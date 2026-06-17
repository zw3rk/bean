---
type: Research
title: "UPLC/CEK evaluator — attack surface, resource runaway & test hardening"
---

# UPLC/CEK evaluator — attack surface, resource runaway & test hardening

> **Purpose.** The UPLC evaluator is *the* place attacker-controlled code runs on
> the node. Analyse bean's evaluator against CPU/memory-runaway and crash attacks;
> establish whether the **execution budget is enforced** and the **cost model is
> size-aware** (the two primary DoS defenses); and catalog the tests/fixtures we
> can port from the canonical Plutus and the alt-nodes to harden it.
>
> **Companion to** [phase-2.md](phase-2.md),
> [../test-fixtures/cross-client-test-inventory.md](../test-fixtures/cross-client-test-inventory.md),
> [../test-fixtures/adversarial-contracts.md](../test-fixtures/adversarial-contracts.md),
> and the network analysis [../ouroboros-network/network-resilience-and-hardening.md](../ouroboros-network/network-resilience-and-hardening.md).
>
> **Provenance.** Compiled 2026-06-10 from a 4-agent pass (rule 11) — bean's
> `plutus-uplc` (local), canonical `plutus` (local), alt-node evaluators (web,
> license-verified), and **PluC** (local) — plus a **direct read** of bean's
> `CostModel.java`, `ExBudget.java`, `CekMachine.java` to verify the central
> claims. All sources Apache-2.0 (Stretto MIT); PluC is our own zw3rk project.

---

## 1. Executive verdict

**Bean's UPLC evaluator has no defense against CPU/memory runaway today — verified
in the source.** Two independent defenses are both absent:

1. **Budget is tracked but never *enforced*.** `ExBudget` has only a saturating
   `add` — no `spend`/compare. `CekMachine.evaluate` accumulates cost and halts
   **only** on `Halted`/`Error`, **never** on budget exhaustion. A non-terminating
   or pathological script runs unbounded (bounded only by wall-clock/OS OOM).
2. **The cost model is a flat stub.** `CostModel` charges a constant `(1000,100)`
   per CEK step and `(10000,100)` per builtin; `addBuiltinCost(builtin, args)`
   **ignores `args`**. So size-dependent builtins (`multiplyInteger`,
   `appendByteString`, `replicateByte`, `integerToByteString`, `expModInteger`, …)
   cost the same whether the input is 1 byte or 1 GB — and several **allocate
   unbounded `byte[]`/`BigInteger`** with no hard cap.

Either alone is a node-DoS vector; both broken means a malicious validator script
can exhaust node CPU or memory at negligible "budget."

**Important context — this is latent, not a live mainnet vuln *yet*.** Plutus
phase-2 is bean's **M5** milestone; per [CLAUDE.md], M2/M3 treat Plutus scripts as
*deferred-authorized* (collateral-on-failure handled; only native scripts are
evaluated). So the evaluator is not yet the production phase-2 gate. **But these
defenses are mandatory *before* bean enforces Plutus phase-2** — this is the #1
security item for M5, not an afterthought.

**The fix is well-understood and corroborated by five independent evaluators**
(canonical Plutus, Scalus, aiken `uplc`, Dugite, and our PluC): a *restricting*
budget that halts on exhaustion + a size-aware cost model from the official JSON +
decoder/builtin hard caps. Good news: bean's CEK machine is already **iterative**
(explicit heap stack), so it is *not* vulnerable to Java-stack-overflow from deep
`force`/`delay`/`apply` chains during evaluation — the gap is budgeting and the
(recursive) flat decoder, not the machine spine.

---

## 2. Bean's evaluator reality (verified — quoted)

