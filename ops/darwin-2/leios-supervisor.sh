#!/usr/bin/env bash
# Supervisor for the cardano-bean LEIOS (magic-164 "Musashi Dojo") producer ON DARWIN-2.
# Co-located with the preview (:3001) + preprod (:3002) bean nodes on the 16 GB box.
#
# ISOLATION: --network leios --db-dir db/leios. FullNodeMain routes EVERYTHING it owns through
# --db-dir (FullNodeMain:339), INCLUDING the praos-nonce checkpoint (fixed to honor --db-dir), so
# this instance's state lives entirely under ~/bean/leios/db/leios and never collides with the real
# preview node's ~/bean/db/preview. --network leios is a first-class named net again (the "leios"
# case was restored in EpochSchedule.forNetwork + NetworkTarget.resolve; its 86400/no-Byron schedule
# is byte-identical to the genesis). Process is managed by the UNIQUE --target ...:164 marker (NOT
# --network, which the preview node no longer shares — but --target is unambiguous regardless).
#
# Bundle is cardano-bean-030498a47 — the TIP-CURRENCY build. Root cause of the 100% orphan (RCA
# 2026-07-04): bean forged on a STALE tip (median 52-slot gap) → self-reorg → orphan; and the multi-peer
# follow (--peers) that would keep the tip current was CONWAY-ONLY (4 gates: MultiPeerFollower RollForward
# + ns8Wrap, PeerHeaderValidator, SelectView) so on Dijkstra/pv-12 Musashi it adopted NOTHING (tip froze,
# looked like a stale intersect + genesis re-sync). All 4 fixed to isParsed() (Conway||Dijkstra) — the
# multi-peer follow now ADVANCES on Dijkstra + keeps the tip CURRENT (watchdog + fast-evict + pipeline +
# #171 self-abandon + #110 k-guard). Plus --relay (below): pushes RBs to the 6-region fly relay for
# PeerSharing + diffusion. --target kept (magic-164 + process marker). Resume-safe (0 storage change).
# ROLLBACK: BUNDLE→cardano-bean-57c9fd735 (prior anti-wedge bundle, or d10ee5e6d for the pre-anti-wedge known-good).
set -u
# $BEAN_BASE exists so scripts/test/leios-supervisor-guard-test.sh can point the guards below at a
# temp tree. Unset in production — the default IS the production path, so the box is unaffected.
BASE=${BEAN_BASE:-/Users/angerman/bean}
LEIOS=$BASE/leios
BUNDLE=$BASE/cardano-bean-549411804-darwin-arm64        # 549411804 (2026-08-17): tx-ingest bearer fixes over 9816c8b1a.
# BEAN-ADR-20260817-01..-04, -15, -16. 9816c8b1a tore down the WHOLE multiplexed bearer on a
# tx-ingest verdict — ChainSync and BlockFetch with it — and armed the idle deadline from the
# instant the socket opened, before the peer had sent a byte. On an OUTBOUND link that bearer is
# this producer's block-egress path, and a bean relay accepting our dial never sends MsgInit at
# all, so the conviction was permanent. Measured on 9816c8b1a: 216 collapses (105 outbound)
# against the very peers we adopt from; bean fell behind, the settled-frontier gate then correctly
# refused to forge on a stale tip, and 0 of 35 elected slots landed in epoch 41.
# Now: a never-fed session is exempt, the backstop is rate-limited process-wide, an empty
# ReplyTxIds to a blocking request is a fault rather than liveness, and the responder never closes
# the mux — only an owner that knows the connection's role can, via an opt-in onDead.
# Jars are 0.1.0-cut.549411804736 (built -PbeanCutSha, so the bundle maps to a commit).
# ROLLBACK: BUNDLE->cardano-bean-9816c8b1a-darwin-arm64, retained on the box, unmodified.
# NOTE: db/leios is UNTOUCHED by this bundle — no genesis-reader change, so no re-seed and no
# cold re-fold. BEAN-ADR-20260817-05 (the raw-base cache key) is deliberately NOT in it: that one
# invalidates every utxo generation by construction and needs its own window.
# (1) #55 GENESIS SHAPE — the motivating fix. Upstream moved the magic-164 genesis payload under
#     `extraConfig.{initialFunds,stakeCredentials,stakePools}.data`; bean read only the top level with no
#     else-branch and SILENTLY seeded ZERO outputs. Confirmed live in this node's own log: five boots
#     "seeded off-heap UTxO from shelley-genesis: 2 initialFunds output(s)" then three at "0". The node kept
#     following anyway because leadership is not asserted for followed headers (an empty sigma makes every
#     issuer absent, so the threshold fails OPEN), BlockValidator is null without --snapshot, and
#     SnapshotUtxoLsm.applyDiff tombstones spends with no existence precondition. So: no seed, no error, no
#     symptom. *** THE FIX ALONE IS NOT ENOUGH: the raw-base cache key is sha256(genesis)+networkId+basePoint
#     and does NOT include the bean version (SnapshotGeneration.java:86-121), so a fixed bean re-uses the
#     cached 0-entry base. db/leios/utxo* generations MUST be discarded on the deploy that carries this. ***
# (2) #53 TX-INGEST WEDGE — TxSubmission2Server had three unbounded channel.receive calls. On mainnet a
#     session sat silent 55.46h (another 137h) while keepalive stayed healthy, recovering only when the PEER
#     reset TCP. Now bounded three ways, ending a session only on cross-session evidence the network is
#     delivering to others. Quiet-network cost: zero.
# (3) #49/#48 WATCHDOGS — both escalated on ordinary Poisson block-gap variance. `f*150 >= 7.0` was a
#     CONSTANT on mainnet (7.5), so the #136 preserve-first path was unreachable; the liveness watchdog was a
#     bare 75s timer firing ~110/day by arithmetic. Both now gate on observed-vs-expected blocks.
# (4) #204 withdrawal drain (already on mainnet since 413557e22).
# Gate: `make check` (now forces --rerun-tasks --no-build-cache and fails unless JUnit XML proves tests ran)
# — 90/90 tasks EXECUTED, 0 from cache, 7024 tests, 0 failures, 0 errors.
# ROLLBACK: BUNDLE->cardano-bean-b10d18f08-darwin-arm64 (it is retained on the box, unmodified).
# Superseded note — b10d18f08: P1-P5 with the P4a header-validation regression FIXED. The 2026-08-01 a1df15c5a deploy froze the tip at 2717336 with 0 adoption and HEADER_CRYPTO on every next header. Root cause was NOT a stale volatile window: SettledNonceCheckpointer.advance folded a settled header only under `if (h.isConway())` (a #78 Conway-only-snapshot leftover) while its cursor advanced over ALL settled blocks, so on Dijkstra/pv-12 Musashi the eta fold stopped dead at the Conway hard fork - the checkpoint at slot 2666222 recorded epoch 3 when its own point is epoch 30, a 27-epoch skew. Now folds unconditionally (fastForwardThrough already skips only un-parsed pre-Conway eras), fails closed on cursor/fold skew, and FullNodeMain refuses to load a checkpoint whose recorded epoch is not its slot's epoch (so a poisoned on-disk praos-nonce cannot re-wedge a fixed node). Pinned by Regression_seed_checkpoint_state_matches_its_point (the old regression stayed green because its fixture chain is Conway-only). ROLLBACK: BUNDLE→cardano-bean-efdb9be7b-darwin-arm64. Gate B stays MONITOR - P5 is an undecided owner policy.
JAVA=$BUNDLE/jdk/bin/java
LIBN=$BUNDLE/lib-native
KEYS=$BASE/keys-leios
GEN=$LEIOS/shelley-genesis.json
# CANONICAL genesis for the magic-164 network, taken from the ouroboros-leios repo that AUTHORS the
# testnet config (upstream's own testnet/pin-config.sh pins the whole set — alonzo/byron/config/
# conway/dijkstra/peer-snapshot/shelley/topology — out of this same tree). We used to fetch
#   https://book.play.dev.cardano.org/environments-pre/leios/shelley-genesis.json
# which serves a DEPLOYED COPY on a path that kept pointing at the PREVIOUS network after the
# 2026-08-07 respin to `prototype-2026w32` (systemStart 2026-08-07T00:00:00Z, epochLength 21600,
# securityParam 108). That stale copy — unchanged since 2026-05-05, systemStart 2026-07-01T00:00:00Z,
# epochLength 86400 — is the genesis this node folded for days: a different eta-0, so a different
# chain, so nothing it forged could ever be adopted. Fetch from the source of truth, not from a
# deployment mirror. (The two URLs happen to agree again as of 2026-08-11; that is not a reason to
# go back — agreeing today is exactly what the mirror also did before 2026-08-07.)
GEN_URL="https://raw.githubusercontent.com/input-output-hk/ouroboros-leios/main/testnet/config/shelley-genesis.json"
LOG=$LEIOS/node.log
# The reset watcher's HANDOFF to the loop top. Written by the watcher when it has verified a respin
# while the node was up; read by the loop top, which bypasses its own 30-minute refresh gate whenever
# it exists and clears it only once the new genesis AND its sha marker are on disk. It is deliberately
# a FILE and not a shell variable: the watcher and the loop top are different processes, and the
# handoff has to survive the producer restart that sits between them.
GEN_RESET_FLAG=$LEIOS/.genesis-reset-pending
MARK='leios-node.play.dev.cardano.org:3001:164'   # unique to THIS node (preview/preprod have no --target)
LOCKDIR=$LEIOS/supervisor.lock       # the claim itself: a DIRECTORY, so mkdir is the atomic test
PIDFILE=$LOCKDIR/pid                 # the claiming supervisor's pid, recorded inside the claim
LEGACY_PIDFILE=$LEIOS/supervisor.pid # pre-lock-directory claim path; read for the changeover only
PID_HOLDER=''      # set by claim_pidfile when another live supervisor owns $LOCKDIR
WATCHER_PID=''     # set when the genesis reset watcher is started; reaped by on_exit
ts() { date '+%F %T'; }

