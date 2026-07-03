#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# bean-supervise.sh — crash supervisor for the darwin-2 producers.
# ADOPTS the running nodes (NEVER restarts a live one); relaunches a DOWN node via
# bean-node.sh (which RESUMES from the existing db — no cold-refold). Run every ~30s
# by launchd. This is purely additive insurance: while a node is up it does nothing.
#
# preview + preprod only. leios keeps its own leios-supervisor.sh (Musashi genesis-reset
# handling the uniform launcher doesn't replicate yet — unifying that is a follow-up).
#
# Markers are UNIQUE per net — NEVER pkill/pgrep bare "FullNodeMain" (matches all three).
# ─────────────────────────────────────────────────────────────────────────────
set -u
BASE=/Users/angerman/bean
LOG=$BASE/supervise.log

supervise() {   # <net> <unique pgrep marker>
  local net="$1" mark="$2"
  if pgrep -f -- "$mark" >/dev/null 2>&1; then return 0; fi   # alive → adopt, no-op
  echo "$(date -u +%FT%TZ) [$net] DOWN — relaunching via bean-node.sh (resume from db)" >> "$LOG"
  nohup "$BASE/bean-node.sh" "$net" >/dev/null 2>&1 &
  disown
}

supervise preview 'cardano-bean-.*--network preview'
supervise preprod 'cardano-bean-.*--network preprod'
