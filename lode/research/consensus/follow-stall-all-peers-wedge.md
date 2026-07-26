---
type: Research
title: "Cause B RCA — the all-peers ChainSync follow wedge"
date: 2026-07-17
---

# Cause B RCA — the all-peers ChainSync follow wedge (1–6.5 min stalls → stale-tip orphans)

- type: Research
- date: 2026-07-17
- branch: `fix/follow-stall-stale-forge` (worktree `bean-follow-stall`, off master `cd0120006`)
- status: response-gap FIXED (#197); terminal wedge mechanism characterized, wire-level pinning open
- evidence: darwin-2 preview/preprod logs (producers up since 2026-07-16T10:52Z, bundle
  `cardano-bean-0cc58a86f`), a live-stall thread dump, and a message-level probe
  (`FollowStallProbeMain`, `gradle :node-ops-tools:followStallProbe`).

## Symptom (the landing-rate RCA's Cause B)

The producer's multi-peer follow freezes for 1–6.5 minutes: both the chain tip and the follow
frontier stop (`tip 253 slots behind wall-clock — would SKIP (forging anyway)`, `behind wall-clock
310s, network 0`). A leader slot inside the freeze forges on the stale (usually still-canonical)
parent; the network is long past it; the forge is orphaned and a +8/+20-block rollback follows
seconds later. Preprod lost 10/41 forges this way in the stable window, preview 5/34 (~24 pp /
~15 pp of the landing gap).

## Reconstructed stall windows (log-derived; slots are seconds on these nets)

Method: for each `[multipeer] STALL: tip frozen >150s …` line, take the last `adopted run` before
it (freeze start) and the first after (recovery); `esc` = `escalating to reconnect` fired;
rollback from the `[reorg]` line. Full extraction in the session notes; representative windows:

| net | freeze slot (start) | recover slot | dur (s) | esc | rollback | watchdog behaviour | what unblocked |
|---|---|---|---|---|---|---|---|
| preview | 117556756 (blk 4475364) | 117557059 | 303 | 0 | +253 depth, +8 blks | PRESERVE only | churn-started NEW peer (195.48.82.218) delivered 8 blks; 14 old peers then fast-evicted as silent |
| preview | 117562431 | 117562832 | 401 | 1 | 93 | PRESERVE → ESCALATE | escalated forceReconnectAll |
| preview | 117570031 | 117570526 | 495 | 1 | 236 | PRESERVE → ESCALATE | escalated reconnect |
| preview | 117602907 | 117603495 | 588 | 1 | 291 | PRESERVE → ESCALATE | escalated reconnect |
| preview | 117611776 (blk 4477446) | 117612060 | 284 | 1 | none | PRESERVE → ESCALATE | escalated reconnect (thread-dumped live) |
| preview | 117614210 (blk 4477539) | 117614509 | 299 | 1 | none | PRESERVE → ESCALATE; fresh churn peers evicted before delivering | escalated reconnect |
| preprod | 128551774 | 128552151 | 377 | 1 | 71 | PRESERVE → ESCALATE | escalated reconnect |
| preprod | 128565876 | 128566188 | 312 | 1 | none | PRESERVE → ESCALATE | escalated reconnect |
| preprod | 128571884 | 128572408 | 524 | 1 | 224 | PRESERVE → ESCALATE | escalated reconnect |

Scale: preview 921 PRESERVE / 982 ESCALATED / 1 PEER_AHEAD / 98 fast-peer-ahead fires; preprod
659 / 2515 / 1 / 44; leios 657 / 577 — the same signature on a different network, so the trigger
is a code path, not chain content or host environment. Durations cluster at ~300 s = the second
watchdog window (PRESERVE at ~150 s, ESCALATE at ~300 s, recovery within seconds of the blunt
reconnect). Stalls recur every ~10–20 min per net — ~25 % of wall time blind.

## The stall shape (hard evidence)

1. **All followed peers' ChainSync goes silent within ~120–530 ms of the same instant** — the mux
   termination dumps at the escalated close show every session's `cs.i` last-activity at the SAME
   age (e.g. 309.3–309.45 s across 19 peers; the spread matches per-peer RTTs 12–136 ms).
   Keepalives keep flowing on the same muxes the whole time (`ka.i … @3ms`), so TCP, the mux
   ingress loop, and the shared egress lock are all alive.
2. **Thread dump during a live stall** (preview pid 75803, 2026-07-17T06:00Z): all 20 `peer-*`
   virtual threads parked in `MuxChannel.receive` ← `ChainSyncClient.receiveNext` ←
   `MultiPeerFollower.pipelinedReceive` (MultiPeerFollower.java:912). No thread in
   `selectAndMaybeSwitch` / fetch / reorg — the selection monitor is FREE. The freeze is not a
   lock; each consume thread is waiting for a ChainSync reply.
3. **The servers owe nothing.** A ChainSync server answers a legal outstanding request immediately
   (AwaitReply at tip) and pushes on every chain advance while in MustReply. Zero cs SDUs for
   300+ s while the network forged 8+ blocks means the servers held no outstanding request from
   the producer — while the client's window accounting believed ≥1 in flight (`toSend=0`,
   parked). One side is wrong, and it is not 20 heterogeneous relays at once.
