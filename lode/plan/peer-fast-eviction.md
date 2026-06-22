---
type: Plan
title: "Fast peer-quality eviction — keep the producer caught-up under real P2P churn"
---

# Fast peer-quality eviction + scoring (where #76 left off)

**Date:** 2026-06-22 · **Status:** implemented (fast-eviction + tests); A/B + producer validation pending
· **Owner:** producer convergence

## 0. Implementation (this change)

- `PeerHealth` (pure classifier) + `PeerHealthMonitor` (advance-tracking from `candidateTips()`
  snapshots + eviction cool-down) in `node/p2p/`; TDD (`PeerHealthTest` 13, `PeerHealthMonitorTest`).
- `MultiPeerFollower.follow` now ticks every `HEALTH_TICK_MILLIS=4 s`: evict peers that fell
  sustainedly behind the field / went silent, top up at once, cooldown-skip the just-evicted; the
  60 s re-select and the 150 s watchdog stay (the latter now only a global backstop). Testable seam
  `healthTick(...)` + `MultiPeerFollowerTest` + `Regression_slow_peer_keeps_follow_behind` (evicted
  at ~12 s, not 150 s).
- Quality/replacement (part 2): the cooldown composes with StickyPeers (#76) delivery-ranking — an
  evicted slow peer's `servedAtMillis` is stale so it churns cold; top-up draws from the
  stake-weighted ledger sample. **Peer-sharing into the live supplier is split to #97** (a diversity
  enhancement; the protocol exists in `sync/`; not on the orphan-fix critical path).
- Gate (part 3): `ForgeSyncGate` verified to skip-not-mint when behind (existing tests); left as the
  backstop (tightening `MAX_SLOTS_BEHIND` wouldn't catch the running-max-stale orphan + risks false
  post-reorg suppression).

## 1. Problem — root cause established by the parallel-follower experiment

Forged blocks orphan when the producer is **behind / on a stale tip at its leader slot** — it
builds on a parent the network has already passed, so the block is born on a losing fork and is
reorged away (caught live: `[reorg] rollback depth=13/33/41/55` immediately after forging). The
inverse is also proven: when the producer is **caught-up at the slot, the block lands cleanly**
(`reorg+0`) — verified on-chain for BEAN1 `4406080` and `4406232` (both `reorg+0`, the network
built on top, Koios-canonical).

