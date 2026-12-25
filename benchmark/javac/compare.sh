#!/usr/bin/env bash
# Copyright 2026 Robin Zhong
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Compares java-index with javac on every name in a Maven or Gradle project.
#
#   mvn package                                   # target/java-index.jar
#   benchmark/javac/compare.sh PROJECT_DIR        # every src/*/java in it
#   benchmark/javac/compare.sh PROJECT_DIR src/main/java src/test/java
#
# Uses the JDK 21+ in JAVA_HOME, or java from the PATH. JINDEX_JAR picks another build.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
jar=${JINDEX_JAR:-$here/../../target/java-index.jar}
[ -f "$jar" ] || { echo "no java-index at $jar: run mvn package, or set JINDEX_JAR" >&2; exit 2; }
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
exports=()
for package in api code tree util; do
  exports+=(--add-exports "jdk.compiler/com.sun.tools.javac.$package=ALL-UNNAMED")
done
exec "$java" "${exports[@]}" -Xmx4g -Djava.util.logging.config.file=/dev/null \
  -cp "$jar" "$here/CompareWithJavac.java" "$here/../results/javac" "$@"
