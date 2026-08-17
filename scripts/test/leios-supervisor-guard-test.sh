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
#
# The generated script is NAMED *leios-supervisor*.sh deliberately. The single-instance guard no
# longer accepts a bare `kill -0` as proof that the recorded pid is a supervisor (-11a below), so a
# fixture that is supposed to hold the lock must also LOOK like one in `ps -ww -o command=` — which
# the deployed `~/bean/leios/leios-supervisor.sh` does by construction.
#
# lib_child_pre injects lines BEFORE the source. The startup path claims the pid file while the file
# is still being sourced, so a case that has to shadow something that claim itself calls (-11b
# shadows `kill`) cannot do it from the body.
lib_child_pre() {                   # lib_child_pre <name> <base-subdir> <pre-source> <body...>
  local name=$1 base=$2 pre=$3
  shift 3
  mkdir -p "$TMP/$base/leios"
  {
    printf '%s\n' 'set -u'
    printf 'BEAN_BASE=%s\n' "$TMP/$base"
    printf 'LEIOS_SUPERVISOR_LIB_ONLY=1\n'
    printf 'export BEAN_BASE LEIOS_SUPERVISOR_LIB_ONLY\n'
    printf '%s\n' "$pre"
    printf '. %s || { echo "SOURCE-FAILED"; exit 9; }\n' "$SUP"
    printf '%s\n' "$@"
  } >"$TMP/$name-leios-supervisor.sh"
  /bin/bash "$TMP/$name-leios-supervisor.sh"
}

lib_child() {                       # lib_child <name> <base-subdir> <body...>
  local name=$1 base=$2
  shift 2
  lib_child_pre "$name" "$base" '' "$@"
}

# ── BEAN-ADR-20260817-11 — a second supervisor must refuse to start ──────────────────────────────
# Sourcing in library mode stops immediately after the claim, so the claim itself is what runs here.
holder_log=$TMP/single/leios/node.log
mkdir -p "$TMP/single/leios"

# Holder: claims, then stays alive so its recorded pid is live. It reports the claim path first, so
# the assertions below never hardcode it — the claim moved from a plain file to a `mkdir` lock in
# -11b and the properties asserted here are unchanged by that.
lib_child holder single 'echo "PIDFILE $PIDFILE"; echo "HOLDER $$"; sleep 60' >"$TMP/holder.out" 2>&1 &
holder_job=$!
holder_pid=''
for _ in 1 2 3 4 5 6 7 8 9 10; do
  holder_pid=$(sed -n 's/^HOLDER \([0-9]*\)$/\1/p' "$TMP/holder.out" 2>/dev/null || true)
  [[ -n "$holder_pid" ]] && break
  sleep 0.3
done
[[ -n "$holder_pid" ]] \
  || fail "the holder never claimed the pid file: $(cat "$TMP/holder.out" 2>/dev/null)"
holder_pidfile=$(sed -n 's|^PIDFILE \(.*\)$|\1|p' "$TMP/holder.out" 2>/dev/null | head -n1)
[[ -n "$holder_pidfile" ]] \
  || fail "the holder never reported its claim path: $(cat "$TMP/holder.out" 2>/dev/null)"
[[ "$(cat "$holder_pidfile" 2>/dev/null | tr -dc '0-9')" == "$holder_pid" ]] \
  || fail "$holder_pidfile does not record the claiming supervisor's pid"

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
[[ -f "$holder_pidfile" ]] \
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

