---
type: Plan
title: "Producer adoption latency — pipelined ChainSync + tip-delivery peer ranking"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Producer adoption latency — keep the forge tip fresh

**Status:** planned (2026-06-25). Scoped by the senior after the Preview producer's
landed-block analysis. Not yet implemented.

**One-line:** the Preview producer forges on a tip that lags the network, so a third of
its forged blocks lose a propagation race instead of landing. Close the lag with
**pipelined ChainSync in the multi-peer follow** + **tip-delivery-ranked peer selection**,
and lift the landed-block rate from ~57 % toward the ~89 % Praos ceiling.

## The problem — quantified (not a guess)

`scripts/forge-outcomes.sh` classified **159 forged blocks** from the live Preview producer
(darwin-2, run of 2026-06-24→25) against the canonical chain (Koios `/blocks?block_height`):

| outcome | count | share | cause | fixable? |
|---|---|---|---|---|
| **landed** | 91 | 57 % | on the canonical chain | — |
| height_battle | 65 | 41 % | lost a height race | mostly |
| slot_battle | 3 | 2 % | same-slot VRF tiebreak loss | no (luck) |

Splitting the 68 losses by **why** (the Δ=5 `RestrictedVRFTiebreaker` window — within Δ the
loss is VRF-decided "luck"; beyond Δ the first-seen/longer fork wins = **we forged on a
stale tip**):

- **propagation = 53** — forge-on-stale-fork. **Fixable.** This is 33 % of *all* forges.
- **vrf = 15** — fair VRF/luck loss. Inherent to Praos.

So the tip-lag costs **~1 in 3 forges**. The achievable ceiling (remove all propagation
losses, keep the inherent vrf+slot losses) is **~89 %** landed (141/159). That is the prize.

This is **not** a validity bug (our blocks are valid — they diffuse and peers pull them; the
winners' canonical hash *is* ours), **not** a clock problem (darwin-2 NTP offset < 15 ms),
and **not** a diffusion-failure (7+ peers pull each forged block). It is purely *tip
freshness at forge time*.

## Root cause (grounded in the code)

Two compounding factors, both in the **producer's** follow path (`MultiPeerFollower` — the
N2N multi-peer follow that drives leadership; **not** `NodeFollower`, the single-peer path):

### 1. The multi-peer follow drives ChainSync **synchronously** (one request per round-trip)

`MultiPeerFollower.runPeer` (node-app/.../MultiPeerFollower.java:857-862) loops
`message = session.requestNext(); handle(message)` — `ChainSyncClient.requestNext`
(network-protocols/.../chainsync/ChainSyncClient.java:57) **sends one `MsgRequestNext`,
blocks for the reply, then repeats**. One request in flight per peer.

In steady state (Preview `f=0.05` ⇒ ~1 block / 20 s) one-RTT-per-block is fine
(RTT ≈ 263 ms ≪ 20 s). The lag accrues on **recovery**: after any stall, churn re-sync, or
burst, the producer drains the backlog **one block per round-trip**, so its tip trails the
network for many RTTs — and if it wins a leader slot during that window, it forges on a
stale parent → a propagation loss.

The single-peer `NodeFollower` **already pipelines** (PIPELINE_DEPTH=100, the
`sendRequestNext()`/`receiveNext()` window at NodeFollower.java:287-368). The pipelined
client API exists (`ChainSyncClient.sendRequestNext`/`receiveNext`, ChainSyncClient.java:87,98)
and the mux channel already carries multiple independent in-flight messages
(network-mux/MuxChannel: ordered FIFO, no one-in-flight constraint). **The producer simply
never adopted the pipelined pattern.**

### 2. Peer selection ranks by adoption-recency, not tip-delivery latency

