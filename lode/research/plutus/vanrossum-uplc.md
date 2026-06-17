---
type: Research
title: "VanRossum (PV11) — UPLC deliverables (source-verified)"
---

# VanRossum (PV11) — UPLC deliverables (source-verified)

> **Verified 2026-06-12** against `IntersectMBO/plutus` `master`
> (`PlutusLedgerApi.Common.Versions`, `PlutusCore.Default.Universe`,
> `PlutusCore.Default.Builtins`) and CIP-0109/0132/0133/0138/0153. This is the
> *what-changes* digest; the execution plan is
> [plan/vanrossum-uplc-support.md](../../plan/vanrossum-uplc-support.md).

VanRossum (Haskell `vanRossemPV`) is the Cardano **Protocol Version 11** intra-era
hard fork — Preview forked to PV11 on **2026-05-08**, mainnet later in 2026. The
predecessors: Chang = PV9 (`changPV`, PlutusV3 + SOP), Plomin = PV10 (`plominPV`).

## Two structural facts

- **No new UPLC language version.** `plcVersionsIntroducedIn` only references
  `plcVersion100` / `plcVersion110`; there is no `plcVersion120`. VanRossum
  back-ports **UPLC 1.1.0 (sums-of-products: `constr`/`case`)** and the full
  builtin set to **PlutusV1/V2** ("unified availability" across V1/V2/V3). Our
  parser already gates `constr`/`case` at `1.1.0` — correct.
- **The new builtins are PlutusV3 `batch6`**:
  `builtinsIntroducedIn PlutusV3 = [(changPV, batch1..4), (plominPV, batch5), (vanRossemPV, batch6)]`.

## batch6 — the VanRossum builtins (verbatim `DefaultFun`)

```
ExpModInteger, DropList, LengthOfArray, ListToArray, IndexArray,
Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul,
InsertCoin, LookupCoin, UnionValue, ValueContains, ValueData, UnValueData, ScaleValue
```

(For reference, `batch5` / Plomin = the bitwise ops + `Ripemd_160`:
`AndByteString, OrByteString, XorByteString, ComplementByteString, ReadBit,
WriteBits, ReplicateByte, ShiftByteString, RotateByteString, CountSetBits,
FindFirstSetBit, Ripemd_160`.)

## Two new builtin *constant types* (`DefaultUni`)

- `DefaultUniProtoArray` — **Array** (CIP-138), `Array a`, constant-time index.
- `DefaultUniValue` — **multi-asset Value / MaryEraValue** (CIP-153).

## Verified signatures / semantics

**CIP-133 — multi-scalar multiplication.**
```
bls12_381_G1_multiScalarMul :: [Integer] -> [G1] -> G1
bls12_381_G2_multiScalarMul :: [Integer] -> [G2] -> G2
```
Scalars first, then points. The two lists **must be non-empty and equal length**,
else the builtin **fails**. Backed by blst Pippenger
(`blst_p1s_mult_pippenger` / `blst_p2s_mult_pippenger`, present in `blst.h`).

**CIP-153 — Value.** A `Value` is a canonical nested map
`CurrencySymbol(bytestring) → TokenName(bytestring) → Integer(quantity)` with
invariants: unique + strictly-ascending keys at both levels, no empty inner maps,
no zero entries, `-2^127 ≤ qty ≤ 2^127-1`.
```
insertCoin    :: CurrencySymbol -> TokenName -> Integer -> Value -> Value   -- qty 0 removes; CS/TN ≤ 32 bytes
lookupCoin    :: CurrencySymbol -> TokenName -> Value -> Integer            -- 0 if absent
unionValue    :: Value -> Value -> Value                                    -- sum at collisions, drop zeros (commutative/associative)
valueContains :: Value -> Value -> Bool                                     -- first ⊇ second (positive amounts)
valueData     :: Value -> Data                                              -- canonical Map encoding
unValueData   :: Data  -> Value                                             -- rejects non-canonical Data
scaleValue    :: Integer -> Value -> Value                                  -- multiply all, drop zeros, range-check
```
**Important:** in PV11, `valueData`/`unValueData` use the **existing `Data` `Map`
representation** — the dedicated `Data | Value` constructor is a **Dijkstra-era**
addition ([plan/dijkstra-hardfork.md](../../plan/dijkstra-hardfork.md)), *not*
VanRossum. So PV11 needs **no `Data` extension**.

