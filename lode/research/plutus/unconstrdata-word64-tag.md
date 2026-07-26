---
type: Research
title: "RCA — unConstrData truncates a Constr 2^64-1 index to -1 (phase-2 error term)"
---

# RCA — phase-2 "Encountered error term" = `unConstrData` truncates a `Constr 2^64-1` index to `-1`

**Status:** root-caused + **FIXED** (TDD; conformance 999/999 preserved).
**Branch:** `work/errterm-rca` (off `master fadd628c9`).
**Class:** the residual from-genesis preprod phase-2 *safe-direction* rejects that
**survived** the `chooseData` bignum fix — bean's CEK hits an explicit `error` where the
chain marked `is_valid=true`. Soak: `dangerous=0, safeDirection=421`; of those ~7 were
"Encountered error term" (V3 SPEND ×3, V3 CERT ×3, V2 SPEND ×1).

## TL;DR

Two **distinct** root causes were behind the "Encountered error term" class:

1. **SPEND (V2 + V3) — a CEK eval-path bug (THIS doc, FIXED).** Plutus `Data`'s `Constr`
   index is an arbitrary-precision `Integer` (the node keeps it unbounded). The **general**
   encoding `tag 102 [i, fields]` can carry an index up to `maxBound Word64 = 2^64-1`.
   `Builtins.decodeCborConstr` decoded the index into a `BigInteger` correctly but then did
   `constructorTag = ct.longValue()`, so `0xFFFF_FFFF_FFFF_FFFF` (= `2^64-1`) overflowed a
   signed Java `long` to **`-1`**. A validator that round-trips such a `Constr` (e.g.
   `unConstrData` then re-`constrData`/`serialiseData` it and `sha2_256`/`equalsData`s the
   bytes) then serialised `Constr (-1)` (`d8 66 82 20 …`) instead of `Constr 2^64-1`
   (`d8 66 82 1b ffff… …`), so its hash/equality check failed and the script hit `error`.
   The encode side had the **same** truncation (`encodeCborConstr`'s `long t = tag.longValue()`
   tripped its "negative tag not allowed" guard for `2^64-1`).