# 20 magic-164 pools (BEAN1-10 + JAVA0-9), same set the origin node forges.
PK="$KEYS/BEAN1,$KEYS/BEAN2,$KEYS/BEAN3,$KEYS/BEAN4,$KEYS/BEAN5,$KEYS/BEAN6,$KEYS/BEAN7,$KEYS/BEAN8,$KEYS/BEAN9,$KEYS/BEAN10,$KEYS/JAVA0,$KEYS/JAVA1,$KEYS/JAVA2,$KEYS/JAVA3,$KEYS/JAVA4,$KEYS/JAVA5,$KEYS/JAVA6,$KEYS/JAVA7,$KEYS/JAVA8,$KEYS/JAVA9"

# Resolve the producer main class from the bundle's own node-app jar — NEVER hardcode it (2026-08-03
# outage: 6a62d5c hardcoded io.iog here without repointing BUNDLE; the mismatch was invisible until the
# next restart turned a WEDGED preprod into a DOWN one, ClassNotFoundException every 30s). Order:
#   1. Bean-Producer-Main-Class manifest attribute (bundles built from zw3rk master d0704d840+).
#   2. Else PROBE the jar for whichever package it actually ships, io.iog then io.iohk (every bundle
#      that predates the manifest attribute — i.e. every bundle currently on the box).
#   3. Else FAIL CLOSED. A launcher that guesses is how this bug survives.
# Prints the resolved class to stdout (for capture) and a route diagnostic to stderr (redirected to
# $LOG at the call site so a launch failure is visible without re-running by hand). Resolved ONCE here,
# not inside the loop: BUNDLE is fixed for the life of this script — a bundle swap means editing BUNDLE
# above and redeploying, which re-runs this on the next process start.
resolve_main_class() {
  local bundle=$1 jar cls
  jar=$(ls "$bundle"/lib/node-app-*.jar 2>/dev/null | head -n1)
  if [ -z "$jar" ]; then
    echo "resolve_main_class: FATAL — no node-app-*.jar under $bundle/lib" >&2
    return 1
  fi
  cls=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' \
        | awk -F': ' '/^Bean-Producer-Main-Class:/{print $2}')
  if [ -n "$cls" ]; then
    echo "resolve_main_class: $cls (route=manifest, jar=$jar)" >&2
    printf '%s' "$cls"; return 0
  fi
  if unzip -l "$jar" 2>/dev/null | grep -q 'com/zw3rk/bean/node/FullNodeMain\.class'; then
    echo "resolve_main_class: com.zw3rk.bean.node.FullNodeMain (route=probe, jar=$jar)" >&2
    printf '%s' com.zw3rk.bean.node.FullNodeMain; return 0
  fi
  if unzip -l "$jar" 2>/dev/null | grep -q 'com/zw3rk/bean/node/FullNodeMain\.class'; then
    echo "resolve_main_class: com.zw3rk.bean.node.FullNodeMain (route=probe, jar=$jar)" >&2
    printf '%s' com.zw3rk.bean.node.FullNodeMain; return 0
  fi
  echo "resolve_main_class: FATAL — neither io.iog nor io.iohk FullNodeMain.class found in $jar (bundle $bundle)" >&2
  return 1
}
# ── Genesis helpers — BSD userland ONLY, no python3 ──────────────────────────────────────────────
# darwin-2's /usr/bin/python3 is the Xcode stub: in a GUI-less SSH session it exits non-zero with
# "xcode-select: error: No developer tools were found". The refresh used to shell out to it twice (to
# validate the JSON and to read systemStart), so EVERY refresh since at least 2026-08-01 failed into
# the "genesis refresh failed (network?)" arm — a hard dependency failure logged as a benign network
# blip, which is why nobody noticed the node was pinned to a dead network's genesis. Never reintroduce
# a python3 (or jq, or any non-base) dependency here. Also note macOS ships NO `timeout(1)`: curl's own
# -m/--retry are the only download timeout available, which is why they are on the curl call below.

