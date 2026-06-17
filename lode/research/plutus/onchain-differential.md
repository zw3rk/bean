---
type: Research
title: "On-chain script differential (real Plutus validators)"
---

# On-chain script differential (real Plutus validators)

`OnChainScriptDifferentialTest` runs bean's evaluator against **real on-chain
Plutus scripts** and the PluC C reference — the end-to-end phase-2 check against
reality (item 3 of the UPLC test-coverage work).

## Corpus + method

The Plutus **contract-validation benchmark** corpus (PluC's
`data/plutus-benchmark/plutus-bench/<NNN>/*.flat.cbor`, 230 dirs): fully-applied
UPLC programs — the script already applied to its datum, redeemer, and the
*real* on-chain `ScriptContext` — captured from `plutus-use-cases` executions on
the blockchain (PlutusV1 and V2). The context is baked into the term, so no
ScriptContext construction is needed to evaluate them.

Per script: bean peels the CBOR byte-string wrapper(s) to raw flat (single- and
double-wrapped both occur) and decodes it with its **own** flat decoder, then
evaluates; PluC evaluates the same flat as the oracle. **Ground truth:** the
chain accepted each tx (so the script succeeds, never `error`), and PluC
reproduces the benchmark (an independent oracle for the budget).

## The flat-decoder fix (item 4)

bean's flat decoder used to read a constant's type as a single natural and its
byte strings as one length-prefixed run — a bean-internal scheme that could not
decode any real on-chain script (whose fully-applied form carries
`data`/list/pair constants — the ScriptContext). It now implements the real
Plutus flat encoding (`UplcFlatDecoder` + the symmetric `UplcFlatEncoder`):

- **Constant type** = a flat list of 4-bit tags (1-prefixed, 0-terminated), a
  pre-order traversal where tag 7 = type application: `(list a) = [7,5,a]`,
  `(pair a b) = [7,7,6,a,b]`, `(array a) = [7,12,a]`.
- **Byte string / string / data / BLS element** = byte-aligned, then chunked
  blocks (1-byte length 0–255 ‖ that many bytes) terminated by a zero-length
  block. The alignment is the flat **filler** (`0*1` to the next byte boundary,
  a full `0x01` byte when already aligned) — the bug that took the longest:
  treating an already-aligned position as a no-op misaligned every aligned
  byte string. List/array values use the 1-prefixed/0-terminated framing.

Validated: `decodeFail=0` on the 120-script sample, the round-trip tests, and
`Regression_flat_real_wire_format` (real-format flat bytes captured from PluC,
independent of bean's encoder).

## Results (120-script sample)

`decodeFail=0, bothOk=92, budgetMismatch=0, unexpected=0, variantSkip=90,
knownGap=22`. bean **decodes and evaluates** real validators in agreement with
PluC; budget is cross-checked to the ex-unit on the clean subset (most real
scripts use `equalsByteString`, variant-C≠E, so PluC's variant-C budget can't be
compared there — `variantSkip`). A divergence on a script that does **not** use
the Data builtins, or any decode failure, fails the test.

## bean Data-CBOR bugs the corpus surfaced — FIXED

The corpus exposed several real `Data` bugs the conformance corpus never hit (it
uses only small, definite-length `Data`). All now fixed (with unit coverage in
`BuiltinsDataTest`; 999/999 conformance preserved); they took `bothOk` 92 → 102:

1. **Indefinite-length / chunked CBOR.** Plutus encodes `Data` bytestrings >64
   bytes as indefinite chunked byte strings (`0x5F…0xFF`). `decodeCborByteString`
   threw on `0x5F`; `skipCborValue` cases 2/3 didn't skip the chunks → misalign.
   Now both handle the indefinite form.
2. **Tagged bignum decode.** `decodeCborInteger`'s tag-2/3 branch reset the
   position to the tag byte (not past it), so `decodeCborByteString` read major 6
   → "got 6". Now skips the 1-byte tag.
3. **Bignum encode.** `encodeCborBignum` did `pos += <new-absolute-pos>` and
   over-allocated by a byte → a gap byte before the magnitude. Fixed.
4. **`classifyData` (chooseData + structural equalsData).** It invented
   "iData/bData/list/mapData wrapper" meanings for Constr tags 121-124 and
   mis-read 2-byte tags (Constr 7+) and bignum tags. There are no such wrappers —
   121-127 / 1280-1400 / 102 are Constr, tag 2/3 is a bignum integer. Rewritten.
5. **`decodeCborList` definite arrays.** The definite branch passed the
   post-header position to `decodeCborArrayElements`, which re-reads the header —
   so it read the first element as the array header (`expected CBOR array, got
   major type 0`). Hidden because bean's own encoder emits indefinite arrays.
6. **`equalsData` is structural, not byte equality.** Two Data can be
   semantically equal yet differ in CBOR; a bean-constructed Data compared
   byte-wise against an on-chain one wrongly differed. Now compares decoded trees.
7. **`ExMemory.dataSize`/`dataNodeCount`** now reuse the (fixed) Builtins
   decoders, so the cost-size and the evaluated value agree on every Data shape.

## Residual — RESOLVED (2026-06-12)

What had been logged here as `knownGap=14`/120 "deep evaluation-path divergences"
(`Cannot apply value of type: Con`, `mkCons`/`constrData` arg-type failures) was
**not** a class of eval bugs — it was **two** decode/builtin root causes, both now
fixed: (1) builtin **flat tags** diverged from the canonical `DefaultFun` `Flat`
map from tag 16 on, so real scripts decoded the *wrong builtin*; (2)
`mkNilData`/`mkNilPairData` returned a `Data` value instead of a typed empty list.
Full root cause, the differential-**decode** technique that found it, the fix, and
the verification — **all 12 formerly-divergent scripts byte-exact (result + CPU +
memory) vs `uplc@252301c`** — are in
[builtin-flat-tags.md](builtin-flat-tags.md) and
[oracle-divergences.md](oracle-divergences.md).

The `bean=ok` cases where PluC hit `headList: empty list` / an `error` term were
**PluC** bugs (canonical `uplc` agrees with bean) — the standing TODO is to
re-base this test's oracle from PluC onto the now-locally-built `uplc@252301c`.
The test still classifies a divergence as a known gap iff the script uses the Data
builtins, and fails on any non-Data divergence, decode failure, or non-Data budget
mismatch.