# release_pidfile must drop our own claim — the WHOLE claim, so the next supervisor can take it —
# and leave anybody else's alone.
set +e
rel=$(lib_child release single-release '
  claim_pidfile || { echo "CLAIM-FAILED"; exit 1; }
  release_pidfile
  [ -f "$PIDFILE" ] && { echo "OWN-CLAIM-NOT-RELEASED"; exit 1; }
  claim_pidfile || { echo "RELEASED-CLAIM-CANNOT-BE-RECLAIMED"; exit 1; }
  release_pidfile
  mkdir -p "$(dirname "$PIDFILE")"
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

# ── BEAN-ADR-20260817-11a — a RECYCLED pid must not wedge the supervisor for ever ─────────────────
# The claim lives in ~/bean/leios and SURVIVES A REBOOT, and macOS recycles low pids hard, so
# `kill -0` alone hands the lock to whatever unrelated process inherited the recorded number — and
# the refusal is then PERMANENT, while the README tells operators not to delete the claim by reflex.
# A live pid is not a live supervisor. Fixture: a plain `sleep`, the same mutation the pre-merge
# review used to demonstrate the outage.
set +e
recycled=$(lib_child recycled recycled '
  release_pidfile
  sleep 120 &
  intruder=$!
  disown "$intruder" 2>/dev/null || true
  mkdir -p "$(dirname "$PIDFILE")"
  printf "%s\n" "$intruder" > "$PIDFILE"
  kill -0 "$intruder" 2>/dev/null || { echo "PRECONDITION: the intruder is not live"; exit 1; }
  case "$(ps -ww -o command= -p "$intruder" 2>/dev/null)" in
    *leios-supervisor*) echo "PRECONDITION: the intruder looks like a supervisor"; kill -9 "$intruder"; exit 1 ;;
  esac
  if claim_pidfile; then
    owner=$(cat "$PIDFILE" 2>/dev/null | tr -dc "0-9")
    [ "$owner" = "$$" ] || { echo "TOOK-OVER-BUT-RECORDED-$owner-NOT-ITSELF"; kill -9 "$intruder"; exit 1; }
    kill -0 "$intruder" 2>/dev/null || { echo "THE-TAKEOVER-SIGNALLED-THE-INTRUDER"; exit 1; }
    kill -9 "$intruder" 2>/dev/null
    echo RECYCLED-OK
  else
    kill -9 "$intruder" 2>/dev/null
    echo "REFUSED-BEHIND-PID-$PID_HOLDER-WHICH-IS-NOT-A-SUPERVISOR"
    exit 1
  fi')
recycled_rc=$?
set -e
[[ "$recycled_rc" -eq 0 && "$recycled" == *RECYCLED-OK* ]] \
  || fail "a LIVE NON-SUPERVISOR holding the recorded pid wedged the launcher. The claim outlives a
        reboot, so a recycled pid is then a PERMANENT producer outage. Require the pid to be running
        this script (ps -ww -o command=), not merely to exist. Output: $recycled"

printf 'PASS: a recycled pid held by a non-supervisor is taken over, not treated as an owner\n'

# ── BEAN-ADR-20260817-11b — a stale takeover must never delete the WINNER's live claim ────────────
# Mutation-verified in review: the takeover's removal was unconditional, so claimant A could delete
# claimant B's freshly-won live claim and both then believed they owned the lock. The interleaving is
# made DETERMINISTIC here by shadowing `kill` in A for exactly ONE `kill -0` call: A pauses precisely
# between "the recorded pid is dead" and its takeover, and resumes only once B has completed a full
# claim. Nothing in the supervisor is aware of the test — the shadow is installed before the source.
toctou=$TMP/toctou-sync
mkdir -p "$toctou"

# A dead pid to seed the stale claim with: spawn, reap, then confirm it really is gone.
/bin/bash -c 'exit 0' & dead_pid=$!
wait "$dead_pid" 2>/dev/null || true
for _ in 1 2 3 4 5 6 7 8 9 10; do
  kill -0 "$dead_pid" 2>/dev/null || break
  sleep 0.3
done
kill -0 "$dead_pid" 2>/dev/null \
  && fail "internal: pid $dead_pid is still live, so it cannot seed a STALE claim"

# Claimant A: pauses inside its first liveness test until B holds the lock.
a_pre='
_kill0_paused=0
kill() {
  if [ "$1" = "-0" ] && [ "$_kill0_paused" = 0 ]; then
    _kill0_paused=1
    : > '"$toctou"'/a-tested
    _n=0
    while [ ! -f '"$toctou"'/b-claimed ] && [ "$_n" -lt 400 ]; do sleep 0.05; _n=$((_n + 1)); done
    return 1
  fi
  command kill "$@"
}'

# 1. Seed a STALE claim: claim normally, release, then record the dead pid.
set +e
seed=$(lib_child seed toctou '
  release_pidfile
  mkdir -p "$(dirname "$PIDFILE")"
  printf "%s\n" '"$dead_pid"' > "$PIDFILE"
  echo SEED-OK')
seed_rc=$?
set -e
[[ "$seed_rc" -eq 0 && "$seed" == *SEED-OK* ]] || fail "could not seed a stale claim: $seed"

# 2. Release A into it. It parks inside the liveness test, having read the dead pid.
lib_child_pre a-claimant toctou "$a_pre" '
  trap - EXIT
  printf "A-WON %s %s\n" "$$" "$PIDFILE"' >"$TMP/a.out" 2>&1 &
a_job=$!
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
  [[ -f "$toctou/a-tested" ]] && break
  sleep 0.3
done
[[ -f "$toctou/a-tested" ]] \
  || fail "claimant A never reached its liveness test: $(cat "$TMP/a.out" 2>/dev/null)"

# 3. B is an ordinary supervisor start: it takes the stale claim over and stays alive, so the A that
#    resumes mid-takeover is racing a genuinely LIVE owner.
lib_child b-claimant toctou '
  printf "B-WON %s %s\n" "$$" "$PIDFILE"
  : > '"$toctou"'/b-claimed
  sleep 30' >"$TMP/b.out" 2>&1 &
b_job=$!
b_out=''
for _ in $(seq 1 40); do
  b_out=$(cat "$TMP/b.out" 2>/dev/null || true)
  case "$b_out" in *B-WON*|*FATAL*) break ;; esac
  sleep 0.3
done

# 4. A resumes as soon as B has claimed, so waiting on A is bounded by A alone.
set +e
wait "$a_job" 2>/dev/null
a_rc=$?
set -e
a_out=$(cat "$TMP/a.out" 2>/dev/null || true)
b_pid=$(printf '%s\n' "$b_out" | sed -n 's/^B-WON \([0-9]*\) .*$/\1/p' | head -n1)
toctou_pidfile=$(printf '%s\n' "$b_out" | sed -n 's|^B-WON [0-9]* \(.*\)$|\1|p' | head -n1)
[[ -n "$b_pid" && -n "$toctou_pidfile" ]] \
  || fail "claimant B never won the stale claim, so the race was never set up. B: $b_out / A: $a_out"
# SIGKILL, never SIGTERM: B's own EXIT trap would release the very claim the assertions inspect.
set +e
kill -9 "$b_pid" 2>/dev/null
wait "$b_job" 2>/dev/null
set -e

winners=0
case "$b_out" in *B-WON*) winners=$((winners + 1)) ;; esac
case "$a_out" in *A-WON*) winners=$((winners + 1)) ;; esac
[[ "$winners" -eq 1 ]] \
  || fail "claimers that believe they own the lock: $winners. A's stale takeover consumed B's LIVE
        claim, so two supervisors run and each reaps the other's JVM every restart period.
        A: $a_out
        B: $b_out"