| Component | File | Finding |
|---|---|---|
| `ExBudget` | `plutus-uplc/.../ExBudget.java` | `record(long cpu, long memory)` with **only** `add` (saturating). No `spend`, no limit, no comparison. |
| `CostModel` | `…/CostModel.java` | per-step flat `(1000,100)` for all 10 node kinds; **`DEFAULT_BUILTIN_OP_COST = (10000,100)`** for *every* builtin; `addBuiltinCost(b, args)` body is `budget = budget.add(DEFAULT_BUILTIN_OP_COST)` — **`args` unused**. Comment: *"placeholder until M5.3 proper cost models."* |
| `CekMachine` | `…/CekMachine.java` | iterative `while(true)` over an explicit `List<CekFrame>` stack (✅ no eval stack-overflow). Calls `costModel.addTermCost`/`addBuiltinCost` but the loop transitions only `Computing→Returning→Halted/Error` — **no budget check anywhere**. `evaluateWithBudget` returns the tally; nothing enforces it. |
| `UplcFlatDecoder` | `…/UplcFlatDecoder.java` | **recursive** `decodeTerm` (Apply/Force/Delay/Constr) with **no depth cap**; `decodeTermList`/list/Constr counts unbounded; constant sizes (`bytestring`, `Data` CBOR, list count) read as `long` then `(int)`-cast into `new byte[…]` — no size cap, truncation/overflow risk. (The audit fixed a truncated-constr NPE → it now throws.) |
| `Builtins` | `…/Builtins.java` | unbounded allocators: `replicateByte`, `integerToByteString`, `appendByteString`, `consByteString`, `shiftByteString` (`new byte[…]` from a script-controlled size); unbounded `BigInteger`: `multiplyInteger`, `expModInteger` (`modPow`), `byteStringToInteger`, `addInteger`. `Data` ops (`equalsData`/`serialiseData`/`chooseData`) traverse script-controlled CBOR with no depth bound. |
| Tests | `…/test/**` | `ConformanceTest(s)` loads the `.uplc`/`.uplc.expected`/`.uplc.budget.expected` triple but only asserts `budget.cpu() ≥ 0` and **`Long.parseLong`s the budget unconditionally** (so it can't consume the `evaluation failure` sentinel). No out-of-budget / size-bomb / malformed-flat / depth-bomb tests. |
| `Phase2Validator` / `ProtocolParams` | `ledger-conway/…` | `Result` returns `budgetUsed` but it is **not** checked against any limit; `ProtocolParams` has no `maxTxExUnits`/`maxBlockExUnits` fields. |

---

## 3. Attack taxonomy → Plutus defense (verified constants) → bean status

| Attack | Canonical Plutus defense | Bean |
|---|---|---|
| **Non-termination / CPU runaway** | `RestrictingSt` spender subtracts per step+builtin and **throws `CekOutOfExError` when CPU or MEM < 0** (`Cek/ExBudgetMode.hs`) | ❌ accumulates, never halts |
| **Size-dependent builtin under-costing** (memory/CPU bomb) | size-aware cost: `ExMemoryUsage` (Integer `⌈log2│n│/64⌉+1` words; ByteString `⌈len/8⌉`; Data `4 + Σchildren`) × per-builtin slope (`max_size`/`added_sizes`/`multiplied_sizes`/`linear_in_x`…) | ❌ flat `(10000,100)`, `args` ignored |
| `integerToByteString` memory bomb | hard cap **536870912** (512 MiB) + temp **10240**-byte cap (`Builtin/Convert.hs`); conformance negative `max-width-input-too-big` (2^65536 → *evaluation failure*) | ❌ `new byte[width]`, no cap |
| `replicateByte` memory bomb | conformance negative `replicateByte 8193 → evaluation failure`; cost `LinearInX` | ❌ `new byte[count]`, no cap |
| `expModInteger` CPU bomb | conformance negatives `mod-zero`/`mod-neg → failure`; `ExpModCost` | ❌ `BigInteger.modPow`, unbounded |
| BigInteger growth (`multiply`/`add`) | memory charged `⌈log2/64⌉` words → budget halts it | ❌ flat |
| Flat-decoder depth bomb / OOM | tag-based flat (bounded structure); Dugite uses explicit `FLAT_MAX_DEPTH=4096` | ❌ recursive, no cap |
| `Data` nesting depth | 4 words/node charged; Dugite caps PlutusData decode depth at **256** | ❌ unbounded CBOR walk |
| Deep `force`/`delay`/`apply` → stack overflow | heap continuation stack | ✅ **bean CEK is iterative** (good) — but decoder is recursive ❌ |
| Malformed / truncated flat | decoder errors out | ⚠️ throws now (audit fix); no fuzz coverage |

---

## 4. The fix — minimal defenses bean must add (priority)

Corroborated across Plutus + Scalus + aiken + Dugite + PluC:

1. **Budget enforcement.** Give `ExBudget` a `spend(cost)` that subtracts from a
   *remaining* budget and throws `OutOfBudget` when `cpu < 0 || mem < 0`. Adopt the
   **spender split** (Scalus/Plutus): a `Restricting` spender (enforces) vs a
   `Counting` spender (tally-only, for conformance budget output). Wire the starting
   budget from the **redeemer `ExUnits`** and enforce the protocol-param
   `maxTxExUnits`/`maxBlockExUnits` in `Phase2Validator`/`ledger-conway`.
2. **Size-aware cost model.** Load `builtinCostModel.json` + `cekMachineCosts.json`
   (V1/V2/V3); implement `ExMemoryUsage` (Integer/ByteString/Data) + the
   costing-function model types; charge per-step + per-builtin-by-size. Replace the
   flat stub.
3. **Builtin hard caps** (defense-in-depth, independent of costing):
   `integerToByteString` width cap, and reject obviously-bomb sizes for
   `replicateByte`/shifts/`appendByteString` before allocating.
4. **Decoder caps:** flat term-depth cap, `Data` depth cap, list/Constr count caps,
   constant-size caps, reject `length > 2^31`.
5. **Tests** — §5.

---

## 5. Test/fixture port plan (incl. reuse from other nodes)

**Tier 1 — directly portable DATA (Apache-2.0):**
1. **IntersectMBO/plutus `plutus-conformance/.../uplc/evaluation/`** — **999 cases /
   4132 files**, each with `.uplc.expected` *and* `.uplc.budget.expected`, including
   the **size-bomb negatives**: `replicateByte 8193`, `integerToByteString` `2^65536`,
   `expModInteger` `mod-zero`/`mod-neg`, plus shift/multiply/append groups. This is
   simultaneously the **budget-parity oracle** and the **adversarial corpus**. Bean
   already has a harness — the **one change** is to detect the `evaluation failure`
   sentinel before `Long.parseLong` (assert a thrown error / out-of-budget instead of
   crashing the parser). Highest ROI of everything in this doc.
2. **IntersectMBO/plutus cost-model JSON** (`plutus-core/cost-model/data/*.json`,
   V1/V2/V3) → replaces bean's flat `CostModel`; the ex-units parity source. (Also
   Dugite's `mainnet_plutus_v3_costmodel.json` as a deployed cross-check.)
3. **HarmonicLabs/plutus-machine `src/__tests__/bench/*.flat`** — **80 real-dApp**
   flat programs (auction, stablecoin, uniswap, escrow…) → load via bean's
   `UplcFlatDecoder`, run under a fixed budget, assert termination-within-budget. A
   realistic CPU/mem stress corpus (Apache-2.0).
4. **Real end-to-end phase-2 scenarios:** amaru `tests/data/phase-two/mainnet/74558bb6/*.cbor`
   + `amaru-plutus/.../script-context-fixtures.json`; Dugite `tests/fixtures/phase2_onchain/tx{0,1,6}.json`
   (tx + resolved inputs + cost models + declared `maxExCpu/Mem`) → `ledger-conway`
   phase-2 budget ITs. (Self-derived expecteds → cross-check vs the live cardano-node
   oracle bean already runs.)

**Tier 2 — re-author (designs/scenarios, not bytes):**
5. **Enforcement refactor:** Scalus `RestrictingBudgetSpender`/`CountingBudgetSpender`
   split + aiken `spend_budget → OutOfExError` + Dugite `SLIPPAGE=200` step-batching →
   bean's `ExBudget.spend` + enforcing spender in `CekMachine`. (The core fix; all
   Apache-2.0/MIT, re-authored in Java.)
