#!/bin/sh
# Pull the cabled iPhone's unified log (nfcd, sharingd, ...) onto the Mac after a bump session.
# Run with sudo: `log collect` refuses an attached device otherwise.
#   sudo scripts/iphone-log-collect.sh [minutes]     (default 10)
# Writes captures/iphone-<stamp>.logarchive (gitignored) and hands it back to the invoking user,
# so it can be read without root:
#   /usr/bin/log show --archive <it> --predicate 'process IN {"nfcd","sharingd"}' --info --debug
set -eu
MIN=${1:-10}
UDID=$(xcrun devicectl list devices 2>/dev/null | awk '/iPhone/ && /available/ {for(i=1;i<=NF;i++) if ($i ~ /^[0-9A-F]{8}-[0-9A-F]{16}$/) print $i; exit}')
[ -n "$UDID" ] || { echo "no available iPhone on the cable" >&2; exit 1; }
cd "$(dirname "$0")/.."
mkdir -p captures
OUT="captures/iphone-$(date +%Y%m%d-%H%M%S).logarchive"
log collect --device-udid "$UDID" --last "${MIN}m" --output "$OUT"
[ -n "${SUDO_USER:-}" ] && chown -R "$SUDO_USER" captures "$OUT"
echo "$OUT"