## Our current status (audited)

| batch6 | CIP | bean status |
|---|---|---|
| `expModInteger` | 109 | present (`EXP_MOD_INTEGER`) |
| `dropList` | 132 | present (`DROP_LIST`) |
| array trio | 138 | **DONE** — real `Const.ProtoArray` (distinct from list); normalize hack removed |
| `bls12_381_G1/G2_multiScalarMul` | 133 | **DONE** — via blst (`Bls12381.g1/g2MultiScalarMul`) |
| 7 Value ops | 153 | **DONE** — `Const.ValueValue` + builtins + Data round-trip |

> **Implemented 2026-06-12** ([plan/vanrossum-uplc-support.md](../../plan/vanrossum-uplc-support.md)):
> all evaluator-level batch6 builtins/types are in (conformance 824/824 + unit tests).
> The real PV11 cost model and phase-2 ledger gating remain M5.

Further:
- **Cost model is a placeholder** (`CostModel.java`: flat `(1000,100)` per node,
  a few hard-coded builtin slopes). Conformance only asserts `budget ≥ 0` and
  ignores the corpus's `*.budget.expected`. VanRossum ships a **new PV11 cost
  model**. (Pre-existing M5 gap that VanRossum widens.)
- **Conformance vectors:** the PluC corpus has **0** MSM / Value tests (predates
  them). Upstream **`plutus-conformance`** has vectors for all new builtins —
  port them ([../test-fixtures/](../test-fixtures/), rules 4/8).
- **Ledger phase-2 gating** by `(ledger language, PV)` is unimplemented (M5/M6).

## CIP reference-vector cross-check (`CipReferenceVectorsTest`)

The bitwise / integer-bytestring / expMod builtins are cross-checked against the
**worked vectors published in the CIPs themselves** (CIP-0121 conversions,
CIP-0122 logical + readBit/writeBits/replicateByte, CIP-0123 shift/rotate/
count/findFirstSetBit; CIP-0109 carries no concrete vectors, so its cases mirror
the conformance corpus). These overlap the corpus in raw coverage (every builtin
already has a `builtin/semantics/<b>/` directory), so the value is **independent
provenance** — the spec authors' hand-worked edge cases (padding vs truncation,
endianness/zero-padding, sub-byte shift/rotate, the explicit error rows).

Findings:
- **CIP-0122 documentation bug**: its example prints
  `readBit [0xF4,0xFF] 10 => False`, but index 10 is bit 2 of the `0xF4` byte —
  the CIP's own `readBit [0xF4] 2 => True` is the same bit, and PluC + the
  conformance corpus (`readBit/case-15`, golden `True`) agree on **True**. Our
  impl is correct; the test pins the correct value with a note.
- CIP-0122's XOR "padding semantics" sub-block mislabels its rows
  `bitwiseLogicalOr`, but the values are the correct XOR results
  (e.g. `0x4F00 ⊕ 0xF4 (pad) = 0xBB00`).

## Sources

- `plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs` (`builtinsIntroducedIn`, `plcVersionsIntroducedIn`, `vanRossemPV`)
- `plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs` (`DefaultUniProtoArray`, `DefaultUniValue`)
- `plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs` (`DefaultFun` batch6 names)
- CIP-0109 (expModInteger), CIP-0132 (dropList), CIP-0133 (MSM), CIP-0138 (Array), CIP-0153 (MaryEraValue)
- `plutus-conformance/test-cases/uplc/evaluation/builtin/semantics/` (vectors for the new builtins)