# The CHANGE DETECTOR for the genesis. This is deliberately a hash of the raw file BYTES, because that
# is precisely what fixes the chain: eta-0 = Blake2b256(raw shelley-genesis file bytes) — see
# consensus/src/main/java/com/zw3rk/bean/consensus/TPraosVrf.java `initialNonce`, "the hash is
# over the exact on-disk genesis bytes; a reformatted/re-serialized copy yields a different eta-0".
# So ANY byte difference is a DIFFERENT CHAIN and must force a wipe. sha256 is not eta-0 (BSD userland
# has no Blake2b) but it does not need to be — it changes exactly when the input bytes change, which
# is the only property this gate needs.
genesis_sha() { shasum -a 256 "$1" 2>/dev/null | awk '{print $1}'; }

# First value of a top-level key in the pretty-printed genesis (one key per line, so no JSON parser
# is warranted). genesis_str for "key": "string", genesis_num for "key": 1234.
genesis_str() { sed -n 's/.*"'"$1"'"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$2" 2>/dev/null | head -n1; }
genesis_num() { sed -n 's/.*"'"$1"'"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$2" 2>/dev/null | head -n1; }

# Structural sanity for a freshly downloaded genesis — the replacement for python3's json.load, which
# only ever proved "this parses". Echoes the reason the file is UNUSABLE and returns 1; echoes nothing
# and returns 0 when it is usable. The networkMagic check is the guard that would have caught the
# 2026-08-07 outage on the first refresh: this launcher's --target and $MARK are hardcoded to :164, so
# a genesis for any other network is wrong BY CONSTRUCTION and must never be adopted.
genesis_reject_reason() {
  local f=$1 k magic
  [ -s "$f" ] || { echo "empty or missing file"; return 1; }
  case "$(tail -c 4 "$f" 2>/dev/null | tr -d '[:space:]')" in
    *'}') : ;;
    *) echo "truncated — does not end in '}'" ; return 1 ;;
  esac
  for k in systemStart networkMagic epochLength securityParam; do
    grep -q "\"$k\"" "$f" || { echo "missing \"$k\""; return 1; }
  done
  magic=$(genesis_num networkMagic "$f")
  [ "$magic" = 164 ] || { echo "networkMagic=${magic:-?}, not the magic-164 network this launcher targets"; return 1; }
  return 0
}

# ── PROCESS REAPING ──────────────────────────────────────────────────────────────────────────────
# `pkill -f "$MARK" 2>/dev/null; sleep 3` used to stand in for "the old JVM is gone". It does not:
# bean's shutdown hook (FullNodeMain) runs persistUpTo, a checkpoint advance and three store closes,
# routinely longer than 3 s on a multi-GB LSM, and there was no death check, no escalation and no
# retry. The `rm -rf db/leios` on the reset path could therefore delete the chain db underneath a
# live persistUpTo, leaving dead-chain checkpoints written against a new genesis.
#
# $MARK (the magic-164 --target) is unique to THIS producer among the three JVMs on this box — but it
# is a SUBSTRING OF A COMMAND LINE, so an operator's `grep <marker> node.log` matches it just as
# well. Candidates are therefore narrowed to processes whose command line ALSO contains
# `FullNodeMain`. That is deliberately the bare class name, never $MAIN_CLASS: an orphan can come
# from an older bundle under the io.iohk package — the very reason resolve_main_class exists — and
# failing to reap such an orphan is the multi-writer db corruption of RCA a09faa6f. `ps -ww` because
# macOS ps truncates a command line otherwise.
REAP_TERM_WAIT=${REAP_TERM_WAIT:-120}   # graceful window: persistUpTo + checkpoint advance + 3 closes
REAP_KILL_WAIT=${REAP_KILL_WAIT:-20}    # after SIGKILL only the kernel's own reaping remains
marked_pids() {
  local pid cmd
  for pid in $(pgrep -f "$MARK" 2>/dev/null); do
    [ "$pid" = "$$" ] && continue
    cmd=$(ps -ww -o command= -p "$pid" 2>/dev/null)
    case "$cmd" in
      *FullNodeMain*) printf '%s\n' "$pid" ;;
    esac
  done
}

