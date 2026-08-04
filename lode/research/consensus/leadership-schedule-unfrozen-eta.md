---
type: Research
title: "#201 — the leadership schedule built from a next-epoch η the node had not frozen"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# #201 — a leadership schedule built from an unfrozen η

## The observation

Mainnet node-1, 2026-08-02, while catching up ~818 000 slots from the 9.5-day #156 wedge, emitted
the leadership schedule for epoch 646 **twice** and for epoch 647 **twice** — same pool, same σ
source, and the two slot sets for each epoch are **disjoint**:

```
10:08:58Z  📅 epoch 646 → 8 slots  [193756695 193892909 193912791 193938679
                                    193968974 194021677 194054349 194094708]   tip still in 645
14:28:08Z  📅 epoch 646 → 3 slots  [193773513 193991647 194058946]             tip now in 646
14:29:48Z  📅 epoch 647 → 3 slots  [194142566 194359608 194478267]             tip still in 646
21:46:59Z  📅 epoch 647 → 3 slots  [194291182 194296837 194533624]             tip now in 647
```

The wrong schedule for epoch N was always the one emitted while the node's own applied tip was still
inside epoch N−1; the corrected one came immediately after the tip crossed into N.

## Why the divergence is η, not σ

The Praos test is `leaderValue(VRF(slot, η)) < 1 − (1−f)^σ`. σ enters **only** through the
threshold, which is monotone in σ. So for a fixed η and VRF key the leader set of a smaller σ is a
**subset** of the set of a larger σ. Any σ error — a stale snapshot, a mis-keyed epoch distribution,
σ-6 — can grow or shrink one set; it can never replace it with a **disjoint** one. Disjointness
therefore proves the VRF *input* moved, i.e. η.

(Discard the tempting "8 slots vs 3 means σ was ~4× too high" reading: λ is a marginal rate, a
redraw under a different η yields 8 with λ unchanged, and the count was a post-hoc observation.)

## Mechanism

η(E+1) = `candidate ⭒ lastEpochBlock`, and the candidate keeps evolving with **every block folded**
until the chain passes `firstSlot(E+1) − 4k/f` (`PraosNonces.applyContribution`:
`beforeFreeze = slot + stabilityWindow < firstSlotOfNextEpoch`). Before that point there is no
η(E+1) — only a projection the next block invalidates.

`LiveEpochNonce` published the winning validator's projection unconditionally, and **both** readiness
gates downstream then keyed off the wrong clock:

| consumer | gate | slot it used | what that slot measures |
|---|---|---|---|
| `FullNodeMain` iCalendar loop | `LeadershipScheduleEmitter.epochNonceStable` | `EpochNonceView.networkTipSlot()` | the highest tip **a peer announced** |
| `LeadershipScheduleProvider` (forge-facing) | `etaReady(epoch, liveSlot)` | the forge loop's slot (`ProducerService`) | **wall clock** |

Neither measures our own fold. 818 000 slots behind, both read "frozen" off the network's progress
while our candidate was an epoch short of the freeze point. Arithmetic for the two field cases
(mainnet `4k/f` = 172 800):

- epoch 646 emitted at 10:08:58Z: network tip 194 098 820 + 172 800 ≥ 193 708 800 ⇒ gate open. Our
  tip 193 280 643 + 172 800 = 193 453 443 < 193 708 800 ⇒ it should have been withheld.
- epoch 647 emitted at 14:29:48Z: network tip 194 114 469 + 172 800 ≥ 194 140 800 ⇒ gate open. Our
  tip (just inside 646) is ~400 000 slots short of 193 968 000 ⇒ likewise.

## Why it is not calendar-only

`📅 leadership schedule ready: epoch 646 — 8 leader slot(s)` at 10:06:01Z comes from
`LeadershipScheduleProvider.install()` — the **producer's** precomputed schedule, not the iCalendar
writer. The forge consumes it: `ProducerService` calls `produce()` only for the pool indices
`leadersAt(slot)` names.

Two aggravators made one bad build govern a whole epoch:

- `install()` does `schedules.put(epoch, …)` and `requestBuildAsync` early-returns on
  `containsKey`, so there was **no η re-validation** — one bad build, one poisoned epoch.
- The failure is **asymmetric**. False positives are caught downstream (`certFor`'s η guard makes
  the forge recompute, so no invalid block can result). A false **negative** — an elected slot the
  wrong schedule omits — is never even evaluated: a silently missed block.

No block was lost this time, by coincidence: the wrong epoch-646 slots all fell during catch-up with
`mayForge` closed, and catch-up finished at 21:45Z on 2026-08-02 at slot 194 140 800 — exactly the
646→647 boundary — so 647's schedule was built post-freeze with correct inputs. Catch-up finishing
**mid-epoch** would have poisoned the epoch in progress.

## Fix

At the source, not at either gate:

- `PeerHeaderValidator.nextEpochNonceFrozen()` states the freeze exactly as
  `PraosNonces.applyContribution` does, over `lastFoldedSlot` — **our** tip, never a peer's and
  never the wall clock.
- `MultiPeerFollower` carries the flag with the nonces (captured in the peer's own thread, so it
  cannot be recomputed against a tip that has since moved) and `LiveEpochNonce` withholds
  `forEpoch(E+1)` / `nextEpochNonce()` until it is true. Every consumer then defers correctly: the
  emitter withholds, the provider reports `ETA_NOT_READY`, the producer falls back to the live
  per-slot leader check.
- Second line of defence: `LeadershipScheduleProvider.leadersAt` revalidates the installed
  schedule's η fingerprint against the η in force and drops it on a mismatch.

Regressions: `Regression_201_leadership_schedule_unfrozen_eta` (node), red→green proven by
temporarily reverting the two accessors; `Regression_201_schedule_eta_revalidation` (forge).

## Relationship to #156 / σ-6

Orthogonal in code — σ-6 is a wrong-but-settled *value*, this is a wrong *readiness predicate* — but
the same epistemic failure, and it is the third instance of it in this subsystem:

| site | predicate | what it proves | what it was read as |
|---|---|---|---|
| `LeadershipScheduleEmitter.epochNonceStable` | network/wall-clock slot past the freeze point | *someone's* chain froze η | our η is frozen |
| `PoolDistributionSource.leadershipSettledEpoch` (#149) | epoch ≤ settled frontier | this σ is immutable | this σ is correct |
| `poolDistributionForEpoch(...).isPresent()` | a distribution exists | σ is available | σ is right |

σ-6 produced a false reject of the canonical chain *through* the second row: the frontier proved
immutability of a σ that was wrong.
