/*
 * Copyright 2026 Gobinath Loganathan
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

package dev.javaindex.resolve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.javaindex.classpath.Dependencies;
import dev.javaindex.index.FileSummary;
import dev.javaindex.index.Snapshot;
import dev.javaindex.index.Summarizer;
import dev.javaindex.index.WorktreeIndex;
import dev.javaindex.model.Member;
import dev.javaindex.model.Target;
import dev.javaindex.model.Universe;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResolverTest {
  private static final Path ROOT = Path.of("/project");

  private final Map<String, String> sources = new LinkedHashMap<>();

  private void file(String rel, String text) {
    sources.put(rel, text);
  }

  /** Resolves at the {@code nth} occurrence of {@code needle} in {@code rel}. */
  private Target resolve(String rel, String needle, int nth) {
    String text = sources.get(rel);
    int offset = -1;
    for (int i = 0; i < nth; i++) {
      offset = text.indexOf(needle, offset + 1);
    }
    assertTrue(offset >= 0, "needle not found: " + needle);
    List<Target> targets = resolver(rel, text).definition(offset + 1);
    return targets.isEmpty() ? null : targets.get(0);
  }

  /** Resolves in {@code text}, which may have been edited since {@code rel} was summarized. */
  private Resolver resolver(String rel, String text) {
    Map<String, FileSummary> summaries = new HashMap<>();
    sources.forEach(
        (r, source) -> summaries.put(r, Summarizer.summarize(Summarizer.hash(source), r, source)));
    WorktreeIndex index = new WorktreeIndex(Snapshot.of(summaries));
    Universe u = new Universe(index, ROOT, Dependencies.EMPTY, Dependencies.jdk());
    return new Resolver(u, text, summaries.get(rel), ROOT.resolve(rel));
  }

  private Target resolve(String rel, String needle) {
    return resolve(rel, needle, 1);
  }

  /** Asserts the target is the identifier {@code name} in {@code rel} (its nth occurrence). */
  private void assertSource(Target target, String rel, String name, int nth) {
    assertTrue(target instanceof Target.Source, "expected source target, got " + target);
    Target.Source s = (Target.Source) target;
    assertEquals(ROOT.resolve(rel), s.file());
    String text = sources.get(rel);
    int offset = -1;
    for (int i = 0; i < nth; i++) {
      offset = text.indexOf(name, offset + 1);
    }
    assertEquals(offset, s.start(), "wrong position for " + name);
  }

  @Test
  void resolvesTypesFieldsMethodsAndLocals() {
    file(
        "src/a/Repo.java",
        """
        package a;
        import java.util.List;
        public class Repo<T> {
          public List<T> items;
          public T first() { return null; }
          public static Repo<String> create() { return new Repo<>(); }
          public Repo() {}
          public Repo(int capacity) {}
        }
        """);
    file(
        "src/b/Service.java",
        """
        package b;
        import a.Repo;
        import java.util.*;
        public class Service {
          private final Repo<Item> repo = new Repo<>(10);
          static class Item { String label; void ping() {} }
          void run(Map<String, Item> byName) {
            Item local = repo.first();
            local.ping();
            byName.get("x").label.length();
            var list = new ArrayList<Item>();
            for (var it : list) { it.ping(); }
            repo.items.get(0).ping();
            Runnable r = () -> local.ping();
            Repo.create().first().length();
          }
        }
        """);

    assertSource(resolve("src/b/Service.java", "Repo<Item>"), "src/a/Repo.java", "Repo", 1);
    // new Repo<>(10) goes to the int constructor
    assertSource(resolve("src/b/Service.java", "Repo<>(10)"), "src/a/Repo.java", "Repo(int", 1);
    assertSource(resolve("src/b/Service.java", "first()"), "src/a/Repo.java", "first", 1);
    assertSource(resolve("src/b/Service.java", "local.ping", 1), "src/b/Service.java", "local", 1);
    assertSource(resolve("src/b/Service.java", "ping();", 1), "src/b/Service.java", "ping", 1);
    assertSource(resolve("src/b/Service.java", "label.length"), "src/b/Service.java", "label", 1);
    assertSource(resolve("src/b/Service.java", "ping(); }"), "src/b/Service.java", "ping", 1);
    assertSource(resolve("src/b/Service.java", "items.get"), "src/a/Repo.java", "items", 1);
    assertSource(resolve("src/b/Service.java", "ping();\n    Runnable"), "src/b/Service.java", "ping", 1);
    assertSource(resolve("src/b/Service.java", "create()"), "src/a/Repo.java", "create", 1);

    // JDK members resolve to bytecode targets
    Target length = resolve("src/b/Service.java", "length()", 1);
    assertTrue(length instanceof Target.Binary b && b.classBinary().equals("java/lang/String"));
    Target get = resolve("src/b/Service.java", "get(\"x\")");
    assertTrue(get instanceof Target.Binary b && b.classBinary().equals("java/util/Map"));
    assertEquals(Member.Kind.METHOD, ((Target.Binary) get).kind());
    // String from Repo<String>.first()
    Target length2 = resolve("src/b/Service.java", "length()", 2);
    assertTrue(length2 instanceof Target.Binary b && b.classBinary().equals("java/lang/String"));
  }

  @Test
  void resolvesInheritanceAnonymousClassesAndStaticImports() {
    file(
        "src/a/Base.java",
        """
        package a;
        public abstract class Base {
          protected int count;
          public static final String NAME = "n";
          protected void inherited() {}
          public interface Listener { void onEvent(String e); }
        }
        """);
    file(
        "src/a/Child.java",
        """
        package a;
        import static a.Base.NAME;
        public class Child extends Base {
          void go() {
            inherited();
            count++;
            NAME.length();
            Listener l = new Listener() {
              @Override public void onEvent(String e) { inherited(); e.trim(); }
            };
            l.onEvent(NAME);
            this.inherited();
            Base.Listener other = null;
          }
          enum Mode { ON, OFF; Mode flip() { return this == ON ? OFF : ON; } }
          record Point(int x, int y) { int sum() { return x + y(); } }
        }
        """);
    assertSource(resolve("src/a/Child.java", "inherited();", 1), "src/a/Base.java", "inherited", 1);
    assertSource(resolve("src/a/Child.java", "count++"), "src/a/Base.java", "count", 1);
    assertSource(resolve("src/a/Child.java", "NAME.length"), "src/a/Base.java", "NAME", 1);
    assertSource(resolve("src/a/Child.java", "Listener l"), "src/a/Base.java", "Listener", 1);
    assertSource(resolve("src/a/Child.java", "inherited(); e"), "src/a/Base.java", "inherited", 1);
    assertSource(resolve("src/a/Child.java", "onEvent(NAME)"), "src/a/Base.java", "onEvent", 1);
    assertSource(resolve("src/a/Child.java", "inherited();\n", 2), "src/a/Base.java", "inherited", 1);
    assertSource(resolve("src/a/Child.java", "Listener other"), "src/a/Base.java", "Listener", 1);
    assertSource(resolve("src/a/Child.java", "OFF :"), "src/a/Child.java", "OFF", 1);
    assertSource(resolve("src/a/Child.java", "x + "), "src/a/Child.java", "x,", 1);
    assertSource(resolve("src/a/Child.java", "y()"), "src/a/Child.java", "y)", 1);
    Target trim = resolve("src/a/Child.java", "trim");
    assertTrue(trim instanceof Target.Binary b && b.classBinary().equals("java/lang/String"));
  }

  @Test
  void parameterInItsOwnHeaderIsNotTheField() {
    file(
        "src/a/Pet.java",
        """
        package a;
        import java.util.List;
        public class Pet {
          @interface Tag { String value(); }
          private String name;
          private List<String> visits;
          private int[] ages;
          Pet(@Tag("name") final String name, List<String> visits, int... ages) {
            this.name = name;
          }
          Pet(@a.Pet.Tag("x") String name) {}
          void rename(int visits, String name) { this.name = name; }
          interface Listener { void renamed(String name); }
          Listener log = new Listener() {
            String name = "log";
            @Override public void renamed(String name) { name.trim(); }
          };
        }
        """);
    String pet = "src/a/Pet.java";
    // each parameter is its own declaration, with or without a body to come
    assertSource(resolve(pet, "name, List"), pet, "name, List", 1);
    assertSource(resolve(pet, "visits, int..."), pet, "visits, int...", 1);
    assertSource(resolve(pet, "ages)"), pet, "ages)", 1);
    assertSource(resolve(pet, "name) {}"), pet, "name) {}", 1);
    assertSource(resolve(pet, "visits, String"), pet, "visits, String", 1);
    assertSource(resolve(pet, "name) { this"), pet, "name) { this", 1);
    assertSource(resolve(pet, "name);"), pet, "name);", 1);
    assertSource(resolve(pet, "name) { name.trim"), pet, "name) { name.trim", 1);
    // what the header says about a parameter still resolves in the class
    assertSource(resolve(pet, "Tag(\"name\")"), pet, "Tag", 1);
    // and in the body both are in scope
    assertSource(resolve(pet, "name = name", 1), pet, "name;", 1);
    assertSource(resolve(pet, "name;\n  }", 1), pet, "name, List", 1);
  }

  @Test
  void onlyAMethodHeaderDeclaresParameters() {
    file(
        "src/a/Shapes.java",
        """
        package a;
        public class Shapes {
          static final int MIN = 0, MAX = 9;
          @interface Null {}
          int[][] rows;
          String names, one;
          Shapes(int[]... rows) {}
          <T> Shapes(@a.Shapes.Null String one, String @Null [] names) {}
          static boolean check(boolean low, boolean high) { return low && high; }
          static final boolean SANE = check(MIN < MAX, MAX > MIN);
          enum Range { SMALL(MIN < MAX, MAX > MIN); Range(boolean low, boolean high) {} }
        }
        """);
    String shapes = "src/a/Shapes.java";
    assertSource(resolve(shapes, "rows)"), shapes, "rows)", 1);
    assertSource(resolve(shapes, "one, String"), shapes, "one, String", 1);
    assertSource(resolve(shapes, "names)"), shapes, "names)", 1);
    // comparisons, though `MAX, MAX > MIN` could be the end of a type and a name
    assertSource(resolve(shapes, "MIN);", 1), shapes, "MIN", 1);
    assertSource(resolve(shapes, "MIN);", 2), shapes, "MIN", 1);
  }

  @Test
  void anUnfinishedCallLeavesTheFieldsBelowItAlone() {
    file(
        "src/a/Store.java",
        """
        package a;
        class Store {
          int size = 1;
          @Deprecated
          private final String owner = "x";
          static final int LIMIT = 3;
          @Deprecated String label;
        }
        """);
    // someone is typing: the text doesn't parse, and the summary is from when it last did
    String typing = sources.get("src/a/Store.java").replace("int size = 1;", "int size = foo(");
    Resolver resolver = resolver("src/a/Store.java", typing);
    for (String field : List.of("owner =", "LIMIT =", "label;")) {
      Symbol symbol = resolver.symbolAt(typing.indexOf(field) + 1);
      assertEquals(Symbol.Kind.FIELD, symbol == null ? null : symbol.kind(), field);
    }
  }

  @Test
  void annotationAttributesBelongToTheAnnotation() {
    file(
        "src/a/Column.java",
        """
        package a;
        public @interface Column {
          String name() default "";
          Class<?> value() default Object.class;
          Index[] indexes() default {};
          @interface Index { String name(); }
        }
        """);
    file(
        "src/b/Owner.java",
        """
        package b;
        import a.Column;
        public class Owner {
          @Column(name = "owner_name", value = Owner.class)
          private String name;
          @Column(indexes = {@Column.Index(name = "by_value")})
          private Object value;
          @Missing(name = "x")
          void use(String s) { use(name = s); }
        }
        """);
    String owner = "src/b/Owner.java";
    assertSource(resolve(owner, "name = \"owner_name\""), "src/a/Column.java", "name", 1);
    assertSource(resolve(owner, "value = Owner"), "src/a/Column.java", "value", 1);
    assertSource(resolve(owner, "indexes ="), "src/a/Column.java", "indexes", 1);
    assertSource(resolve(owner, "Index(name"), "src/a/Column.java", "Index {", 1);
    assertSource(resolve(owner, "name = \"by_value\""), "src/a/Column.java", "name", 2);
    // an annotation we can't find: nothing, and never the field of that name
    assertNull(resolve(owner, "name = \"x\""));
    // an assignment as an argument is still an assignment
    assertSource(resolve(owner, "name = s"), owner, "name;", 1);
  }

  @Test
  void caseLabelsNameTheEnumsConstants() {
    file("src/a/Mode.java", "package a;\npublic enum Mode { READ, WRITE, String }\n");
    file(
        "src/a/Store.java",
        """
        package a;
        public class Store {
          static final Object READ = null;
          static final int MAX = 3;
          Mode mode() { return null; }
          int run(Mode mode, int size) {
            switch (mode) {
              case READ:
                { size++; }
              case WRITE: break;
              case String: break;
            }
            switch (size) { case MAX: return 1; }
            return switch (this.mode()) {
              case WRITE, READ -> 2;
              default -> 3;
            };
          }
        }
        """);
    String store = "src/a/Store.java";
    // the constant, not a field or a class that happens to have its name
    assertSource(resolve(store, "READ:"), "src/a/Mode.java", "READ", 1);
    assertSource(resolve(store, "WRITE:"), "src/a/Mode.java", "WRITE", 1);
    assertSource(resolve(store, "String:"), "src/a/Mode.java", "String", 1);
    assertSource(resolve(store, "WRITE, READ"), "src/a/Mode.java", "WRITE", 1);
    assertSource(resolve(store, "READ ->"), "src/a/Mode.java", "READ", 1);
    // in a switch over anything else a label is an ordinary constant
    assertSource(resolve(store, "MAX:"), store, "MAX", 1);
  }

  @Test
  void constructsNestedClassesThroughTheirOuterClass() {
    file(
        "src/a/Schema.java",
        """
        package a;
        public class Schema {
          public static class Empty {}
          public static class Request {
            public Request(String id) {}
            public Request(String id, int size) {}
          }
          static Object Empty() { return null; }
        }
        """);
    file(
        "src/b/Client.java",
        """
        package b;
        import a.Schema;
        class Client {
          Object empty = new Schema.Empty();
          Object sized = new Schema.Request("1", 2);
          Object plain = new a.Schema.Request("1");
        }
        """);
    String client = "src/b/Client.java";
    assertSource(resolve(client, "Empty()"), "src/a/Schema.java", "Empty {", 1);
    assertSource(resolve(client, "Request(\"1\", 2"), "src/a/Schema.java", "Request(String id, int", 1);
    assertSource(resolve(client, "Request(\"1\");"), "src/a/Schema.java", "Request(String id)", 1);
  }

  @Test
  void picksOverloadForStringConcatenationArgument() {
    file(
        "src/a/Mapper.java",
        """
        package a;
        public class Mapper {
          public <T> T read(java.io.Reader src, Class<T> type) { return null; }
          public <T> T read(String content, Class<T> type) { return null; }
          void use(int value, StringBuilder sb) {
            read("{\\"v\\":" + value + "}", Mapper.class);
            read(value + 1 + "x", Mapper.class);
            read("" + sb.length(), Mapper.class);
          }
        }
        """);
    for (int nth = 1; nth <= 3; nth++) {
      assertSource(
          resolve("src/a/Mapper.java", "read(", nth + 2), "src/a/Mapper.java", "read", 2);
    }
  }

  @Test
  void picksOverloadForMapForEachLambdaParameters() {
    file(
        "src/a/Names.java",
        """
        package a;
        import java.util.Map;
        public class Names {
          static String qualify(String prefix, String name) { return null; }
          static String[] qualify(String prefix, String[] names) { return null; }
          void use(Map<String, String[]> byAlias) {
            byAlias.forEach((alias, columns) -> {
              for (String c : qualify(alias, columns)) {}
            });
          }
        }
        """);
    assertSource(resolve("src/a/Names.java", "qualify(alias"), "src/a/Names.java", "qualify", 2);
  }

  @Test
  void typesConditionalWithNullBranch() {
    file(
        "src/a/Cascades.java",
        """
        package a;
        public class Cascades {
          static boolean isEmpty(String s) { return true; }
          static boolean isEmpty(Object[] array) { return true; }
          static String[] values() { return null; }
          void use(boolean none) {
            final var picked = none ? null : values();
            isEmpty(picked);
          }
        }
        """);
    assertSource(
        resolve("src/a/Cascades.java", "isEmpty(picked"), "src/a/Cascades.java", "isEmpty", 2);
  }

  @Test
  void leavesOverloadUnresolvedWhenArgumentTypeIsUnknown() {
    file(
        "src/a/Pick.java",
        """
        package a;
        public class Pick {
          static void take(String s) {}
          static void take(Integer i) {}
          void use() {
            take(Missing.value());
          }
        }
        """);
    assertNull(resolve("src/a/Pick.java", "take(Missing"));
  }

  @Test
  void picksOverloadByShapeOfFunctionalArgument() {
    file(
        "src/a/Group.java",
        """
        package a;
        import java.util.function.Function;
        public class Group<T> {
          public interface Action<T, U, X> { void accept(T listener, U event, X param); }
          public interface Listener { void onLoad(String event, Integer type); }
          public <R, U, X> R fire(U event, X param, Function<T, R> fun) { return null; }
          public <U, X> void fire(U event, X param, Action<T, U, X> action) {}
          void use(Group<Listener> group) {
            group.fire("e", 1, Listener::onLoad);
            group.fire("e", 1, (l, e, p) -> {});
            group.fire("e", 1, l -> null);
          }
        }
        """);
    assertSource(resolve("src/a/Group.java", "fire(\"e\"", 1), "src/a/Group.java", "fire", 2);
    assertSource(resolve("src/a/Group.java", "fire(\"e\"", 2), "src/a/Group.java", "fire", 2);
    assertSource(resolve("src/a/Group.java", "fire(\"e\"", 3), "src/a/Group.java", "fire", 1);
  }

  @Test
  void picksOverloadForArithmeticArgument() {
    file(
        "src/a/Money.java",
        """
        package a;
        public class Money {
          static Money valueOf(double d) { return null; }
          static Money valueOf(long l) { return null; }
          int hours() { return 1; }
          void use(Money a, Money b, double rate) {
            valueOf(a.hours() + b.hours() * 2);
            valueOf(-a.hours() + rate);
          }
        }
        """);
    assertSource(resolve("src/a/Money.java", "valueOf(a.hours"), "src/a/Money.java", "valueOf", 2);
    assertSource(resolve("src/a/Money.java", "valueOf(-a"), "src/a/Money.java", "valueOf", 1);
  }

  @Test
  void staticImportOfOverloadedMethodIsNoReference() {
    file(
        "src/a/Strings.java",
        """
        package a;
        public class Strings {
          public static String qualify(String p, String n) { return n; }
          public static String[] qualify(String p, String[] n) { return n; }
          public static boolean isEmpty(String s) { return true; }
        }
        """);
    file(
        "src/b/Use.java",
        """
        package b;
        import static a.Strings.isEmpty;
        import static a.Strings.qualify;
        class Use {
          void m() { qualify("a", "b"); isEmpty("c"); }
        }
        """);
    Map<String, FileSummary> summaries = new HashMap<>();
    sources.forEach(
        (r, text) -> summaries.put(r, Summarizer.summarize(Summarizer.hash(text), r, text)));
    Universe u =
        new Universe(
            new WorktreeIndex(Snapshot.of(summaries)), ROOT, Dependencies.EMPTY, Dependencies.jdk());
    String text = sources.get("src/b/Use.java");
    Resolver r = new Resolver(u, text, summaries.get("src/b/Use.java"), ROOT.resolve("src/b/Use.java"));
    // The overloaded name's import line is left out; the call still counts.
    assertEquals(List.of(text.indexOf("qualify(")), r.occurrences("qualify").stream().map(Resolver.Occurrence::start).toList());
    // A single method's import is a reference, as jdtls reports it.
    assertEquals(2, r.occurrences("isEmpty").stream().filter(o -> !o.targets().isEmpty()).count());
  }

  @Test
  void toleratesBrokenBuffers() {
    file(
        "src/a/Ok.java",
        """
        package a;
        public class Ok {
          void m() {
            String s = "unterminated;
            Ok other = new Ok();
            other.m();
          }
        }
        """);
    assertSource(resolve("src/a/Ok.java", "m();"), "src/a/Ok.java", "m()", 1);
  }

  @Test
  void infersGenericMethodsAndLambdaParameters() {
    file(
        "src/a/Person.java",
        """
        package a;
        public class Person implements Comparable<Person> {
          public String getName() { return ""; }
          public int getAge() { return 0; }
          public Address address() { return null; }
          public int compareTo(Person o) { return 0; }
        }
        """);
    file(
        "src/a/Address.java",
        """
        package a;
        public class Address { public String city; }
        """);
    file(
        "src/a/Service.java",
        """
        package a;
        import java.util.*;
        class Service {
          void run(List<Person> people, Map<String, List<Person>> byCity) {
            people.forEach(p -> p.getName());
            people.stream().map(p -> p.address()).map(a -> a.city).filter(c -> c.isEmpty());
            people.stream().map(Person::getName).forEach(n -> n.trim());
            Optional.of(people.get(0)).get().getAge();
            List.of(new Person()).get(0).getName();
            byCity.computeIfAbsent("x", key -> new ArrayList<>()).add(null);
            people.stream().map(p -> { Address addr = p.address(); return addr; }).findFirst().get().city.length();
            Comparator<Person> cmp = (x, y) -> x.getName().compareTo(y.getName());
            Collections.max(people).getAge();
            people.forEach((Person typed) -> typed.address());
          }
        }
        """);
    String svc = "src/a/Service.java";
    // forEach(Consumer<? super T>): p is a Person
    assertSource(resolve(svc, "getName());"), "src/a/Person.java", "getName", 1);
    // map(Function<? super T, ? extends R>) binds R from the lambda body, through two maps
    assertSource(resolve(svc, "city).filter"), "src/a/Address.java", "city", 1);
    Target isEmpty = resolve(svc, "isEmpty");
    assertTrue(isEmpty instanceof Target.Binary b && b.classBinary().equals("java/lang/String"), "" + isEmpty);
    // a method reference binds R from the referenced method's return type
    Target trim = resolve(svc, "trim");
    assertTrue(trim instanceof Target.Binary b && b.classBinary().equals("java/lang/String"), "" + trim);
    // static generic factory: Optional.of(T) -> Optional<Person>
    assertSource(resolve(svc, "getAge();", 1), "src/a/Person.java", "getAge", 1);
    // varargs generic factory: List.of(E...) -> List<Person>
    assertSource(resolve(svc, "getName();\n"), "src/a/Person.java", "getName", 1);
    // lambda parameter typed from a generic parameter: key is the map's key type
    Target key = resolve(svc, "key ->");
    assertTrue(key instanceof Target.Source, "" + key);
    // block lambda: R comes from its return statement
    Target length = resolve(svc, "length()");
    assertTrue(length instanceof Target.Binary b && b.classBinary().equals("java/lang/String"), "" + length);
    // assignment target: Comparator<Person>.compare(T, T) types x and y
    Target compareTo = resolve(svc, "compareTo(y");
    assertTrue(compareTo instanceof Target.Binary b && b.classBinary().equals("java/lang/String"), "" + compareTo);
    assertSource(resolve(svc, "getName());\n    Collections"), "src/a/Person.java", "getName", 1);
    // <T extends Object & Comparable<? super T>> T max(Collection<? extends T>)
    assertSource(resolve(svc, "getAge();", 2), "src/a/Person.java", "getAge", 1);
    // explicitly typed lambda parameter
    assertSource(resolve(svc, "address());\n  }"), "src/a/Person.java", "address", 1);
  }

  @Test
  void resolvesMembersThroughTypeVariableBounds() {
    file(
        "src/a/Entity.java",
        """
        package a;
        public class Entity {
          public Integer getId() { return 0; }
        }
        """);
    file(
        "src/a/Named.java",
        """
        package a;
        public interface Named { String name(); }
        """);
    file(
        "src/a/Util.java",
        """
        package a;
        import java.util.*;
        class Util<E extends Entity> {
          E held;
          static <T extends Entity> T byId(Collection<T> entities, int id) {
            for (T entity : entities) {
              if (entity.getId() == id) { return entity; }
            }
            return null;
          }
          static <T extends Entity & Named> void both(T x) {
            x.getId();
            x.name();
          }
          static <T> void plain(T x) { x.hashCode(); }
          static <T extends Entity> void list(List<T> items) { items.get(0).getId(); }
          void field() { held.getId(); }
        }
        """);
    String util = "src/a/Util.java";
    assertSource(resolve(util, "getId() == id"), "src/a/Entity.java", "getId", 1);
    // intersection bound: each bound's members
    assertSource(resolve(util, "getId();\n    x.name"), "src/a/Entity.java", "getId", 1);
    assertSource(resolve(util, "name();"), "src/a/Named.java", "name", 1);
    // unbounded: Object's members
    Target hash = resolve(util, "hashCode");
    assertTrue(hash instanceof Target.Binary b && b.classBinary().equals("java/lang/Object"), "" + hash);
    // a call returning a type variable
    assertSource(resolve(util, "getId(); }\n  void"), "src/a/Entity.java", "getId", 1);
    // a field typed by the class's type variable
    assertSource(resolve(util, "getId(); }\n}"), "src/a/Entity.java", "getId", 1);
  }

  @Test
  void infersLambdaParametersThroughSelfTypedGenericApis() {
    // The shapes of AssertJ: assertThat(Collection<? extends E>) returns
    // AbstractCollectionAssert<?, ...> with a wildcard self type, and assertThat(List) a
    // ListAssert<E>; allMatch(Predicate<? super ELEMENT>) is inherited through self-typed classes.
    file(
        "src/x/AbstractIterableAssert.java",
        """
        package x;
        import java.util.function.Predicate;
        public abstract class AbstractIterableAssert<
                SELF extends AbstractIterableAssert<SELF, ACTUAL, ELEMENT, ELEMENT_ASSERT>,
                ACTUAL extends Iterable<? extends ELEMENT>,
                ELEMENT,
                ELEMENT_ASSERT>
            implements ObjectEnumerableAssert<SELF, ELEMENT> {
          public SELF hasSize(int expected) { return null; }
          public SELF allMatch(Predicate<? super ELEMENT> predicate) { return null; }
        }
        """);
    file(
        "src/x/ObjectEnumerableAssert.java",
        """
        package x;
        import java.util.function.Predicate;
        public interface ObjectEnumerableAssert<SELF extends ObjectEnumerableAssert<SELF, ELEMENT>, ELEMENT> {
          SELF anyMatch(Predicate<? super ELEMENT> predicate);
        }
        """);
    file(
        "src/x/AbstractListAssert.java",
        """
        package x;
        import java.util.List;
        public abstract class AbstractListAssert<
                SELF extends AbstractListAssert<SELF, ACTUAL, ELEMENT, ELEMENT_ASSERT>,
                ACTUAL extends List<? extends ELEMENT>,
                ELEMENT,
                ELEMENT_ASSERT>
            extends AbstractIterableAssert<SELF, ACTUAL, ELEMENT, ELEMENT_ASSERT> {}
        """);
    file(
        "src/x/AbstractCollectionAssert.java",
        """
        package x;
        import java.util.Collection;
        public abstract class AbstractCollectionAssert<
                SELF extends AbstractCollectionAssert<SELF, ACTUAL, ELEMENT, ELEMENT_ASSERT>,
                ACTUAL extends Collection<? extends ELEMENT>,
                ELEMENT,
                ELEMENT_ASSERT>
            extends AbstractIterableAssert<SELF, ACTUAL, ELEMENT, ELEMENT_ASSERT> {}
        """);
    file(
        "src/x/ListAssert.java",
        """
        package x;
        import java.util.List;
        public class ListAssert<ELEMENT>
            extends AbstractListAssert<ListAssert<ELEMENT>, List<? extends ELEMENT>, ELEMENT, Object> {}
        """);
    file(
        "src/x/Assertions.java",
        """
        package x;
        import java.util.Collection;
        import java.util.List;
        public class Assertions {
          public static <E> ListAssert<E> assertThat(List<? extends E> actual) { return null; }
          public static <E> AbstractCollectionAssert<?, Collection<? extends E>, E, Object> assertThat(
              Collection<? extends E> actual) { return null; }
        }
        """);
    file(
        "src/a/Visit.java",
        """
        package a;
        public class Visit { public Integer getId() { return 0; } }
        """);
    file(
        "src/a/VisitTest.java",
        """
        package a;
        import static x.Assertions.assertThat;
        import java.util.Collection;
        import java.util.List;
        class VisitTest {
          Collection<Visit> getVisits() { return null; }
          List<Visit> visitList() { return null; }
          void test() {
            assertThat(getVisits()).hasSize(1).allMatch(value -> value.getId() != null);
            assertThat(visitList()).hasSize(1).anyMatch(v -> v.getId() != null);
          }
        }
        """);
    String test = "src/a/VisitTest.java";
    assertSource(resolve(test, "getId() != null);\n    assertThat"), "src/a/Visit.java", "getId", 1);
    assertSource(resolve(test, "getId() != null);\n  }"), "src/a/Visit.java", "getId", 1);
  }
}