[[ "$(cat "$toctou_pidfile" 2>/dev/null | tr -dc '0-9')" == "$b_pid" ]] \
  || fail "the surviving claim does not record the winner $b_pid (it holds
        '$(cat "$toctou_pidfile" 2>/dev/null)') — the loser overwrote it. A: $a_out"
[[ "$a_rc" -ne 0 ]] \
  || fail "claimant A exited 0 while $b_pid held the lock: $a_out"
case "$a_out" in
  *"pid $b_pid already holds"*) ;;
  *) fail "claimant A refused but did not name the live winner $b_pid: $a_out" ;;
esac

printf 'PASS: a stale takeover cannot double-claim against a concurrent winner (winner %s)\n' "$b_pid"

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

# ── BEAN-ADR-20260817-21 (WIRING) — the destructive decisions must be EXECUTED, not grepped ───────
# The reap itself is proven above, but for a long time the only assertions on the WIRING were the
# three greps below, and the pre-merge review mutation-verified that two unambiguously fail-open
# mutants passed the ENTIRE suite with zero failures: dropping the `continue`/`return` that stops the
# launch while the db is still owned (a second writer against an owned database), and adding a second
# `rm -rf "$LEIOS/db/leios"` to the branch that REFUSES to wipe (deleting the db under a live JVM).
# The loop body therefore lives in supervise_once(), ABOVE the test seam, and the four cases below
# run it for real: a fake JVM stands in for the producer and `reap_marked` is doubled, because no
# process can be made to survive SIGKILL. Everything else is the production path.
gen_running='{\"systemStart\":\"2026-07-01T00:00:00Z\",\"networkMagic\":164,\"epochLength\":86400,\"securityParam\":108}'
gen_respun='{\"systemStart\":\"2026-08-07T00:00:00Z\",\"networkMagic\":164,\"epochLength\":21600,\"securityParam\":108}'

