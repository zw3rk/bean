---
type: Research
title: "Builtin flat tags — the bug that real on-chain scripts caught (2026-06-12)"
---

# Builtin flat tags — the bug that real on-chain scripts caught (2026-06-12)

A subtle, conformance-invisible bug: bean's UPLC **flat decoder mapped builtin
tags to the wrong builtins**, so real on-chain scripts decoded into structurally
correct but *semantically wrong* terms and mis-evaluated. Plus a second bug —
`mkNilData` returned a `Data` value instead of an empty list. Both are fixed;
bean is now **byte-for-byte conformant to the canonical `uplc@252301c`** (result
+ CPU + memory) on every script tested. This note records the bug, how it was
found, the fix, and the guards against regression.

Related: [oracle-divergences.md](oracle-divergences.md) (the adjudication table +
the pinned oracle binary), [onchain-differential.md](onchain-differential.md)
(the corpus + harness), [cost-model.md](cost-model.md).

---

## Symptom

`OnChainScriptDifferentialTest` ran bean over real on-chain validators
(PlutusV1/V2, fully applied to their datum/redeemer/ScriptContext). 11 of them
failed in bean while succeeding under the reference, in two clusters:

- `Cannot apply value of type: Con` — bean applied a *constant* (e.g. a
  `ByteStringValue`) as if it were a function.
- `Builtin MK_CONS/CONSTR_DATA failed: argument must be a constant, got
  BuiltinApp` / `must be ProtoList, got DataValue`.

These looked like 11 separate "deep Data eval-path bugs." They were **two** root
causes.

## How it was found — differential **decode**, not differential eval

The breakthrough was to stop comparing *eval results* and compare the *decoded
term*. For a failing script (364, 428):

1. bean decodes the raw flat → `UplcAst.Program` → print via `formatTermResolved`.
2. `uplc convert -i <rawflat> --if flat --of textual` → bean parses that text
   (`UplcParser.toDeBruijn`) → print via the same `formatTermResolved`.
3. `diff` the two normalized dumps.

The structure (lam/force/delay/apply counts) matched **exactly**, but the
**builtin identities differed**:

```
364:  bean (builtin sha2256)            uplc (builtin lessThanBytestring)
      bean (builtin sha3256)            uplc (builtin lessThanEqualsBytestring)
428:  bean (builtin mkPairData)         uplc (builtin mkNilData)
```

Both evaluators read the *same bytes* — so bean was decoding the wrong builtin.

> **Lesson:** when a decoded script mis-evaluates but the reference succeeds,
> differential-**decode** it (compare the term, normalized through one printer)
> before suspecting the CEK machine. A wrong builtin in function position is the
> tell of a tag/decoder bug, not an eval bug.

## Root cause 1 — wrong builtin flat tags

`UplcAst.BuiltinFunction`'s flat-encoding tags diverged from the **canonical
Plutus `DefaultFun` `Flat` instance** from tag 16 onward — an invented scheme.
The flat builtin tag is a fixed 7-bit field (`builtinTagWidth = 7`), and the
canonical map is **append-only / never reordered** (so it is wire-stable across
versions). bean's was scrambled:

| flat tag | bean decoded as (WRONG) | canonical `DefaultFun` |
|---|---|---|
| 16 | `sha2_256` | `lessThanByteString` |
| 17 | `sha3_256` | `lessThanEqualsByteString` |
| 18–21 | blake2b/ed25519/ecdsa/schnorr | sha2/sha3/blake2b/ed25519 |
| 48 | `serialiseData` | `mkPairData` |
| 49–51 | mkPair/mkNil/mkNilPair | mkNil/mkNilPair/serialise |
| 52–53 | bls G1_add/G1_neg | ecdsa/schnorr |
| 54+ | bls G1/G2 (own order) | bls (canonical order) |
| 16, 17 (real) | `lessThanByteString` was parked at **91/92** | — |

