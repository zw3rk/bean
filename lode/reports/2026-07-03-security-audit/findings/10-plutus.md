---
type: Report
title: "PLUTUS findings"
---

# PLUTUS findings

Scope: the UPLC phase-2 evaluator under `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/`.
Files read in full: `CekMachine.java`, `UplcFlatDecoder.java`, `UplcFlatEncoder`(surveyed), `Builtins.java`,
`BuiltinBitwise.java`, `BuiltinCbor.java`, `BuiltinData.java`, `BuiltinCrypto.java`, `BuiltinBls.java`,
`BuiltinValue.java`, `CostModel.java`, `BuiltinCostModel.java`, `CostingFun.java`, `ExMemory.java`,
`DeepStack.java`, `UplcAst.java`, plus the cost-model JSON shapes and the `Phase2Validator` call site
(`ledger-conway`) to establish how untrusted script bytes reach the decoder/evaluator and whether the
budget bounds them. Threat model per prompt: scripts are attacker-supplied bytes; the evaluator must
terminate within CPU+memory budget and never be a DoS vector, audited as if enforcement is ON.

---

### [HIGH] `decodeCborByteString` bypasses its truncation guard for CBOR 8-byte length ≥ 2^63 → multi-GB allocation not charged to budget
- **ID:** PLUTUS-1
- **Location:** `BuiltinCbor.java:471-484` (guard at :475, alloc at :479); length source `decodeCborLength` `BuiltinCbor.java:412-421`; also reachable via `decodeCborInteger` bignum path `BuiltinCbor.java:365-375`
- **Category:** wire-parsing/DoS
- **Confidence:** high
- **Description:** `decodeCborLength` returns a raw signed `long` for `additional == 27` (the 8-byte length form). For an encoded length ≥ 2^63 the returned `len` is **negative**. The subsequent guard `if (pos + len > cbor.length) throw ...` is then *bypassed* because `pos + (negative) < cbor.length`. Execution reaches `new byte[(int) len]`. `(int) len` truncates the 64-bit value to its low 32 bits, which for a crafted header (e.g. major-type-2 initial byte `0x5B` followed by `0xFF FF FF FF 7F FF FF FF`) is a large positive `int` such as `0x7FFFFFFF` → a ~2 GB heap allocation from ~9 input bytes. This path is reached at CEK-eval time from `unBData`/`unConstrData`/`unMapData`/`unListData`/`equalsData`/`serialiseData`/`chooseData` on an attacker-supplied `Data` value. Crucially, the builtin's cost (`addBuiltinCost`, `CekMachine.java:778-780`) is computed from the *input* Data size (~small), NOT the claimed output length, so the execution budget does not bound this allocation.
- **Impact:** A single small phase-2 script (well under maxTxSize) can force a multi-gigabyte `byte[]` allocation → `OutOfMemoryError` / GC thrash on the validating node, before the budget can stop it. Remote DoS on every follower that validates the tx; if enforced, a divergence hazard (nodes with different heap sizes crash vs succeed).
- **Recommendation:** In `decodeCborLength`/`decodeCborByteString`, treat the length as unsigned and reject any `len < 0` OR `len > cbor.length - pos` *before* allocating (compare using `Long.compareUnsigned` / an explicit `len > remaining` check on the long). Same fix is needed anywhere `decodeCborLength`/`readCborLength` feeds an allocation or a `new byte[(int)len]` cast (`decodeCborByteString`, and validate the analogous element-count casts). Cardano's Data CBOR never uses 8-byte lengths for real bytestrings, so rejecting `additional==27` bytestring lengths outright is also acceptable and matches practice.

