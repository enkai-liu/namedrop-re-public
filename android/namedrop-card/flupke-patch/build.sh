#!/bin/sh
# Rebuild flupke-0.9.4-namedrop.jar from the upstream jar + src/ (the one patched class).
set -e
cd "$(dirname "$0")"
M=https://repo1.maven.org/maven2
J=build/jars; mkdir -p $J build/cls
for c in tech/kwik/flupke/0.9.4/flupke-0.9.4 tech/kwik/kwik/0.12.1/kwik-0.12.1 tech/kwik/agent15/4.0/agent15-4.0 tech/kwik/qpack/2.0.1/qpack-2.0.1; do
  f=$J/$(basename $c).jar
  [ -f $f ] || curl -sf -o $f $M/$c.jar
  [ "$(curl -sf $M/$c.jar.sha1 | cut -c1-40)" = "$(shasum -a 1 $f | cut -c1-40)" ] || { echo "SHA-1 mismatch: $f"; exit 1; }
done
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
"$JAVA_HOME/bin/javac" --release 11 -nowarn -cp "$J/flupke-0.9.4.jar:$J/kwik-0.12.1.jar:$J/agent15-4.0.jar:$J/qpack-2.0.1.jar" \
  -d build/cls src/tech/kwik/flupke/server/impl/Http3ServerConnectionImpl.java
cp $J/flupke-0.9.4.jar build/out.jar
# Replace the class and all its inner/anonymous classes.
zip -q -d build/out.jar 'tech/kwik/flupke/server/impl/Http3ServerConnectionImpl*.class'
(cd build/cls && zip -q ../out.jar tech/kwik/flupke/server/impl/Http3ServerConnectionImpl*.class)
mv build/out.jar flupke-0.9.4-namedrop.jar
echo "built flupke-0.9.4-namedrop.jar"