4. **Fresh sessions always recover.** Every one of the 982+2515 escalated reconnects recovered
   (fresh session + fresh `ChainSyncPipeline` + re-intersect); in the no-escalation stalls a
   churn-started NEW peer delivered the missing blocks while the 20 established sessions stayed
   silent (and were then fast-evicted as "behind the field").
5. **Not reproducible outside the producer.** `FollowStallProbeMain` — the exact production
   classes (`tcpFactory`, depth-16 `ChainSyncPipeline`, `pipelinedReceive`), same 20 peers —
   ran through TWO live producer stalls and received every block the producer was frozen through
   (4477521–28, 4477540–49), including a run with the producer's flush latency injected
   (`--handle-delay-ms 1500`). The wedge needs the full producer runtime.

Wire facts the probe established (useful, previously unknown):

- At-tip RollForward pushes carry `tip.blockNo = header.blockNo − 1` on every observed peer (the
  announced tip lags the delivered header by one); catch-up deliveries carry `tip == header`.
  Benign today (`target = max(1, …)` floors the window), but any future logic comparing
  `received` to `peerTip` must expect `received > peerTip` at the live edge.
- The depth-16 initial window fill (first `topUp` with an empty fragment sends 16 requests)
  drains at ONE final per block at the live edge — a fresh session spends its first ~16 blocks
  (~5–6 min) with a deep server-side request queue. During that phase a freeze is impossible
  (the server owes many replies), which masks the wedge in short probe runs.

## Classification

- **Terminal state:** a per-session pipelined-window desync — the client parks in `receiveNext`
  believing ≥1 request is in flight while the server's ChainSync state machine is Idle. Hit all
  ~20 sessions within one propagation/RTT spread of the same instant (the last adoption before
  the freeze). Only session teardown heals it. The birth mechanism is NOT yet wire-level pinned:
  the pure `ChainSyncPipeline` accounting is airtight under every traced interleaving (all
  finals decrement; AwaitReply keeps its slot; over-requesting is self-healing), the codec
  consumes exact message boundaries, egress is serialized per-mux and demonstrably alive, and
  the probe could not reproduce it outside the producer. Open leads for the wire-level pin:
  tcpdump on the producer during a stall (needs box access), or an in-node cs.i/window
  state-dump on watchdog fire (small follow-up patch).
- **Detection gap (the damage multiplier — FIXED, #197):** both watchdog escalation signals rely
  on a validated peer candidate being AHEAD of our tip — but the candidate tips freeze WITH the
  stall (no headers arrive), so a hard wedge classifies as "all peers caught up to us" ⇒
  `PRESERVE_DIFFUSION` for the first 150 s window, escalation only at ~300 s. The wall-clock
  evidence that refutes the quiet-network hypothesis (zero blocks over a window expecting ~7.5;
  P ≈ 0.05 %) was removed from the loop by #177 — correctly for the TRIGGER (a 45 s wall-clock
  trigger thrashed on ordinary gaps), but it belongs in the RESPONSE.
- **Recovery gap (secondary, open):** mid-stall churn top-ups DO start fresh peers — which would
  recover the stall — but the health tick fast-evicts them as "slow/silent" seconds after
  connect, before they finish the per-peer validator seeding walk (`fastForwardToAnchor` walks
  the settled chain) and deliver. Observed live (stall at 117614210: `churn: +2` followed by
  `fast-evict 2 slow/silent` twice). A connect-grace exemption in the health thresholds would
  let the cheap, diffusion-preserving recovery work at the ~60 s churn cadence. Left as
  follow-up (touches eviction semantics; needs its own tests).

## The #197 fix (this branch)

`MultiPeerFollower.stallResponse` now takes the network's expected block count over the stall
window (`MultiPeerConfig.activeSlotsPerSecond × 150 s`, wired from the node's active-slot
coefficient; `0.0` = unknown keeps the old behaviour bit-for-bit). When zero observed blocks over
the window is statistically implausible (`quietWindowImplausible`, threshold 7.0 expected ⇒
P(quiet) ≈ e^−7 ≈ 0.09 %), a no-peer-ahead stall escalates to the proven blunt reconnect on the
FIRST watchdog fire — cutting the blind window from ~300 s to ~155 s. `RECONNECT_PEER_AHEAD`,
the #136 preserve-first response on sparse/unknown nets, the #171 equal-height behaviour, and the
#124/#177 watchdogs are unchanged; the 150 s trigger itself is untouched (ordinary tens-of-seconds
quiet can never fire — pinned in the regression).

Tests: `Regression_197_dense_net_quiet_stall_first_fire_reconnect` (dense-net first-fire
escalation; unknown/sparse-density compatibility; peer-ahead precedence; the implausibility
predicate; the negative no-false-fire-below-window case; config normalisation).

Genuine-quiet cost: a real 150 s block gap on preview/preprod (~2/day; observed live during probe
run 1: slots 117613357→117613478, 121 s) now costs one cheap reconnect instead of a preserve —
the reconnect re-establishes sessions in ~1–2 s and the recovery logs show adoption within
seconds.

