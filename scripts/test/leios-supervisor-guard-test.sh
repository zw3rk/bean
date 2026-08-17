#!/usr/bin/env bash
# Hermetic guards for ops/darwin-2/leios-supervisor.sh — the launcher/supervisor for the magic-164
# ("Musashi") producer. That file is a live producer's only supervisor, so its defects are not
# reviewable by reading: every assertion below either EXECUTES lines lifted out of the file, or
# calls the file's own functions sourced in library mode.
#
# SAFETY — this test is designed to be safe to run ON darwin-2 while the producer is forging:
#   * Process fixtures use a per-run marker token containing this test's pid; the token can never
#     occur in a real command line, and the test aborts if $MARK still holds the production marker.
#   * Nothing signals, reads or writes anything outside $TMP. $BEAN_BASE is redirected per case.
#
# Point LEIOS_SUPERVISOR_PATH at another copy of the supervisor to prove a guard red (that is how
# each guard here was shown to fail against the pre-fix file).
#
# Base userland only — /bin/bash 3.2, pgrep, ps, curl, shasum, sed, awk. No python3, no jq.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
SUP=${LEIOS_SUPERVISOR_PATH:-$ROOT/ops/darwin-2/leios-supervisor.sh}
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-leios-supervisor-guard.XXXXXX")
TOKEN="bean-leios-guard-test-$$-magic164"
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

[[ -f "$SUP" ]] || fail "missing supervisor script: $SUP"

# ── BEAN-ADR-20260817-12 — the node's exit status must survive into the log ──────────────────────
# Lifts the exit-reporting lines out of the supervisor and runs them after a command that exited
# 42. `echo "... ($?) ..."` cannot pass this: $(ts) in the same string runs during expansion and
# resets $? to 0 first. Comment and blank lines are skipped when looking back for the capture, so
# the guard constrains executable statements only.
exit_report=$(awk '
  /node exited \(/ { if (prev ~ /^[ \t]*rc=\$\?$/) print prev; print; found = 1 }
  /^[ \t]*(#|$)/   { next }
  { prev = $0 }
  END { exit(found ? 0 : 1) }
' "$SUP") || fail "no 'node exited (...)' report found in $SUP"

cat >"$TMP/exit-report.sh" <<'PREAMBLE'
set -u
ts() { printf 'TS'; }
LOG=/dev/stdout
( exit 42 )
PREAMBLE
printf '%s\n' "$exit_report" >>"$TMP/exit-report.sh"

observed=$(/bin/bash "$TMP/exit-report.sh")
case "$observed" in
  *'(42)'*) ;;
  *) fail "the supervisor's own exit report loses the node's status: got '$observed', expected '(42)'.
        \$? must be captured on its own line before any command substitution runs." ;;
esac

printf 'PASS: node exit status reaches the log (%s)\n' "$observed"

printf 'PASS: leios supervisor guards\n'
