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
double-wrapped both occur), PluC transcodes the flat to textual UPLC (`--echo`),
bean parses + evaluates that (its 999/999-validated textual path), and PluC
evaluates the flat directly. **Ground truth:** the chain accepted each tx (so the
script succeeds, never `error`), and PluC reproduces the benchmark (an
independent oracle for the budget).

We do **not** decode the on-chain flat format in bean here — bean's flat decoder
predates real-script constants (it reads a constant's type as a single natural,
but real Plutus encodes it as a 4-bit-tag list with `apply`, and bytestrings as
chunked blocks). PluC owns the flat→text step; bean owns evaluation. (Fixing
bean's flat decoder to the real format is separate, item-4 work.)

## Results (120-script sample)

`bothOk=100, budgetMismatch=0, unexpected=0, variantSkip=98, knownGap=20`. bean
evaluates real validators in agreement with PluC; budget is cross-checked to the
ex-unit on the clean subset (most real scripts use `equalsByteString`, which is
variant-C≠E, so PluC's variant-C budget can't be compared there — `variantSkip`).

## Findings — bean Data-handling gaps (tracked, not yet fixed)

The corpus surfaced real bean bugs, all in **`Data` CBOR handling** (the
conformance corpus uses only small, definite-length `Data`, so it never exercised
these). The test allowlists these by error signature and fails on anything else:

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
4. Downstream of (1): on Data-saturated scripts bean's mis-decode takes a
   different branch than PluC (`bean=ok` where PluC hits `headList: empty list`
   or an `error` term).

Fixing these spans the core Data-CBOR path and must land with its own
conformance coverage (indefinite-length `Data` vectors) to avoid regressing the
999. Tracked as M5 phase-2 hardening.