### [MEDIUM] Flat decoder `readNatural` has no chunk-count bound → quadratic-time / large-BigInteger blowup at decode time (pre-budget)
- **ID:** PLUTUS-2
- **Location:** `UplcFlatDecoder.java:126-138` (`readNatural`), used by `readNaturalLong` (:140), `decodeZigzag` (:432), `decodeBuiltinIndex` (:448)
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** `readNatural` loops while the continuation bit is set, doing `result = result.add(chunk.multiply(power))` and `power = power.multiply(128)` each iteration, with **no cap on the number of 7-bit chunks**. An attacker fills the script with continuation-bit-set bytes (all `0xFF`), so a ~16 KB script (maxTxSize) drives ~18k iterations; `power` grows to ~2^126000 and the running `multiply`/`add` on ever-larger BigIntegers is ~O(n²) in bignum limbs, producing a multi-KB BigInteger per natural. `readNaturalLong` only checks `bitLength() > 63` *after* the full BigInteger is built, so the blowup already happened; and integer/zigzag constants keep the full unbounded BigInteger. Decode runs on the DeepStack worker (128 MiB stack) **inside** `Phase2Validator` before any ExBudget exists — decode CPU/memory is entirely uncharged. Bounded by maxTxSize so not catastrophic per script, but it is attacker-amplified, uncharged work multiplied by every redeemer/script in a tx and every follower.
- **Impact:** Uncharged, super-linear decode-time CPU + allocation per script; a mempool of such txs is a cheap amplification vector. Not caught by the execution budget (which only starts after decode).
- **Recommendation:** Cap the chunk count in `readNatural` (a natural in a real flat program is tiny; e.g. reject > ~10 chunks / > 64–128 bits) and fail closed, mirroring the `readNaturalLong` intent but *before* building the giant value. For fields that must fit a long (indices/tags/version), decode directly into a bounded accumulator instead of an unbounded BigInteger.

### [MEDIUM] `expModInteger` modular-inverse path can throw `ArithmeticException` masked as generic builtin failure; exponent size not independently bounded
- **ID:** PLUTUS-3
- **Location:** `BuiltinBitwise.java:237-251` (`expModInteger`), cost shape `exp_mod_cost` `CostingFun.java:130-141`
- **Category:** logic-bug / wire-parsing/DoS
- **Confidence:** medium
- **Description:** Two concerns. (1) For a negative exponent the code calls `base.modInverse(mod)`; when `gcd(base, mod) != 1` (e.g. `base = 0`, or `base` sharing a factor with a composite `mod`) `BigInteger.modInverse` throws `ArithmeticException("BigInteger not invertible")`. In `CekMachine.applyFunToArg` (`:628-630`) a `RuntimeException` from a builtin is turned into `CekState.Error(...)` — a script error, which is a *valid* denotation only if the canonical Plutus `expModInteger` also errors on a non-invertible base; if upstream returns a defined failure vs a different error class this is a consensus-divergence risk (needs cross-check against the Plutus denotation for the non-invertible / `base==0,exp<0` cases). (2) `base.modPow(exp, mod)` cost is charged via `exp_mod_cost` before execution (good), but the cost function keys on the *word sizes* `ee` (exponent) and `mm` (modulus); a huge exponent with a small modulus is cheap in the model yet `modPow`'s work is ~O(log exp · mod²). Confirm the model's `ee` term actually bounds the real modPow cost for adversarial (large-exp, small-mod) inputs; if not, it is an under-charge.
- **Impact:** Possible accept/reject divergence from cardano-node on non-invertible negative-exponent inputs; possible CPU under-charge for large-exponent modPow.
- **Recommendation:** Verify the exact upstream denotation for `expModInteger` with `exp<0 && gcd(base,mod)!=1` and `base==0` and match its failure semantics precisely (regression test). Confirm the `exp_mod_cost` coefficients bound worst-case `modPow` CPU; if the cost keys only on modulus, add/verify an exponent-magnitude term.

