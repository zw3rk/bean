---
type: Research
title: "UPLC engine attack surface — DoS / robustness hardening + fuzzer"
status: implemented
---

# UPLC engine attack surface — DoS / robustness hardening + fuzzer

> Multi-agent research (4 passes — 2 published-vector, 2 code-mapping — reconciled + the
> high-value findings re-verified directly in source). Goal: break bean's UPLC (Untyped
> Plutus Core) phase-2 evaluator (`plutus-uplc`), then harden it and build a fuzzer.
> **Premise:** value/budget *correctness* is already very strong (999/999 conformance +
> differential vs canonical `uplc` and PluC, asserting result **and** CPU+memory). The
> unhardened axis is **adversarial / DoS / determinism** — and for a Turing-complete
> evaluator the ExUnits budget is the *only* termination guarantee, so any uncharged step,
> pre-budget crash, or undercharged builtin is exploitable.

---

## 1. bean's verified posture (what is already solid)

- **CEK core is iterative** — `CekMachine.run()`/`step()` is a `while` loop over `CekState`
  with an explicit heap `ArrayList<CekFrame>` continuation stack (the canonical CEK design).
  Deep application/lambda nesting consumes *budgeted heap*, not native frames → no
  StackOverflow **in the evaluator core**.
- **Every CEK step is charged** before it reduces (`CostModel.addTermCost` per `Computing`
  step); the **"duplicate uncharged stepper" HIGH finding is fixed** (`f70a5261` —
  `forceToConst` now threads `costModel` through `run()`; `Regression_cek_forced_subeval_charges_budget`).
- **Budget is saturating** `(long cpu, long memory)` (`ExBudget.addSaturating` → `Long.MAX_VALUE`),
  matching Plutus `SatInt` — no overflow/negative bypass. Values use `BigInteger`.
- **Crypto builtins are length-gated + canonical**: Ed25519 32/64; ECDSA low-S + r,s range;
  Schnorr BIP340; **BLS does the explicit `blst_p1_in_g1`/`p2_in_g2` subgroup check after
  uncompress** (`Bls12381.java:142/185/316/421`) → **not** vulnerable to the blst
  subgroup-skip class (CVE-2023-2003). `integerToByteString`/`replicateByte` capped at the
  correct deployed **8192** (`Bitwise.hs`'s `maximumOutputLength`, *not* CIP-0121's 2²⁹−1).
  div/mod-by-zero, `indexByteString` OOB, and the chunked-bytestring length are bounded.

---

## 2. Attack-vector catalogue (published precedents → UPLC CEK meaning)

Ranked by leverage. Precedents are `[V]`erified on the cited source; the bean mapping is the
hardening target.

