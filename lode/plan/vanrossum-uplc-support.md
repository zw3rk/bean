---
type: Plan
title: "VanRossum (PV11) UPLC support — implementation plan"
---

# VanRossum (PV11) UPLC support — implementation plan

> **Purpose.** Bring our UPLC evaluator up to the VanRossum / Protocol-Version-11
> builtin set. The *what-changes* digest (source-verified) is
> [research/plutus/vanrossum-uplc.md](../research/plutus/vanrossum-uplc.md); this is
> the *how*. Scope is the **pure evaluator** (CEK + builtins + constant types);
> ledger phase-2 gating and the full cost model are called out but largely deferred
> to M5/M6 ([research/plutus/phase-2.md](../research/plutus/phase-2.md)).
>
> Follows the TDD loop and test-before-impl gate (CLAUDE.md §TDD, rules 0/4/8) and
> the crypto policy (rule 10) — BLS work extends the blst FFM binding, never a
> hand-rolled primitive.

## Status (2026-06-12)

- **Phase 1 (MSM, CIP-133): DONE** — `bls12_381_G1/G2_multiScalarMul` via blst; tests.
- **Phase 2 (Array, CIP-138): DONE** — real `Const.ProtoArray`; the `array→list`
  normalize hack removed; 824/824 honest.
- **Phase 3 (Value, CIP-153): DONE** — `Const.ValueValue` + all 7 builtins +
  `valueData`/`unValueData` (Data Map) + flat codec; unit tests + golden vector.
- **Phase 0 (test infra): DONE** — array normalize-hack removed (Phase 2); the
  **upstream `plutus-conformance` corpus is integrated** via
  `scripts/fetch-plutus-conformance.sh` + `scripts/conformance-upstream.sh`
  (`-Dpluc.conformance.dir` override; 999 cases, same file format). All VanRossum
  builtin subsets pass against it (G1/G2 multiScalarMul 24/24, insertCoin 15/15,
  lookupCoin 2/2, unionValue 9/9, valueContains 12/12, valueData 6/6, unValueData
  28/28, scaleValue 7/7, builtin/constant/value 15/15). The opt-in exact-budget
  assertion path remains blocked behind the real cost model (Phase 4).
- **Phase 4 (cost model): M5** — cost params for the new builtins added to the
  existing *approximate* model; the real size-based PV11 cost model (load ~200 params,
  the ~10 cost-shape functions, cost-by-argument-size, validate against
  `*.budget.expected`) is M5-scale, as scoped below.
- **Phase 5 (ledger gating): M5/M6** — needs phase-2 validation infrastructure that
  does not yet exist; deferred as scoped below.

All evaluator-level VanRossum builtins/types are implemented and validated against
the authoritative upstream vectors; the PluC corpus stays 824/824.

> **The upstream corpus earned its keep.** Integrating it caught five semantic bugs
> my hand-written tests + the (inaccurate) CIP prose had missed: MSM
> empty→identity / truncate-to-shorter / signed-4096-bit scalar bound; `unionValue`
> overflow; `valueContains` negative-quantity rejection; `unValueData` 32-byte key
> limit; and `parseValueLiteral` key/range validation + duplicate-key merging.

> **Non-VanRossum drift (follow-up, not this work).** The full upstream corpus is
> **999 cases vs our PluC snapshot's 824**; after the VanRossum fixes, ~18 upstream
> cases for *existing* builtins/constants still fail (`bool/string/integer/pair/list/
> unit/constr` constant formatting, `writeBits`, `case`) — newer than our snapshot,
> a separate triage. `scripts/conformance-upstream.sh` (no `--subset=`) surfaces them.
>
> **Re-measured 2026-09-16** against upstream `7d6eead0` (the vendored corpus is still pinned at
> `252301cb`): the corpus is now 1009 cases and **66 fail**, not ~18 — and upstream has renamed the
> budget goldens to `<case>.budget.expected`, which `ConformanceTests` does not look for, so those
> 66 are result mismatches with every budget assertion silently inert. The drift report is
> `scripts/conformance-upstream.sh --fetch-only`.

## Gap summary

VanRossum adds PlutusV3 `batch6` (no new UPLC language version; UPLC stays 1.1.0).
Of `batch6` we already have `expModInteger` and `dropList`. **Missing / wrong:**

1. **Array type (CIP-138)** — faked as `ProtoList`; the conformance harness's
   `normalize()` rewrites `array→list`, so our 824/824 does *not* truly validate
   arrays. Need a first-class `Array` constant.
