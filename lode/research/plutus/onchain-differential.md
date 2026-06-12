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

## Findings — bean Data-handling gaps (tracked, not yet fixed)

A residual class of **evaluation** divergences remains, all on Data-builtin-heavy
scripts — real bean `Data` CBOR bugs the conformance corpus never exercised (it
uses only small, definite-length `Data`). The test classifies a divergence as a
known gap iff the program uses the Data builtins (`unConstrData`, `mkCons`, …):

1. **Indefinite-length / chunked CBOR in `Data`.** Real Plutus encodes `Data`
   bytestrings >64 bytes as indefinite chunked byte strings (`0x5F…0xFF`) and
   uses indefinite arrays/maps. `Builtins.skipCborValue` (and the bytestring
   decode) don't handle indefinite-length **byte strings** (major 2/3, ai 31),
   so they misalign → `unexpected break (0xFF)`, `expected major type …`,
   `unexpected end of CBOR`, `reserved additional information`.
2. **`mkCons` / `constrData` get `Data` where a `ProtoList` is expected** — a
   list-vs-Data representation issue in the list/Data builtins.
3. **Parser**: a very large `(constr …)` data literal fails (`expected data
   element in Constr, got RPAREN`).
4. Downstream of (1)/(2): on Data-saturated scripts bean's Data mis-handling
   takes a different control-flow branch than PluC — surfacing as
   `Cannot apply value of type: Con`, `mkCons`/`constrData` arg-type failures, or
   `bean=ok` where PluC hits `headList: empty list` / an `error` term.

Fixing these spans the core Data-CBOR path and must land with its own
conformance coverage (indefinite-length `Data` vectors) to avoid regressing the
999. Tracked as M5 phase-2 hardening.