The parallel-follower study (#84) isolated *why* the producer is sometimes behind:

- Two **non-producing followers** (`5db34850` and `7e362ee7`) on an **identical pinned peer set**
  tracked the live tip in **perfect lockstep with zero `STALL` events** for an hour.
- The **producer**, on churning `--ledger-peers`, logged repeated
  `STALL: tip frozen >150s — forcing reconnect` and deep reorgs.

So the follow code is fine; the producer falls behind because a **slow / stalling ledger-peer is
not evicted fast enough**. The only health signal today is `FollowStallWatchdog`'s **150 s**
global backstop — catastrophic for a producer: up to 150 s behind ⇒ every forge in that window is
DOA. With good peers, convergence is perfect.

**Not the fix (rejected):** a fixed peer list (production must thrive on real ledger-peers +
peer-sharing) or a post-slot **re-forge** (minting a 2nd block for the same slot = **equivocation**
— protocol violation; honest peers down-score/fork).

## 2. The fix — three parts

### (1) Fast per-peer health detection + eviction  *(primary signal; the core of this work)*

Replace the 150 s global backstop **as the primary signal** with seconds-scale **per-peer** health.
Key insight: use a **relative** signal so a genuinely quiet network never triggers a false eviction —
a peer is unhealthy only when it falls behind *the other peers*, not behind wall-clock.

Per-peer state (from `CandidateRegistry` → `CandidateFragment.tip()` → `SelectView.blockNo`):

- `peerHeight` — the peer's latest delivered tip block number.
- `lastAdvanceMillis` — wall-clock when `peerHeight` last increased.
- `lastSeenMillis` — wall-clock of last activity (header or keepalive response).

Classifier `PeerHealth.classify(states, bestHeight, now, thresholds)` → per peer
`{HEALTHY | EVICT_LAGGING | EVICT_SILENT}`:

- **EVICT_SILENT:** `now - lastSeenMillis > SILENT_MILLIS` — dead/unresponsive.
- **EVICT_LAGGING:** `bestHeight - peerHeight >= LAG_BLOCKS` **and**
  `now - lastAdvanceMillis >= LAG_GRACE_MILLIS` — sustained behind the best peer (not momentary
  propagation jitter). The **best peer has lag 0 ⇒ is never lagging**; a quiet network (no peer
  advancing) ⇒ all lag 0 ⇒ **no evictions**.
- **Floor:** never evict below `MIN_PEERS`; never evict the unique best peer.

A **fast health-monitor tick** (every `HEALTH_TICK_MILLIS` ≈ 4 s) computes `bestHeight`, runs the
classifier, and for each evictee: clears its `wanted` flag + closes its session (its `runPeer`
exits), then triggers an **immediate top-up reconcile** (don't wait for the 60 s cycle).

Initial thresholds (tunable constants, justified, not magic):

| const | value | rationale |
|---|---|---|
| `HEALTH_TICK_MILLIS` | 4 000 | seconds-scale vs the 150 s backstop; cheap (in-memory) |
| `LAG_BLOCKS` | 3 | > normal ±1-block propagation jitter seen in the experiment |
| `LAG_GRACE_MILLIS` | 8 000 | a peer must be behind for a sustained window, not a blip |
| `SILENT_MILLIS` | 30 000 | > keepalive interval (20 s) + slack |
| `MIN_PEERS` | 5 | never strand the follow with too few sources |

`FollowStallWatchdog` (150 s) stays as a **last-resort backstop** only.

### (2) Quality-scored replacement + peer-sharing

Eviction frees a slot; the top-up must pull a **better** peer, not another random one.

- Extend the #76 delivery signal into a **per-candidate quality score** (EWMA of tip-delivery
  recency + connection success / eviction history) — study/reuse `sync/AdaptivePeerSelector` +
  the scoreboard pattern already built for from-genesis sync.
- `StickyPeers` already keeps hot peers across reconciles; the top-up should **prefer
  high-scored candidates** and **demote recently-evicted ones** (cool-down) to avoid re-dialing a
  known-bad peer immediately.
- **Peer-sharing:** confirm whether the live `GovernorPeerProvider`/`LedgerPeerSource` already
  surfaces peer-shared addresses; if so, feed them through the scoreboard; if not, record as a
  scoped follow-on (don't block the core eviction fix on it).

### (3) Gate as safety net

`ForgeSyncGate` already refuses to lead when behind the best-known tip (`MAX_SLOTS_BEHIND`). With
fast eviction keeping us caught-up it should rarely fire, but it must remain correct: on the rare
slot where we are genuinely behind, **skip** the forge (a missed slot) rather than mint a doomed
fork block. Verify + add a focused test; consider whether the tolerance wants tightening once the
eviction lands (a too-loose gate still lets a slightly-behind forge through).

## 3. Non-goals

- Re-forge / second block per slot (equivocation).
- Hand-pinned production peer sets (the pinned followers were a *diagnostic*, not a fix).
- Changing fork-choice / the follow selection (proven equivalent across bundles).

## 4. Test plan (rules 0, 4, 8, 9)

- **`PeerHealthTest`** (unit, +/-): healthy kept; lagging evicted after grace; silent evicted;
  quiet network ⇒ no evictions; `MIN_PEERS` floor respected; best peer never evicted; a peer that
  *was* lagging then caught up is **not** evicted.
- **`PeerHealthPropertyTest`** (jqwik): never evict below `MIN_PEERS`; never evict the strict best;
  classification monotone in lag.
- **`MultiPeerFollowerTest`** (integration): a scripted slow peer (stops advancing while others
  do) is evicted within ≈ `LAG_GRACE_MILLIS + HEALTH_TICK_MILLIS`, and a replacement starts.
- **`Regression_<issue>_slow_peer_keeps_follow_behind`** (rule 9): the pre-fix behaviour
  (follow stays behind until the 150 s watchdog) fails the test; the eviction makes it pass.

## 5. Validation plan (live)

1. **A/B harness** (already running): rebuild the fix as a bundle, run it as a **third
   non-producing follower** on real ledger-peers alongside the `7e362ee7` baseline; over a soak,
   the fix must show **fewer/zero `STALL` events** and tighter tip-tracking.
2. **Producer:** deploy to darwin-2, measure **landing rate over many forges** (the KPI) — expect a
   rise from the orphan-streak baseline toward the caught-up-forge lands (BEAN1, 4406232).

## 6. Risks + mitigations

- **False eviction of a good peer** → relative-to-best signal + `LAG_GRACE_MILLIS` + `MIN_PEERS`
  floor + never-evict-best.
- **Evict→re-dial churn of the same bad peer** → eviction cool-down in the scorer.
- **Quiet network mistaken for stall** → relative signal (all lag 0 ⇒ no evict); the 150 s
  watchdog remains for a true global freeze.
- **Live disruption** → validate on the follower A/B harness *before* touching the producer; deploy
  to the producer in a forge gap.

## 7. Root-cause UPDATE (#100/#101) — it was NOT follow-lag; it was forging on a fork

The fast-eviction work (§1–6) is sound and improves follow health (#94: 0 stalls, fast laggard
eviction), but the **producer landing-rate KPI did not move**: 8/17 (47%) post-fix vs 8/19 (42%)
pre-fix. So slow-peer follow-lag was **not** the orphan cause. Re-RCA:

- **Every orphan is a height battle** where the winner forges **4–49 slots LATER** than bean —
  bean is *first*, but on the wrong branch. (0 slot battles: bean never loses a VRF tiebreak.)
- **Proof from the producer log**: bean forged 4406530@slot 115441990 with the gate reporting
  `network 0` (caught up), then *immediately* `[reorg] rollback depth=25 (tip 115441990 →
  ancestor 115441965), +2 new blocks`. Bean's branch from 115441965 had 1 block (its forge); the
  network's had 2. **Bean forged a born-orphan on a branch 1–2 blocks behind the network's best
  chain.** Reorgs of depth 25–34 routinely follow forges.
- **NOT structural / low stake** (a 1.3M-stake pool lands consistently); **NOT the relay** (24
  inbound followers connect via the tunnel). The slot-based `ForgeSyncGate.caughtUp` passes when
  bean is a block or two behind on a fork because its running-max announced tip goes stale-high
  after a reorg and reads `network 0`.

### The fix (#101, the validated-candidate refinement `ForgeSyncGate`'s own doc promised)

Before leading a slot, `ProducerWiring.mayForge`:
1. `MultiPeerFollower.adoptBestNow()` — force a cross-peer fork-choice eval and adopt the best
   **validated** chain (no-op when ours is preferred; the adopt-first avoids over-suppression).
2. `ForgeSyncGate.onBestValidatedChain(ourBlockNo, bestCandidateBlockNo)` — compare block
   **height** against the highest **validated** candidate (`registry.candidateTips`, which a
   liar's unvalidatable headers cannot inflate). If a peer's validated chain is still strictly
   higher, **skip the slot** rather than forge a born-orphan. Fails open on the single-peer path.

Safe failure mode: a buggy gate skips slots (fewer blocks), never forges invalid ones. Deployed to
the producer as `5dff9153`. The skip log line `not leading slot N: bean tip block X behind a
validated peer chain (block Y)` is both the enforcement and the diagnostic: frequent skips ⇒ the
orphans were known-but-not-adopted (this fix catches them); forges that still orphan ⇒ the better
chain arrives *after* forge → need the **guarded re-forge** (#103, only when the first block was
never served: 0 pulls + no announce, else equivocation).

Memory: [[forge-on-fork-root-cause]], [[forge-propagation-via-ssh-tunnel]] (corrected).
