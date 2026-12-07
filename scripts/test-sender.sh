#!/bin/sh
# Loopback test of the Pixel's SENDER side (2026-11-29), on the Mac, no hardware: MdnsPeerWatch on
# the iPhone's captured _asquic announcement, then NameDropSender -> NameDropReceiver over a scoped
# link-local (fe80::1%lo0) with the APK's SNAP keystore. See tools/SenderCheck.java.
set -e
REPO="$(cd "$(dirname "$0")/.." && pwd)"
HP="$REPO/android/namedrop-card"
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
TRIALS="${TRIALS:-10}"
# One-way delay, uniform, ms. 5-450 drives Kwik to srtt ~400, rttvar ~200 (PTO > 1 s), near the
# 2026-11-15 mosey0 take (srtt 258, rttvar 220). 10-250 gives PTO ~0.6-0.9 s, and the old fixed
# close then survives a lost reply, so it does not reproduce the bug.
DMIN="${DMIN:-5}"
DMAX="${DMAX:-450}"
SEED="${SEED:-1}"
G="$HOME/.gradle/caches/modules-2/files-2.1"

jar() { find "$G/$1" -name "$2" ! -name '*sources*' | head -1; }
CP="$HP/kwik-patch/kwik-0.12.1-namedrop.jar:$HP/flupke-patch/flupke-0.9.4-namedrop.jar"
for j in "tech.kwik/agent15 agent15-4.0.jar" "tech.kwik/qpack qpack-2.0.1.jar" \
         "at.favre.lib/hkdf hkdf-2.0.0.jar" "com.io7m.repackage.io.whitfin/io.whitfin.siphash io.whitfin.siphash-2.0.1.jar" \
         "com.googlecode.plist/dd-plist dd-plist-1.28.jar"; do
  set -- $j
  p="$(jar "$1" "$2")"
  [ -n "$p" ] || { echo "missing $2 in the Gradle cache: build the app once (./gradlew assembleDebug)"; exit 1; }
  CP="$CP:$p"
done
# NameDropReceiver.main uses org.json (Android ships it). Compile against android.jar for that
# one symbol; main is never called here, so it is not needed at run time.
ANDROID_JAR="$(ls -d "$HOME"/Library/Android/sdk/platforms/android-*/android.jar 2>/dev/null | tail -1)"
[ -n "$ANDROID_JAR" ] || { echo "no android.jar under ~/Library/Android/sdk/platforms"; exit 1; }

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
SRC="$HP/app/src/main/java/com/namedrop/card/h3"
"$JAVA_HOME/bin/javac" -nowarn -d "$OUT" -sourcepath "$HP/app/src/main/java" -cp "$CP:$ANDROID_JAR" \
  "$SRC/NameDropReceiver.java" "$SRC/NameDropSender.java" "$SRC/MdnsPeerWatch.java" "$SRC/AirDropSend.java" "$SRC/AirDropFiles.java" "$HP/tools/SenderCheck.java" "$HP/tools/SenderStallCheck.java"
# Kwik/receiver chatter is hidden; GREPV='^$' shows everything.
DEFAULT_GREPV='^(\[|[0-9][0-9]:[0-9][0-9]|.*[Kk]wik)'
GREPV="${GREPV:-$DEFAULT_GREPV}"
# The desktop JDK refuses mint-snapkey-cert.sh's anonymous cert ("Empty issuer DN not allowed"; Android's
# Conscrypt accepts it), so the test gets a CN'd cert over the SAME key, in a temp dir.
KEYS="$OUT/keys"; mkdir -p "$KEYS"
cp "$REPO/scratchpad/asquic-keys/snapkey-key.pem" "$KEYS/"
openssl req -new -x509 -key "$KEYS/snapkey-key.pem" -out "$KEYS/snapkey-cert.pem" -days 1 -subj "/CN=sender-test" 2>/dev/null
"$JAVA_HOME/bin/java" -cp "$OUT:$CP" com.namedrop.card.h3.SenderCheck \
  "$KEYS" "$HP/tools/fixtures/iphone-asquic-announce-20261129.bin" "${HOST:-fe80::1%lo0}" \
  2>&1 | grep -vE "$GREPV"
# The 2026-12-06 stalls on mosey0: a connection black-holed after its Initial, a slow but live handshake, and
# a one-way outage after /Hello (tools/SenderStallCheck.java, with its own control arm).
"$JAVA_HOME/bin/java" -cp "$OUT:$CP" com.namedrop.card.h3.SenderStallCheck \
  "$KEYS" "${HOST:-fe80::1%lo0}" \
  2>&1 | grep -vE "$GREPV"