Peers are kept "sticky" by *when they last delivered an adopted run*
(`StickyPeers.wrap` + `MultiPeerFollower.lastServedAtMillis`, stamped on a SWITCHED adoption,
180 s hot window) and evicted only when grossly behind (`PeerHealth`: ≥3 blocks behind for
≥8 s, or silent ≥30 s; `minKeep=6`). **Nothing ranks peers by who delivers each new tip
first.** A peer that is *consistently 1–2 blocks/seconds slow* (but never 3-behind/30 s-silent)
is kept — and dragging the producer's tip 1–2 blocks back is exactly enough to lose the
propagation race. There is **no per-peer header-arrival-latency signal** today — only
adoption-batch timestamps and candidate-tip heights.

### Corollary — the forge-veto heuristic is miscalibrated

The producer's `--forge-veto` logs `tip N slots behind wall-clock` and "would SKIP" when N is
large. But N is dominated by **normal block sparseness** (time since the last block ≈ 20 s
avg), *not* real adoption lag — which is why 91 forges flagged "behind" still **won**.
Enforcing this veto as-is would skip winnable forges. A real per-peer tip-delivery signal
(below) lets the veto distinguish "fresh tip, just no recent block" (forge) from "behind the
network's tip" (skip) — fixing the forge decision *and* unblocking a correct enforce-veto.

## Design

### Part A — Pipeline ChainSync in `MultiPeerFollower` (the bulk of the win)

Port the proven `NodeFollower` window into the per-peer loop. Per peer:

- Track `inFlight` and `target = min(DEPTH, peerTipBlockNo − ourReceivedBlockNo)` — **never
  request past the peer's announced tip** (a request that reaches the tip returns
  `AwaitReply` and stays pending the peer's next block).
- Top-up: `while (inFlight < target) { session.sendRequestNext(); inFlight++; }`
- `receiveNext()`: on `AwaitReply` → flush buffered headers, **do not decrement `inFlight`**
  (the request is still in flight); on `RollForward`/`RollBackward` → `inFlight--`, then the
  existing `handle()` (extend the `CandidateFragment`, batch headers, `flush()` at
  BATCH_HEADERS=64 or peer-tip).
- BlockFetch stays **serial** (one `fetchRange` per branch) — pipelining is ChainSync-only;
  the win is header-arrival latency, which is what gates how fresh the producer's *candidate*
  tip is.

**Per-peer DEPTH is small, not 100.** NodeFollower's 100 suits single-peer catch-up; the
producer follows ~16 peers, so 100×16 = 1600 in-flight requests is needless mux/heap pressure
and risks the ChainSync channel buffer cap (462 kB; a header ~1–2 kB ⇒ ~8–16 headers fits
comfortably). Start at **DEPTH=16 per peer**, tune by the catch-up metric. The depth need only
cover `RTT × block-arrival-rate` during a burst.

**Pipelining alone is necessary but not sufficient** — it accelerates *recovery* but does not
help the already-at-tip case. Part B keeps the producer at the tip so it rarely needs to
recover.

### Part B — Tip-delivery-ranked peer selection

- **Instrument per-peer tip-delivery latency.** In `runPeer`'s `RollForward` handler, when a
  header advances *this peer's* tip to a new highest slot S, record `(S, now)`. A small shared
  "first-seen-at per slot" map yields, per peer, *how often and how far behind the fastest
  peer it delivers each new tip*. Keep an EWMA per peer: `tipLagMillis`.
- **Rank + evict by it.** Feed `tipLagMillis` into `StickyPeers` (prefer low-lag deliverers as
  sticky/hot) and add a `PeerHealth` verdict `EVICT_SLOW_TIP` for peers whose EWMA tip-lag
  exceeds a threshold (e.g. > 2 s behind the field) *even if* they clear the coarse
  3-block/30-s gates — subject to `minKeep`. This replaces "keep whoever adopted recently"
  with "keep whoever delivers the tip fastest."
