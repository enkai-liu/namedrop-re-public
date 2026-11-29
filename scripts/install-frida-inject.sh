#!/usr/bin/env bash
# Put frida-inject on the Pixel so namedrop-card's root engine can load the NFC coexist hook
# (scripts/frida/nfc-coexist-hook.js, variant rm-listen) by itself when NameDrop starts.
#
#   scripts/install-frida-inject.sh            # version 17.24.3 (matches the device's frida-server)
#   FRIDA_VERSION=17.x.y scripts/install-frida-inject.sh
#
# Downloads the official release asset from github.com/frida/frida, pushes it to
# /data/local/tmp/frida-inject and makes it executable. Root (Magisk) is needed to run it, not to
# install it. After this, Start in the app logs "NAMEDROP HOOK active rm-listen" in logcat (tag NDHCE).
#
# Frida 17 has no Java global under frida-inject, so the APK ships the bundled hook
# (scripts/frida/build-hook.sh -> nfc-coexist-hook.bundle.js), not the plain script.
set -euo pipefail

VER="${FRIDA_VERSION:-17.24.3}"
ASSET="frida-inject-${VER}-android-arm64"
URL="https://github.com/frida/frida/releases/download/${VER}/${ASSET}.xz"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "downloading $URL"
curl -fL --retry 3 -o "$WORK/$ASSET.xz" "$URL"
xz -d "$WORK/$ASSET.xz"
file "$WORK/$ASSET" | grep -q "ELF 64-bit.*aarch64" || { echo "not an arm64 ELF: $(file "$WORK/$ASSET")"; exit 1; }

adb push "$WORK/$ASSET" /data/local/tmp/frida-inject
adb shell chmod 755 /data/local/tmp/frida-inject
adb shell su -c '/data/local/tmp/frida-inject --version'
echo "installed. Start NameDrop in the app, then: adb logcat -d -s NDHCE | grep HOOK"