6. **Caps as JUnit constants** from Dugite `DESIGN.md`: `FLAT_MAX_DEPTH=4096`,
   PlutusData depth `256`, kontinuation depth `4096`, `bigint_to_bounded ≤ min(64 KiB,
   mem/8)`, length-header clamps → bean depth/size-bomb tests.
7. **Fuzz → jqwik properties** from Dugite's `fuzz/` methodology
   (`*_program_decode`, `plutus_data_decode`, `cbor_skip_value_depth`,
   `plutus_bignum`): "decoder never throws unchecked / never OOMs on ≤N-byte arbitrary
   input," "flat round-trips," "bignum > 8 bytes errors."
8. **Regression tests** from Dugite's Bug A–H catalog (Bug H = the 256→4096 depth fix)
   → cleanroom bean regressions; and the conformance negatives as rule-9 cases.

**Local differential oracle — PluC** (`~/Projects/zw3rk/pluc-claude-code`, Apache-2.0,
our own): a C UPLC evaluator with an **enforced PlutusV3 cost model + budget**, 100%
conformance, used **out-of-process** (no FFI). Contract: `pluc script.{uplc,flat}` →
result on **stdout**, budget `({cpu: X | mem: Y})` on **stderr**. Bean can diff **both
result AND budget** against PluC locally — a budget-parity oracle complementing the
canonical `.budget.expected`. PluC also bundles the conformance corpus and a multi-VM
comparison harness (Haskell/Rust/Go/Python/C++). *(PluC lacks a root `LICENSE` file
though its README states Apache-2.0; since it's our project and used as an oracle (not
vendored), low risk — add the `LICENSE` file when convenient.)*