- **Fix the forge-veto** to gate on `tipLagMillis` (am I behind the network's tip?) instead of
  `slots-behind-wall-clock` (which conflates sparseness). Then the veto can safely move to
  *enforce* — skip only genuinely-stale forges, never winnable fresh ones.

## Increments (TDD; each shippable + independently measurable)

1. **Instrument tip-delivery latency** *(measure first — validates the hypothesis, no behavior
   change).* Per-peer header-arrival-vs-first-seen EWMA in `MultiPeerFollower`; expose a metric
   + a `[tip-lag]` log line; surface the producer's tip-freshness distribution. This tells us
   whether the lag is recovery-bound (→ Part A dominates) or chronic-slow-peer (→ Part B
   dominates), sequencing the rest. +/- unit tests on the EWMA + first-seen map.
2. **Pipeline ChainSync in `runPeer`.** The window port. **The critical correctness point is
   the `AwaitReply` accounting** (a tip-reaching request must stay in the in-flight count) —
   unit-test it against a scripted `ChainSyncResponder` over `MuxLoopback`, asserting the window
   invariants (never exceed DEPTH, never exceed peer-tip distance, AwaitReply doesn't free a
   slot). Integration test: replay an N-block backlog and assert drain ≈ `N/DEPTH` round-trips,
   not `N`.
3. **Tip-delivery ranking + eviction.** Composite `StickyPeers` score + `EVICT_SLOW_TIP`;
   unit-test ranking/eviction ordering (respecting `minKeep`); soak the steady-state tip-lag
   distribution tightening.
4. **Forge-veto recalibration** to `tipLagMillis`; then flip veto → enforce. Regression: a
   "fresh tip, no recent block" leader slot must FORGE; a "behind the network" slot must SKIP.
5. **End-to-end validation.** Re-run `scripts/forge-outcomes.sh` over a fresh producer run;
   the acceptance gate below.

## Acceptance criteria (tied to the data)

- **Primary:** propagation losses (forge-on-stale-fork) drop from **53/159 (33 %)** toward
  **< 5 %**; landed rate rises **57 % → ~85–90 %** (residual = inherent vrf+slot ≈ 11 %).
- **Secondary:** per-peer tip-delivery p50 < 1 s, p95 < 3 s; catch-up drain rate ≈
  `DEPTH × block-rate` (not RTT-bound).
- **Guardrails:** no rise in header-validation cost; no mux buffer overflow; total in-flight
  bounded; no `MultiPeerFollower`/`MuxLoopback` test regressions (note: `MuxLoopbackTest.concurrentChannels`
  is known-flaky — rerun); no churn-instability increase.

## Risks / subtleties

- **AwaitReply window accounting** — the #1 bug risk; a tip-reaching request stays in flight.
  Unit-test exhaustively.
- **Memory/mux pressure** — bound DEPTH×peers; respect the 462 kB ChainSync channel cap.
- **Pipelining helps recovery, not steady-state-at-tip** — Part B is what keeps the producer
  fresh; ship the instrument (Incr 1) first to confirm the recovery-vs-chronic split.
- **Interaction with fast-eviction** (the `peer-fast-eviction` branch) — churn re-syncs (fresh
  intersect + catch-up) themselves cause tip-lag spikes; Part B should make eviction *smarter*
  (drop slow-tip deliverers, keep fast ones), reducing churn-induced lag — watch the churn rate.
- **Inherent ceiling ~89 %** — the 15 vrf + 3 slot-battle losses are luck; do not chase them.

## As-built — Increment 2 (pipelined ChainSync in the multi-peer follow)

**Status:** landed (2026-07-01), default OFF (byte-identical), operator-flipped. This is the
Part-A / Increment-2 "bulk of the win". Increments **1 + 3** (tip-lag instrument + delivery-ranked
eviction/stickiness) are now landed too — see the next section. Increment 4 (veto recalibration)
remains.

**First, the investigation that re-scoped the veto.** The `--forge-veto` wall-clock gate cannot be
made the fix by tuning `K`. Its staleness signal is `wall-clock − tipSlot`, which on Preview
(`f=0.05`, 1 s slots ⇒ mean inter-block gap 20 s, exponential) is **dominated by normal block
sparseness**, not by real adoption lag: `P(gap>K)=e^(−0.05K)` ⇒ a caught-up producer's tip is >25
slots behind wall-clock ~29 % of the time, >45 slots ~10 %. That is why **91 of the 159 forges the
monitor flagged "behind" still LANDED** (§Corollary). The freeze-orphans (parent 62–87 slots stale)
and normal-sparseness gaps therefore **overlap** on the wall-clock axis — no `K` separates doomed
from winnable forges, so tightening `K` (e.g. 45→20–25) only skips *more* winnable forges, and the
enforce-flip gate (`{would-SKIP} ⊇ {orphans}` ∧ `{would-SKIP} ∩ {landings} ≈ ∅`) fails. And the
event-driven late-spin (`W=2 s`) cannot rescue a skip: the live stall it targets is the
silent-connection freeze (`PeerHealth.silentMillis=30 s` / `OUTBOUND_READ_TIMEOUT_MILLIS=60 s` /
`STALL_RECOVERY_MILLIS=150 s`), so the follow cannot deliver a fresh tip inside 2 s — ENFORCE would
mostly convert orphans into *skips*, cutting the forge count without raising landed forges.
**Conclusion: leave the veto OFF; cut the adoption lag instead.**

**What shipped.** `ChainSyncPipeline` (a pure, exhaustively-tested window state machine) +
`MultiPeerFollower.pipelinedReceive` (the seam) + `serveWhileConnected` wiring, gated by
`--follow-pipeline-depth <N>` (`BEAN_FOLLOW_PIPELINE_DEPTH`, default **1**). At depth 1 the consume
loop is the exact legacy synchronous `session.requestNext()` path (byte-identical — every existing
`MultiPeerFollowerTest` stays green); at depth `N>1` it keeps up to `N` `MsgRequestNext` in flight
per peer (bounded by the peer-tip distance), so a header backlog drains in ~one RTT per window
instead of one RTT per header. The `AwaitReply` accounting — a tip-reaching request stays in flight,
only a *final* reply frees a slot — is the #1 correctness risk and is pinned in
`ChainSyncPipelineTest` + `Regression_forge_on_fork_pipelined_chainsync`. The pipelined mux methods
were added to `PeerSession` as **default** methods (fallback to synchronous `requestNext`), so no
test double changed; the live `tcpFactory` session overrides them with `ChainSyncClient`'s real
pipelined calls.

**Deploy plan.** On each producer set `--follow-pipeline-depth 16` (per peer; ~16 peers × 16 =
256 in-flight requests, and a header ~1–2 kB ⇒ ~16–32 kB per peer, well under the 462 kB ChainSync
channel cap). Roll one producer first. **Measure** with `scripts/forge-outcomes.sh` over ≥1 epoch:
the primary gate is propagation losses **53/159 (33 %) → <5 %** and landed rate **57 % → ~85–90 %**;
watch the `📊 lat[30s]` tip-lag line (tip should sit ≤1 block behind the network's best) and the
churn rate (no increase). Depth 1 stays the safe rollback (env `BEAN_FOLLOW_PIPELINE_DEPTH=1`).
Pipelining accelerates *recovery* drain; the residual steady-state chronic-slow-peer lag needs
Increment 3 (tip-delivery-ranked stickiness), so expect a large step, not the full ceiling, from
this alone.

## As-built — Increments 1 + 3 (tip-delivery-ranked, sticky peer selection = Part B)

**Status:** landed (2026-07-01). Increment 1 (the tip-lag instrument) is **always on**
(measurement-only, no behaviour change); Increment 3 (ranking/eviction by it) is gated behind
`--peer-rank <adoption|tip-delivery>` (`BEAN_PEER_RANK`), default **`adoption`** = byte-identical to
the pre-change selection — the instant-revertible de-risk that mirrors `--follow-pipeline-depth 1`.

**Root cause confirmed against the code (not the brief).** Peer *retention/preference* ranked by the
wrong signal in three places, all keyed to **adoption-recency** (who won the cross-peer fork-choice),
never to **who hands us each new tip first**:

- `StickyPeers` retention read `MultiPeerFollower.servedAtMillis` = `lastServedAtMillis`, stamped
  **only on a SWITCHED adoption** (`MultiPeerFollower.selectAndMaybeSwitch`, the `Outcome.SWITCHED`
  arm — `lastServedAtMillis.put(peer, …)`). Only **one** peer per new tip (the `bestPeer` winner) is
  stamped, so an on-chain-but-slightly-slow peer whose fragment never wins looks identical to a fast
  one. (`FullNodeMain` builds the `peerServedAt` lookup for `StickyPeers.wrap`.)
- The `#64` governor quality metric (`MutablePeerMetrics.markServed/markFetched`) is stamped in the
  **same** SWITCHED arm — adoption-recency again, and only active in FLAG/ENFORCE (non-default).
- `PeerHealth` (`HEALTH_THRESHOLDS = (3 blocks, 8 s grace, 30 s silent, keep 6)`) evicts only the
  *grossly* behind; a chronically-1–2-block/second-slow peer clears every gate. **There was no
  per-peer header-arrival-latency signal at all.**

That is precisely the ~33 % forge-on-stale-fork residual pipelining (Part A) can't touch: the
producer stays anchored to a peer that is on the right chain but chronically slow to deliver, so its
tip trails and a leader slot forges on a stale parent.

**What shipped.**

- **Increment 1 — `TipDeliveryTracker`** (`node-app/.../p2p/`, mirrors `RttTracker`): a shared
  "first-seen at height" map (earliest wall-clock any peer delivered each block height) + a per-peer
  EWMA of `max(0, now − firstSeen(height))`. The fastest deliverer of a height scores 0; the rest
  score how far behind the field they were. Withheld until `minSamples` deliveries (hysteresis vs a
  one-off slow header); the first-seen map is pruned to a recent height window so a catch-up peer
  replaying settled blocks re-seeds (lag 0) rather than reading an ancient reference. Recorded on
  **every** successfully-extended header in `MultiPeerFollower.handle`'s `RollForward` case (always
  on). Exposed read-only as `tipLagMillis(peer)`; a throttled `📊 [tip-delivery] … p50/p95` line is
  emitted each reconcile loop.
- **Increment 3 — ranking + eviction, flag-gated.** Under `--peer-rank tip-delivery`:
  - `StickyPeers` retention swaps its `servedAtMillis` signal to `tipDeliveryServedAtMillis(peer)` =
    `now − smoothedLagMillis(peer)` (a fast deliverer looks freshly served → protected; a slow one
    looks stale → churned first), with a small 3 s hot-window that acts as the lag cutoff. This
    reuses the existing `StickyPeers.wrap` machinery verbatim — no `StickyPeers` change.
  - `PeerHealth` gains a `Verdict.EVICT_SLOW_TIP`: a new optional `Thresholds.slowTipLagMillis`
    (4 s) evicts a peer whose smoothed tip-lag exceeds it **even when it clears the coarse gates**,
    ranked *behind* silent/lagging and bounded by `minKeep`. `Observation`/`Thresholds` gained the
    field via **backward-compatible constructors**, so every existing `PeerHealthTest` /
    `PeerHealthMonitorTest` stays byte-identical (the gate is off unless the threshold is present).
    `MultiPeerFollower` selects `HEALTH_THRESHOLDS_TIP` and feeds the tip-lag map only in
    tip-delivery mode.
- **Untouched by design:** `MultiPeerSelection.bestPeer` / `ChainOrder` — chain *adoption* still
  folds only the Praos order, so the ranking change never alters **which chain we accept**; a peer
  feeding a bad chain is still rejected/banned regardless of speed (`failOpenOrBan`, the >k ban).
  Pinned by `Regression_chronic_slow_tip_peer_deprioritized` (a chronically-slow-but-on-chain peer
  is `EVICT_SLOW_TIP` under tip-delivery yet `HEALTHY` under adoption; and `bestPeer` still adopts
  the strictly-longer chain even when the *slow* peer serves it).

**Tests (TDD, red→green):** `TipDeliveryTrackerTest` (8: first-deliverer-0, EWMA, hysteresis,
out-of-order re-delivery, pruning, percentiles), `PeerHealthTest` +6 (EVICT_SLOW_TIP fires only when
enabled, off by default, fast peer never evicted, ranking vs silent/lagging, minKeep),
`NodeConfigTest` +4 (`--peer-rank` parse/default/reject), the regression above. `:consensus:test`
`:node-app:test` green; google-java-format + Apache headers clean.

**Deploy plan.** Increment 1 needs no flag — after deploying this build, watch the always-on
`📊 [tip-delivery] N peer(s) … p50=… p95=…` line on the producers to confirm the recovery-vs-chronic
split (Part A already cut recovery lag; a stubborn p95 with a low p50 ⇒ a chronic-slow tail Increment
3 targets). Then flip **one** producer to `--peer-rank tip-delivery` (or `BEAN_PEER_RANK=tip-delivery`)
— it now retains the fastest deliverers and slow-tip-evicts the chronic tail (subject to `minKeep 6`,
so the follow is never stranded; the evict→re-dial cool-down still applies). **Measure** with
`scripts/forge-outcomes.sh` over ≥1 epoch on top of `--follow-pipeline-depth 16`: the primary gate is
propagation losses toward **< 5 %** and landed **→ ~85–90 %**; watch the churn rate (Increment 3
should make eviction *smarter*, not churnier — drop slow-tip deliverers, keep fast ones) and the
`📊 [tip-delivery]` p95 (should tighten). Rollback is instant: `--peer-rank adoption` (the default).
Increment 4 (recalibrate `--forge-veto` onto `tipLagMillis` instead of wall-clock, then flip to
enforce) can build on the now-available per-peer tip-freshness signal.

## References

- The proven pattern to port: `NodeFollower` pipelined ChainSync —
  `node-app/.../NodeFollower.java:287-368` (PIPELINE_DEPTH=100, window top-up + AwaitReply skip).
- Pipelined client API (already exists): `ChainSyncClient.sendRequestNext`/`receiveNext` —
  `network-protocols/.../chainsync/ChainSyncClient.java:87,98`.
- The synchronous loop to replace: `MultiPeerFollower.runPeer` :857-862, `handle()` :968-1034,
  `flush()` :1037-1054.
- Peer ranking/eviction seams: `node-app/.../p2p/StickyPeers.java`, `PeerHealth.java`,
  `PeerHealthMonitor.java`; the adoption stamp `MultiPeerFollower.lastServedAtMillis` :1085;
  `TipEvent`/`TipEvents`.
- Fork-choice + σ-settled-frontier (the forge gate context): `MultiPeerSelection.bestPeer`,
  `ChainSelection`, `ReorgCoordinator`, `LedgerStateTracker.leadershipSettledEpoch`.
- Upstream design: ouroboros-network's `chainSyncClientPipelined` + pipelining decision policy —
  bean's `NodeFollower` already mirrors it; the multi-peer port should match the same window
  semantics. Confirm against the typed-protocols ChainSync pipelined client.
- The measurement tooling: `scripts/forge-outcomes.sh` (landed / slot_battle / height_battle +
  loss_kind), `scripts/forge-metrics.R` (the figure), `reports/bean-real-forges.pdf`.
- Live data this plan is built on: 159 forges → 91 landed / 53 propagation / 15 vrf / 3 slot
  (Preview epoch 1339, darwin-2).
