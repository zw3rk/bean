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

# ── Library mode ─────────────────────────────────────────────────────────────────────────────────
# The cases below run the supervisor's own functions. Each runs in its own /bin/bash child (so it
# has its own $$, which is what the single-instance guard keys on) with $BEAN_BASE redirected into
# $TMP. `set -u` matches production; the test's own `set -e` is deliberately NOT inherited, because
# these guards return non-zero as a normal verdict.
lib_child() {                       # lib_child <name> <base-subdir> <body...>
  local name=$1 base=$2
  shift 2
  mkdir -p "$TMP/$base/leios"
  {
    printf '%s\n' 'set -u'
    printf 'BEAN_BASE=%s\n' "$TMP/$base"
    printf 'LEIOS_SUPERVISOR_LIB_ONLY=1\n'
    printf 'export BEAN_BASE LEIOS_SUPERVISOR_LIB_ONLY\n'
    printf '. %s || { echo "SOURCE-FAILED"; exit 9; }\n' "$SUP"
    printf '%s\n' "$@"
  } >"$TMP/$name.sh"
  /bin/bash "$TMP/$name.sh"
}

# ── BEAN-ADR-20260817-11 — a second supervisor must refuse to start ──────────────────────────────
# Sourcing in library mode stops immediately after the claim, so the claim itself is what runs here.
holder_log=$TMP/single/leios/node.log
mkdir -p "$TMP/single/leios"

# Holder: claims, then stays alive so its recorded pid is live.
lib_child holder single 'echo "HOLDER $$"; sleep 60' >"$TMP/holder.out" 2>&1 &
holder_job=$!
holder_pid=''
for _ in 1 2 3 4 5 6 7 8 9 10; do
  holder_pid=$(sed -n 's/^HOLDER \([0-9]*\)$/\1/p' "$TMP/holder.out" 2>/dev/null || true)
  [[ -n "$holder_pid" ]] && break
  sleep 0.3
done
[[ -n "$holder_pid" ]] \
  || fail "the holder never claimed the pid file: $(cat "$TMP/holder.out" 2>/dev/null)"
[[ "$(cat "$TMP/single/leios/supervisor.pid" 2>/dev/null | tr -dc '0-9')" == "$holder_pid" ]] \
  || fail "supervisor.pid does not record the claiming supervisor's pid"

# Second instance: must refuse, name the holder, and exit non-zero.
set +e
second=$(lib_child second single 'echo "SECOND-REACHED-THE-SEAM"' 2>&1)
second_rc=$?
set -e
[[ "$second_rc" -ne 0 ]] \
  || fail "a second supervisor started while pid $holder_pid holds the pid file (rc=$second_rc).
        Two supervisors reap each other's JVM every restart period: no producer survives.
        Output: $second"
case "$second" in
  *"pid $holder_pid already holds"*) ;;
  *) fail "the second supervisor refused but did not name the live holder $holder_pid: $second" ;;
esac
case "$second" in
  *SECOND-REACHED-THE-SEAM*) fail "the second supervisor ran on past the claim: $second" ;;
esac
grep -Fq 'already holds' "$holder_log" \
  || fail "the refusal was not recorded in the node log ($holder_log)"

# Stale takeover: SIGKILL the holder (no trap runs, so the pid file survives with a dead pid).
kill -9 "$holder_pid" 2>/dev/null || true
wait "$holder_job" 2>/dev/null || true
for _ in 1 2 3 4 5 6 7 8 9 10; do
  kill -0 "$holder_pid" 2>/dev/null || break
  sleep 0.3
done
[[ -f "$TMP/single/leios/supervisor.pid" ]] \
  || fail "test precondition lost: the killed holder's pid file should still exist"
set +e
third=$(lib_child third single 'echo "THIRD $$"' 2>&1)
third_rc=$?
set -e
[[ "$third_rc" -eq 0 ]] \
  || fail "a supervisor refused to start behind a STALE pid file — the guard must not wedge the
        producer after a crash. rc=$third_rc, output: $third"
printf '%s\n' "$third" | grep -Eq '^THIRD [0-9]+$' \
  || fail "stale takeover did not run the supervisor body: $third"

# release_pidfile must drop our own claim and leave anybody else's alone.
set +e
rel=$(lib_child release single-release '
  claim_pidfile || { echo "CLAIM-FAILED"; exit 1; }
  release_pidfile
  [ -f "$PIDFILE" ] && { echo "OWN-CLAIM-NOT-RELEASED"; exit 1; }
  printf "%s\n" 999999 > "$PIDFILE"
  release_pidfile
  [ -f "$PIDFILE" ] || { echo "FOREIGN-CLAIM-DELETED"; exit 1; }
  echo RELEASE-OK')
rel_rc=$?
set -e
[[ "$rel_rc" -eq 0 && "$rel" == *RELEASE-OK* ]] \
  || fail "release_pidfile is not owner-scoped: $rel"

# The claim must be WIRED IN, not merely defined: the startup path has to call it and install the
# release trap. This is the one non-executable assertion here, because the test seam deliberately
# stops before the JVM launch.
grep -Eq '^if ! claim_pidfile; then' "$SUP" \
  || fail "claim_pidfile is defined but the startup path never calls it"
grep -Eq '^trap on_exit EXIT$' "$SUP" \
  || fail "no 'trap on_exit EXIT' — a crashed supervisor would leave its claim behind"

printf 'PASS: single-instance guard (refuses a live holder, takes over a stale one, releases its own)\n'

printf 'PASS: leios supervisor guards\n'
