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

# ── BEAN-ADR-20260817-21 — reap by proof, not by a fixed sleep ───────────────────────────────────
# Fixtures are real long-lived processes carrying $TOKEN. Nothing here can touch a real producer:
# $MARK is reassigned to $TOKEN, which contains this test's pid, and the reap refuses to run at all
# unless it does (asserted inside the child).
case "$TOKEN" in
  *"$$"*) ;;
  *) fail "internal: the process fixtures must be keyed on this test's pid" ;;
esac

reap_child() {                      # reap_child <name> <base-subdir> <body...>
  local name=$1 base=$2
  shift 2
  lib_child "$name" "$base" "
MARK='$TOKEN'
case \"\$MARK\" in *$$*) ;; *) echo 'REFUSING: MARK is not the test token'; exit 1 ;; esac
$*"
}

# A decoy that carries the marker but is NOT a producer — an operator grepping the log looks exactly
# like this. It must be neither reported nor signalled: the old bare pkill would have killed it, and
# treating it as an owner would refuse the launch of a producer forever.
set +e
decoy_out=$(reap_child decoy reap-decoy '
  /bin/bash -c "while :; do sleep 1; done" "grep $MARK node.log" &
  decoy=$!
  disown "$decoy" 2>/dev/null || true
  sleep 1
  pgrep -f "$MARK" >/dev/null 2>&1 || { echo "PRECONDITION: pgrep does not see the decoy"; exit 1; }
  [ -z "$(marked_pids)" ] || { echo "DECOY-REPORTED-AS-PRODUCER"; kill -9 $decoy; exit 1; }
  reap_marked || { echo "REAP-FAILED-ON-DECOY"; kill -9 $decoy; exit 1; }
  kill -0 $decoy 2>/dev/null || { echo "DECOY-WAS-KILLED"; exit 1; }
  kill -9 $decoy 2>/dev/null
  echo DECOY-OK')
decoy_rc=$?
set -e
[[ "$decoy_rc" -eq 0 && "$decoy_out" == *DECOY-OK* ]] \
  || fail "the marker alone decides who gets killed and who owns the db: $decoy_out"

# A producer that ignores SIGTERM must be escalated to SIGKILL and VERIFIED gone.
set +e
kill_out=$(reap_child escalate reap-escalate '
  REAP_TERM_WAIT=2
  /bin/bash -c "trap \"\" TERM; while :; do sleep 1; done" \
    com.zw3rk.bean.node.FullNodeMain --target "$MARK" &
  stuck=$!
  disown "$stuck" 2>/dev/null || true
  sleep 1
  [ -n "$(marked_pids)" ] || { echo "PRECONDITION: fixture not marked"; kill -9 $stuck; exit 1; }
  reap_marked || { echo "REAP-RETURNED-FAILURE"; kill -9 $stuck 2>/dev/null; exit 1; }
  kill -0 $stuck 2>/dev/null && { echo "REAP-RETURNED-0-WHILE-STILL-ALIVE"; kill -9 $stuck; exit 1; }
  echo ESCALATE-OK')
kill_rc=$?
set -e
[[ "$kill_rc" -eq 0 && "$kill_out" == *ESCALATE-OK* ]] \
  || fail "a producer that ignores SIGTERM was not escalated to SIGKILL and verified: $kill_out"

# A producer whose shutdown hook takes longer than the old fixed `sleep 3` must be WAITED OUT, not
# killed: the graceful path is what writes persistUpTo + the checkpoint. The fixture records that it
# ran its own TERM handler to completion, which a SIGKILL would have prevented.
set +e
slow_out=$(reap_child graceful reap-graceful '
  REAP_TERM_WAIT=60
  flag=$LEIOS/graceful.flag
  /bin/bash -c "trap \"sleep 5; echo done > \$0; exit 143\" TERM; while :; do sleep 0.2; done" \
    "$flag" com.zw3rk.bean.node.FullNodeMain --target "$MARK" &
  slow=$!
  disown "$slow" 2>/dev/null || true
  sleep 1
  started=$(date +%s)
  reap_marked || { echo "REAP-RETURNED-FAILURE"; kill -9 $slow 2>/dev/null; exit 1; }
  elapsed=$(( $(date +%s) - started ))
  kill -0 $slow 2>/dev/null && { echo "REAP-RETURNED-0-WHILE-STILL-ALIVE"; kill -9 $slow; exit 1; }
  [ -f "$flag" ] || { echo "SHUTDOWN-HOOK-WAS-CUT-SHORT"; exit 1; }
  [ "$elapsed" -ge 4 ] || { echo "RETURNED-AFTER-${elapsed}s-SO-IT-DID-NOT-WAIT"; exit 1; }
  echo "GRACEFUL-OK-${elapsed}s"')
slow_rc=$?
set -e
[[ "$slow_rc" -eq 0 && "$slow_out" == *GRACEFUL-OK* ]] \
  || fail "a shutdown hook longer than the old 3s window was not waited out: $slow_out"

# Wiring: the destructive operations must be gated on the reap's verdict, and no unverified pkill may
# remain anywhere in the file.
! grep -qE '^[^#]*pkill' "$SUP" \
  || fail "an unverified pkill survives in $SUP: $(grep -nE '^[^#]*pkill' "$SUP")"
grep -A1 'if reap_marked; then' "$SUP" | grep -Fq 'rm -rf "$LEIOS/db/leios"' \
  || fail "'rm -rf \$LEIOS/db/leios' is not gated on reap_marked returning 0"
grep -q 'if ! reap_marked; then' "$SUP" \
  || fail "the launch path does not refuse when the db is still owned"

printf 'PASS: reap by proof — %s, decoy untouched, SIGKILL escalation verified\n' "${slow_out##*GRACEFUL-OK-}"

printf 'PASS: leios supervisor guards\n'
