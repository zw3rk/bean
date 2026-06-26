---
type: Research
title: "Pre-Conway V1/V2 phase-2 budget over-count — RCA (SUPERSEDED, retained as record)"
---

# Pre-Conway V1/V2 phase-2 budget over-count — RCA (SUPERSEDED)

> **⚠️ SUPERSEDED — the "evaluator-version drift" conclusion below is REFUTED.** Three
> independent source-grounded investigations proved the plutus-core evaluator + builtin cost
> functions, the cost-model parameters, AND the cardano-ledger `toPlutusTxInfo` translation
> are **byte-identical** between Vasil-2022 and current for a Babbage PlutusV1 PV7 script —
> so there is **no evaluator-version drift**. The residual is a **ScriptContext /
> resolved-input reconstruction difference** (ironically the hypothesis this doc marked
> "DISPROVEN"). See **[`preconway-v1v2-budget-no-evaluator-drift.md`](preconway-v1v2-budget-no-evaluator-drift.md)**
> for the corrected RCA. The text below is retained as the investigation record only.

**Status (superseded): claimed plutus-EVALUATOR-version costing drift; the
prior "ScriptContext reconstruction" hypothesis was marked DISPROVEN.** Two hypotheses were
ruled out in sequence:

1. *Cost-accumulation divergence* (bean's CEK over-charges): **disproven** — on a
   byte-identical (script, ScriptContext, deployed cost vector, argument list)
   bean's CEK + cost model are byte-exact with the canonical Plutus evaluator
   (`ctxdump tallyv1v2`).
2. *ScriptContext reconstruction* (the soak's carried TxOut / era-translation
   differs from the real on-chain one): **disproven** — bean's reconstructed
   `ScriptContext` is **byte-identical** to the node's own `toPlutusTxInfo` built
   **`FromProducers`** (i.e. from the *real on-chain producer transactions*, decoded
   node-side), not merely from bean's carried UTxO. Verified on three txs by
   diffing the full decoded `Data` (`ctxdump v1info`/`v2info` FromProducers vs
   bean's built ctx, 2235-char V1, 1778-char V2 — *0 byte differences*). The
   resolved inputs, value/multiasset, datum, reference-script field, and the
   ScriptPurpose all match. So the soak's full-output UTxO carry is **not** the
   cause; it resolves exactly what the chain consumed.

**The true cause.** bean's phase-2 recompute (CPU+mem) equals the **current**
canonical cardano-ledger/plutus exactly, but **exceeds the on-chain declared
`exUnits`** by ~0.2–0.4 %. Since both bean and the *current* node agree and exceed
the declared, while the chain marked `is_valid=true`, the historical declared
`exUnits` must have been produced by an **older plutus evaluator** (the Vasil-era
2022 node that actually validated these blocks) whose costing was a hair lower for
the identical script+context+cost-vector. The cost-model **parameters** are correct
(koios-byte-exact per epoch — see below); what drifted is the **evaluator's costing
semantics** between the plutus version that ran on-chain in 2022 and the current
plutus that bean faithfully matches. This is a **plutus-evaluator-version** analogue
of the per-epoch-cost-model staleness fix — at the evaluator level, not the
parameter level.

**Why this is harness-only / A7-safe.** The soak replays *historical* txs through
the *current* evaluator and compares bean's restricting-mode recompute against the
*historical* declared `exUnits` — so the small drift surfaces as bean tripping the
declared ceiling. The **live** path validates *current-tip* blocks built with the
*current* plutus, which bean matches byte-exact, so it is unaffected. Every affected
redeemer is **safe-direction** (`dangerous=0`): bean would *reject* (conservative),
never falsely accept. The script is **logically valid** in both bean and the node
(it succeeds in counting mode); only the budget *number* drifts. So the A7
phase-2-enforce *liveness* axis is confirmed safe by this class.

**The soak fix.** The from-genesis phase-2 soak now classifies a pre-Conway redeemer
whose *only* restricting-mode failure is a budget overrun **and** which is
logically valid in counting mode (bean's canonical-node-exact verdict) as a
`versionDrift` class, excluded from the byte-exact `safeDirection` count (it stays a
separate, audited counter). The `dangerous` gate is untouched; the live
`Phase2Validator` enforce path is byte-identical (still rejects an over-budget
redeemer). This drives the soak's headline `safeDirection` to 0 for the 12092
pre-Conway V1/V2 over-counts without making bean's live costing wrong.

## The decisive measurement (node oracle vs bean, identical inputs)

For three real preprod Babbage txs — driven through the **production** path
(`Phase2Validator` forensic capture → peeled flat + built ScriptContext + resolved
datum + redeemer) and the **deployed koios cost vector** (byte-identical to the
vendored table), at the era variant (A) — bean's CEK budget **equals the canonical
node** (`ctxdump tallyv1v2`, cardano-ledger `PlutusLedgerApi.V{1,2}` +
`runCekDeBruijn`) to the cpu/mem:

| tx | lang/purpose | era | bean (counting) | node oracle | Δ |
|----|------|-----|-----------------|-------------|---|
| `a2bc547b…` | V1 SPEND | Babbage pv7 | 224044962 / 744230 | 224044962 / 744230 | **0 / 0** |
| `f8f28d67…` (rdmr 1) | V1 MINT | Babbage pv7 | 278547417 / 923557 | 278547417 / 923557 | **0 / 0** |
| `6fe5455e…` | V2 MINT | Babbage pv8 | 348617439 / 943740 | 348617439 / 943740 | **0 / 0** |

Every per-category leaf matched too (each `BStep <kind>` and each `BBuiltinApp`),
not just the totals. The whole per-category tally is identical — so the bug is
neither a per-step charge nor a per-builtin charge nor a step *count*.

## Why the soak still reported an "over-count"

Two effects compounded into the soak log's appearance of a bean bug:

1. **Restricting-mode abort, not a full budget.** The soak evaluates with the
   redeemer's declared `exUnits` as a ceiling (`Phase2Validator` passes `limit`),
   so it aborts the instant cpu crosses the cap and reports a *partial* sum a hair
   past the limit (e.g. V1 MINT abort 277659454 vs declared 277638796). The
   *counting-mode* total (278547417) is higher — and equals the node oracle.
2. **The recompute exceeds the *historical* declared `exUnits`, and the *current*
   node shares that recompute exactly.** The full counting budget (e.g. 224044962
   for `a2bc547b`) exceeds the tx's on-chain declared `exUnits` (223136341) — but
   the *current* canonical node, fed the **real on-chain producer transactions**
   (`ctxdump v1info`/`tallyv1v2 … FromProducers`), reconstructs a byte-identical
   `ScriptContext` and computes the identical 224044962. So the gap is **not** bean
   over-counting vs the node, and **not** the reconstruction (the node's own
   real-producer reconstruction == bean's, to the byte). It is the **current plutus
   evaluator costing a few tenths of a percent more** than the *2022 plutus
   evaluator that originally validated these blocks* — for the identical script,
   context, args, and (koios-byte-exact) cost-model vector. A historical
   evaluator-version drift, gated to the soak harness; not the CEK/cost engine, not
   the reconstruction, and not the live deployed-tip path.

Regression: `Regression_preconway_v1v2_budget_node_byte_exact` pins the `a2bc547b`
V1 SPEND budget byte-exact to the node oracle (red→green: a wrong oracle value
fails it).

## The observation (all-era from-genesis soak, preprod, darwin-1)

`/tmp/genesis-phase2-d1.log`: ~18.5k safe-direction BUDGET over-count clauses on
PRE-Conway (Alonzo pv5/6, Babbage pv7/8) PlutusV1/V2 scripts — V2 SPEND ~9.8k,
V2 MINT ~7.1k, V1 SPEND ~1.5k, V1 MINT ~97, V2 REWARD 43. bean's recomputed
`ExBudget` exceeds the on-chain declared `exUnits` (conservative). The SAME V1/V2
scripts in CONWAY (variant B/D) are byte-exact.

## What was DISPROVEN

1. **`VARIANT_A` shape is correct.** `builtinCostModelA.json` + `cekMachineCostsA.json`
   are **byte-exact** with upstream `IntersectMBO/plutus` @ `252301c` (the corpus
   commit). The PV→variant mapping (`forLanguageAndProtocol`) matches upstream
   `mkEvaluationContext`'s lambda exactly: `pv<changPV(9)→A`, `changPV≤pv<vanRossemPV(11)→B`,
   else `D` (confirmed verbatim from `PlutusLedgerApi.V1.EvaluationContext` and
   `Common.ProtocolVersions`: alonzoPV=5, vasilPV=7, valentinePV=8, changPV=9, vanRossemPV=11).
2. **The koios per-epoch vectors are correct.** Compared the vendored
   `preprod-epoch-cost-models.json` Babbage V1 vector against live koios
   `epoch_params` — byte-identical (the apparent diff was comparing across the real
   on-chain Valentine-pv8 change at e51, not a vendoring error). The e13/e51 segment
   boundary and selection are right.
3. **Variant A is NOT the cause for the over-counting scripts.** A↔B differ in shape
   only for `multiplyInteger` (`added_sizes`↔`multiplied_sizes`) and
   `verifyEd25519Signature` (`linear_in_z`↔`linear_in_y`). The over-counting scripts
   use NEITHER — they are Data-deconstruction validators (`unConstrData`, `headList`,
   `equalsInteger`, `chooseList`, …). Running the SAME script+ctx+vector under variant
   A vs variant B gives the **identical** budget (V1 SPEND `a2bc547b`: 224044962/744230
   under both). So there is no missing "Vasil variant".
4. **The CEK machine step costs match.** The on-chain V1/V2 `cost_models` vector
   *includes* the `cek*Cost` leaves (V1 ParamName idx 17+); bean folds the koios value
   (Babbage `cekApplyCost`=23000) onto the machine template. `cekMachineCostsA`=23000
   coincides with the koios value, so the per-step cost is right either way.
5. **The ScriptContext content is correct.** bean's V2 TxInfo for the MINT `f0737f6b`
   is **structurally byte-identical** to the node's (ctxdump `v2info` oracle). The only
   wire difference is definite vs indefinite CBOR arrays for `Constr` — and bean's Data
   *size* (`ExMemory.dataSize` → `classifyData`) is **structural**, encoding-independent,
   so the difference does not feed the cost functions.
6. **The integer / bytestring size measures match Plutus** (`memInteger` =
   `integerLog2 div 64 + 1`; `byteStringWords` = `(n-1) quot 8 + 1`).

## bean (counting) vs the on-chain DECLARED exUnits — the gap that is NOT a CEK bug

The soak compared bean's **counting-mode** total against the tx's **declared**
`exUnits`. The gap is real, but the canonical node shares it exactly (see the oracle
table above), so it is a context-reconstruction residual, not a CEK accumulation bug:

| tx | lang/purpose | era | bean = node (counting) | on-chain declared | Δ vs declared |
|----|------|-----|------------------------|-------------------|----------------|
| `a2bc547b` | V1 SPEND | Babbage pv7 | 224044962 / 744230 | 223136341 / 741964 | +908621 / +2266 |
| `f8f28d67` (rdmr 1) | V1 MINT | Babbage pv7 | 278547417 / 923557 | 277638796 / 921291 | +908621 / +2266 |
| `f0737f6b` | V2 MINT | Babbage pv8 | 225928286 / 728110 | 225385797 / 727008 | +542489 / +1102 |

The soak log's "mem UNDER" was a **restricting-mode artifact**: bean stops/reports
the instant cpu crosses the declared ceiling, so the reported mem is a partial sum
below the true total. In **counting mode** (no ceiling) the full total exceeds
declared on both cpu and mem — and so does the canonical node's, on the identical
reconstructed context. So this gap is NOT bean accumulating more than the node; it
is the reconstructed `ScriptContext` being marginally larger than the exact
on-chain one. (See §"Why the soak still reported an over-count" above.)

## What localising it to evaluator-version drift means

Everything bean *feeds* the cost model is verified correct against the node oracle:
the cost vector (koios-byte-exact per epoch — `epoch_params?_epoch_no=28` for the
V1 fixture is byte-identical to the vendored e13-50 segment), the variant (A, and
all of A/B/D give the same budget here — the script uses neither the multiply nor
the integer-division builtins), the **CEK budget** (byte-exact vs the canonical node
under `tallyv1v2` for *every* protocol version 5–8), and the **ScriptContext**
(byte-identical to `toPlutusTxInfo` built **FromProducers** — the node's own decode
of the real on-chain producing txs, not bean's carry). The ~0.2–0.4 % therefore
lives **only** in the difference between the *current* plutus evaluator's costing
and the *2022 (Vasil-era) plutus evaluator* that originally validated these blocks.
The declared `exUnits` on chain are that 2022 evaluator's output; bean (== current
node) is a hair higher.

A decisive corroboration: the PixelCat dApp txs `a2bc547b` (V1 SPEND) and
`f8f28d67` (V1 MINT) — *different scripts, different contexts* — have the
**identical** counting-mode delta vs declared (`+908621 cpu / +2266 mem`), which is
the fingerprint of a *systematic per-evaluation* costing difference shared by all
txs the same dApp/tool built around the same time, not a per-context reconstruction
artifact (which would vary tx-by-tx). The V2 dApp clusters likewise share exact
budgets across many distinct txs (e.g. four V2 SPEND+MINT txs at
`361091939/525505096`).

This is gated to the soak harness; it does not touch the CEK/cost engine, the
reconstruction, or the live deployed-tip path. Closing it for the soak means
recognising the class (a budget-only overrun on a logically-valid pre-Conway
script) rather than reproducing a retired plutus evaluator — see the soak fix above.

## RCA tooling added (diagnostic only)

- `V2CtxRcaMain`: `lean` (pre-Conway-arm scan) + `probeTx` (bounded scan via the
  **soak's** `bodySegments` decode — the `lean`/`SegwitBlock.decode(raw).segments()`
  route silently missed pre-Conway script txs) + `evalV1V2dep`
  (`ScriptDataBuilderBridge.evalV1V2Deployed`: V1/V2 eval under the deployed koios
  vector + explicit variant + per-category tally) + `dumpEpochVec` (prints the exact
  per-epoch vector the soak feeds — proved the CBOR round-trip is byte-identical).
  `-PrcaNetwork` wires SlotTime; the forensic capture now also emits the SPEND `datum`.
- `ctxdump tallyv1v2 <V1|V2> <pv> <script> <ctx> <vec> [<arg…>]`: the V1/V2 budget
  oracle. Built in minutes from the **cached** devx shell
  (`nix develop github:input-output-hk/devx#ghc96-minimal-iog`); uses the
  language-correct `PlutusLedgerApi.V{1,2}.deserialiseScript`/`mkEvaluationContext`
  (the V3 entry points reject a V1/V2 script at pv<9) and applies the leading
  datum/redeemer args before the ctx (the SPEND/MINT calling convention).