# Reap every marked producer: SIGTERM, bounded wait for the shutdown hook, escalate to SIGKILL, then
# VERIFY. Returns 0 only when nothing marked is left — that is the ONLY state in which a caller may
# delete db/leios or launch a writer. Returns 1 when something survived both signals, and the caller
# must then touch nothing.
reap_marked() {
  local pids waited
  pids=$(marked_pids)
  [ -n "$pids" ] || return 0
  echo "[supervisor $(ts)] reaping marked leios JVM(s):" $pids "— SIGTERM, then up to ${REAP_TERM_WAIT}s for the shutdown hook" >> "$LOG"
  kill -TERM $pids 2>/dev/null
  waited=0
  while [ "$waited" -lt "$REAP_TERM_WAIT" ]; do
    if [ -z "$(marked_pids)" ]; then
      echo "[supervisor $(ts)] marked JVM(s) exited gracefully after ${waited}s" >> "$LOG"
      return 0
    fi
    sleep 1
    waited=$((waited + 1))
  done
  echo "[supervisor $(ts)] !!! marked JVM(s) alive after ${REAP_TERM_WAIT}s of SIGTERM:" $(marked_pids) "— escalating to SIGKILL" >> "$LOG"
  kill -KILL $(marked_pids) 2>/dev/null
  waited=0
  while [ "$waited" -lt "$REAP_KILL_WAIT" ]; do
    if [ -z "$(marked_pids)" ]; then
      echo "[supervisor $(ts)] marked JVM(s) gone ${waited}s after SIGKILL" >> "$LOG"
      return 0
    fi
    sleep 1
    waited=$((waited + 1))
  done
  echo "[supervisor $(ts)] !!! marked JVM(s) SURVIVED SIGKILL:" $(marked_pids) "— this db is still owned" >> "$LOG"
  return 1
}

# ── GENESIS RESET WATCHER ────────────────────────────────────────────────────────────────────────
# The genesis refresh sits at the TOP of the supervise loop and the JVM runs in the FOREGROUND, so a
# node that stays up for two weeks never re-checks the genesis: the reset detector cannot fire during
# the window it exists to cover. Musashi respins every couple of weeks, and the 2026-08-07 multi-day
# outage was exactly this node folding a dead network's genesis.
#
# This watcher runs for the life of the supervisor and deliberately does almost nothing. It NEVER
# writes $GEN, never touches the sha markers and never deletes anything: on a verified change it only
# SIGTERMs the producer, and the resulting exit drops into the loop top where the single existing
# refresh+wipe path does that work under the usual serialisation. Requirements before it will restart
# a forging producer: the download succeeded, genesis_reject_reason accepted it (so a truncated fetch
# or another network's magic cannot trigger a restart), its bytes differ from the sha the node is
# folding, and the NEXT poll agrees — one anomalous fetch is not enough.
#
# A DETECTED RESET MUST NEVER BE SILENTLY DROPPED, and the suppression that keeps this watcher from
# SIGTERMing the producer on every poll used to do exactly that. It compared "$sha:$recorded" against
# the last pair it acted on — but $recorded is written only by the loop-top refresh, and that refresh
# is itself gated on $GEN being older than 30 min. One gated-out pass therefore left the pair
# unchanged, which suppressed EVERY later firing for the life of the supervisor: the precise opposite
# of the old comment here, which claimed the reset "cannot" go undetected. The same held on the
# `reap_marked ||` path, where the loop top can never run at all because the JVM never exited.
#
# So the suppression key is now the HANDOFF ITSELF ($GEN_RESET_FLAG):
#   * the loop top bypasses its 30-minute gate whenever the flag exists, so a detection cannot be
#     thrown away by a node that happened to restart in the last half hour, and
#   * the flag is cleared only by a refresh that actually completed, so "already handed off" can never
#     become permanent.
# When the reap FAILS the flag is dropped again, because nothing will ever consume it — the producer is
# still running, so the loop top cannot run, and this watcher is then the only thing left that could
# notice. Re-arming costs nothing there: a failed reap means no producer was restarted.
# NAMED RESIDUAL: if the loop-top refresh cannot download at all while a handoff is pending, the flag
# stays (so the bypass stays armed for the next pass) and this watcher stays quiet. That state is not
# silent — it is two `!!!` lines in the log plus the flag on disk — but the retry then waits for the
# next producer exit rather than the next poll.
# GEN_WATCH_INTERVAL=0 disables the watcher without a redeploy.
GEN_WATCH_INTERVAL=${GEN_WATCH_INTERVAL:-1800}
genesis_reset_watcher() {
  local tmp=$GEN.watch seen='' sha='' recorded=''
  while true; do
    sleep "$GEN_WATCH_INTERVAL"
    rm -f "$tmp" 2>/dev/null
    if ! curl -fsSL -m 30 --retry 4 --retry-delay 5 --retry-connrefused -o "$tmp" "$GEN_URL" 2>/dev/null; then
      seen=''; continue
    fi
    if ! genesis_reject_reason "$tmp" >/dev/null; then
      seen=''; continue
    fi
    sha=$(genesis_sha "$tmp")
    recorded=$(cat "$LEIOS/.genesis-sha256" 2>/dev/null | tr -d '[:space:]')
    if [ -z "$sha" ] || [ -z "$recorded" ] || [ "$sha" = "$recorded" ]; then
      seen=''; continue
    fi
    if [ "$sha" != "$seen" ]; then
      seen=$sha; continue            # first sighting: wait for the next poll to agree
    fi
    # Act ONCE PER HANDOFF, not once per lifetime. The loop-top refresh owns everything after the
    # SIGTERM and sleeps 20 s before it runs; without this the watcher would SIGTERM the producer again
    # on every poll until the wipe lands. A further respin upstream changes $sha and arms it again.
    if [ "$(cat "$GEN_RESET_FLAG" 2>/dev/null | tr -d '[:space:]')" = "$sha" ]; then
      continue
    fi
    # Record the handoff BEFORE the SIGTERM: the loop top must find it however fast the JVM exits.
    # If it cannot be recorded, do NOT signal the producer. The handoff IS the mechanism — without it
    # a restart cannot apply the reset and would only cost forges, once every poll. Log and re-check;
    # $seen is left armed, so this repeats every interval until somebody fixes the filesystem.
    if ! printf '%s\n' "$sha" > "$GEN_RESET_FLAG" 2>/dev/null; then
      echo "[supervisor $(ts)] !!! NETWORK RESET DETECTED (upstream genesis sha256 $sha, the node is folding $recorded) but the handoff $GEN_RESET_FLAG could NOT be written — NOT signalling the producer, because a restart without the handoff applies nothing. Fix the filesystem under $LEIOS." >> "$LOG"
      continue
    fi
    echo "[supervisor $(ts)] NETWORK RESET while the node was UP — upstream genesis sha256 $sha, the node is folding $recorded. SIGTERM the producer so the loop-top refresh can wipe and re-sync." >> "$LOG"
    if ! reap_marked; then
      rm -f "$GEN_RESET_FLAG" 2>/dev/null
      echo "[supervisor $(ts)] !!! reset watcher could not reap the producer (it survived SIGTERM+SIGKILL), so the loop top will never run and nothing can consume the handoff — re-arming, the next poll retries" >> "$LOG"
    fi
    seen=''
  done
}

