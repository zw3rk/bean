---
type: Report
title: "Phase-2 block-path enforce flip (HE-C6) — the A7 decision"
date: 2026-06-27
---

# Phase-2 block-path enforce flip (HE-C6)

**Decision (A7): flip block-path phase-2 validation from monitor to *enforce*, default-on under the
node's enforce posture** — the same standard already applied to header and phase-1. The mempool
already enforces phase-2; this closes the last "trusts the chain's `is_valid` flag" gap on the
*follow* path.

## What changed

- `EnforcementPosture.resolvePhase2Enforce(enforce, override)` — pure policy: with no override,
  phase-2 follows the header/phase-1 enforce posture; `-Dcardano.bean.phase2.enforce=true|false`
  overrides (a per-layer kill-switch / soak knob).
- `FullNodeMain` wires `BlockValidator.setPhase2Enforce(...)` from that resolver (was
  `Boolean.getBoolean`, i.e. opt-in-off).
- The startup posture banner reports phase-2 enforce/monitor honestly; the now-closed
  `phase-2 is_valid (block path)` entry is removed from `DeferredRules`.
- The reject mechanism itself was already in place (`BlockValidator.check` →
  `phase2Divergences` → `ValidationException`), covered by
  `BlockValidatorTest.phase2EnforceHaltsOnAnIsValidDivergence`.

## Why it is now safe — HE-C5 discharged

HE-C6 was deliberately held default-off while the `is_valid` *aggregate* (HE-C5) was unproven: a
wrong block-path phase-2 enforce **forks** the node. HE-C5's only blocker was that the from-genesis
replay was a **false oracle** — bean hardcoded the variant-E/PV11 cost model, so budget-sensitive
scripts on older protocol versions falsely diverged.

That is now closed. Per-epoch deployed cost models (`EpochCostModelTable`) + per-epoch enacted
protocol version (`EnactedProtocolVersion`) feed each replayed block its deployed cost model and PV,
making from-genesis a **true** oracle. The all-era from-genesis soak is **byte-exact**:

```
phase2Blocks = 4,784,807   (alonzo 107,595 · babbage 2,447,792 · conway 2,229,420)
redeemers ≈ 5.7M   match = 3,625,313 (every script tx)
dangerous = 0      safeDirection = 0      threw = 0
phase-1: dangling = 0   witness = 0   conservation = 0
```

So phase-2's accept-side is now as strong as header/phase-1 — and stronger than the synthetic soaks
that gated those flips (full preprod history, every era, the production code path).

## Eleven real phase-2 bugs found + fixed on the way (each regression-pinned)

| # | bug | regression |
|---|---|---|
| 1 | V1/V2 `txInfoDCert` emitted empty | `Regression_v1v2_txinfo_dcert` |
| 2 | witness datums not deduped by hash | `Regression_duplicate_witness_datum_dedup` |
| 3 | `chooseData` misclassified a bignum as Constr | `Regression_choosedata_bignum` |
| 4 | ECDSA verify *threw* on a non-verifying sig | `Regression_ecdsa_zero_sig` |
| 5 | Word64 `Constr` index truncated | `Regression_unconstrdata_word64_tag` |
| 6 | PV9-bootstrap deposit-cert `Just`→`Nothing` | `Regression_v3_pv9_deposit_cert` |
| 7 | pre-vanRossem V3 divide costed under variant E not C | `Regression_v3_pre_vanrossem_divide_variant_c` (+ `Regression_v3_enacted_pv_not_header_pv`) |
| 8 | `PROPOSE` redeemer didn't resolve the guardrail script | `Regression_phase2_propose_guardrail_script_resolution` |
| 9 | `consByteString` strict everywhere (V1/V2 wrap mod-256) | `Regression_consbytestring_wrap_mod256_pre_variant_c` |
| 10 | pre-Conway validRange upper bound exclusive (must be inclusive ≤pv8) | `Regression_phase2_validrange_upperbound_preconway_inclusive` |
| 11 | duplicate redeemer pointers not deduped (node is last-wins) | `Regression_duplicate_redeemer_pointer_dedup` |

Several (4, 9, 10, 11) are enforce-critical — a live node would have mis-evaluated. The phase-2
**engine** is independently proven byte-exact at the per-builtin level vs the canonical node
(`ctxdump tallyv1v2`).

## Flip checklist (runbook §6)

- [x] Reject corpus green — `Phase2RejectCorpusTest`, `RejectVectors`, HE-D6 pinned to a stock node.
- [x] Accept-side soak green — **from-genesis byte-exact, all eras** (the strongest synthetic form),
      + windowed Preview A6 + preprod (~14 k blocks, 0 div).
- [x] Kill-switch — `BEAN_ENFORCE_VALIDATION=0`/`--monitor` (all layers) and
      `-Dcardano.bean.phase2.enforce=false` (phase-2 alone).
- [x] Posture banner reflects the new default (`EnforcementPosture`).
- [x] Multi-peer keeps a reject recoverable (de-peer, not halt) — the recommended enforcing topology.
- [ ] **Residual belt-and-suspenders (not a gate):** a Preview *from-genesis* phase-2 confirmation
      and a live multi-epoch enforce follow. Tracked, owner/infra-gated; per runbook §0.1 these
      are the real-time-network residue, not the consensus gate.
- [ ] **Mainnet** stays gated on off-heap UTxO + a mainnet monitor soak (HE-E5/E6), one layer at a
      time — unchanged by this flip.

## Refs

- `lode/runbooks/enforcement-flips.md` §1, §2.3 (HE-C5 → HE-C6)
- `lode/roadmap.md` §9.2
- ADR-0027 (from-genesis phase-2 soak), ADR-0029 (parallel evaluation)
- `EnforcementPosture`, `BlockValidator`, `FullNodeMain`, `DeferredRules`