2. **BLS multi-scalar-mul (CIP-133)** — `bls12_381_G1/G2_multiScalarMul` absent.
3. **Value type + 7 builtins (CIP-153)** — entirely absent.
4. **Cost model** — placeholder; not the real PV11 model (pre-existing M5 gap).
5. **Phase-2 ledger gating** by `(ledger language, PV)` — unimplemented (M5/M6).

## Phases

### Phase 0 — test infrastructure & honesty *(small)*
- Port the upstream `plutus-conformance` vectors for the new builtins
  (`bls12_381_G1/G2_multiScalarMul`, `insertCoin`, `lookupCoin`, `unionValue`,
  `valueContains`, `valueData`, `unValueData`, `scaleValue`, plus the array trio,
  `dropList`, `expModInteger`) into our corpus path. Record provenance/licence in
  [research/test-fixtures/](../research/test-fixtures/).
- **Remove the `array→list` normalize hack** in `ConformanceTest.normalize()` so
  array tests exercise a real Array type (Phase 2 makes them pass honestly).
- Add an **opt-in exact-budget** assertion path (compare against `*.budget.expected`),
  off by default until Phase 4.

### Phase 1 — BLS multi-scalar-mul / CIP-133 *(small–medium)*
- Extend `Bls12381` (crypto-ffi-sodium, blst FFM) with
  `g1MultiScalarMul(scalars, points)` / `g2MultiScalarMul(...)` via
  `blst_p1s_mult_pippenger` / `blst_p2s_mult_pippenger` (+ the `*_scratch_sizeof`
  helpers). Marshal the point/scalar arrays; reduce scalars mod `r`.
- Add the 2 builtins; enforce **non-empty and equal-length** lists → evaluation
  failure otherwise (CIP-133).
- +/- tests + ported vectors. *Lowest risk — the blst binding already exists.*

### Phase 2 — real Array type / CIP-138 *(medium)*
- `UplcAst.Const.ArrayValue` (immutable vector), distinct from `ProtoList`.
- Parser: `(con (array T) [ … ])`; formatter; CEK value handling.
- `listToArray` / `indexArray` (O(1)) / `lengthOfArray` operate on the new type.
- Flat/CBOR codec for `DefaultUniProtoArray` (so flat-decoded on-chain array
  *constants* round-trip) + cost.
- Drop the Phase-0 normalize hack; arrays now pass conformance honestly.

### Phase 3 — Value type / CIP-153 *(large)*
- `UplcAst.Const.ValueValue` holding the canonical
  `CurrencySymbol → TokenName → Integer` structure; enforce the CIP-153 invariants
  (sorted unique keys, no empty inner maps, no zero entries, `±2^127` bound).
- Parser/formatter for the value constant; CEK value handling.
- The 7 builtins (`insertCoin`, `lookupCoin`, `unionValue`, `valueContains`,
  `scaleValue`, and `valueData`/`unValueData` ↔ the **existing `Data` `Map`**
  encoding — **no `Data` extension** in PV11; that is Dijkstra-era).
- Flat/CBOR codec for `DefaultUniValue` + cost.
- Confirm exact ordering/Data round-trip against CIP-153 + the plutus denotations
  during TDD. *Most complex phase: invariants + Data round-trip + new encoding.*

### Phase 4 — real PV11 cost model *(large; broader M5)*
- Load machine + per-builtin cost params from PV11 protocol-parameters JSON;
  implement the real cost shapes (constant / linear-in-size / size-products).
- Validate against corpus `*.budget.expected` and the plutus-conformance budgets;
  flip on the Phase-0 exact-budget assertions. Required for phase-2 accept/reject.

### Phase 5 — ledger phase-2 gating *(M5/M6, deferred)*
- Encode `builtinsIntroducedIn` / `plcVersionsIntroducedIn` per
  `(ledger language, protocol version)` so phase-2 validation admits exactly the
  builtins/features legal at the active PV — including VanRossum's "unified
  availability" (all builtins + UPLC 1.1.0 in V1/V2).

## Sequencing & verification

Phase 0 → 1 (quick, high-confidence) → 2 → 3 (the two new constant types are the
real work) → 4 (cost model; broader, can proceed in parallel) → 5 (deferred).
Phases 1–3 are pure-evaluator and independently shippable.

**Verification:** differential against upstream `plutus-conformance` vectors
(authoritative); PluC as the differential oracle once it tracks `batch6`; for BLS,
cross-check MSM against repeated `scalarMul`+`add`.

## Open questions to confirm during implementation

- Exact flat/CBOR type tags for `DefaultUniProtoArray` and `DefaultUniValue`
  (read the plutus `Flat`/CBOR instances).
- `valueData` canonical `Data` shape (map nesting + key ordering) vs our existing
  `Data` `Map` encoder.
- PV11 numeric protocol-version constant and the exact cost-model parameter set
  shipped with VanRossum.