# ── SINGLE-INSTANCE GUARD ────────────────────────────────────────────────────────────────────────
# The pid file used to be written here and never read again: no flock, no self-check, no trap. Two
# supervisors is then not a cosmetic problem but a self-sustaining outage — B's reap kills A's JVM,
# A restarts and reaps B's, and no producer survives longer than one restart period (~23 s), for as
# long as both run.
#
# The claim is a DIRECTORY. `mkdir` is atomic against a second claimant and, unlike a file, it cannot
# be unlink-then-recreated, so a takeover is a rename of the whole claim rather than a blind delete.
# Two things this guard got wrong before, both of them outages:
#
#  (a) A LIVE PID IS NOT A LIVE SUPERVISOR. The claim lives in ~/bean/leios and SURVIVES A REBOOT,
#      after which the recorded (low, heavily recycled) number can belong to anything at all — a
#      plain `sleep` is enough to reproduce it. With `kill -0` as the only liveness test such a
#      collision refuses the launch FOR EVER, while ops/darwin-2/README.md tells operators not to
#      remove the claim by reflex: a permanent producer outage caused by the guard that exists to
#      protect uptime. So the recorded pid must also BE running this script. INVARIANT: the deployed
#      copy keeps a name containing `leios-supervisor` (README "Deploy"); renaming it makes a LIVE
#      supervisor look stale, which is the opposite failure — two supervisors.
#  (b) A TAKEOVER MUST BE PREDICATED ON THE PID IT TESTED. `rm -f "$PIDFILE"` was unconditional, so
#      between "the recorded pid is dead" and the removal another claimant could win the lock and
#      have its LIVE claim deleted — after which both sides believed they owned it. So the stale
#      claim is MOVED ASIDE with rename(2) (of two takers only one finds the source; the other's mv
#      fails ENOENT instead of destroying anything) and then CHECKED: a claim whose recorded pid is
#      not the dead pid we tested is somebody's fresh one, and goes straight back.
# Both are pinned by scripts/test/leios-supervisor-guard-test.sh (-11a, -11b), which drives the
# second case through a deterministic interleaving rather than hoping to hit the window.

# Is $1 a live SUPERVISOR? `ps -ww -o command= -p` is the same primitive marked_pids selects on
# (-ww because macOS ps truncates a command line otherwise, which would hide the script name).
supervisor_pid_live() {
  local cmd
  kill -0 "$1" 2>/dev/null || return 1
  cmd=$(ps -ww -o command= -p "$1" 2>/dev/null)
  case "$cmd" in
    *leios-supervisor*) return 0 ;;
    *) return 1 ;;
  esac
}

# Returns 0 on claim; 1 with $PID_HOLDER set to the live owner (or `unknown`) otherwise.
claim_pidfile() {
  local existing='' attempt=0 stale=''
  # CHANGEOVER ONLY: the claim used to be the plain file $LEGACY_PIDFILE. A supervisor started from
  # this script while one from the previous script is still running would otherwise see no claim at
  # all and both would run. Drop this block once no old-format supervisor can be alive any more.
  existing=$(cat "$LEGACY_PIDFILE" 2>/dev/null | tr -dc '0-9')
  if [ -n "$existing" ] && [ "$existing" != "$$" ] && supervisor_pid_live "$existing"; then
    PID_HOLDER=$existing
    return 1
  fi
  [ -e "$LEGACY_PIDFILE" ] && rm -f "$LEGACY_PIDFILE" 2>/dev/null   # proven not a live supervisor
  existing=''
  while [ "$attempt" -lt 3 ]; do
    attempt=$((attempt + 1))
    if mkdir "$LOCKDIR" 2>/dev/null; then
      # A failed write means a taker read our brand-new claim before we recorded anything and moved
      # it aside. Re-race rather than report a claim whose pid nobody can read.
      printf '%s\n' $$ > "$PIDFILE" 2>/dev/null && return 0
      continue
    fi
    existing=$(cat "$PIDFILE" 2>/dev/null | tr -dc '0-9')
    [ "$existing" = "$$" ] && return 0                 # already ours
    if [ -n "$existing" ] && supervisor_pid_live "$existing"; then
      PID_HOLDER=$existing
      return 1
    fi
    # Stale: an empty/garbage claim, a supervisor that died without releasing, or a recycled pid now
    # held by something that is not a supervisor. Consume it, then prove that is what we consumed.
    stale=$LOCKDIR.stale.$$
    rm -rf "$stale" 2>/dev/null
    if mv "$LOCKDIR" "$stale" 2>/dev/null; then
      if [ "$(cat "$stale/pid" 2>/dev/null | tr -dc '0-9')" = "$existing" ]; then
        rm -rf "$stale" 2>/dev/null                    # the dead claim we tested, and nothing else
      elif ! mv "$stale" "$LOCKDIR" 2>/dev/null; then
        rm -rf "$stale" 2>/dev/null                    # a third claimant took the path meanwhile
      fi
    fi
  done
  PID_HOLDER=${existing:-unknown}
  return 1
}

# Release only OUR OWN claim, and release it COMPLETELY — a lock directory left behind without its
# pid file can never be claimed by mkdir again, which is the permanent outage of (a) by another
# route. A supervisor that lost the race must never unlink the live owner's claim.
release_pidfile() {
  local owner
  owner=$(cat "$PIDFILE" 2>/dev/null | tr -dc '0-9')
  if [ "$owner" = "$$" ]; then
    rm -f "$PIDFILE" 2>/dev/null
    rmdir "$LOCKDIR" 2>/dev/null
  fi
  return 0
}