2. **CERT (V3) — a ScriptContext field bug, protocol-version-conditional (separate, NOT
   fixed here).** See [§V3 CERT](#v3-cert--separate-pv9-deposit-bug) below — reported for the
   senior engineer to direct (needs threading the protocol-major version through
   `ScriptContextBuilder`).

## The SPEND bug — evidence

Representative: **V3 SPEND `2ed1a74a2c192ba725753aeec5434a2a412f2b9885845003817300882f11feeb`**
(preprod, Conway, `is_valid=true`).

Method: `gradle :node-ops-tools:v2CtxRca -Pv2Args="lean <immutableDir> <txid> <outDir>"` (dumps the
resolved context + peeled flat), then `evalV3 <flat> <ctx.hex>` under bean's CEK, and
`ctxdump eval <flat> <ctx.hex>` for the node's canonical evaluator — discriminating
context-vs-eval.

- **The harness's raw-slot artifact had to be peeled off first.** The `v2CtxRca` harness
  builds the context with `slotTime=null`, so the validity-interval bound is the **raw slot**,
  not the **POSIX time** the real soak emits. That alone diverged the validity range and masked
  the real bug. Patching bean's context's validity-range bound slot→POSIX (the value the soak
  builds) made bean's **TxInfo byte-identical to the node's** (`ctxdump v3info`), isolating the
  residual.
- On that byte-identical context: **`ctxdump eval` SUCCEEDS** (node: `cpu=561440151
  mem=2109910`) but **bean's CEK still ERRORs** ("Encountered error term"). ⇒ the context is
  correct; the bug is in bean's **CEK eval path** (the CHOOSE_DATA-class situation).
- CEK trace tail: the validator reconstructs outputs as `Data`, `serialiseData`s each,
  `appendByteString`s them, `sha2_256`s the concatenation, and `equalsByteString`s it against a
  datum-stored hash → **false** → `error`.
- Diffing bean's reconstructed-output blob against the node's `txInfoOutputs` (decoded as Data):
  **a single divergence** — the node had a `Constr` index of `18446744073709551615` (`2^64-1`)
  where **bean had `-1`**. `ctxdump showdata` on bean's blob even fails to *decode* at the
  offending byte (`DeserialiseFailure … "expected word"`) — the node's decoder insists on a
  `Word64` constructor tag.

Wrong code — `plutus-uplc/.../uplc/Builtins.java`:

```java
// decodeCborConstr (general tag-102 branch):
BigInteger ct = decodeCborInteger(cbor, posRef);
constructorTag = ct.longValue();               // 2^64-1 → -1  (signed-long overflow)
...
new UplcAst.Const.IntegerValue(BigInteger.valueOf(constructorTag))   // -1 re-widened

// encodeCborConstr:
long t = tag.longValue();                       // 2^64-1 → -1
if (t < 0) throw … "negative tag not allowed";  // wrongly rejects 2^64-1
```

The node keeps the index as an unbounded `Integer` end-to-end. `PlutusCore.Data.encodeData`
encodes a `Constr i` with `i` in `[0, maxBound Word64]` as `tag 102 <> listLen 2 <>
encodeWord64 i <> …` (it only "soft-fails" for `i` outside `[minBound Word64, maxBound Word64]`,
which can't re-decode). So `Constr 2^64-1` is a perfectly valid on-chain value.

## The fix

Keep the constructor tag a `BigInteger` throughout (`Builtins.java`):

- `decodeCborConstr`: `constructorTag` is a `BigInteger`; the general branch keeps
  `decodeCborInteger(...)` directly (no `longValue()`); the compact/alternative branches use
  `BigInteger.valueOf(...)`.
- `encodeCborConstr`: dispatch on the `BigInteger` (`tag.signum() < 0`, `tag.compareTo(SEVEN)`,
  `tag.compareTo(ONE_TWENTY_EIGHT)`); the `int` casts stay only inside the compact/alternative
  branches where the value is provably `< 128`. The general branch already used
  `encodeCborInteger(tag)` (full BigInteger), so it was already correct once reached.

Verification (after the fix, on the byte-identical POSIX context):

- **V3 SPEND** `2ed1a74a…`: bean's CEK **SUCCEEDS** — `cpu=561437771 mem=2109910` (memory
  byte-exact vs node's `2109910`; the tiny CPU delta `~2380` is a separate cost-accounting
  residual, unrelated to the error term).
- **V2 SPEND** `2edd684fb762fb4cc464367aa5a01b5e129e202e41b68f755a4e28d9ea293802`: its
  `txInfoOutputs` datums also carry `Constr 2^64-1`; after the fix bean's V2 TxInfo is
  byte-identical to the node's, and the spending validator (the **reference script**
  `2ee477c6…`, not the witnessed minting policy `ca20b307…`) **SUCCEEDS** under bean's CEK
  (`cpu=338423906 mem=1155842`).
- **Conformance: 999/999** preserved; the full `plutus-uplc` suite is green.

Regression: `Regression_unconstrdata_word64_tag` (red→green) — `unConstrData`/`serialiseData`
round-trip of a `Constr 2^64-1 []`, plus the negative-index path stays self-consistent.

<a id="v3-cert--separate-pv9-deposit-bug"></a>

## V3 CERT — separate PV9 deposit bug (reported, NOT fixed)

The three V3 CERT error-terms are a **different** root cause: a `RegDepositTxCert` /
`UnRegDepositTxCert` (Conway `reg_cert`/`unreg_cert`, the cert with an explicit deposit).
`ScriptContextBuilder.txCertV3` unconditionally emits the deposit as `Just deposit`
(`maybeLovelace`). But cardano-ledger's `Cardano.Ledger.Conway.TxInfo.transTxCert` (current
upstream) emits **`Nothing`** during the Conway **bootstrap phase (PV9)** —
`hardforkConwayBootstrapPhase pv = pvMajor pv == 9` — a deliberately-preserved PV9 bug
(`#4863`, "can never be removed for Conway"); only at PV10+ is it `Just deposit`.

Evidence: V3 CERT `d4fb0cf2…` — bean built the cert as
`Constr 0 [ScriptCred, Just 2000000]`; the script reconstructs and `equalsData`-compares
against `Constr 0 [ScriptCred, Nothing]` → false → `error`. Patching bean's context's three
`Just 2000000` occurrences → `Nothing` makes the **same script under the same CEK SUCCEED**
(cpu/mem = the redeemer's declared exUnits exactly). So it is purely a context field, and the
tx was validated at PV9.

**Fix direction (not a one-liner):** thread the protocol-major version (already known to
`Phase2Validator` for cost-model selection) through `ScriptContextBuilder.apply` →
`buildContext` → `txCertV3`, and emit `Nothing` for the `RegStaking`/`UnRegStaking`
deposit/refund when `protocolMajor == 9`. This changes the public `buildContext`/`apply`
signatures + several call sites, so it is left for the senior engineer to direct.
