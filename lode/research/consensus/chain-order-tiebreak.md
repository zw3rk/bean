---
type: Research
title: "Praos chain-order tiebreak — slot battle vs height battle (the VRF rule)"
---

# Praos chain-order tiebreak — slot vs height battle

How Ouroboros Praos picks between two competing chains, and what a **slot battle** vs a **height
battle** mean precisely. Source: ouroboros-consensus `Ouroboros.Consensus.Protocol.Praos.Common`
(`comparePraos`) + `Shelley/Ledger/Config.hs` (the configured Δ). Verified against the local
reference repo (rule 3).

## The rule

1. **Block number (length) first** — the longer chain always wins outright. A tiebreak happens
   *only* between chains of **equal** block number ("a battle").
2. Equal length, the tiebreak (`comparePraos`):
   - **a. Same slot AND same issuer** → higher **OCert issue number** wins (one pool minting twice
     at the same slot, e.g. after a key rotation).
   - **b. VRF tiebreaker** → the **smaller leader-VRF wins** (`compare` on `Down . tieBreakVRF`) —
     but only when *armed* (see 3).
   - **c. Neither armed** → **no tiebreaker; first-seen wins** (the node keeps the chain it already
     holds).
3. The VRF tiebreaker is **armed** per `VRFTiebreakerFlavor`:
   - `UnrestrictedVRFTiebreaker` — always (historical default of all eras).
   - `RestrictedVRFTiebreaker Δ` — only when the two tips' slots differ by **≤ Δ**. The Shelley
     config sets **Δ = 5 slots** (`RestrictedVRFTiebreaker 5`, "the usual value"); mainnet/Preview
     use this.

   *Motivation:* if block B is diffused more than Δ after block A at the same height, B's issuer
   "should have" built on A; letting B win by a luckier VRF would let late / poorly-configured pools
   steal blocks. So beyond Δ the VRF tiebreak is disabled and the first-seen block is kept.

## Slot battle vs height battle

- **Slot battle** = equal length, tips at the **same slot** (gap 0). Always **VRF-decided — smaller
  VRF wins**. An irreducible "luck" loss.
- **Height battle** = equal length, tips at **different slots** (gap > 0):
  - **gap ≤ Δ (5)** → still **VRF-decided** (smaller VRF wins) — also a fair / luck loss.
  - **gap > Δ (5)** → **NOT VRF-decided**; first-seen / whichever fork gets extended wins — a
    **propagation race**. For a *producer*, losing here means it **forged on a stale/late tip**
    (forge-on-fork) — a **fixable** loss, not bad luck.

So `min(vrfA, vrfB)` decides slot battles and *close* (≤5-slot) height battles; far-apart height
battles are decided by diffusion order, not VRF.

## Why it matters for us

bean's orphans classify as `height_battle` with **large** slot gaps (28–79 slots ≫ Δ=5) — i.e.
**propagation losses** (forge-on-fork, #124/#125), NOT VRF losses. So they are **fixable** (keep
bean's adopted tip current), not irreducible luck. `scripts/forge-outcomes.sh` therefore also emits
the slot gap + a `loss_kind` (`vrf` vs `propagation`), so we can track the *fixable* losses driving
toward zero independently of the irreducible VRF losses.

## Source
- `ouroboros-consensus/.../Praos/Common.hs` — `comparePraos`, `VRFTiebreakerFlavor`
- `ouroboros-consensus/.../Shelley/Ledger/Config.hs` — Δ = `RestrictedVRFTiebreaker 5`
- Consumers: [forge-on-fork-stall.md](forge-on-fork-stall.md), `scripts/forge-outcomes.sh`,
  `scripts/forge-metrics.R`