on_exit() {
  if [ -n "$WATCHER_PID" ]; then kill "$WATCHER_PID" 2>/dev/null || true; fi
  release_pidfile
}

# ── ONE PASS OF THE SUPERVISE LOOP ───────────────────────────────────────────────────────────────
# This is a FUNCTION, above the test seam, on purpose. It used to be the body of the `while true`
# loop at the bottom of the file, where no test could reach it — and the only assertions on its two
# destructive decisions (launch only over a db nobody owns; wipe only over a db nobody owns) were
# greps. A pre-merge review then mutation-verified two fail-open edits that passed the whole suite
# with zero failures: dropping the `continue` after the launch gate, and adding a second
# `rm -rf "$LEIOS/db/leios"` to the arm that refuses to wipe. Both are now executed by
# scripts/test/leios-supervisor-guard-test.sh against a fake JVM, and that file also asserts that
# nothing destructive has migrated back below the seam.
#
# `return` where the loop body used to `continue`: the caller is `while true; do supervise_once; done`,
# so every return path must do its own backoff before returning.
supervise_once() {
  # Genesis refresh (reset-aware). Musashi resets every couple of weeks — on a change, wipe THIS
  # node's chain data only (never touches preview/preprod) and re-sync.
  # The change gate is the genesis HASH, not systemStart. It used to be systemStart, and that is the
  # second half of the 2026-08-07 multi-day outage: eta-0 = Blake2b256(raw shelley-genesis bytes), so a
  # respin that REUSES a systemStart — or that only moves epochLength/securityParam/genDelegs/initial
  # funds and leaves systemStart alone — produces a completely different chain while looking IDENTICAL
  # to a systemStart comparison. The node then keeps folding a chain built on the old genesis forever,
  # with no wipe and no complaint. Compare the bytes. systemStart is still recorded, but for LOGGING
  # ONLY — it must never again be the thing that decides whether we wipe.
  #
  # $GEN_RESET_FLAG BYPASSES the 30-minute mtime gate. The watcher writes it when it has verified a
  # respin while the node was up, and a detection that the gate throws away is a node left folding a
  # dead chain: if the node happened to restart in the last half hour the refresh would be skipped,
  # nothing would record a new sha, and the watcher's own suppression key would never change again.
  if [ ! -f "$GEN" ] || [ -f "$GEN_RESET_FLAG" ] || [ -z "$(find "$GEN" -mmin -30 2>/dev/null)" ]; then
    genfail=""; genrc=0
    curl -fsSL -m 30 --retry 4 --retry-delay 5 --retry-connrefused -o "$GEN.new" "$GEN_URL" 2>>"$LOG" || genrc=$?
    if [ "$genrc" != 0 ]; then
      genfail="download from $GEN_URL failed (curl exit $genrc)"
    elif ! genreason=$(genesis_reject_reason "$GEN.new"); then
      genfail="downloaded genesis from $GEN_URL REJECTED — $genreason"
    fi
    if [ -z "$genfail" ]; then
      newsha=$(genesis_sha "$GEN.new")
      newstart=$(genesis_str systemStart "$GEN.new")
      oldsha=$(cat "$LEIOS/.genesis-sha256" 2>/dev/null || true)
      oldstart=$(cat "$LEIOS/.genesis-systemstart" 2>/dev/null || true)
      # No hash marker yet (first run after this fix, or someone hand-placed a genesis on the box):
      # seed the comparison from the genesis the node is ACTUALLY running on, never from the download.
      # Trusting the download here would let the very first refresh swap a stale genesis out silently
      # without wiping — precisely the failure this gate exists to catch. Empty (no local genesis at
      # all) means a fresh install, and a fresh install has no chain data to wipe.
      [ -n "$oldsha" ] || oldsha=$(genesis_sha "$GEN")
      if [ -n "$oldsha" ] && [ "$newsha" != "$oldsha" ]; then
        echo "[supervisor $(ts)] NETWORK RESET — genesis BYTES changed, so eta-0 and the chain changed (sha256 $oldsha -> $newsha; systemStart ${oldstart:-none} -> ${newstart:-none}) — wiping leios chain data + re-sync" >> "$LOG"
        # The wipe and the genesis swap are ONE unit, and the wipe only happens over a db nobody
        # owns. If the reap cannot prove that, keep the OLD genesis (its mtime is untouched, so the
        # next pass re-downloads and retries the whole thing) rather than recording a new genesis
        # whose wipe never happened — a recorded-but-unwiped reset disarms this gate and leaves the
        # node folding a dead chain, which is the 2026-08-07 outage.
        if reap_marked; then
          rm -rf "$LEIOS/db/leios" 2>/dev/null
        else
          echo "[supervisor $(ts)] !!! REFUSING to wipe $LEIOS/db/leios — a marked producer survived SIGTERM+SIGKILL. Deleting the db under a live persistUpTo leaves dead-chain checkpoints against the new genesis. Keeping the old genesis; retrying in 60s." >> "$LOG"
          sleep 60
          return 1
        fi
      fi
      mv -f "$GEN.new" "$GEN"
      [ -n "$newsha" ] && echo "$newsha" > "$LEIOS/.genesis-sha256"
      [ -n "$newstart" ] && echo "$newstart" > "$LEIOS/.genesis-systemstart"
      # The handoff is COMPLETE — and only here. The genesis on disk and the sha marker are now
      # upstream's, so the watcher's suppression may end. A FAILED refresh deliberately keeps the flag
      # so the bypass stays armed for the next pass; see the watcher for the residual that leaves.
      rm -f "$GEN_RESET_FLAG" 2>/dev/null
    else
      # LOUD, and never again phrased as a benign fallback. The previous wording — "genesis refresh
      # failed (network?); using existing local genesis" — is what let a hard, permanent, 100%-
      # reproducible python3 failure sit in the log from 2026-08-01 reading like a transient blip.
      # A failed refresh is NOT "no change": it means we do not KNOW whether the network moved, and
      # the node is about to fold whatever happens to be on disk. Keep the rejected download for the
      # postmortem instead of deleting the only evidence.
      localsha=$(genesis_sha "$GEN"); localstart=$(genesis_str systemStart "$GEN")
      mv -f "$GEN.new" "$GEN.rejected" 2>/dev/null || rm -f "$GEN.new" 2>/dev/null
      echo "[supervisor $(ts)] !!! GENESIS REFRESH FAILED — $genfail" >> "$LOG"
      echo "[supervisor $(ts)] !!! NOT VERIFIED AGAINST UPSTREAM. Continuing on the LOCAL genesis (sha256 ${localsha:-none}, systemStart ${localstart:-none}). If magic-164 was re-spun, this node is folding a DEAD chain and will forge nothing anyone adopts. Investigate now — this is not a transient network blip." >> "$LOG"
    fi
  fi
  [ -f "$GEN" ] || { echo "[supervisor $(ts)] no genesis; retry 60s" >> "$LOG"; sleep 60; return 1; }

  # SINGLE-WRITER GUARD (multi-writer db corruption RCA a09faa6f). A redeploy/restart did NOT
  # reliably reap the PREVIOUS bundle's JVM, so up to THREE leios producers wrote one db/leios at
  # once — and each store-open wipes stray LSM runs (LsmUtxoStore.deleteRunFilesNotIn), so the
  # writers raced to unlink each other's live run-*.idx → a 190× NoSuchFileException crash-loop and
  # nobody could own :3003. Reap any orphan holding this db BEFORE we launch (the storage FileLock
  # now also refuses a second writer fast, so this reaps the orphan → the fresh start gets the lock
  # instead of crash-looping against it). $MARK is the UNIQUE magic-164 --target, so this can never
  # touch the co-located preview/preprod JVMs. reap_marked VERIFIES the orphan is gone; launching a
  # second writer because a fixed `sleep 3` expired is the corruption this guard exists to prevent,
  # so an unreapable owner means we do not launch at all.
  if ! reap_marked; then
    echo "[supervisor $(ts)] !!! NOT LAUNCHING — a marked producer still owns $LEIOS/db/leios after SIGTERM+SIGKILL. Two writers on one db unlink each other's live LSM runs (RCA a09faa6f). Retrying in 20s." >> "$LOG"
    sleep 20
    return 1
  fi
  rm -f "$LEIOS/db/leios/node.socket" 2>/dev/null
  echo "[supervisor $(ts)] starting leios producer :3003 (load: $(uptime | sed 's/.*load/load/'))" >> "$LOG"
  # GATE B IS BACK ON THE SHIPPED MONITOR DEFAULT (-Dcardano.bean.leios.eb.enforce=false; was true).
  # Musashi announces EB k+1 on the very RB that certifies EB k, so certified EBs form a transaction
  # DEPENDENCY CHAIN. A single body-only fold drops that EB's txs, so every later EB spending them
  # fails phase-1 "input not found in UTxO" — a self-sustaining cascade (396 distinct EBs / 21644
  # parks in one 18.7 h run, every missing input a #0). Under enforce each link burns the full 120 s
  # park window before degrading to the SAME body-only fold; for a DETERMINISTIC phase-1 failure that
  # window can never change the verdict, because the closure bytes and the base UTxO are both frozen
  # while the node is blocked on that very block. Cost: ~13.5 h of an 18.7 h run — the producer sat
  # 4 h behind the tip and kept losing ground, forging/voting nothing. MONITOR reaches the identical
  # fold instantly, so the node follows, forges and votes again.
  # This does NOT fix the underlying EB-tx divergence — it removes the stall that divergence causes.
  # Re-flip to =true only after the cascade root cause is fixed and re-soaked.
  # -Xmx3g + free-ratio/periodic-GC keep 3 JVMs coexisting on the 16 GB box. This number MUST equal
  # the flag below — it said -Xmx5g while the flag passed -Xmx3g, and comment/flag drift is the exact
  # defect class resolve_main_class's own header blames for the 2026-08-03 preprod outage. Pinned by
  # scripts/test/leios-supervisor-guard-test.sh, which compares the documented value to the flag.
  # --db-dir db/leios ⇒ chain db + utxo + overlay + praos-nonce + socket all under ~/bean/leios/db/leios.
  # MULTI-PEER FOLLOW (the fix for the single-peer follow-stall lag that orphans forged blocks): the
  # `--target` single-peer NodeFollower.follow lacks stall recovery — one fragile upstream oscillates
  # the tip 0-258s, so the producer forges on a stale fork → orphan. `--peers` routes the follow
  # through MultiPeerFollower.followMultiPeer, which has the FollowStallWatchdog + fast per-peer
  # eviction + pipelined ChainSync natively, AND the #171 equal-height self-abandon a producer still
  # needs even with its owned relay: at equal height it abandons a private fork for the network's branch
  # instead of stranding on a 100%-orphan strand. That abandon is DISABLED by default when a --relay is
  # present (producerMode && relays.isEmpty()), so `--abandon-equal-height-fork` (#171 Lever 2, RCA
  # a9cd5e67) is REQUIRED here to force it on — without it bean orphaned ~99% of its leios forges.
  # --target is KEPT: it still
  # supplies the magic-164 + the unique process marker `--target ...:164`, harmless on the multi-peer
  # path (peers drive the follow). REQUIRES a bundle carrying the from-genesis multi-peer seed
  # (followMultiPeer used to demand --snapshot; magic-164 is snapshot-less, so the per-peer header
  # validators now seed from the producer's own from-genesis η-fold + live σ). The authoritative
  # ouroboros-leios peer-snapshot.json bootstrap advertises ONE relay for 100% of stake
  # (leios-node.play.dev.cardano.org:3001, hub-and-spoke), but the on-chain Dijkstra POOL
  # REGISTRATIONS carry distinct SPO relays — the live follow discovers ~10-14 of them. #110
  # --ledger-peer-min-distinct 5 FLOORS the all-ledger fill at 5 distinct upstreams so the
  # from-genesis σ under-credit (P3.1) cannot collapse the sqrt-weighted sample back to one hub;
  # a corroborating peer set makes bestCandidateBlockNo track the network's canonical tip.
  # Main-class is $MAIN_CLASS, resolved from the bundle itself (resolve_main_class above, before the
  # loop) — never hardcoded. See that function's header for why: a hardcoded string here caused the
  # 2026-08-03 preprod outage on the sibling launcher.
  "$JAVA" -Xmx3g -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 \
    -XX:G1PeriodicGCInterval=60000 -XX:+G1PeriodicGCInvokesConcurrent \
    -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError \
    --enable-native-access=ALL-UNNAMED --add-exports=java.base/sun.net.dns=ALL-UNNAMED \
    -Dcardano.bean.libsodium.path="$LIBN/libsodium.23.dylib" \
    -Dcardano.bean.libblst.path="$LIBN/libblst.dylib" \
    -Dcardano.bean.libsecp256k1.path="$LIBN/libsecp256k1.dylib" \
    -Dcardano.bean.peer.leadership.off=true \
    -Dcardano.bean.leios.eb.enforce=false \
    -Dcardano.bean.forge.partitionVeto=monitor \
    -Dcardano.bean.forge.partitionVetoConfirmFires=1 \
    -Dcardano.bean.mempool.bytes=134217728 \
    -Dcardano.bean.freeze.perpool=true \
    -cp "$BUNDLE/lib/*" \
    "$MAIN_CLASS" \
    --network leios --target leios-node.play.dev.cardano.org:3001:164 \
    --peers leios-node.play.dev.cardano.org:3001 --ledger-peers 8 --follow-pipeline-depth 16 \
    --ledger-peer-min-distinct 5 \
    --abandon-equal-height-fork \
    --db-dir db/leios \
    --relay 149.248.207.219:4003 \
    --relay-auth-skey "$BASE/relay-creds/leios/relay-auth.skey" \
    --relay-auth-cert "$BASE/relay-creds/leios/relay-auth.cert" \
    --shelley-genesis "$GEN" \
    --producer --pool-keys "$PK" \
    --leios-wire demo --leios-produce --protocol-major 12 --listen 3003 --inbound-forwarded \
    --forge-spin-to-boundary --forge-spin-pre-boundary-ms 25 \
    --forge-veto-ahead-fork enforce \
    --leadership-ical db/leios/leadership \
    --socket db/leios/node.socket >> "$LOG" 2>&1
  # CAPTURE $? ON ITS OWN LINE. This used to be `node exited ($?)` inline, and `$(ts)` in the same
  # string runs FIRST, resetting $? before it is read — so EVERY exit was logged as a clean (0).
  # That destroyed the highest-value triage signal a producer has: 143 (SIGTERM, e.g. a second
  # supervisor reaping this JVM), 137 (OOM killer), 3 (-XX:+ExitOnOutOfMemoryError, set above) and
  # 127 (missing JVM) all read identically. Comments do not touch $?, so this block is safe here;
  # no COMMAND may be inserted between the JVM above and the assignment below. Pinned by
  # scripts/test/leios-supervisor-guard-test.sh, which executes these two lines with a known exit.
  rc=$?
  echo "[supervisor $(ts)] node exited ($rc); restarting in 20s" >> "$LOG"
  sleep 20
  return 0
}

