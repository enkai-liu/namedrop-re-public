#!/bin/sh
# Desktop check of the Pixel's SNAP READER (SnapReader.java) against our own card applet and the
# exact reader APDUs a real iPhone sent. Plain javac: SnapReader/SnapApplet import nothing from android.*.
set -eu
cd "$(dirname "$0")/../android/namedrop-card"
SRC=app/src/main/java/com/namedrop/card
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
javac -d "$OUT" "$SRC/SnapReader.java" "$SRC/SnapApplet.java" "$SRC/SnapBlobs.java" "$SRC/SnapIdentity.java" tools/SnapReaderCheck.java
java -cp "$OUT" com.namedrop.card.SnapReaderCheck
