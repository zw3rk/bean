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
| σ-4 | stake | **rare** σ-too-low on a *marginal* canonical block → false-reject → `#149` wedge | `IncrementalStake` **produce/consume/undo attribution drift**: one base-address delegator under-counted ~100 k ADA (a UTxO change not attributed to its stake credential) (`#158`) | minimal `applyTransaction` produce/consume/undo correction (`#166`) | **RCA done; fix #166 in progress; validation #168 queued** | [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md) |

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
  UTxO re-scan*; flags exactly the σ-4 produce/consume/undo class.
- **`BlockCountSeedDriftIT`** — two consecutive-epoch snapshots as oracle for σ-1.
- **`BeanSigmaDriftReplayIT`** — replays settled chunks 1329→1332 (+ a reorg-identity
  check) for σ-2.
- For σ-4 specifically: the captured `[hdr-diag]` reject line (σ, f, leaderValue,
  vrfOutput) + 80-digit arithmetic (to prove the reject is *correct given σ* and
  quantify the shortfall) + `SnapshotLoader.loadStakeSnapshot` mark-vs-set per-credential
  diff on bean's **own persisted snapshot** — strictly more decisive than a fresh node.

## Current state (2026-06-25)

η, σ-1, σ-2, σ-3 are fixed and in the production bundle; the Preview producer runs
**header + phase-1 in enforce mode** across multiple epoch boundaries, forging. The one
**open** defect is **σ-4 (#158)** — the marginal-block false-reject — with the RCA done
and the fix (`#166`) + validation (`#168`) the active work. Closing it is what lets
leadership enforcement be clean on the marginal-win case (and removes the last #149
wedge trigger).

The σ-settled frontier ([leadership-settled-frontier](leadership-settled-frontier.md),
#149) is **orthogonal**: it bounds *when* leadership may be asserted (and was where #158
surfaced — its §3 leader-value hypothesis was disproven by the #158 RCA), but it does not
fix the under-count itself.

## Cross-refs

- η: [g1-nonce-soak-2026-06-15](g1-nonce-soak-2026-06-15.md)
- σ-1: [g1c-rewards-block-count-seed](g1c-rewards-block-count-seed.md)
- σ-2: [poolrelays-followed-certs](../ledger/poolrelays-followed-certs.md)
- σ-4: [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md)
- frontier / wedge: [leadership-settled-frontier](leadership-settled-frontier.md)
- threshold stack (exonerated): [chain-selection](chain-selection.md),
  `NonIntegral`/`FixedPoint`/`LeaderElection` (consensus)
- stake/reward context: [rewards](../ledger/rewards.md),
  [snapshot-format](../ledger/snapshot-format.md)