# ── STARTUP ──────────────────────────────────────────────────────────────────────────────────────
cd "$LEIOS" || { echo "supervisor: cannot cd $LEIOS"; exit 1; }
if ! claim_pidfile; then
  pidmsg="[supervisor $(ts)] FATAL: supervisor pid $PID_HOLDER already holds $LOCKDIR — refusing to start. A second supervisor reaps this one's JVM on every pass, so neither producer survives; the box would forge nothing while looking supervised. That pid is live AND is running a leios-supervisor, so this is not a recycled-pid collision. Stop it, or remove $LOCKDIR if you have confirmed it is stale."
  echo "$pidmsg" >> "$LOG"
  echo "$pidmsg" >&2
  exit 1
fi
trap on_exit EXIT

# TEST SEAM — scripts/test/leios-supervisor-guard-test.sh sources this file with
# LEIOS_SUPERVISOR_LIB_ONLY set, to exercise the guards above against real processes under a temp
# $BEAN_BASE. Everything below starts or supervises a JVM and must never run under test. Unset in
# production, so the launcher is unchanged.
[ -z "${LEIOS_SUPERVISOR_LIB_ONLY:-}" ] || return 0

MAIN_CLASS="$(resolve_main_class "$BUNDLE" 2>>"$LOG")" || {
  echo "[supervisor $(ts)] FATAL: cannot resolve producer main class for bundle $BUNDLE — refusing to start (see $LOG)" >> "$LOG"
  exit 1
}

