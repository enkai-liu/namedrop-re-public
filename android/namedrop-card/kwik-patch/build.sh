#!/bin/sh
# Rebuild kwik-0.12.1-namedrop.jar: the Maven Central kwik 0.12.1 jar with two byte patches (README.md):
#   1. the max_udp_payload_size transport parameter we ADVERTISE lowered from 1500 to $MAX (default 1350);
#   2. the server's minimum Initial datagram size lowered from 1200 to $MIN_INITIAL (default 0 = accept
#      any size), because an iPhone can send its first Initial in a 1042 B datagram.
set -e
cd "$(dirname "$0")"
MAX="${MAX:-1350}"
MIN_INITIAL="${MIN_INITIAL:-0}"
M=https://repo1.maven.org/maven2/tech/kwik/kwik/0.12.1/kwik-0.12.1.jar
mkdir -p build/cls
f=build/kwik-0.12.1.jar
[ -f $f ] || curl -sf -o $f $M
[ "$(curl -sf $M.sha1 | cut -c1-40)" = "$(shasum -a 1 $f | cut -c1-40)" ] || { echo "SHA-1 mismatch: $f"; exit 1; }
C=tech/kwik/core/impl/TransportParameters.class
F=tech/kwik/core/server/impl/InitialPacketMinimumSizeFilter.class
rm -rf build/cls/* && (cd build/cls && unzip -q ../kwik-0.12.1.jar $C $F)
# patch <class> <old value> <new value> <expected count>: rewrite `sipush old` (11 hi lo) in place.
patch() {
python3 - "build/cls/$1" "$2" "$3" "$4" <<'PY'
import sys
p, o, m, want = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
assert 0 <= m <= 32767
b = open(p, "rb").read()
old, new = bytes([0x11, o >> 8, o & 0xFF]), bytes([0x11, m >> 8, m & 0xFF])
n = b.count(old)
assert n == want, f"{p}: expected {want} x sipush {o}, found {n}"
open(p, "wb").write(b.replace(old, new))
PY
}
# Both TransportParameters constructors initialise maxUdpPayloadSize with `sipush 1500`.
patch $C 1500 "$MAX" 2
# InitialPacketMinimumSizeFilter.processDatagram: `if (len < 1200) discard("Initial packet is smaller
# than minimum size")`. With 0 the comparison never discards.
patch $F 1200 "$MIN_INITIAL" 1
JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
[ "$("$JAVA_HOME/bin/javap" -cp build/cls -c -p tech.kwik.core.impl.TransportParameters | grep -c "sipush        $MAX$")" = 2 ] \
  || { echo "javap does not show 2 x sipush $MAX"; exit 1; }
[ "$("$JAVA_HOME/bin/javap" -cp build/cls -c -p tech.kwik.core.server.impl.InitialPacketMinimumSizeFilter | grep -c "sipush        $MIN_INITIAL$")" = 1 ] \
  || { echo "javap does not show sipush $MIN_INITIAL in the Initial size filter"; exit 1; }
cp build/kwik-0.12.1.jar build/out.jar
(cd build/cls && zip -q ../out.jar $C $F)
mv build/out.jar kwik-0.12.1-namedrop.jar
echo "built kwik-0.12.1-namedrop.jar (max_udp_payload_size $MAX, min Initial datagram $MIN_INITIAL)"
