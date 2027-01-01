#!/usr/bin/env bash
# Build: JDK 21+ and the vendored zstd-jni jar in libs/ (no network needed).
set -euo pipefail
cd "$(dirname "$0")"

SKIP_TESTS=0
if [ "${1:-}" = "--skip-tests" ]; then
  SKIP_TESTS=1
fi

ZSTD_JAR="$(ls libs/zstd-jni-*.jar | head -1)"
if [ -z "$ZSTD_JAR" ]; then
  echo "missing libs/zstd-jni-*.jar" >&2
  exit 1
fi

rm -rf build
mkdir -p build/classes build/test-classes build/libs build/fat

find core/src/main/java cli/src/main/java -name '*.java' | sort > build/sources.txt
javac -encoding UTF-8 --release 21 -cp "$ZSTD_JAR" -d build/classes @build/sources.txt

# Fat CLI jar: our classes + zstd-jni classes and natives (its manifest/module-info excluded).
(cd build/fat && unzip -q "../../$ZSTD_JAR" -x "META-INF/MANIFEST.MF" "module-info.class" "META-INF/versions/*/module-info.class" "META-INF/*.SF" "META-INF/*.DSA" "META-INF/*.RSA")
jar --create --file build/libs/chunkfold-cli.jar --main-class dev.chunkfold.cli.Main -C build/classes . -C build/fat .

if [ "$SKIP_TESTS" = "0" ]; then
  find core/src/test/java -name '*.java' | sort > build/test-sources.txt
  javac -encoding UTF-8 --release 21 -cp "build/classes;$ZSTD_JAR" -d build/test-classes @build/test-sources.txt
  java -cp "build/classes;build/test-classes;libs/*" dev.chunkfold.core.TestMain
fi

echo "built: build/libs/chunkfold-cli.jar"