A mis-decoded builtin then produced a constant where a function was expected
(`Cannot apply value of type: Con`), or a still-partial builtin where a constant
was expected (`mkCons … BuiltinApp`).

### Why conformance (999/999) never caught it

The conformance corpus is **textual** — it addresses builtins by **name**
(`(builtin lessThanByteString)`), which the parser resolves via
`BUILTIN_INDEX.get(name)`. Only the **flat decoder** calls `byIndex(tag)`, and
the only flat the suite fed it was bean's *own* re-encode (self-consistent with
the wrong tags) or the corpus (textual). **Real on-chain flat is the only input
that carries the canonical tags** — so only the on-chain differential exercised
the broken path.

### The fix (commit `0ef39e9`)

- Renumbered every `BuiltinFunction` constant to its canonical `DefaultFun` tag,
  declared in tag order. Verified against the upstream
  `PlutusCore.Default.Builtins` `instance Flat DefaultFun` *and* the canonical
  `uplc` decoder.
- `byIndex(tag)` now resolves via the **`index` field**, not the declaration
  ordinal (`BY_INDEX` is an array keyed by the tag, tolerant of gaps). This
  decouples the wire mapping from enum order so adding/removing a constant can
  never silently shift it again.
- The five non-canonical `*_AGGREGATE` helpers (no upstream Flat tag) get
  out-of-band **sentinel tags ≥ 200**, so they remain addressable by name but can
  never collide with a real on-chain tag (canonical tags run 0..100).

The canonical map (0..100) is reproduced inline in `UplcAst.BuiltinFunction`; the
authoritative source is `IntersectMBO/plutus`
`plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs` (`instance Flat
DefaultFun`, ~line 2513).

## Root cause 2 — `mkNilData`/`mkNilPairData` returned a Data value

`mkNilData : () -> list data` (and `mkNilPairData : () -> list (pair data
data)`) returned `Constr 0 []` (CBOR `D8 79 80`) instead of an **empty list**.
Real validators build the ScriptContext field list with `mkCons (iData ..)
(mkNilData ..)`, which then died on "argument 1 must be ProtoList". The old hack
also made the conformance `mkCons-fail` case fail for the *wrong* reason (mkCons
got a non-list, rather than a type mismatch).

### The fix (commit `44c2027`)

- `ProtoList` now carries a nullable coarse element `Type`; `mkNilData` returns
  `ProtoList(DATA, [])`, `mkNilPairData` returns `ProtoList(PAIR, [])`.
- `mkCons` unlifts its head **as** the list's element type: it fails only when the
  list's element type is *explicitly* known (the empty-list-from-`mkNilData`
  case, where there is no element to infer from) **and** the head's coarse type is
  also known and differs. It deliberately does **not** infer the type from
  existing elements — some literals decode inconsistently (`(con (list
  bls12_381_G2_element) [0x..])` elements decode as bytestrings), and inference
  raised false mismatches (it broke `multiScalarMul-05a/b` on the first attempt).
- `tailList` preserves the element type.

This keeps `mkCons-fail` failing for the right reason, `mkCons-01/02` passing, and
makes the real-script `mkCons (data) (mkNilData ())` succeed.

## Verification — all byte-exact vs `uplc@252301c`

The reference `uplc` available locally was **1.47**, which *predates* the corpus
commit `252301c` and carries a slightly different cost model — it showed small
mixed-sign CPU deltas (e.g. 364 −3343, 510 −4.96M with a −154 memory delta) even
after the fix. To settle whether those were a bean bug or a version artifact, we
**built `uplc@252301c`** (= plutus **1.65.0.0**, the exact commit bean's cost
model *and* the corpus are vendored from):

