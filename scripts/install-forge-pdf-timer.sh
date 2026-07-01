#!/usr/bin/env bash
# install-forge-pdf-timer.sh — install a launchd timer that keeps the forge PDFs current for each forge.
# Runs regen-forge-pdfs.sh every INTERVAL seconds; that script is change-detected, so the render only
# fires when a network's CSV actually changed (a new forge). launchd survives sleep/wake/logout, so the
# PDFs track forges without a fragile long-lived foreground loop.
#
#   make forge-pdf-timer                 # install / refresh (INTERVAL=120s default)
#   INTERVAL=60 make forge-pdf-timer     # tighter cadence
#   make forge-pdf-timer ARGS=--uninstall
#   log: ~/Library/Logs/bean-forge-pdfs.log   status: launchctl list | grep bean-forge-pdfs
set -euo pipefail
LABEL=com.zw3rk.bean-forge-pdfs
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/regen-forge-pdfs.sh"
LOG="$HOME/Library/Logs/bean-forge-pdfs.log"
INTERVAL="${INTERVAL:-120}"
DOMAIN="gui/$(id -u)"

unload() { launchctl bootout "$DOMAIN/$LABEL" 2>/dev/null || launchctl unload -w "$PLIST" 2>/dev/null || true; }

if [ "${1:-}" = "--uninstall" ]; then
  unload; rm -f "$PLIST"; echo "uninstalled $LABEL"; exit 0
fi

test -f "$SCRIPT" || { echo "regen script not found: $SCRIPT" >&2; exit 1; }
mkdir -p "$HOME/Library/LaunchAgents" "$(dirname "$LOG")"
cat > "$PLIST" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/bash</string>
    <string>$SCRIPT</string>
  </array>
  <key>StartInterval</key><integer>$INTERVAL</integer>
  <key>RunAtLoad</key><true/>
  <key>ProcessType</key><string>Background</string>
  <key>StandardOutPath</key><string>$LOG</string>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict>
</plist>
PLIST

unload
launchctl bootstrap "$DOMAIN" "$PLIST" 2>/dev/null || launchctl load -w "$PLIST"
echo "installed $LABEL → every ${INTERVAL}s"
echo "  script: $SCRIPT"
echo "  log:    $LOG"
echo "  status: launchctl list | grep bean-forge-pdfs"
