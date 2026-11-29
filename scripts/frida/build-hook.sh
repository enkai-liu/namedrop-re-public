#!/usr/bin/env bash
# Build nfc-coexist-hook.bundle.js (the hook + frida-java-bridge) for frida-inject.
# The APK ships the bundle as namedrop/nfc-coexist-hook.js (symlink in app/src/main/resources).
# Re-run after any change to nfc-coexist-hook.js, then rebuild the app.
set -euo pipefail
cd "$(dirname "$0")"
[ -d node_modules ] || npm ci --no-audit --no-fund
npx frida-compile nfc-coexist-hook.entry.js -o nfc-coexist-hook.bundle.js
ls -la nfc-coexist-hook.bundle.js
