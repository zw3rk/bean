---
type: Runbook
title: "Fork-choice differential (Stage F2)"
---

# Fork-choice differential (Stage F2)

> The decisive correctness gate for chain selection (plan
> [chain-selection-multi-peer.md](../plan/chain-selection-multi-peer.md) §F2): on competing
> chains, **bean must select the same tip a stock cardano-node does.** A wrong tiebreak silently
> follows minority forks → orphaned blocks (the plan's #1 risk).

It has two legs. The first is locally runnable and gates every change; the second is owner-gated
(it needs a live/recorded cardano-node oracle, like `make soak`).

## Leg 1 — spec-derived differential (local, `make fork-choice-diff`)

The Praos chain order is fully sourced and reconciled in
[lode/research/consensus/chain-selection.md](../research/consensus/chain-selection.md) (two
independent passes over ouroboros-consensus `main`). Leg 1 asserts bean's comparator selects the
tip that order dictates, on constructed competing chains:

- `ChainOrderTest` — each clause in isolation: longest wins; same-slot+issuer → higher opcert;
  different issuer → lower raw VRF within the 5-slot window; outside the window incomparable; the
  documented non-transitivity worked example (slots 0/3/6, VRF 3/2/1).
- `ChainOrderProperties` (jqwik) — the order laws: irreflexive, asymmetric, longest-dominates,
  outside-window-no-switch, transitive on the same-slot/issuer total-order slice.
- `MultiPeerSelectionTest` — the cross-peer fold picks the spec-correct winner among N candidates.
- `AdversarialFollowTest` — end-to-end through the real pipeline: a longer valid chain is adopted,
  but an invalid header / equal-length-worse-VRF / shorter / `>k` fork is rejected, chain intact.

Because the "expected" tip here is derived from the **sourced** rule (not a reimplementation), Leg 1
catches a wrong tiebreak deterministically and offline. Run: `nix develop -c make fork-choice-diff`.

## Leg 2 — live differential vs a stock cardano-node (owner-gated)

Leg 1 trusts the sourced rule; Leg 2 removes that trust by comparing against the reference node on
the **same inputs**. Owner-gated for the same reason as `make soak` — it needs a running/prebuilt
cardano-node and network access the auto-mode classifier denies.

Procedure (when the owner runs it):

1. **Capture competing chains.** Either (a) replay a real reorg window: record the ChainSync
   stream (headers + the RollBackward/RollForward) bean saw across a Preview/Preprod reorg (the
   `[txsub]`/follow traces already log points; add a header dump), or (b) synthesise two valid
   competing branches off a shared ancestor with known VRF/opcert/slot relationships.
2. **Ask the oracle.** Feed the same competing headers to a stock cardano-node (e.g. via a local
   devnet or by observing which tip it adopts on the recorded window) and record its selected tip.
3. **Ask bean.** Run the same headers through `MultiPeerSelection` / the follow pipeline and record
   bean's selected tip.
4. **Assert identical tips** for every window. Any divergence is a fork-choice bug — investigate
   against [chain-selection.md](../research/consensus/chain-selection.md) before shipping.

This is the gate the plan's Definition of Done requires green before bean produces blocks while
following multiple peers; **F3** (the multi-peer soak across a deliberate peer drop + a real reorg,
extending `make soak`) is its liveness complement.

## Status

- Leg 1: **green** — `make fork-choice-diff` (ChainOrder + properties + multi-peer selection +
  adversarial corpus).
- Leg 2 / F3: **owner-gated**, not yet run (same gating as the M6 soak).