loop_fixture='
  MAIN_CLASS=leios.guard.test.NoSuchMain
  JAVA=$LEIOS/fake-java.sh
  { echo "#!/bin/sh"; echo "printf launched >> \"$LEIOS/java-ran\""; echo "exit 7"; } > "$JAVA"
  chmod +x "$JAVA"
  sleep() { return 0; }               # the retry backoffs are not what these cases are about
  reset_fixture() {                   # an upstream respin the node has not folded yet
    GEN_URL="file://$LEIOS/upstream.json"
    printf "%s" "'"$gen_running"'" > "$LEIOS/running.json"
    printf "%s" "'"$gen_respun"'"  > "$LEIOS/upstream.json"
    cp "$LEIOS/running.json" "$GEN"
    touch -t 202601010000 "$GEN"      # older than the -mmin 30 refresh gate at the loop top
    genesis_sha "$LEIOS/running.json" > "$LEIOS/.genesis-sha256"
    mkdir -p "$LEIOS/db/leios"
    : > "$LEIOS/db/leios/CHAIN-WITNESS"
  }
'

# 1. The db is still owned: the launch must not happen at all.
set +e
gate_out=$(reap_child launch-refuse launch-refuse "$loop_fixture"'
  reap_marked() { return 1; }
  printf "%s" "'"$gen_running"'" > "$GEN"      # mtime NOW, so the refresh gate is not the subject
  supervise_once
  [ -f "$LEIOS/java-ran" ] && { echo "LAUNCHED-WHILE-THE-DB-WAS-STILL-OWNED"; exit 1; }
  grep -q "NOT LAUNCHING" "$LOG" || { echo "NO-REFUSAL-RECORDED"; exit 1; }
  echo GATE-OK')
gate_rc=$?
set -e
[[ "$gate_rc" -eq 0 && "$gate_out" == *GATE-OK* ]] \
  || fail "a second writer was launched against a db a marked producer still owns. Each store-open
        wipes stray LSM runs, so the writers unlink each other's live run-*.idx (RCA a09faa6f).
        Output: $gate_out"

# 2. …and the converse, which is just as expensive: a free db must still be launched on. A guard that
#    refuses to start costs exactly the forges it was written to protect.
set +e
launch_out=$(reap_child launch-ok launch-ok "$loop_fixture"'
  reap_marked() { return 0; }
  printf "%s" "'"$gen_running"'" > "$GEN"
  supervise_once
  [ -f "$LEIOS/java-ran" ] || { echo "REFUSED-TO-LAUNCH-OVER-A-FREE-DB"; exit 1; }
  grep -q "node exited (7)" "$LOG" || { echo "EXIT-STATUS-LOST: $(cat "$LOG")"; exit 1; }
  echo LAUNCH-OK')
launch_rc=$?
set -e
[[ "$launch_rc" -eq 0 && "$launch_out" == *LAUNCH-OK* ]] \
  || fail "the supervisor did not launch a producer over a db nobody owns: $launch_out"

# 3. A reset was detected but the db is still owned: NOTHING may be deleted, the genesis and its sha
#    marker must stay as they were (a recorded-but-unwiped reset disarms the gate for ever), and no
#    producer may be launched.
set +e
norm_out=$(reap_child wipe-refuse wipe-refuse "$loop_fixture"'
  reap_marked() { return 1; }
  reset_fixture
  supervise_once
  [ -f "$LEIOS/db/leios/CHAIN-WITNESS" ] \
    || { echo "WIPED-db/leios-UNDER-AN-UNREAPABLE-PRODUCER"; exit 1; }
  grep -q "REFUSING to wipe" "$LOG" || { echo "NO-REFUSAL-RECORDED"; exit 1; }
  cmp -s "$GEN" "$LEIOS/running.json" || { echo "SWAPPED-THE-GENESIS-WITHOUT-WIPING"; exit 1; }
  [ "$(cat "$LEIOS/.genesis-sha256")" = "$(genesis_sha "$LEIOS/running.json")" ] \
    || { echo "RECORDED-A-SHA-WHOSE-WIPE-NEVER-HAPPENED"; exit 1; }
  [ -f "$LEIOS/java-ran" ] && { echo "LAUNCHED-AFTER-A-REFUSED-WIPE"; exit 1; }
  echo WIPE-REFUSED-OK')
norm_rc=$?
set -e
[[ "$norm_rc" -eq 0 && "$norm_out" == *WIPE-REFUSED-OK* ]] \
  || fail "the reset path deleted or recorded something while a marked producer still owned the db.
        Deleting db/leios under a live persistUpTo leaves dead-chain checkpoints against the new
        genesis, which is the 2026-08-07 outage. Output: $norm_out"

# 4. …and the converse: over a db nobody owns, the wipe and the genesis swap are ONE unit.
set +e
wipe_out=$(reap_child wipe-ok wipe-ok "$loop_fixture"'
  reap_marked() { return 0; }
  reset_fixture
  supervise_once
  [ -e "$LEIOS/db/leios/CHAIN-WITNESS" ] && { echo "db/leios-NOT-WIPED-ON-A-RESET"; exit 1; }
  cmp -s "$GEN" "$LEIOS/upstream.json" || { echo "GENESIS-NOT-SWAPPED"; exit 1; }
  [ "$(cat "$LEIOS/.genesis-sha256")" = "$(genesis_sha "$LEIOS/upstream.json")" ] \
    || { echo "SHA-MARKER-NOT-UPDATED"; exit 1; }
  [ -f "$LEIOS/java-ran" ] || { echo "DID-NOT-RELAUNCH-AFTER-THE-WIPE"; exit 1; }
  echo WIPE-OK')
wipe_rc=$?
set -e
[[ "$wipe_rc" -eq 0 && "$wipe_out" == *WIPE-OK* ]] \
  || fail "a detected reset over a free db did not wipe, swap and relaunch as one unit: $wipe_out"

printf 'PASS: fail-closed wiring EXECUTED — no launch and no wipe while the db is owned, both when free\n'

# ── BEAN-ADR-20260817-27a — the documented heap must be the heap that is passed ───────────────────
# Derived comparison, not a pinned number: whatever the flag says, the comments must say the same.
# Comment/flag drift is the defect class this file's own resolve_main_class header blames for the
# 2026-08-03 preprod outage, and it had already recurred here (-Xmx5g documented, -Xmx3g passed).
xmx_flag=$(grep -E '^[^#]*-Xmx' "$SUP" | sed -n 's/.*-Xmx\([0-9]*[a-zA-Z]\).*/\1/p')
[[ $(printf '%s\n' "$xmx_flag" | grep -c .) -eq 1 ]] \
  || fail "expected exactly one -Xmx flag in $SUP, found: $(printf '%s ' $xmx_flag)"
xmx_docs=$(grep -E '^[[:space:]]*#.*-Xmx' "$SUP" | sed -n 's/.*-Xmx\([0-9]*[a-zA-Z]\).*/\1/p' | sort -u)
[[ -n "$xmx_docs" ]] \
  || fail "no comment documents -Xmx any more; the drift guard must not be neutered by deleting it"
while read -r documented; do
  [[ "$documented" == "$xmx_flag" ]] \
    || fail "the comments document -Xmx$documented but the launcher passes -Xmx$xmx_flag"
done <<<"$xmx_docs"

printf 'PASS: documented heap matches the flag (-Xmx%s)\n' "$xmx_flag"

# ── BEAN-ADR-20260817-27b — a respin must be noticed while the node is UP ────────────────────────
# The refresh sits at the top of the loop and the JVM runs in the foreground, so a node that stays up
# for two weeks never re-checks the genesis. The watcher must SIGTERM the producer on a verified
# change — and must not touch it otherwise. Upstream is a local file:// URL, so nothing leaves the box.
watch_body='
  GEN_WATCH_INTERVAL=1
  GEN_URL="file://$LEIOS/upstream.json"
  printf "%s" "{\"systemStart\":\"2026-07-01T00:00:00Z\",\"networkMagic\":164,\"epochLength\":86400,\"securityParam\":108}" > "$LEIOS/running.json"
  printf "%s" "{\"systemStart\":\"2026-08-07T00:00:00Z\",\"networkMagic\":164,\"epochLength\":21600,\"securityParam\":108}" > "$LEIOS/respun.json"
  cp "$LEIOS/running.json" "$GEN"
  /bin/bash -c "while :; do sleep 1; done" \
    com.zw3rk.bean.node.FullNodeMain --target "$MARK" &
  producer=$!
  disown "$producer" 2>/dev/null || true
  sleep 1
  [ -n "$(marked_pids)" ] || { echo "PRECONDITION: producer not marked"; kill -9 $producer; exit 1; }
  ( trap - EXIT; genesis_reset_watcher ) &
  watcher=$!
  disown "$watcher" 2>/dev/null || true
'

# Upstream still matches what the node folds: the producer must be left alone.
set +e
quiet_out=$(reap_child watch-quiet watch-quiet "$watch_body"'
  cp "$LEIOS/running.json" "$LEIOS/upstream.json"
  genesis_sha "$LEIOS/running.json" > "$LEIOS/.genesis-sha256"
  n=0
  while [ $n -lt 6 ]; do sleep 1; n=$((n + 1)); done
  kill $watcher 2>/dev/null
  kill -0 $producer 2>/dev/null || { echo "PRODUCER-RESTARTED-WITHOUT-A-RESET"; exit 1; }
  grep -q "NETWORK RESET" "$LOG" 2>/dev/null && { echo "FALSE-RESET-LOGGED"; kill -9 $producer; exit 1; }
  kill -9 $producer 2>/dev/null
  echo QUIET-OK')
quiet_rc=$?
set -e
[[ "$quiet_rc" -eq 0 && "$quiet_out" == *QUIET-OK* ]] \
  || fail "the reset watcher disturbed a producer whose genesis had not changed: $quiet_out"

# Upstream respun: the producer must be SIGTERMed so the loop top can wipe and re-sync.
set +e
reset_out=$(reap_child watch-reset watch-reset "$watch_body"'
  cp "$LEIOS/respun.json" "$LEIOS/upstream.json"
  genesis_sha "$LEIOS/running.json" > "$LEIOS/.genesis-sha256"
  n=0
  while [ $n -lt 25 ]; do
    kill -0 $producer 2>/dev/null || break
    sleep 1
    n=$((n + 1))
  done
  # Give the watcher several more polls with the reset still unresolved: it must not keep firing.
  sleep 5
  kill $watcher 2>/dev/null
  kill -0 $producer 2>/dev/null && { echo "PRODUCER-STILL-UP-AFTER-${n}s-DESPITE-A-RESPIN"; kill -9 $producer; exit 1; }
  grep -q "NETWORK RESET while the node was UP" "$LOG" || { echo "NO-RESET-RECORDED"; exit 1; }
  fires=$(grep -c "NETWORK RESET while the node was UP" "$LOG")
  [ "$fires" -eq 1 ] || { echo "WATCHER-FIRED-${fires}-TIMES-FOR-ONE-RESET"; exit 1; }
  [ -f "$GEN_RESET_FLAG" ] || { echo "NO-HANDOFF-RECORDED-FOR-THE-LOOP-TOP"; exit 1; }
  [ "$(cat "$GEN_RESET_FLAG" | tr -d "[:space:]")" = "$(genesis_sha "$LEIOS/respun.json")" ] \
    || { echo "THE-HANDOFF-NAMES-THE-WRONG-GENESIS"; exit 1; }
  [ -f "$GEN" ] || { echo "WATCHER-REMOVED-THE-GENESIS"; exit 1; }
  cmp -s "$GEN" "$LEIOS/running.json" || { echo "WATCHER-SWAPPED-THE-GENESIS-ITSELF"; exit 1; }
  [ "$(cat "$LEIOS/.genesis-sha256")" = "$(genesis_sha "$LEIOS/running.json")" ] \
    || { echo "WATCHER-MOVED-THE-SHA-MARKER"; exit 1; }
  echo "RESET-OK-${n}s"')
reset_rc=$?
set -e
[[ "$reset_rc" -eq 0 && "$reset_out" == *RESET-OK* ]] \
  || fail "a respin while the node was up did not reach the producer: $reset_out"

grep -q '( trap - EXIT; genesis_reset_watcher ) &' "$SUP" \
  || fail "genesis_reset_watcher is defined but never started"
grep -Fq 'GEN_WATCH_INTERVAL=0' "$SUP" \
  || fail "the reset watcher has no documented off switch"

printf 'PASS: reset watcher fires on a respin (%s) and leaves an unchanged genesis alone\n' \
  "${reset_out##*RESET-OK-}"

# ── BEAN-ADR-20260817-27c — a DETECTED reset must never be silently dropped ───────────────────────
# The watcher must fire once per handoff, not once per lifetime. Suppression used to key on the pair
# "$sha:$recorded", and $recorded is written only by the loop-top refresh — which the loop top itself
# gates on $GEN being older than 30 min. One gated-out pass therefore left the pair unchanged and
# silenced this watcher PERMANENTLY, the exact opposite of its own comment ("it cannot leave the reset
# undetected"). Two paths, two cases:

# (a) The handoff flag must make the loop top bypass its own -mmin 30 gate.
set +e
bypass_out=$(reap_child gen-flag-bypass gen-flag-bypass "$loop_fixture"'
  reap_marked() { return 0; }
  GEN_URL="file://$LEIOS/upstream.json"
  printf "%s" "'"$gen_running"'" > "$LEIOS/running.json"
  printf "%s" "'"$gen_respun"'"  > "$LEIOS/upstream.json"
  cp "$LEIOS/running.json" "$GEN"                      # mtime NOW: the gate blocks the refresh
  genesis_sha "$LEIOS/running.json" > "$LEIOS/.genesis-sha256"
  supervise_once
  cmp -s "$GEN" "$LEIOS/running.json" \
    || { echo "PRECONDITION: the -mmin 30 gate did not block the refresh"; exit 1; }
  # The watcher has now verified a respin and handed it off. The refresh MUST run regardless of mtime.
  printf "%s\n" "$(genesis_sha "$LEIOS/upstream.json")" > "$GEN_RESET_FLAG"
  supervise_once
  cmp -s "$GEN" "$LEIOS/upstream.json" \
    || { echo "HANDOFF-DROPPED-THE-MMIN-GATE-STILL-BLOCKED-THE-REFRESH"; exit 1; }
  [ "$(cat "$LEIOS/.genesis-sha256")" = "$(genesis_sha "$LEIOS/upstream.json")" ] \
    || { echo "SHA-MARKER-NOT-UPDATED"; exit 1; }
  [ -f "$GEN_RESET_FLAG" ] && { echo "HANDOFF-FLAG-NEVER-CONSUMED-SO-THE-BYPASS-IS-PERMANENT"; exit 1; }
  echo BYPASS-OK')
bypass_rc=$?
set -e
[[ "$bypass_rc" -eq 0 && "$bypass_out" == *BYPASS-OK* ]] \
  || fail "a reset the watcher DETECTED was dropped by the loop top. If the node happened to restart
        in the last half hour the refresh is gated out, and with nothing to carry the detection across
        that gate the node folds a dead chain until somebody notices by hand. Output: $bypass_out"

# (b) When the reap FAILS the loop top can never run, so nothing will consume the handoff — the
#     watcher must re-arm instead of going quiet for ever. Re-arming is free here: a failed reap
#     means no producer was restarted.
set +e
rearm_out=$(reap_child watch-rearm watch-rearm '
  GEN_WATCH_INTERVAL=1
  GEN_URL="file://$LEIOS/upstream.json"
  printf "%s" "'"$gen_running"'" > "$LEIOS/running.json"
  printf "%s" "'"$gen_respun"'"  > "$LEIOS/upstream.json"
  cp "$LEIOS/running.json" "$GEN"
  genesis_sha "$LEIOS/running.json" > "$LEIOS/.genesis-sha256"
  reap_marked() { return 1; }        # survives SIGTERM+SIGKILL, so the loop top never gets to run
  ( trap - EXIT; genesis_reset_watcher ) &
  watcher=$!
  disown "$watcher" 2>/dev/null || true
  n=0; fires=0
  while [ $n -lt 30 ]; do
    fires=$(grep -c "NETWORK RESET while the node was UP" "$LOG" 2>/dev/null)
    [ -n "$fires" ] || fires=0
    [ "$fires" -ge 2 ] && break
    sleep 1
    n=$((n + 1))
  done
  kill $watcher 2>/dev/null
  [ "$fires" -ge 2 ] \
    || { echo "WATCHER-WENT-QUIET-AFTER-ONE-UNREAPABLE-FIRING-fires=$fires"; exit 1; }
  [ -f "$GEN_RESET_FLAG" ] \
    && { echo "LEFT-A-HANDOFF-BEHIND-THAT-NOBODY-CAN-EVER-CONSUME"; exit 1; }
  echo "REARM-OK-${fires}-fires"')
rearm_rc=$?
set -e
[[ "$rearm_rc" -eq 0 && "$rearm_out" == *REARM-OK* ]] \
  || fail "the reset watcher silenced itself after a firing whose reap failed. The producer is still
        running, so the loop-top refresh cannot run either, and this watcher is then the only thing
        left that could notice. Output: $rearm_out"

printf 'PASS: a detected reset survives the -mmin gate and an unreapable producer (%s)\n' \
  "${rearm_out##*REARM-OK-}"

# ── Wiring must stay ABOVE the test seam ─────────────────────────────────────────────────────────
# Everything below the seam is unreachable from every case in this file, which is exactly how the two
# fail-open mutants above went unnoticed. Nothing that deletes, launches or decides may live there.
below_seam=$(awk '/LEIOS_SUPERVISOR_LIB_ONLY:-/ { seam = 1; next } seam' "$SUP" \
  | grep -vE '^[[:space:]]*(#|$)')
case "$below_seam" in
  *"rm -rf"*|*"rm -f"*|*"kill "*)
    fail "a destructive command lives BELOW the test seam, where no case in this file can reach it:
$below_seam" ;;
esac
printf '%s\n' "$below_seam" | grep -qE '^[[:space:]]*supervise_once$' \
  || fail "the supervise loop no longer delegates its body to supervise_once, so the launch and wipe
        decisions are back below the test seam and only greps can see them:
$below_seam"

printf 'PASS: leios supervisor guards\n'
