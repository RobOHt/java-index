/*
 * Copyright 2026 Robin Zhong
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;
import com.sun.tools.javac.api.BasicJavacTask;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Symbol.ClassSymbol;
import com.sun.tools.javac.code.Symbol.MethodSymbol;
import com.sun.tools.javac.code.Symbol.VarSymbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeScanner;
import dev.javaindex.classpath.ClasspathProvider;
import dev.javaindex.index.FileSummary;
import dev.javaindex.model.Target;
import dev.javaindex.project.Project;
import dev.javaindex.project.Worktree;
import dev.javaindex.resolve.Resolver;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * Compares java-index with javac on every name in a project. Run it with {@code compare.sh}.
 *
 * <p>javac compiles the sources in memory and says what each name refers to. java-index opens the
 * same project the way its server does and is asked for the definition at the same offsets. Then
 * the usages of every field, enum constant, method and constructor are collected both ways, with
 * the call behind "find references" and {@code java_callers}, and compared as whole lists.
 *
 * <p>Files javac reports an error in are left out: it has no trustworthy answer for them.
 */
public final class CompareWithJavac {
  private CompareWithJavac() {}

  /** A place in a source file. */
  record At(Path file, int offset) {}

  /**
   * A name, and what javac says it refers to: {@code decl} in the project, or {@code member} of
   * {@code binary} in a library. {@code alsoRight} are other places that answer the question as well.
   */
  record Name(
      int offset, String text, String kind, At decl, Set<At> alsoRight, String binary, String member, List<String> params) {}

  /** Where each symbol written in the project is declared. */
  private static final Map<Symbol, At> DECLARED = new IdentityHashMap<>();

