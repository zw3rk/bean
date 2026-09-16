---
type: ADR
title: "ADR-0015: Split `LedgerValidator` into UTXO and UTXOW sub-validators"
---

# ADR-0015: Split `LedgerValidator` into UTXO and UTXOW sub-validators

- **Status:** Proposed (decision-framing; implementation gated on the M5 phase-2 churn
  settling — `LedgerValidator` is an actively-changed file owned by the phase-2 stream)
- **Date:** 2026-06-16
- **Related:** [ADR-0009](0009-extract-consensus-module.md) (the precedent — a
  behaviour-preserving structural split with a `make verify-rules` gate; **that gate and that
  target were deleted in `ee45c36b1`, 2026-08-02 — see ADR-0009's 2026-09-16 Update**),
  [../review/2026-06-16_tech-debt-sweep-5.md](../review/2026-06-16_tech-debt-sweep-5.md)
  (the file-size finding that prompted this)

## Context

`ledger-conway/.../LedgerValidator.java` is **1205 lines** — over the project's <~1000
guideline — and bundles **three** responsibilities the Cardano ledger spec keeps
distinct:

1. **Orchestration** — driving block/tx validation and recording the resulting
   `BlockDiff` (the mutable diff recorder).
2. **The UTXO rules** — ~15 `requireXxx` Conway phase-1 checks (fee, tx/value/output
   size, min-UTxO, collateral, ex-units, network id, governance-action deposit,
   value conservation, …).
3. **The UTXOW rules** — witnessing: `requireWitnesses`, native-script credential
   checks, script-witness present/extraneous (`neededScriptHashes` /
   `providedScriptHashes`), VKey/bootstrap witnesses.

In the Cardano ledger STS these are **two separate rules** (`UTXO` and `UTXOW`, the
latter invoking the former). Crammed into one class they obscure that boundary, make
the file a merge-conflict hotspot (it is the single most-churned ledger file — slot-time
threading, intra-block UTxO evolution, extraneous-witness diagnostics, phase-2 hooks),
and make each rule-set harder to test in isolation.

## Decision

Extract the **UTXOW** witness rules into a `WitnessValidator` (and, optionally, the
value/asset-conservation cluster into a `ConservationCheck`), leaving `LedgerValidator`
as the UTXO rules + orchestration. This is a **stateful object split**, not a `git mv`:
the witness rules share `LedgerValidator`'s `utxo`/`pparams`/`recorder` state, so the
extraction wires those in via the new class's constructor (the pattern ADR-0009 used to
kill the consensus↔ledger coupling). **Behaviour-preserving** — no rule changes; the
existing UTXO/UTXOW tests are the safety net (`nix develop -c gradle :ledger-conway:check`
must stay green, plus a re-run of the M3.5/phase-1 gates).

## Consequences

- The UTXO vs UTXOW boundary becomes explicit and independently testable; each file
  drops well under 1000 lines; the merge-conflict surface on the hot file shrinks.
- It is a real refactor (constructor wiring + import churn across the validator's
  callers), so it is **scheduled, not opportunistic** — done in one focused pass when
  the phase-2 stream is not mid-change, to avoid colliding with the active
  `BlockValidator`/phase-2 work in the same module.
- No new module (unlike ADR-0009) — both classes stay in `ledger-conway`; the dependency
  direction is unchanged, so the `dep-direction-check` gate is unaffected. **(2026-09-16: there is
  no `dep-direction-check` gate any more — `ee45c36b1` deleted it. The reasoning stands; the gate
  it names does not. See ADR-0009's 2026-09-16 Update.)**

## Alternatives considered

- **Leave it (1205 lines).** Cohesive-ish but genuinely two STS rules; the file-size
  guideline and the conflict-hotspot cost argue against.
- **A new `ledger-utxow` module.** Overkill — the witness rules share too much state
  with UTXO; a same-module class split is the right granularity.
- **Split by Conway era-feature** (governance vs value vs collateral). Less principled
  than the spec's UTXO/UTXOW seam and cuts across shared helpers.