1. **Flat-decoder robustness / builtin-tag desync — most likely to actually bite.** The
   decoder runs *before* the budget. Vectors: deeply-nested terms (depth bomb), unbounded
   length/count (CWE-789 allocate-from-untrusted-length), out-of-range/unavailable builtin
   tags, over-long naturals, **trailing bytes** (ledger `RemainderError`, V2+), non-closed
   bodies (free vars), constr tag ≥ 2⁶⁴, the 64-byte on-wire constant limit, per-PV
   builtin/constant-type **availability**. Precedents: cbor2 depth bomb
   (GHSA-3c37-wwvx-h642), protobuf `Any` recursion-limit bypass (#25071), Netty
   decompression CVEs. bean's "unknown term tag" cascade is the canonical desync symptom.
2. **Uncharged / undercharged step or builtin → in-budget unbounded execution.** UPLC is
   Turing-complete (Ω, Y); the meter is the sole bound. Any step that does work without
   charging, or a builtin whose cost mis-scales (units error / wrong degree), runs unbounded
   *within* its declared budget. Precedents: Solana `big_mod_exp` bits-vs-bytes ~64×
   undercharge (CertiK); Ethereum Shanghai/EIP-150/1884/2929 repricings (flat-priced
   O(n)-touching opcodes). cardano-node charges every `StepKind`; overshoot is bounded by
   `slippage=200 × step_cost`; builtins charged individually.
3. **Memory OOM via under-metered / allocate-then-charge builtins.** Memory cost must be
   proportional to *output* size and charged *before* allocation. Precedents: EVM memory gas
   (charge-then-allocate, super-linear); Solana sBPF "metering after the call" (Zellic).
   Targets: bignum growth (`multiplyInteger`/`expModInteger`), `appendByteString`/`consByteString`,
   `serialiseData`, list growth. Integer ExMemory = word count, ByteString = ⌈len/8⌉ words,
   Data = 4/node (all `[V]` from `ExMemoryUsage.hs`).
4. **Crypto-builtin malformed input / BLS subgroup.** Must `error` (script failure), never
   crash/non-determinism. BLS subgroup check is *separate* from uncompress (blst won't do it;
   CVE-2023-2003). ECDSA reject high-S. bean already does these (§1) — fuzz to confirm.
5. **Stack overflow as a consensus + crash surface.** SOE depends on `-Xss`/JIT/platform →
   node A rejects, node B accepts = split. Through an FFM crypto downcall the red-zone SOE is
   an **uncatchable JVM crash**. The accept/reject boundary must be an explicit protocol cap,
   never the host stack.
6. **Budget integer overflow** — must saturate, not wrap (bean does). **Determinism** — no
   float, no hash-iteration-order, no locale-default case folding in any consensus-observable
   path; bignum not `long`.

---

## 3. Confirmed findings in bean (verified in source)

### HIGH
- **U-1 — Flat decoder recursion → StackOverflowError (pre-budget crash).**
  `UplcFlatDecoder.decodeTerm` (recurses for Delay/Lambda/Apply/Force/Constr/Case, lines
  143-173, 365) and `parseConstType` (234-241) have **no depth cap**. A small (<100 KB)
  flat script of nested `Force`/`Delay` overflows the JVM native stack *at decode time,
  before the budget exists* — an uncatchable `Error` (or a JVM crash through FFM frames), and
  `-Xss`-dependent ⇒ consensus divergence. Analogue of the CBOR-DEPTH fix we already shipped
  for tx decoding (made iterative + a 65536 backstop).
- **U-2 — `Data` recursion → StackOverflowError.** `Builtins.canonicalizeData` (728, recurses
  735/747-748/755), `decodeCborConstr/Map/List`, and `dataListEquals` recurse with no depth
  cap → `serialiseData`/`equalsData`/`unConstrData`/`equalsData` on a deeply-nested `Data`
  (from a redeemer/datum, or built at runtime via repeated `constrData`) crashes phase-2.
- **U-3 — Non-canonical builtins reachable + ZERO-cost (DoS + consensus divergence).** Five
  BLS aggregate ops — `bls12_381_{G1,G2}_add_aggregate`, `{G1,G2,GG}_verify_aggregate` — are
  in the enum (`UplcAst.java:403-407`, indices **200-204**), flat-decodable (`BUILTIN_INDEX`),
  and dispatched/executed (`Builtins.java:173-177`), yet have **no cost entry → `ExBudget.ZERO`**
  (`BuiltinCostModel.java:77-83`). The enum comment itself says they are "**not** canonical
  `DefaultFun` members." So a flat script invoking index 200-204 runs expensive BLS pairings at
  **zero budget** (DoS), and cardano-node *rejects* those indices (per-PV builtin-availability)
  ⇒ bean accepts/runs scripts the node rejects. Fix: reject builtin indices not available in
  the protocol version at decode (and/or make these unreachable); never ZERO-cost-execute.

### MEDIUM
- **U-4 — No trailing-bytes (`RemainderError`) check.** `UplcFlatDecoder.decode` (54-59)
  never asserts all input consumed ⇒ bean accepts trailing bytes the ledger rejects on V2+
  scripts (a decode-leniency divergence).
- **U-5 — Allocate-then-charge in `evalBuiltin`.** `CekMachine` (~681-694) runs
  `Builtins.evaluateBuiltin` (allocates the result) **before** `costModel.addBuiltinCost`.
  Bounded in production (ExMemory caps total at tens of MB), but unbounded in **counting
  mode** (no ceiling — the test/diagnostic path) and the wrong order vs the reference. Fix:
  compute output size, charge, *then* allocate for the size-growing builtins.
- **U-6 — `forceToConst` native re-recursion.** Now correctly *charged* (U the dup-stepper
  fix), but it still **re-enters `run()` on the native stack**; a crafted chain of nested
  forced thunks (each builtin arg a `Delay` forcing another) recurses → potential SO. Lower
  reachability than U-1/U-2 but a residual native-stack surface; bound the re-entry depth.
- **U-7 — `readNatural` unbounded + silent `longValue()` truncation.** No cap on the 7-bit
  chunk count (a small CPU-DoS building a huge `BigInteger`), and `readNaturalLong()`
  silently truncates for the constr tag / de-Bruijn index / builtin index — a determinism
  hazard if bean and the reference disagree on an over-long natural. Fail-closed instead.
- **U-8 — No backstop beyond the budget + footguns.** No step-cap/wall-clock; a no-budget
  `evaluate()` public API and an unbounded counting mode exist. Defense-in-depth: a generous
  step-count/alloc backstop, and never run untrusted input through the no-budget path.

### Lower / to-confirm
- Free/out-of-range de-Bruijn is rejected at *eval* (`CekEnvironment.lookup` returns null →
  must error cleanly), not at decode (spec wants a closed-term check). Confirm the `Var` step
  errors (not NPE) and consider a decode-time closed-term check.
- Confirm `blst` rev ≥ 0.3.11 (belt-and-braces; bean's explicit subgroup check already
  mitigates CVE-2023-2003 regardless).

---

## 4. UPLC fuzzer architecture (extend the existing seam)

bean already has `plutus-uplc/src/propertyTest/UplcDifferentialProperties.java` (jqwik,
differential vs PluC on result + CPU + memory) over a deliberately **safe subset** (closed,
total, integer-only, shallow). Extend it toward the adversarial axis rather than rebuild.

1. **Generative well-scoped/saturated UPLC-AST generator** (Pałka–Claessen recipe): recursive
   size-budgeted `Arbitrary<UplcAst.Term>` over the full sealed `Term` hierarchy, every
   de-Bruijn index resolving (bean is **1-based**), builtins force/arity-correct — so terms
   reach deep CEK reduction, not just decode errors. Deliberately include the amplifying
   builtins the safe subset excludes (`multiplyInteger`, `appendByteString`, `consByteString`,
   `integerToByteString`, `serialiseData`, `equalsData`) at **adversarial max sizes**.
2. **Flat-bytes mutator** — encode generated terms to flat wire bytes (fuzz `UplcFlatDecoder`)
   + a raw-bytes mutation/garbage layer for malformed/truncated/deep-nesting/huge-natural
   decode cases (surfaces U-1/U-4/U-7).
3. **Differential oracle** — extend off the safe subset; compare result + CPU + memory ExUnits
   vs canonical `uplc` (and PluC). The EVMFuzz/Csmith "disagreement = bug" template; generate
   only within the deterministic spec fragment.
4. **Invariant (reference-free) checks** — per the list below; this is where the DoS bugs
   surface without an oracle.
5. **Engines** — jqwik (structural shrinking, free) for the in-process oracle; optionally
   Jazzer `@FuzzTest` whose crash classes (uncaught exception, **OutOfMemoryError**,
   **StackOverflowError**, timeout) are *exactly* the UPLC bug signatures, with fork-mode +
   per-input timeout.
6. **Seeds** — the 999 conformance cases + the ~90-520 real on-chain scripts (`make
   onchain-diff`) + captured redeemers; structural (not byte-level) shrinking.

**Invariants the fuzzer asserts** (for every generated/mutated input):
1. **No host crash** — returns value / clean `Error` / clean `BudgetExhausted`; never
   `StackOverflowError`, `OutOfMemoryError`, or timeout.
2. **Decode safety** — `flatDecode(adversarial)` decodes or throws a bounded, deterministic
   exception; never SO or huge pre-allocation.
3. **Monotonic budget drain** — every CEK step strictly decreases remaining CPU; `mem` never
   increases.
4. **Charge-before-allocate** — budget for a size-growing builtin is debited before the result
   is materialized (targets U-5).
5. **Output-proportional cost**, **asymptotic parity** (bean's Java cost matches the declared
   degree on max inputs — the re-implementation-skew check).
6. **Differential agreement** — same term ⇒ identical result + CPU + memory vs `uplc`/PluC.
7. **Determinism** — identical across runs/JVMs/platforms; no hash-order/locale/FP/time/RNG.

---

## 5. Proposed plan (mirrors the tx-fuzzer arc)

TDD throughout; each fix → a `Regression_*`; differential/conformance must stay 999/999.

- **P-U1 — Decoder depth caps (U-1, U-2, U-7) + closed-decode (U-4). ✅ DONE.** A shared
  `termDepth` counter on the flat reader (`enterTerm`/`exitTerm`, `MAX_TERM_DEPTH = 100_000`)
  + a `MAX_DATA_DEPTH` cap on `canonicalizeData`/`dataStructEquals`; flat decode + eval run on
  a 128 MiB depth-safe worker (`DeepStack`) so the explicit cap — not host `-Xss` — is the
  boundary, fail-closed. `readNaturalLong` rejects `bitLength > 63` (no silent truncation);
  `requireEndAfterFiller` asserts all-input-consumed. Tests: `FlatDecoderDepthTest`,
  `AdversarialInputTest.serialiseOfDeepDataDoesNotStackOverflow`. *(O(depth²)
  `canonicalizeData` skew noted in P-U3 — backstop only, unreachable within tx/budget limits.)*
- **P-U2 — Reject non-canonical / unavailable builtins (U-3). ✅ DONE.** The five sentinel
  `*_AGGREGATE` BLS builtins (index ≥ 200) no longer resolve from a wire/flat builtin index
  (`buildByIndex` skips `index >= FIRST_NON_CANONICAL_INDEX = 200`; `byIndex` throws), and the
  flat decoder validates the builtin index at decode (`decodeBuiltinIndex`), closing the
  zero-cost DoS + the divergence. `Regression_uplc_noncanonical_builtin` (byIndex 200-204
  throw; canonical 0/51/92/100 resolve; a flat script with tag 200 fails to decode).
- **P-U3 — Charge-before-allocate (U-5) + counting-mode/no-budget hardening (U-8). ✅ DONE.**
  `evalBuiltin` now charges (`addBuiltinCost`) *before* `Builtins.evaluateBuiltin`, so a
  builtin whose result would exceed the budget throws before materializing it — matching the
  reference's charge-then-execute order (conformance 999/999 confirms the total is unchanged).
  The no-budget `evaluate()` and counting-mode `evaluateWithBudget()` are now documented
  trusted-input-only (no termination bound). No step-cap backstop: it would wrongly bound
  legitimate counting-mode runs and every step is already charged.
- **P-U4 — The UPLC fuzzer module/suite (§4). ✅ DONE.** `UplcFuzzProperties` (jqwik,
  always-on, reference-free) asserts invariants 1–5/7: no host crash, decode safety on
  valid-then-mutated + raw-garbage flat bytes, determinism, flat round-trip (encode∘decode
  preserves result + ex-units), and charge-before-allocate (a doubling `appendByteString`
  chain fails closed with `BudgetExhausted`, not OOM). The type-directed generator
  (INT/BYTES/BOOL) includes the amplifying builtins the differential's safe subset excludes,
  at occasionally-adversarial sizes. The differential oracle (invariant 6) stays in
  `UplcDifferentialProperties` / `make onchain-diff`. `make uplc-fuzz` runs the suite. The
  charge-before-allocate probe surfaced + fixed a latent bug: a builtin-cost `BudgetExhausted`
  was swallowed by `applyFunToArg`'s `catch (RuntimeException)` and rewrapped as a generic
  `CekException`, contradicting its documented "propagates out of the CEK loop" contract; it
  now re-throws ahead of the catch-all (regression
  `Regression_uplc_builtin_budget_overrun_propagates`).
- **P-U5 — `forceToConst` de-recursion (U-6) + closed-term/de-Bruijn confirm. ✅ DONE.** A
  re-entry depth is threaded through `run/step/handleReturn/applyFunToArg/evalBuiltin/
  forceToConst` (incremented only at the single `forceToConst→run` re-entry) and fails closed
  past `MAX_FORCE_REENTRY_DEPTH = 10_000` — bounding the one native-stack recursion in eval
  independent of host `-Xss`. The `Var` step already errors cleanly on free/out-of-range de
  Bruijn (`lookup→null→Error`, no NPE). Tests in `AdversarialInputTest`
  (`deeplyNestedForceToConstFailsClosedNotStackOverflow`,
  `moderatelyDeepForceToConstChainEvaluates`, `freeOrOutOfRangeDeBruijnVarErrorsCleanly`).

---

## 6. Sources & caveats

Published: Plutus `Cek/Internal.hs` (slippage 200), `ExMemoryUsage.hs` (size metrics +
consensus-immutability warning), `Bitwise.hs` (8192 cap), `SerialisedScript.hs` (decoder
hardening: RemainderError, builtin/constant availability, 64-byte constant limit, constr-tag
bound), CIP-49 (secp256k1 error-vs-False), CIP-381/133 + blst README + **CVE-2023-2003**
(BLS subgroup), CIP-109 (expModInteger), spec Appendix C / `flat-serialisation.tex` /
`data-cbor.tex`. Precedents: Ethereum EIP-150/1884/2929/3336, Solana big_mod_exp (CertiK) +
sBPF (Zellic), Wasmtime/eWASM metering, cbor2/protobuf/Netty decoder CVEs, Pałka–Claessen
(well-typed lambda gen), Zest/JQF/Jazzer, EVMFuzz/Csmith/EMI.

Caveats: **no public Plutus CVE** for phase-2 (core-evaluator audit by VacuumLabs is funded,
no report yet) — this checklist is from spec + source + the Aiken cross-impl divergence
ledger, not a published vuln list. U-5 is bounded in production by ExMemory (the real
exposure is counting mode + ordering hygiene). U-3's on-chain reachability is gated by the
node rejecting those indices, but bean's mempool (phase-2 enforce) and the divergence are
real. Re-verify the exact deployed `integerToByteString` cap against the live cost model
before relying on a specific number (bean uses 8192, which matches `Bitwise.hs`).
