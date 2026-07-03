#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# bean-supervise.sh — crash-supervisor LOOP for the darwin-2 producers (preview + preprod).
#
# WHY a nohup loop, not launchd: macOS LaunchAgents need an Aqua (GUI) session to load, which
# SSH does NOT have (`launchctl load` → rc 134; `bootstrap gui/$UID` → "Domain does not support
# specified action"). leios-supervisor.sh already uses this same nohup-while-loop pattern, so this
# is the uniform, SSH-deployable mechanism. (The bundled .plist is a best-effort reboot hook that
# only loads at the next GUI login.)
#
# SINGLETON (pidfile) so a nohup start + a login-item start can't both run. ADOPTS running nodes
# (never restarts a live one); relaunches a DOWN node via bean-node.sh (RESUMES from db — no refold).
#
# Start:  nohup bash ~/bean/bean-supervise.sh >/dev/null 2>&1 & disown
# Stop:   kill "$(cat ~/bean/supervise.pid)"
# ─────────────────────────────────────────────────────────────────────────────
set -u
BASE=/Users/angerman/bean
LOG=$BASE/supervise.log
LOCK=$BASE/supervise.pid
INTERVAL=30

# Singleton: bail if another supervisor is already alive.
if [ -f "$LOCK" ] && kill -0 "$(cat "$LOCK" 2>/dev/null)" 2>/dev/null; then
  echo "$(date -u +%FT%TZ) supervisor already running (pid $(cat "$LOCK")) — exiting" >> "$LOG"
  exit 0
fi
echo $$ > "$LOCK"
echo "$(date -u +%FT%TZ) supervisor started (pid $$, interval ${INTERVAL}s)" >> "$LOG"
trap 'rm -f "$LOCK"' EXIT

# Liveness is checked by the node's LISTEN socket, NOT `pgrep -f <command-string>`: a pgrep marker
# also matches diagnostic/monitor commands that merely CONTAIN the marker string (this masked a real
# down once and delayed the relaunch, 2026-07-03). A node binds its --listen port EARLY (before
# catch-up) and nothing else holds it, so the socket is an unambiguous, adopt-any-launcher liveness test.
supervise() {   # <net> <listen-port>
  local net="$1" port="$2"
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN -t >/dev/null 2>&1; then return 0; fi   # listening → up, adopt
  echo "$(date -u +%FT%TZ) [$net] DOWN (nothing listening on :$port) — relaunching via bean-node.sh (resume)" >> "$LOG"
  nohup "$BASE/bean-node.sh" "$net" >/dev/null 2>&1 &
  disown
}

while true; do
  supervise preview 3001
  supervise preprod 3002
  sleep "$INTERVAL"
done