**Vibe-coded caveat:** Dugite/Stretto *expected* budgets are self-derived — use them
for threat IDs, caps, and harness design; take **expected budgets only from
IntersectMBO/plutus or PluC**.

---

## 6. License compliance

| Source | License | Use |
|---|---|---|
| IntersectMBO/plutus (corpus + cost JSON) | Apache-2.0 | **vendor** (the oracle) |
| HarmonicLabs/plutus-machine, uplc | Apache-2.0 | vendor `.flat` corpus |
| aiken-lang/aiken `uplc` | Apache-2.0 | design reference |
| scalus | Apache-2.0 | design reference (JVM sibling) |
| pragma-org/amaru, uplc | Apache-2.0 | vendor phase-2 fixtures |
| michaeljfazio/dugite | Apache-2.0 | caps + fuzz methodology (expecteds secondary) |
| **PluC** (zw3rk) | Apache-2.0 (README; **no LICENSE file** — add one) | local oracle (not vendored) |

All vendored fixtures must be logged in [../test-fixtures/SOURCES.md](../test-fixtures/SOURCES.md)
with the pinned upstream SHA + attribution; preserve upstream `NOTICE`/copyright.

---

## 7. Prioritized hardening + test queue

1. **Budget enforcement** — `ExBudget.spend` + a `Restricting` spender that halts on
   exhaustion. *The* critical fix.
2. **Wire the starting budget** from redeemer `ExUnits` + protocol-param
   `maxTx/BlockExUnits`; `Phase2Validator` enforces per-tx and per-block caps.
3. **Size-aware cost model** from the official JSON (`ExMemoryUsage` + costing
   functions); retire the flat stub.
4. **Builtin hard caps + decoder caps** (depth/size/count; `integerToByteString` width).
5. **Wire the plutus-conformance corpus** — fix the `evaluation failure` sentinel; one
   move gets budget parity **and** the size-bomb negatives into `make`.
6. **PluC differential-oracle harness** (out-of-process result+budget diff) in the nix
   shell.
7. **jqwik fuzz properties** (decoder/bignum, from Dugite methodology) + the 80-program
   `.flat` budget-stress corpus.
8. **Regression tests** from the Dugite Bug catalog + conformance negatives (rule 9).

## 8. Corrections & confirmations

- **Confirmed by direct read:** flat `CostModel` `(1000,100)`/`(10000,100)` with
  `args` ignored; `ExBudget` add-only; `CekMachine` never halts on budget; CEK loop is
  iterative (no eval stack-overflow); the flat **decoder** is recursive + unbounded.
- **Resolved an agent discrepancy:** there are **no** `FAST/MEDIUM/EXPENSIVE` cost
  buckets — it is a single flat `DEFAULT_BUILTIN_OP_COST`. (One sub-agent mis-described
  this; the file is authoritative.)
- **Scope:** Plutus phase-2 is bean's **M5** (deferred today), so this is a latent gap,
  **not** a live mainnet vulnerability — but it is the mandatory #1 M5 hardening item
  before bean enforces phase-2.
- **OPEN:** PluC reports 770/770 conformance in its README but ships ~2476 corpus files
  (≈999 cases) — version drift; immaterial to its oracle value. Add a `LICENSE` file to
  PluC before treating it as anything more than an out-of-process oracle.
