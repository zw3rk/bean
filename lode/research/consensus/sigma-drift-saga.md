---
type: Research
title: "The leadership-drift saga — one symptom, several distinct root causes (overview)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# The leadership-drift saga — one symptom, several distinct root causes

A single recurring **symptom** drove a long investigation: a node bootstrapped from a
Mithril snapshot, following Preview, **disagreed with the canonical chain about
leadership** a few epochs in — sometimes rejecting headers the network accepted
(σ/η too low), sometimes the reverse. Under per-header enforce this escalates to a
network-wide ban and a follow wedge (#149).

The trap was to treat it as *one* bug. It was **not**. Leadership
(`leaderValue/2²⁵⁶ < 1 − (1−f)^σ`, keyed by the epoch nonce η) consumes two
independently-maintained live states, and **each had its own distinct defect**:

- **η — the epoch nonce** (consensus header state, `PraosState`): one defect.
- **σ — the stake distribution** (ledger state, `LedgerState`): **four** distinct
  defects, found and fixed one at a time.

The threshold arithmetic itself (`NonIntegral.taylorExpCmp` over `FixedPoint`
Digits34, and `leaderValue`) was **proven bit-exact against cardano-ledger and never
a cause** — every divergence was a *wrong input* (η or σ), never wrong math
([#158 RCA §"what it is NOT"](../ledger/sigma-undercount-158-rca.md)).

This doc is the map. Each row links to its full RCA; read those for the mechanism.

## The defects, in the order they were peeled back

| # | State | Symptom signature | Root cause | Fix | Status | RCA |
|---|-------|-------------------|------------|-----|--------|-----|
| η | nonce | **100 %** of headers diverge *past the first boundary*, all producers | follow used the snapshot's η and paused at the boundary — wrong self-evolved η (incl. a re-delivery **double-fold**, the G1 idempotency guard) | maintain η live across boundaries (keystone); `lastFoldedSlot` idempotency guard | ✓ done | [g1-nonce-soak](g1-nonce-soak-2026-06-15.md) |
| σ-1 | stake | **~0.9 %** sporadic, σ-too-low, a few epochs after bootstrap | bootstrap seeded `nesBprev` but **not `nesBcur`** → first boundary's block-count collapses → reward under-credit two epochs out (per-pool, ratio-changing) | `seedBlocksThisEpoch` (`2113784c`) | ✓ done | [g1c-rewards-block-count-seed](g1c-rewards-block-count-seed.md) |
| σ-2 | stake | a whole pool **drops to σ=0** the moment it gains delegated stake | pools **delegated after the snapshot** (zero stake at snapshot, absent from `nesPd`) had no VRF key seeded into `registeredPools` → dropped from the distribution (`#35`) | seed VRF keys from the **full `psStakePools`** set, not just `nesPd` (`seedPoolVrfKeys`/`loadStakePoolVrfKeys`) | ✓ done | [poolrelays-followed-certs](../ledger/poolrelays-followed-certs.md), `BeanSigmaDriftReplayIT` |
| σ-3 | stake | σ **over-count** for accounts that withdrew rewards | a reward **withdrawal** did not empty the withdrawn reward account in the live σ (`#160`) | apply withdrawals to σ — empty the withdrawn account (`9e0a0ec3`) | ✓ done | (#160; covered by `SyntheticSigmaExactnessTest`) |
| σ-4 | stake (**reward half**) | **rare** σ-too-low on a *marginal* canonical block → false-reject → `#149` wedge | a **governance-action deposit return** bean never credited: when an action is removed at a boundary (expired/enacted) its `govActionDeposit` (100 k ADA on early Preview) returns to its return account's reward balance; bean tracked proposals for RATIFY but never returned the deposit, so a delegator that tabled an action and let it expire was under-counted by the deposit (`#158`). **Not** a UTxO/`IncrementalStake` drift — the intermediate guess was a confound (the off-heap over-reported a *spent* output; the UTxO-only `StakeConsistencyCheck` is blind to the reward half) | return expired deposits at the boundary in `LedgerState.tickEpoch` (`refundExpiredProposalDeposits`, after SNAP), seeded from the bootstrap gov state + folded from live proposals (`#166`) | ✓ done (regression `Regression_158_gov_deposit_refund_sigma`) | [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md) |
| σ-6 | stake (**the TOTAL / denominator**) | **any** pool's marginal canonical block false-rejected, a few hundred blocks into a fresh epoch; error grows the longer the node runs | **POOLREAP never cleared the delegations pointing at a reaped pool.** `reapRetiredPools` dropped the pool + refunded its deposit but left its delegators in the live `delegations` map, so every later `freezeLiveSnapshot` froze stake upstream had already deactivated and `StakeSnapshots.distributionOf` summed it into `totalActiveStake`. Unlike σ-1…σ-5 (per-pool *numerator* errors) this is the shared **denominator**, so **every** surviving pool's σ is too small at once — which is why the wedge is not rare. Verified against `Shelley/Rules/PoolReap.hs` (`removeStakePoolDelegations (delegsToClear cs retired)`), `State/Account.hs:255-265`, `State/Stake.hs:141-156` (`ActiveStake` = registered ∧ **delegated** ∧ non-zero; `ssTotalActiveStake` its sum) | `clearDelegationsTo` in `reapRetiredPools`, after `freezeLiveSnapshot` (EPOCH: SNAP before POOLREAP), journaled so a reorg restores it | ✓ done (regression `Regression_156_poolreap_orphaned_delegation_sigma_total`) | this file §σ-6 below |
| σ-5 | stake (**reward half**) | σ-too-low for a pool operator after a **pool retirement** | **POOLREAP deposit refund** bean never credited: a retiring pool's registration deposit returns to its reward-account credential (else treasury) at the boundary, after SNAP; `reapRetiredPools` dropped the pool but never refunded the deposit. Same reward-half class as σ-4; investigated because a task re-raised the (disproven) "boundary-delegation drop" framing — falsified again against source + a synthetic test (`mark ← incrementalStakeDistr(live)` captures every within-epoch delegation, `Snap.hs:91-93`) | refund the deposit in `reapRetiredPools` (after `freezeLiveSnapshot`), seeded from the snapshot's `poolDeposit` pparam | ✓ done (regression `Regression_poolreap_deposit_refund_sigma`) | [poolreap-deposit-refund](../ledger/poolreap-deposit-refund.md) |

## Why a sub-percent σ error mattered at all (the coupling)

σ-1/σ-4 are tiny relative errors, invisible on the overwhelming majority of blocks.
They bite only **marginal wins** — a block whose `leaderValue/2²⁵⁶` sits microscopically
below the σ threshold (for #158's block, `+1.78×10⁻⁶`). The correct σ raises the
threshold just enough to clear it; bean's under-counted σ doesn't, so the *canonical*
block is false-rejected. Under the per-header leadership check that single reject
escalates to a network ban + the multi-peer follow wedge (#149). So "0.5 % σ off"
reads as "rare, mysterious, catastrophic" rather than "uniformly slightly wrong."

## The method that cracked it — synthetic-first, no external oracle

Every one of these was pinned **offline, from artefacts already on disk**, not from a
live cardano-node oracle (the CLAUDE.md "synthetic ground truth" principle, which this
saga is the canonical example of):

- **`SyntheticSigmaExactnessTest`** (ledger-conway) — credential UTxO/reward/delegation
  defined so per-pool σ is known by construction; drives bean's real σ pipeline. Pinned
  σ-3 to the reward half where a live oracle gave only an ambiguous aggregate delta.
- **`StakeConsistencyCheck`** (`#159`) — the invariant *live incremental σ == a fresh
  UTxO re-scan*; covers the **UTxO half**. For σ-4 it was a **false lead** — it reported a
  large incremental-vs-off-heap Δ that turned out to be the off-heap over-reporting a
  *spent* output, and being UTxO-only it is **blind to the reward-half** deposit return
  that actually caused σ-4. Lesson: split σ into its UTxO and reward halves before trusting
  a UTxO-only invariant.
- **`BlockCountSeedDriftIT`** — two consecutive-epoch snapshots as oracle for σ-1.
- **`BeanSigmaDriftReplayIT`** — replays settled chunks 1329→1332 (+ a reorg-identity
  check) for σ-2.
- For σ-4 specifically: the captured `[hdr-diag]` reject line + 80-digit arithmetic
  (reject is *correct given σ*; gap = `100,000,271,293`) → pin the gap to its **single
  credential** (`104b7df2…`) → split that credential's σ into halves (UTxO correct, reward
  short by ~`1e11` = the old `govActionDeposit`) → Koios `proposal_list` confirming
  104b7df2 owns a 100k-ADA `TreasuryWithdrawals` action dropped (deposit returned) in epoch
  1335. The mechanism is then proven by `Regression_158_gov_deposit_refund_sigma` (synthetic,
  no oracle).

## Current state (2026-06-25)

η, σ-1, σ-2, σ-3 are fixed and in the production bundle; the Preview producer runs
**header + phase-1 in enforce mode** across multiple epoch boundaries, forging. **σ-4
(#158) is now fixed too** — `LedgerState` returns an expired governance action's deposit
to its return account at the boundary (`refundExpiredProposalDeposits`), seeded from the
bootstrap gov state and folded from live proposals, with `Regression_158_gov_deposit_refund_sigma`
red→green and the full `ledger-conway` suite green. With the deposit returned, 104b7df2's
σ reaches `691.8e9`, pool1397kpa7 clears the threshold, and block 4,411,744 is admitted —
leadership enforcement is now clean on the marginal-win case (removing the last #149 wedge
trigger). The one residual is a deploy/soak re-fold to confirm end-to-end, and wiring the
deposit return on *enacted* (not just expired) actions for byte-exact timing.

**σ-5 (POOLREAP deposit refund)** is now fixed too — `reapRetiredPools` refunds a retiring
pool's deposit to its reward account at the boundary (after SNAP), regression
`Regression_poolreap_deposit_refund_sigma` red→green. The **open** reward-half residual is the
**enacted** gov-action deposit return: bean returns a `gasDeposit` only on *expiry*
(`refundExpiredProposalDeposits`), while cardano-ledger returns it for *enacted* actions too, at
the enactment epoch (`Conway/Rules/Epoch.hs:318-326`). Wiring that into the σ path is gated on the
RATIFY-enact flip (`-Dcardano.bean.ratify.enact`, default off, not yet connected to `LedgerState`)
and is the next item; until it lands the follow-path leadership kill-switch stays.

## σ-6 (2026-08-03) — the denominator, not a numerator

σ-1…σ-5 were all **per-pool numerator** errors: rare, marginal, one pool at a time. σ-6 is the
first defect in the **shared denominator**, and that changes the risk profile completely.

**Mechanism.** cardano-ledger's POOLREAP ends with
`certDStateL . accountsL %~ removeStakePoolDelegations (delegsToClear cs retired)`
(`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs`), where
`delegsToClear cState pools = foldMap spsDelegators $ Map.restrictKeys psStakePools pools` —
i.e. **every delegator of a retiring pool loses its stake-pool delegation** at the boundary that
reaps the pool. `removeStakePoolDelegations` (`libs/cardano-ledger-core/.../State/Account.hs:255`)
sets `stakePoolDelegation := Nothing` and nothing else, so the account, its reward balance and its
deposit survive (POOLREAP even asserts it "may not create or remove account addresses"). Those
credentials are then no longer *delegated*, and `ActiveStake` — "only credentials that are
registered, delegated, and have non-zero stake" (`State/Stake.hs:141-156`) — excludes them, so
they leave `ssTotalActiveStake = sumAllActiveStake ssActiveStake`, the denominator of every pool's
`spssStakeRatio = poolStake / ssTotalActiveStake` (`State/SnapShots.hs:195-212`).

bean's `reapRetiredPools` did the pool-side removal and the σ-5 deposit refund but **never the
delegation clear**. The orphans stayed in the live `delegations` map, every later
`freezeLiveSnapshot` froze them into the `mark`, and `StakeSnapshots.distributionOf` summed their
bucket into `totalActiveStake` — deliberately, because that sum is *correct* for a pool merely
absent from the frozen pool set (WP12). A reaped pool's delegators are the one case where it is
not.

**Why it wedges rather than merely drifts.**

- It lowers σ for **every** surviving pool simultaneously, so the false-reject is not restricted to
  one pool's blocks. A denominator inflated by ~0.5 % puts ~0.5 % of all canonical blocks inside
  the reject band ⇒ the expected time-to-wedge is a few hundred blocks, not a few epochs.
- It is **monotone**: every reap adds to it, nothing removes it (an orphan only leaves when it
  re-delegates or de-registers). A bootstrap resets it to zero — the loaded `nesPd`-derived
  mark/set/go are exact — and it then grows again from the first self-frozen mark (`E0+2`).
  That restart-dependence is precisely the "wrong, **non-deterministic** stake total" the
  `PeerHeaderValidator` kill-switch comment names: same chain, different σ depending on when this
  process last bootstrapped.
- It becomes load-bearing **at an epoch boundary**, when the inflated self-frozen `mark` rotates
  into the `set`. Both August wedges froze early in a fresh epoch (mainnet tip 193280643 = 3 843
  slots into epoch 645; preprod tip 129267184 = 12 784 slots into epoch 303).
- It is in the **settled `set`**, not the catch-up `mark` — the exact residual
  [leadership-settled-frontier](leadership-settled-frontier.md) §Residual predicted would mean the
  #149 frontier gate is insufficient and a deeper aggregation defect remains (tracked as #156).

**Not** the σ-2 / #35 "self-frozen mark **drops** delegations" class, which was investigated and
falsified twice. This is its mirror image: the mark **keeps** a delegation it should have dropped.
Looking for a missing delegation is why it survived two passes.

Fixed by `LedgerState.clearDelegationsTo`, called from `reapRetiredPools` (so it runs after
`freezeLiveSnapshot`, matching SNAP-before-POOLREAP) and journaled through `removeDelegation` so a
reorg across the boundary restores it. Pinned by
`Regression_156_poolreap_orphaned_delegation_sigma_total` (ledger-conway): red at
`totalActiveStake 1000 ≠ 700`, green after, plus the SNAP-before-POOLREAP timing guard, the
account-survival guard, and the reorg-reversibility guard.

The σ-settled frontier ([leadership-settled-frontier](leadership-settled-frontier.md),
#149) is **orthogonal**: it bounds *when* leadership may be asserted (and was where #158
surfaced — its §3 leader-value hypothesis was disproven by the #158 RCA), but it does not
fix the under-count itself.

## Gate 1 correction (2026-08-04) — σ-6 is NOT the mainnet #156 cause

The §σ-6 entry above reads the August wedges as σ-6's manifestation. The offline replay of the
actual wedge header (`Regression_156_mainnet_wedge_header_leadership`, real mainnet bytes) shows
that is wrong for mainnet, on timing rather than magnitude.

**What the replay establishes.** The op-cert/KES/VRF chain verifies against the epoch-645 η node-1
logged, for the wedged header *and* for the last header it accepted — so the failing sub-check
really was the leader threshold (previously only inferred). The header's critical σ\* is
`0.002554142138`; the issuer held `54 629 264 107 418` lovelace of active stake in both epoch-643
snapshots — an identical **numerator** — giving σ = 0.002551034 (nesPd) and 0.002553241 (mark), a
few parts in 10 000 *below* σ\*. So #156 is a marginal-win false-reject whose verdict turns on
`ssTotalActiveStake` to its **fourth significant digit** — the denominator, exactly σ-6's class.

**Why σ-6 nevertheless cannot be it.** Leadership in epoch E uses the snapshot frozen at the
boundary into E−1, so epoch 645's σ was frozen at slot 192844800 — the 644 boundary. bean
bootstrapped at slot 192842902, 1898 slots earlier, so that boundary was its **first** epoch tick on
mainnet; `tickEpoch` freezes before it reaps (`LedgerState.java:1456,1458`, SNAP-before-POOLREAP);
and the live delegation map is seeded from the snapshot's DState `poolDelegation`
(`seedDelegations` ← `loadAccounts`), which upstream has already cleared. **No orphan could exist
yet.** σ-6 first contaminates the mark frozen at the *645* boundary, i.e. σ for epochs ≥ 646.

σ-6 remains real, correctly fixed, and load-bearing for later epochs. But #156's mainnet
denominator error is **still unattributed** — it is somewhere in `freezeLiveSnapshot`'s inputs (the
reward half incl. the open *enacted* gov-deposit return, the UTxO half, or the `IncrementalStake`
bootstrap seed). Preprod's wedge was not checked and may or may not share the exemption. Call the
open item **σ-7** rather than re-reading it as σ-6.

## Cross-refs

- η: [g1-nonce-soak-2026-06-15](g1-nonce-soak-2026-06-15.md)
- σ-1: [g1c-rewards-block-count-seed](g1c-rewards-block-count-seed.md)
- σ-2: [poolrelays-followed-certs](../ledger/poolrelays-followed-certs.md)
- σ-4: [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md)
- #156 Gate 1 + the flip: [leadership-enforcement-flip](../../plan/leadership-enforcement-flip.md)
- #201 (unfrozen next-epoch η): [leadership-schedule-unfrozen-eta](leadership-schedule-unfrozen-eta.md)
- leios follow manifestation (HEADER_CRYPTO leadership false-reject + fork wedge on Musashi):
  [sigma-undercount-header-false-reject](../leios/sigma-undercount-header-false-reject.md)
- frontier / wedge: [leadership-settled-frontier](leadership-settled-frontier.md)
- threshold stack (exonerated): [chain-selection](chain-selection.md),
  `NonIntegral`/`FixedPoint`/`LeaderElection` (consensus)
- stake/reward context: [rewards](../ledger/rewards.md),
  [snapshot-format](../ledger/snapshot-format.md)