case "$GEN_WATCH_INTERVAL" in
  ''|*[!0-9]*)
    echo "[supervisor $(ts)] GEN_WATCH_INTERVAL='$GEN_WATCH_INTERVAL' is not a number — using 1800s" >> "$LOG"
    GEN_WATCH_INTERVAL=1800 ;;
esac
if [ "$GEN_WATCH_INTERVAL" -gt 0 ]; then
  # `trap - EXIT` at the CALL SITE: the supervisor's on_exit releases the pid file and belongs to the
  # supervisor alone. $$ is the parent's pid inside a subshell, so an inherited EXIT trap here would
  # let the watcher's exit unlink a live claim.
  ( trap - EXIT; genesis_reset_watcher ) &
  WATCHER_PID=$!
  echo "[supervisor $(ts)] genesis reset watcher started (pid $WATCHER_PID, every ${GEN_WATCH_INTERVAL}s)" >> "$LOG"
else
  echo "[supervisor $(ts)] genesis reset watcher DISABLED (GEN_WATCH_INTERVAL=0) — a Musashi respin will go unnoticed until the node next exits" >> "$LOG"
fi

# The loop is deliberately this thin: every decision it used to make inline now lives in
# supervise_once() above the test seam, where scripts/test/leios-supervisor-guard-test.sh executes it.
# Nothing that deletes, launches or decides may be added here — that suite asserts it, because code
# below the seam is unreachable from every test in the file.
while true; do
  supervise_once
done
