---
type: ADR
title: "ADR-0016: Extract the Data-CBOR codec from `Builtins` into `DataCbor`"
---

# ADR-0016: Extract the Data-CBOR codec from `Builtins` into `DataCbor`

- **Status:** Proposed (decision-framing; implementation gated on the M5 phase-2 churn
  settling — `Builtins.java` is an actively-changed file owned by the phase-2 stream)
- **Date:** 2026-06-16
- **Related:** [ADR-0009](0009-extract-consensus-module.md) (structural-split
  precedent), [ADR-0015](0015-split-ledger-validator-utxo-utxow.md) (the sibling
  ledger split from the same sweep),
  [../review/2026-06-16_tech-debt-sweep-5.md](../review/2026-06-16_tech-debt-sweep-5.md)

## Context

`plutus-uplc/.../Builtins.java` is **2904 lines** — by far the largest file in the
tree, and CLAUDE.md already flags that splitting it "requires its own ADR." It holds
**two** responsibilities:

1. **The builtin implementations** — ~110 `DefaultFun` cases dispatched from
   `evaluateBuiltin` (the cohesive core; this is *correctly* one unit, just verbose —
   leave it).
2. **A complete hand-rolled Data-CBOR codec** (~650 lines): `canonicalizeData`,
   `encodeCbor*`/`decodeCbor*`, `classifyData`, `skipCborValue`, and the CBOR
   header/length helpers — the machinery behind `serialiseData` and the `Data`
   builtins. This is conceptually a **separate component** that happens to live in the
   builtins file.

The codec is also consumed **outside** `Builtins`: `UplcParser`, `ExMemory`, and
`ledger-conway`'s `ScriptContextBuilder` (plus tests) call `Builtins.decodeCbor*` /
`encodeCbor*` / `classifyData`. So today a cross-module dependency reaches *into* the
builtins file for codec entry points — a coupling that a dedicated codec class would
make explicit and stable.

## Decision

Extract the Data-CBOR cluster into a `DataCbor` (a.k.a. `DataCborCodec`) class in
`plutus-uplc`, public where it has cross-module callers, and repoint
`UplcParser`/`ExMemory`/`ScriptContextBuilder`/tests at it. `Builtins` keeps the ~110
builtin cases and calls `DataCbor` for `serialiseData` / `*Data`. **Behaviour-preserving**
— no codec changes; the conformance suite (999/999, value + budget), the on-chain
differential, and the `BuiltinsDataTest` suite are the safety net.

## Consequences

- `Builtins.java` drops by ~650 lines (well toward the guideline), and the
  Data-CBOR codec gets a name + a home, with its cross-module entry points explicit
  rather than reaching into the builtins file.
- It is **not** a pure same-file move: the external callers must be repointed, and the
  codec has had active bug-fix churn (indefinite/chunked CBOR, tagged bignums,
  `classifyData`, definite-array decode) — so the extraction is **scheduled** for a
  window when the phase-2 stream is not mid-change in this file, to avoid a guaranteed
  merge conflict.
- No new module — `DataCbor` stays in `plutus-uplc`; dependency direction unchanged.
- Naturally folds in the two dead private helpers the sweep flagged
  (`determinePosLen`, `stripLeadingZeros`) — drop them as part of the extraction.

## Alternatives considered

- **Leave it (2904 lines).** The CBOR codec is a clean, sizeable, separately-evolving
  unit with external callers — the strongest split candidate in the tree.
- **Split the builtins themselves** (by category: integers/bytestrings/crypto/data/…).
  Rejected — the dispatch `switch` is cohesive and category files would fragment one
  tight responsibility; the CBOR codec is the real seam.
- **Move the codec to `cbor`.** Tempting (it is CBOR), but it is *Data*-specific
  (Plutus `Data` canonical encoding, not general CBOR) and depends on the UPLC `Data`
  model — it belongs in `plutus-uplc`, not the generic `cbor` module.