```
nix build github:IntersectMBO/plutus/252301cbb76fab8b764f26338e9c0682275b05a4#uplc \
  --accept-flake-config \
  --extra-substituters https://cache.iog.io \
  --extra-trusted-public-keys hydra.iohk.io:f/Ea+s+dFdN+3Y/G+FDgSq+a5NEWhJGzdjvKNGv0/EQ=
# → /nix/store/d56c01zyzn5sblhalg3g9igkrifywimx-plutus-executables-exe-uplc-1.65.0.0/bin/uplc
#   (real nix build → NO DYLD_* workaround needed, unlike the gc'd 1.47)
```

Against `uplc@252301c`, **all 12 formerly-divergent on-chain scripts are
byte-identical — result AND CPU AND memory** (364, 404, 407, 410, 424, 428, 445,
461, 473, 507, 510, 520). The `uplc 1.47` deltas — **including 510's −154 memory
delta** — vanish; they were purely a 1.47-vs-252301c cost-model version artifact,
consistent with bean being 999/999 exact against `252301c`'s budget goldens.
(Notably 445, previously "both bean and PluC wrong" at ~24M, is now exact at
`735842558` — the wrong tag had been mis-costing it.) Full table:
[oracle-divergences.md](oracle-divergences.md).

## Independent confirmation (PluC review, 2026-06-13)

A PluC-side review independently verified the current `DefaultFun` order against
`IntersectMBO/plutus` master and landed on the **same** authoritative tags
(`expModInteger`=87 … `indexArray`=91, then `bls12_381_G1/G2_multiScalarMul`=92/93,
`insertCoin`…`scaleValue`=94…100; constant universe `ProtoArray`=12, `Value`=13).
It also flagged the **pre-fix** bean enum as a cautionary example ("phantom
`*_AGGREGATE` at 73–77, duplicate `lessThanByteString` at 91–92 pushing MSM to
97/98 — do not copy bean's tags"); that describes the bug fixed in `0ef39e9`. Our
post-fix enum matches the authoritative table exactly (validated below).
Note also that the mid-2025 PluC tarball had experimental `caseList`/`caseData`
at 92/93; those were **removed** upstream and 92/93 are now the MSM ops — bean has
no such builtins and decodes 92/93 as MSM.

## Regression guards

- **`Regression_builtin_flat_tags`** — the dedicated lock. A hard-coded
  authoritative `tag → builtin` table (0..100, transcribed from upstream, *not*
  derived from bean's enum) asserts `byIndex(tag)` for every canonical tag; every
  builtin round-trips through the real flat codec; the exact historical mis-tags
  (16↛sha2_256, 48↛serialiseData, MSM at 92/93 not 97/98) are explicitly
  negated; tags are unique (catches a duplicate); the phantom `*_AGGREGATE`
  helpers are asserted out-of-band (≥200, unreachable by a real tag); unknown/gap
  tags are rejected; and `ProtoArray`(12)/`Value`(13) constants round-trip.
  **Teeth-checked:** reintroducing `lessThanByteString` at 91 fails 4 of its
  methods. This is the guard the original bug slipped past — conformance uses
  names, never `byIndex`.
- `Regression_flat_real_wire_format` + `OnChainScriptDifferentialTest`
  (`decodeFail=0`, no non-Data divergence) exercise the flat decoder on real
  scripts — the path conformance can't reach.
- `BuiltinsDataTest`: `mkNilDataIsEmptyList`, `mkConsDataOntoMkNilDataSucceeds`,
  `mkConsIntegerOntoMkNilDataFails`, `mkConsIntegerOntoIntegerListSucceeds`.
- The canonical tag map lives in `UplcAst.BuiltinFunction` with a comment tying it
  to upstream; `byIndex` keys on the `index` field so enum edits can't reshuffle
  the wire mapping.

## Open follow-up

Re-base `OnChainScriptDifferentialTest`'s oracle from the fallible PluC C
reimplementation onto the now-locally-built `uplc@252301c`. That fixes the 507/520
mis-scoring (where PluC, not bean, is wrong) and lets the test assert real budgets
byte-for-byte (the new binary needs no DYLD hack, so it can be driven from the
JUnit harness).