  private static final Map<Path, String> TEXT = new ConcurrentHashMap<>();

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println("usage: compare.sh PROJECT_DIR [SOURCE_DIR...]");
      System.exit(2);
    }
    Path out = Path.of(args[0]).toAbsolutePath().normalize();
    Path root = Path.of(args[1]).toRealPath();
    List<Path> dirs = new ArrayList<>();
    for (int i = 2; i < args.length; i++) {
      dirs.add(root.resolve(args[i]));
    }
    if (dirs.isEmpty()) {
      dirs = sourceDirs(root);
    }
    Path cache = Files.createDirectories(out.resolve("cache"));
    List<Path> jars = new ClasspathProvider(cache, ForkJoinPool.commonPool()).classpath(root, List.of()).get();

    List<String> rows = Collections.synchronizedList(new ArrayList<>());
    Map<Path, List<Name>> names = askJavac(files(dirs), jars, root, rows);

    Project project = new Project(cache);
    Worktree worktree = project.open(root, jars.stream().map(Path::toString).toList());
    worktree.ready().get();
    worktree.awaitClasspath(120_000);

    compareNames(worktree, root, names, rows);
    compareUsages(worktree, root, names, rows);
    Path report = out.resolve(root.getFileName() + ".tsv");
    Collections.sort(rows);
    Files.write(report, rows);
    System.out.println("\nevery difference: " + report);
    System.exit(0); // the project's pools are still up
  }

  /** Every {@code src/<set>/java} below {@code root}, outside build output. */
  private static List<Path> sourceDirs(Path root) throws IOException {
    try (Stream<Path> s = Files.walk(root)) {
      return s.filter(p -> p.endsWith("java") && p.getParent().getParent() != null && p.getParent().getParent().endsWith("src"))
          .filter(p -> !root.relativize(p).toString().matches(".*\\b(target|build|out)\\b.*"))
          .filter(Files::isDirectory)
          .toList();
    }
  }

  private static List<Path> files(List<Path> dirs) throws IOException {
    List<Path> out = new ArrayList<>();
    for (Path dir : dirs) {
      try (Stream<Path> s = Files.walk(dir)) {
        s.filter(p -> p.toString().endsWith(".java") && !p.endsWith("module-info.java")).forEach(out::add);
      }
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // javac's side

  private static Map<Path, List<Name>> askJavac(List<Path> files, List<Path> jars, Path root, List<String> rows)
      throws IOException {
    var javac = ToolProvider.getSystemJavaCompiler();
    var problems = new DiagnosticCollector<JavaFileObject>();
    var manager = javac.getStandardFileManager(problems, null, StandardCharsets.UTF_8);
    String classpath = jars.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    List<String> options = List.of("-proc:none", "-nowarn", "-Xmaxerrs", "1000000", "-cp", classpath);
    var task = (JavacTask) javac.getTask(null, manager, problems, options, null, manager.getJavaFileObjectsFromPaths(files));
    List<CompilationUnitTree> units = new ArrayList<>();
    task.parse().forEach(units::add);
    task.analyze();
    Types types = Types.instance(((BasicJavacTask) task).getContext());

    Set<Path> broken = new HashSet<>();
    for (Diagnostic<? extends JavaFileObject> d : problems.getDiagnostics()) {
      if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null) {
        Path file = Path.of(d.getSource().toUri());
        broken.add(file);
        rows.add("javac error\t" + root.relativize(file) + ":" + d.getLineNumber() + "\t" + d.getMessage(null).lines().findFirst().orElse(""));
      }
    }
    System.out.printf("javac read %,d files, %,d of them with errors (left out)%n", files.size(), broken.size());

    for (CompilationUnitTree unit : units) {
      Path file = Path.of(unit.getSourceFile().toUri());
      TEXT.put(file, Files.readString(file));
      new Declarations(file).scan((JCTree) unit);
    }
    Map<Path, List<Name>> out = new TreeMap<>();
    for (CompilationUnitTree unit : units) {
      Path file = Path.of(unit.getSourceFile().toUri());
      if (!broken.contains(file)) {
        Uses uses = new Uses((JCTree.JCCompilationUnit) unit, file, types);
        uses.scan((JCTree) unit);
        out.put(file, uses.names);
      }
    }
    return out;
  }

  /** Finds where everything written in a file is declared. */
  private static final class Declarations extends TreeScanner {
    private final Path file;
    private final String text;

    Declarations(Path file) {
      this.file = file;
      this.text = TEXT.get(file);
    }

    /** javac puts a class or type parameter at its keyword or annotations: the name comes after. */
    private void nameAfter(Symbol s, int from, String name) {
      Matcher m = Pattern.compile("(?<![\\p{L}\\p{N}_$])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}_$])").matcher(text);
      if (s != null && from >= 0 && m.find(from)) {
        DECLARED.put(s, new At(file, m.start()));
      }
    }

    /** Leaves out what javac made up, such as default constructors: its name isn't in the text. */
    private void nameAt(Symbol s, int offset, String name) {
      if (s != null && offset >= 0 && text.startsWith(name, offset)) {
        DECLARED.put(s, new At(file, offset));
      }
    }

    @Override
    public void visitClassDef(JCTree.JCClassDecl t) {
      if (!t.name.isEmpty()) {
        nameAfter(t.sym, t.pos, t.name.toString());
      }
      super.visitClassDef(t);
    }

    @Override
    public void visitMethodDef(JCTree.JCMethodDecl t) {
      if (t.sym != null && (t.sym.flags() & (Flags.GENERATEDCONSTR | Flags.GENERATED_MEMBER)) == 0) {
        nameAt(t.sym, t.pos, (t.sym.isConstructor() ? t.sym.owner.name : t.name).toString());
      }
      super.visitMethodDef(t);
    }

    @Override
    public void visitVarDef(JCTree.JCVariableDecl t) {
      nameAt(t.sym, t.pos, t.name.toString());
      super.visitVarDef(t);
    }

    @Override
    public void visitTypeParameter(JCTree.JCTypeParameter t) {
      nameAfter(t.type == null ? null : t.type.tsym, t.pos, t.name.toString());
      super.visitTypeParameter(t);
    }
  }

  /** Collects every name in a file that refers to something. */
  private static final class Uses extends TreeScanner {
    final List<Name> names = new ArrayList<>();
    private final JCTree.JCCompilationUnit unit;
    private final Path file;
    private final String text;
    private final Types types;
    /** The T of {@code new T(...)}, which stands for the constructor. */
    private final Map<JCTree, Symbol> constructors = new IdentityHashMap<>();
    /** The T of {@code new T(...) {...}}, which stands for T or whichever constructor it calls. */
    private final Set<JCTree> anonymous = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<JCTree, String> kinds = new IdentityHashMap<>();

    Uses(JCTree.JCCompilationUnit unit, Path file, Types types) {
      this.unit = unit;
      this.file = file;
      this.text = TEXT.get(file);
      this.types = types;
    }

    @Override
    public void visitNewClass(JCTree.JCNewClass t) {
      JCTree name = t.clazz;
      if (name instanceof JCTree.JCAnnotatedType a) {
        name = a.underlyingType;
      }
      if (name instanceof JCTree.JCTypeApply a) {
        name = a.clazz;
      }
      if (t.def != null) {
        anonymous.add(name);
      } else if (t.constructor != null) {
        constructors.put(name, t.constructor);
      }
      super.visitNewClass(t);
    }

    @Override
    public void visitAnnotation(JCTree.JCAnnotation t) {
      for (JCTree arg : t.args) {
        if (arg instanceof JCTree.JCAssign assign) {
          kinds.put(assign.lhs, "annotation attribute");
        }
      }
      super.visitAnnotation(t);
    }

    @Override
    public void visitCase(JCTree.JCCase t) {
      for (JCTree label : t.labels) {
        if (label instanceof JCTree.JCConstantCaseLabel c
            && c.expr instanceof JCTree.JCIdent name
            && name.sym != null
            && (name.sym.flags() & Flags.ENUM) != 0) {
          kinds.put(name, "enum constant in a case label");
        }
      }
      super.visitCase(t);
    }

    @Override
    public void visitPackageDef(JCTree.JCPackageDecl t) {}

    @Override
    public void visitImport(JCTree.JCImport t) {
      if (!t.staticImport) { // a static import names every overload, so it has no one answer
        super.visitImport(t);
      }
    }

    @Override
    public void visitVarDef(JCTree.JCVariableDecl t) {
      super.visitVarDef(t);
      At at = DECLARED.get(t.sym);
      if (at != null && !(t.sym.owner instanceof ClassSymbol) && at.equals(new At(file, t.pos))) {
        names.add(new Name(t.pos, t.name.toString(), "local or parameter, where it is declared", at, Set.of(), null, null, null));
      }
    }

    @Override
    public void visitIdent(JCTree.JCIdent t) {
      add(t, t.pos, t.name.toString(), t.sym);
    }

    @Override
    public void visitSelect(JCTree.JCFieldAccess t) {
      super.visitSelect(t);
      add(t, TreeInfo.getEndPos(t, unit.endPositions) - t.name.length(), t.name.toString(), t.sym);
    }

    @Override
    public void visitReference(JCTree.JCMemberReference t) {
      super.visitReference(t);
      if (!t.name.contentEquals("<init>")) {
        add(t, TreeInfo.getEndPos(t, unit.endPositions) - t.name.length(), t.name.toString(), t.sym);
      }
    }

    private void add(JCTree tree, int offset, String name, Symbol symbol) {
      // Trees javac made up (an enum constant's type, a lambda parameter's) don't match the text.
      if (symbol == null || offset < 0 || !text.startsWith(name, offset) || Set.of("this", "super", "class").contains(name)) {
        return;
      }
      Symbol s = constructors.getOrDefault(tree, symbol).baseSymbol();
      if (s instanceof Symbol.PackageSymbol || s.type == null || s.type.hasTag(TypeTag.ERROR)) {
        return;
      }
      ClassSymbol owner = s.owner instanceof ClassSymbol c ? c : null;
      String kind = kinds.getOrDefault(tree, kind(s, owner, tree));
      At decl = DECLARED.get(s);
      if (decl == null && owner != null && DECLARED.containsKey(owner)) {
        // Written nowhere: an implicit constructor leads to its class, a record's accessor to its component.
        decl = s.isConstructor() ? DECLARED.get(owner) : component(owner, s);
      } else if (decl == null && owner == null && s instanceof VarSymbol && s.owner != null && s.owner.owner instanceof ClassSymbol r) {
        decl = component(r, s); // the parameter of a compact constructor
      }
      if (decl != null) {
        Set<At> also = new HashSet<>();
        if (anonymous.contains(tree)) {
          for (Symbol m : s.members().getSymbols()) {
            if (m.isConstructor() && DECLARED.containsKey(m)) {
              also.add(DECLARED.get(m));
            }
          }
        }
        names.add(new Name(offset, name, kind, decl, also, null, null, null));
        return;
      }
      ClassSymbol library = s instanceof ClassSymbol c ? c : owner;
      if (library == null || DECLARED.containsKey(library) || library.name.contentEquals("Array")) {
        return; // an enum's values(), an array's length
      }
      List<String> params = null;
      if (s instanceof MethodSymbol m) {
        params = m.type.getParameterTypes().stream().map(this::erased).toList();
      }
      names.add(
          new Name(offset, name, kind, null, anonymous.contains(tree) ? Set.of(new At(file, 0)) : Set.of(),
              library.flatName().toString().replace('.', '/'), s instanceof ClassSymbol ? null : s.name.toString(), params));
    }

    private static At component(ClassSymbol record, Symbol s) {
      for (Symbol m : record.members().getSymbolsByName(s.name)) {
        if (m instanceof VarSymbol && DECLARED.containsKey(m)) {
          return DECLARED.get(m);
        }
      }
      return null;
    }

    private static String kind(Symbol s, ClassSymbol owner, JCTree tree) {
      if (s instanceof Symbol.TypeVariableSymbol) {
        return "type variable";
      }
      if (s instanceof ClassSymbol) {
        return "class";
      }
      if (s instanceof MethodSymbol) {
        return s.isConstructor() ? "constructor" : tree instanceof JCTree.JCMemberReference ? "method reference" : "method";
      }
      return owner != null ? "field" : "local or parameter";
    }

    /** A parameter type the way {@link Target#erased} writes it. */
    private String erased(Type t) {
      if (t.hasTag(TypeTag.ARRAY)) {
        return erased(((Type.ArrayType) t).elemtype) + "[]";
      }
      return t.hasTag(TypeTag.TYPEVAR) ? "?" : t.isPrimitive() ? t.toString() : types.erasure(t).tsym.name.toString();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Name by name

  private static void compareNames(Worktree w, Path root, Map<Path, List<Name>> names, List<String> rows) {
    Map<String, int[]> tally = new ConcurrentHashMap<>();
    names.entrySet().parallelStream().forEach(e -> {
      Resolver resolver = resolver(w, e.getKey());
      for (Name n : e.getValue()) {
        List<Target> targets = resolver == null ? List.of() : resolver.definition(n.offset);
        Target got = targets.isEmpty() ? null : targets.get(0);
        int verdict = got == null ? 1 : right(n, got) ? 0 : 2;
        tally.computeIfAbsent(n.kind, k -> new int[3]);
        synchronized (tally) {
          tally.get(n.kind)[verdict]++;
        }
        if (verdict > 0) {
          rows.add(String.join("\t", verdict == 1 ? "no answer" : "wrong", n.kind, show(root, new At(e.getKey(), n.offset)), n.text,
              "javac: " + (n.decl != null ? show(root, n.decl) : n.binary + (n.member == null ? "" : "#" + n.member + n.params)),
              "java-index: " + show(root, got)));
        }
      }
    });
    System.out.printf("%n%-42s%10s%10s%12s%10s%n", "names", "checked", "right", "no answer", "wrong");
    int[] all = new int[3];
    new TreeMap<>(tally).forEach((kind, n) -> {
      line(kind, n);
      for (int i = 0; i < 3; i++) {
        all[i] += n[i];
      }
    });
    line("all", all);
  }

  private static void line(String label, int[] n) {
    int total = n[0] + n[1] + n[2];
    System.out.printf("%-42s%,10d%9.1f%%%,12d%,10d%n", label, total, 100.0 * n[0] / total, n[1], n[2]);
  }

  private static Resolver resolver(Worktree w, Path file) {
    String rel = w.rel(file);
    String text = w.text(rel);
    FileSummary summary = w.summary(rel);
    return text == null || summary == null ? null : new Resolver(w.universe(), text, summary, w.root().resolve(rel));
  }

  private static boolean right(Name n, Target got) {
    if (got instanceof Target.Source s) {
      At at = new At(s.file(), s.start());
      return at.equals(n.decl) || n.alsoRight.contains(at);
    }
    Target.Binary b = (Target.Binary) got;
    if (!b.classBinary().equals(n.binary)) {
      return false;
    }
    boolean constructor = b.member() != null && b.kind().name().equals("CONSTRUCTOR");
    if (n.member == null) {
      return b.member() == null || constructor && !n.alsoRight.isEmpty();
    }
    if (b.member() == null) {
      return n.member.equals("<init>"); // java-index shows a library class rather than its constructor
    }
    if (!(constructor ? n.member.equals("<init>") : n.member.equals(b.member()))) {
      return false;
    }
    if (n.params == null) {
      return true;
    }
    if (b.arity() != n.params.size()) {
      return false;
    }
    for (int i = 0; b.erasedParams() != null && i < n.params.size(); i++) {
      String p = b.erasedParams().get(i);
      if (!p.startsWith("?") && !p.equals(n.params.get(i))) {
        return false;
      }
    }
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // Usage lists

  private static void compareUsages(Worktree w, Path root, Map<Path, List<Name>> names, List<String> rows) {
    Map<At, String> members = new ConcurrentHashMap<>();
    Set<String> memberNames = new HashSet<>();
    DECLARED.forEach((s, at) -> {
      if (s.owner instanceof ClassSymbol && !(s instanceof Symbol.TypeSymbol) && names.containsKey(at.file)) {
        members.put(at, (s.flags() & Flags.ENUM) != 0 ? "enum constant" : s instanceof VarSymbol ? "field" : s.isConstructor() ? "constructor" : "method");
        memberNames.add((s.isConstructor() ? s.owner.name : s.name).toString());
      }
    });

    Map<At, Set<At>> expected = new ConcurrentHashMap<>();
    Map<At, Set<At>> either = new ConcurrentHashMap<>(); // uses javac allows several answers for
    names.forEach((file, list) -> list.forEach(n -> {
      At use = new At(file, n.offset);
      if (!use.equals(n.decl) && n.decl != null && members.containsKey(n.decl)) {
        expected.computeIfAbsent(n.decl, k -> new HashSet<>()).add(use);
      }
      n.alsoRight.forEach(at -> either.computeIfAbsent(at, k -> new HashSet<>()).add(use));
    }));

    Map<At, Set<At>> found = new ConcurrentHashMap<>();
    Pattern word = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");
    names.keySet().parallelStream().forEach(file -> {
      Resolver resolver = resolver(w, file);
      if (resolver == null) {
        return;
      }
      String text = TEXT.get(file);
      Set<String> here = word.matcher(text).results().map(m -> m.group()).filter(memberNames::contains).collect(Collectors.toSet());
      for (String name : here) {
        for (Resolver.Occurrence o : resolver.occurrences(name)) {
          At use = new At(file, o.start());
          if (text.startsWith("import ", text.lastIndexOf('\n', o.start() - 1) + 1)) {
            continue;
          }
          for (Target t : o.targets()) {
            if (t instanceof Target.Source s) {
              At decl = new At(s.file(), s.start());
              if (members.containsKey(decl) && !decl.equals(use)) {
                found.computeIfAbsent(decl, k -> ConcurrentHashMap.newKeySet()).add(use);
              }
            }
          }
        }
      }
    });

    Map<String, int[]> tally = new TreeMap<>();
    members.forEach((decl, kind) -> {
      Set<At> want = expected.getOrDefault(decl, Set.of());
      Set<At> got = found.getOrDefault(decl, Set.of());
      Set<At> fine = either.getOrDefault(decl, Set.of());
      List<At> missing = want.stream().filter(u -> !got.contains(u)).toList();
      List<At> extra = got.stream().filter(u -> !want.contains(u) && !fine.contains(u)).toList();
      int[] n = tally.computeIfAbsent(kind, k -> new int[4]);
      n[0]++;
      n[1] += missing.isEmpty() && extra.isEmpty() ? 1 : 0;
      n[2] += missing.isEmpty() ? 0 : 1;
      n[3] += extra.isEmpty() ? 0 : 1;
      missing.forEach(u -> rows.add(String.join("\t", "usage missing", kind, show(root, decl), show(root, u))));
      extra.forEach(u -> rows.add(String.join("\t", "usage false", kind, show(root, decl), show(root, u))));
    });
    System.out.printf("%n%-42s%10s%10s%12s%10s%n", "usage lists", "declared", "exact", "miss a use", "false one");
    tally.forEach((kind, n) -> System.out.printf("%-42s%,10d%9.1f%%%,12d%,10d%n", kind, n[0], 100.0 * n[1] / n[0], n[2], n[3]));
  }

  // ---------------------------------------------------------------------------------------------

  private static String show(Path root, Target t) {
    if (t == null) {
      return "-";
    }
    return t instanceof Target.Source s
        ? show(root, new At(s.file(), s.start()))
        : t instanceof Target.Binary b ? b.classBinary() + (b.member() == null ? "" : "#" + b.member() + b.erasedParams()) : "";
  }

  private static String show(Path root, At at) {
    String text = TEXT.computeIfAbsent(at.file, f -> {
      try {
        return Files.readString(f);
      } catch (IOException e) {
        return "";
      }
    });
    int offset = Math.min(at.offset, text.length());
    long line = 1 + text.substring(0, offset).chars().filter(c -> c == '\n').count();
    int from = text.lastIndexOf('\n', offset - 1) + 1;
    int to = text.indexOf('\n', offset);
    return root.relativize(at.file) + ":" + line + ":" + (offset - from + 1) + " " + text.substring(from, to < 0 ? text.length() : to).strip();
  }
}