## Expected impact (honestly bounded)

The fix halves the stall's blind window (~300 s → ~155 s); it does not prevent the first 150 s.
Of the sampled `would SKIP (forging anyway)` leader slots, ~30–40 % fired >150 slots into a
stall — those forges (e.g. the 253-slot worked example `20afb193d91c…`, the 291-slot preview
stall) are prevented; sub-150-slot stale forges are not. Bounded estimate: prevents roughly a
third to a half of the classified Cause-B orphans (preprod 10/41, preview 5/34) ⇒ roughly
+8–12 pp preprod, +5–7 pp preview landing rate, to be re-measured after deploy. The remaining
headroom lives in the recovery gap (fresh-peer eviction race) and the terminal wedge itself.

## The partition self-forge blind spot (follow-up fix, branch fix/partition-self-forge-blindness)

Observed live TWICE on leios/Musashi (2026-07): a **partitioned producer** — peers connected,
keepalives flowing, **zero network blocks delivered** — keeps forging, and its own solo forges
advance the tip. Live signature: `⛓ followed` lines stop entirely, `⚒️ forged` continues, no STALL
escalation; the node soloed a doomed fork ~2,400 blocks behind the real network before a manual
restart (an earlier ~12 min episode cost 61 orphans).

**The masking mechanism (file:line at the pre-fix tree):** every stall watchdog keys on
`ChainDb.tipVersion()` — `MultiPeerFollower.follow` feeds it to both `FollowStallWatchdog`s
(`MultiPeerFollower.java:1367-1368` and `:1439`), and `ChainDb.addBlockLocked`
(`storage/.../ChainDb.java:293`) bumps `tipVersion` for **every** appended block, including the
forge loop's own `addBlock`. `FollowStallWatchdog.stalled` treats any tip change as progress
(`FollowStallWatchdog.java:62-66`), so on a dense net (leios f=0.05, ~30 % election share ⇒ a
self-forge every ~60–70 s, inside the 150 s window) the quiet/stall window resets forever. The
#177 fast path can't fire either: candidates froze at the partition-time network height and the
solo fork grows PAST them (`peerAheadByHeight` false). #197's density escalation is never
consulted — it runs only after the (never-firing) watchdog fires.

**The fix:** quiet/density detection keyed on **network-delivered blocks only**. A volatile
`NetworkDeliveryStamp` (wall-clock millis + adopted tip height, one torn-free reference) is
stamped solely at `selectAndMaybeSwitch`'s SWITCHED commit — the only path that adopts
peer-fetched blocks; self-forged appends never stamp it. Each follow-loop tick judges the
delivery drought with `networkPartitionSuspected(droughtMillis, selfForgedInDrought,
activeSlotsPerSecond)`: expected **network** blocks ≈ `f×W − S` where `S` is bean's own forges in
the window — the **self-calibrating share estimate** (`E[S] = share·f·W` makes `f×W − S` unbiased
for `(1−share)·f·W`), judged by the same `quietWindowImplausible` e⁻⁷ bar as #197. On fire:
`forceReconnectAll()`, once per drought window, plus `restartWindow` on both tipVersion-keyed
watchdogs so blunt recoveries never stack within a few ticks (and conversely, an existing
watchdog's blunt recovery resets the drought baseline).

**Guardrails:** density unconfigured (`0.0` default) keeps the watch OFF (mirrors #197's opt-in —
no sparse/unknown-net false-fire). `S = 0` (no self-forge in the drought) defers to the proven
#69/#136/#177/#197 machinery — this watchdog covers ONLY the masked regime they cannot see. A
sole/majority devnet producer supplies ≈ the whole density itself, so the network expectation
stays ≈ 0 and legitimately-quiet peers are never thrashed.

**Bounds (honest):** on leios (f=0.05, ~30 % share) escalation lands at ~200 s of zero deliveries
(`0.05×200 − 3 = 7`) instead of never — a partition shorter than ~200 s still solos ~3 blocks'
worth of forges plus reconnect-recovery seconds; the 12 min/61-orphan episode would have been cut
at ~1/4 of its length, the ~2,400-block episode at ~200 s. If reconnecting the same peers cannot
restore delivery (an upstream-side wedge), the watch re-fires once per subsequent ~200 s window —
bounded churn, with reconcile/ledger-peer churn bringing fresh addresses between fires. Share
noise at the bar is Poisson (±√S ⇒ true exponent ~5.3–8.7 at fire), i.e. a genuinely-quiet
false-fire costs one cheap reconnect at roughly the #197-accepted rate. The single-peer
`NodeFollower` path is NOT covered by this fix (multi-peer follow only).

Tests: `Regression_partition_self_forge_watchdog_blindness` — the red loop-level reproduction
(silent peers + self-forge appends ⇒ escalation fires; pre-fix it never did), the delivering-peer
and stamp-placement negatives, the pure-predicate positives/negatives (live leios shape,
below-bar, unknown density, sole/majority devnet, S=0), and `restartWindow` deferral.