### [LOW] `readBit`/`writeBits`/`shiftByteString` use `BigInteger.longValue()` (silent truncation) instead of `longValueExact()`
- **ID:** PLUTUS-4
- **Location:** `BuiltinBitwise.java:93` (`readBit` — `idx.longValue()`), `:112` (`writeBits` — `iv.value().longValue()`); contrast `shiftByteString`/`rotateByteString` which correctly use `longValueExact` (`:152`,`:194`)
- **Category:** consensus-correctness
- **Confidence:** medium
- **Description:** `readBit` and `writeBits` reduce the bit-position `BigInteger` with `longValue()`, which **silently truncates** to the low 64 bits (two's complement). A position ≥ 2^64 (or e.g. `2^64 + k`) truncates to a small value that may pass the `pos/8 >= s.length` bounds check and read/write the *wrong* bit, whereas the canonical builtin treats an out-of-range position as an evaluation error (or a defined out-of-bounds failure). The bytestring itself is small so this is not an OOB crash, but it is a wrong result → wrong accept/reject vs the node.
- **Impact:** Consensus divergence on adversarial (astronomically large) bit indices in `readBit`/`writeBits`.
- **Recommendation:** Use `longValueExact()` (as shift/rotate already do) and fail closed on overflow, matching those siblings; add a negative-and-huge-index regression vector.

### [LOW] `sliceByteString` uses `longValue()` on start/count — truncation of huge indices
- **ID:** PLUTUS-5
- **Location:** `Builtins.java:404-405` (`sliceByteString`: `startBI.longValue()`, `countBI.longValue()`)
- **Category:** consensus-correctness
- **Confidence:** low
- **Description:** `start`/`count` are read with `longValue()` (truncating). Because the subsequent clamps (`start<0→0`, `count<0→0`, `start>=len→empty`, `start+count>len→clamp`) neutralise most out-of-range values, the observable result is usually still the empty/clamped slice. But a start/count ≥ 2^63 that truncates to a *small in-range* positive value would return a non-empty slice where the canonical builtin would return empty (or error). Needs a cross-check against the upstream `sliceByteString` denotation for out-of-Int64 offsets to confirm parity; marking low pending that.
- **Impact:** Potential slice-result divergence on astronomically large offset/length. `start+count` on two `long`s could also overflow (wrap negative) and skip the clamp — though the `start>=bs.length` early return covers realistic sizes.
- **Recommendation:** Decide the canonical behaviour for out-of-Int64 slice args and enforce it explicitly (clamp on the BigInteger before narrowing, or fail closed via `intValueExact`/`longValueExact`), with a regression vector.

### [LOW] `Phase2Validator` uses the redeemer's *declared* exUnits as the eval ceiling without clamping to `maxTxExUnits`
- **ID:** PLUTUS-6
- **Location:** `ledger-conway/.../Phase2Validator.java:165` (`new ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem())`), consumed by `CekMachine.evaluateWithinBudget` (`CekMachine.java:311`)
- **Category:** resource-exhaustion
- **Confidence:** low
- **Description:** The CEK restricting ceiling is taken verbatim from the transaction's declared `exUnits`. If nothing upstream clamps declared exUnits to the protocol `maxTxExUnits`, an attacker can declare an arbitrarily large budget and force the evaluator to run for a correspondingly long time (a legitimately-terminating but very expensive script). The evaluator itself is faithfully honoring the ceiling; the DoS bound is the ceiling. This is properly phase-1's job (reject a tx whose declared exUnits exceed `maxTxExUnits`), so this is flagged as a boundary concern for the evaluator's safety, out of strict scope.
- **Impact:** Per-tx CPU/memory bounded only by declared exUnits, not by the network cap, if phase-1 does not clamp.
- **Recommendation:** Confirm phase-1 rejects `declaredExUnits > maxTxExUnits`; defensively, `Phase2Validator` could `min(declared, maxTxExUnits)` the ceiling so the evaluator can never be asked to spend past the network cap.

### [INFO] Builtins with no cost-model entry charge ZERO and still execute
- **ID:** PLUTUS-7
- **Location:** `BuiltinCostModel.java:84-93` (`cost` returns `ExBudget.ZERO` for a missing entry), dispatch `Builtins.java:71-217`
- **Category:** cost-model / logic-bug
- **Confidence:** low
- **Description:** `BuiltinCostModel.cost` returns `ExBudget.ZERO` for any builtin without a JSON entry, and `evalBuiltin` will still run the builtin's denotation. Today this is mitigated because (a) `UplcAst.BuiltinFunction.byIndex` rejects non-canonical/sentinel tags at decode (`UplcAst.java:456-462`, `UplcFlatDecoder.java:453`), and (b) variant-E is asserted to cover all canonical builtins. But it is fail-*open* by construction: if a future model file (or a deployed on-chain `cost_models` vector reconstructed via `CostModelFromFlat`) is missing an entry for a builtin that *is* reachable, that builtin runs uncharged — an under-charge/DoS. The prompt calls out exactly this class (a code path doing work not charged to the budget).
- **Impact:** Latent uncharged-work path if model coverage and the decodable-builtin set ever drift apart.
- **Recommendation:** Fail closed: a saturated builtin with no cost entry should abort evaluation (script error) rather than execute for free, at least in restricting/enforce mode. Add a build-time assertion that every `byIndex`-resolvable builtin has a cost entry in each deployed model.

### [INFO] `equalsData`/`serialiseData`/`unValueData` re-decode the same Data subtrees repeatedly (O(n·depth) work) — cost keyed on top-level node count only
- **ID:** PLUTUS-8
- **Location:** `BuiltinData.dataStructEquals` `BuiltinData.java:173-230`; `BuiltinCbor.canonicalizeData` `BuiltinCbor.java:952-990`; `ExMemory.dataSize`/`dataNodeCount` `ExMemory.java:165-225`
- **Category:** cost-model / resource-exhaustion
- **Confidence:** low
- **Description:** The structural `Data` operations decode a node, then for each child re-slice its CBOR bytes and recursively re-decode from scratch (`decodeCborList`/`decodeCborMap`/`decodeCborConstr` each re-parse). `ExMemory.dataSize`/`dataNodeCount` do the *same* full re-decode again just to size the argument. So a single `equalsData`/`serialiseData` on a Data value of depth d and n nodes does repeated re-parsing whose total work can be markedly super-linear in the encoded byte length, while the cost function is a `linear`/`node-count` measure computed once. Bounded by maxTxSize (Data ≤ tens of KB) and the `MAX_DATA_DEPTH` backstop, so not an unbounded bomb, but a possible constant-factor/complexity under-charge vs the reference machine's structural cost accounting.
- **Impact:** Modest CPU under-charge / amplification on deeply-nested Data; not a hard OOM.
- **Recommendation:** Confirm the measured spend for adversarial deep/wide Data matches the canonical evaluator within tolerance; if not, decode-once into a tree and share it between the size measure and the operation.

---

## Notes / things that looked OK

- **Budget charged before work (U-5):** `evalBuiltin` charges `addBuiltinCost` *before* `Builtins.evaluateBuiltin`
  (`CekMachine.java:778-789`), and the per-step machine cost is charged in `addTermCost` before the term reduces
  (`:388`). `BudgetExhausted` is re-thrown (not masked) at `:619-625`. Charge-then-execute ordering is correct — the
  large-integer / large-bytestring result builtins (`multiplyInteger` `multiplied_sizes`, `appendByteString`
  `added_sizes`, etc.) are bounded because the pre-charge is a function of input sizes that upper-bound the result size.
- **Native recursion is bounded (U-1/U-2/U-6):** flat decode and CEK eval run on the 128 MiB `DeepStack` worker with
  explicit `MAX_TERM_DEPTH` / `MAX_DATA_DEPTH` (100 000) and `MAX_FORCE_REENTRY_DEPTH` (10 000) caps that fail closed
  with a clean exception rather than a host-`-Xss`-dependent `StackOverflowError`. The CEK loop itself is iterative
  (explicit `ArrayList` continuation), and every frame push corresponds to a budget-charged term step.
- **de Bruijn is 1-based** end-to-end: `CekEnvironment.lookup` rejects index ≤ 0 and the flat decoder / lambda binder
  agree (`CekMachine.java:128-137`, `UplcFlatDecoder.java:212-220`).
- **Division/mod by zero** guarded in all of divide/quotient/remainder/mod (`Builtins.checkDivisionByZero`), and
  `expModInteger` rejects `mod <= 0`.
- **`integerToByteString`/`replicateByte`** cap width/count at 8192 and validate byte range; `sliceByteString` clamps
  negatives; array/list index builtins bounds-check.
- **ECDSA/Schnorr/Ed25519 failure semantics** look correct: malformed input → script error; well-formed non-verifying
  (incl. r==0/s==0) → boolean false; high-S rejected (`BuiltinCrypto.java:122-171`). Primitives come from vetted libs
  (rule-10 compliant).
- **BLS DST length** capped at 255 (`BuiltinBls.java:69,111`); MSM scalars bounded to the CIP-133 signed-4096-bit range.
  (Subgroup checks are delegated to `Bls12381.uncompress` in `crypto-ffi-sodium` — out of this scope; flagged for the
  crypto-FFM auditor to confirm `blst_p1_in_g1`/`p2_in_g2` are actually invoked on uncompress.)
- **`saturating Int64` cost arithmetic** (`CostingFun.Sat`) matches Plutus `SatInt` (clamps to ±(2^63-1), handles
  mul/add/sub overflow), so cost accumulation cannot silently wrap negative and defeat the ceiling.
- Non-scope but adjacent: whether the subgroup/point-validity checks and native-arena lifetimes in `Bls12381`,
  `SodiumVrf`, etc. are correct belongs to the crypto-ffi-sodium audit; whether phase-1 clamps declared exUnits belongs
  to the ledger audit (see PLUTUS-6).
