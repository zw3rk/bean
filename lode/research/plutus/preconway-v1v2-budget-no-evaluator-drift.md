---
type: Research
title: "Pre-Conway V1/V2 phase-2 budget over-count — the evaluator-version-drift RCA is refuted"
---

# Pre-Conway V1/V2 phase-2 budget over-count — the "evaluator-version drift" RCA is REFUTED

**Status: the prior diagnosis is WRONG.** The companion doc
[`preconway-v1v2-budget-overcount.md`](preconway-v1v2-budget-overcount.md) concluded the
~0.2–0.4 % pre-Conway V1/V2 budget over-count is a *plutus-evaluator-version costing drift*
("the current evaluator costs a hair more than the 2022 Vasil evaluator for the identical
script + context + cost vector"). **Three independent, source-grounded investigations
disprove that conclusion.** There is **no evaluator-version drift** to vendor — the
2022-Vasil and current plutus produce the *identical* budget for these inputs. The residual
is therefore a **ScriptContext / resolved-input reconstruction difference**, not an
evaluator difference, and the "era-exact evaluator" framing has nothing to vendor.

This was investigated under the M8 task "pin the exact 2022-vs-current evaluator difference
and vendor era-exact evaluator semantics". The honest finding is that the premise does not
hold: the evaluator did not change.

## The fixture (the canonical over-counting case)

`a2bc547b…` — a real preprod **Babbage (pv7) PlutusV1 SPEND**, 2022-10-22
(validity upper bound POSIX `1666472925000`), captured by the from-genesis phase-2 soak's
forensic capture. Fixtures in
`ledger-conway/src/test/resources/phase2/preconway-budget/`:
peeled flat validator (`*.flat`), production-built ScriptContext (`*.ctx`), resolved datum
(`*.datum`), redeemer (`*.redeemer` = `d87c80`), and the koios preprod-e13 Babbage PlutusV1
166-param cost vector (`v1-e13-babbage.csv`, byte-identical to the on-chain ground truth).

- bean (= current plutus) counting-mode budget: **224044962 / 744230**
- on-chain **declared** exUnits: **223136341 / 741964**
- delta: **+908621 cpu / +2266 mem** — the *identical* delta also appears on the V1 MINT
  `f8f28d67` (different script/context, same dApp), the fingerprint of a fixed,
  context-shared difference (not a per-context size effect).

## What was PROVEN (the three era-stability proofs)

**(1) The plutus-core evaluator + builtin cost functions are byte-identical, Vasil-2022 →
current.** Diffing `IntersectMBO/plutus` between the Vasil release `a56c96598b`
(2022-07-29, present locally at `/Users/angerman/Projects/iohk/plutus`) and a 2024 master
(`d42f3e6`):
- The 2022 single `builtinCostModel.json` carries the **identical cost-function `type`** for
  every one of the script's builtins as bean's variant-A: `unConstrData`/`fstPair`/`sndPair`/
  `headList`/`tailList`/`chooseList`/`ifThenElse`/`un{B,I,List,Map}Data` = `constant_cost`;
  `equalsInteger` cpu = `min_size`; `equalsByteString` cpu = `linear_on_diagonal`. **No shape
  changed.**
- 2022 `cekMachineCosts.json` = `cekStartupCost` 100/100, every other step 23000/100 — the
  same values bean folds from the on-chain vector. The HEAD machine costs only *append*
  `cekConstrCost`/`cekCaseCost` (UPLC 1.1.0 SOP) — never charged by a V1 1.0.0 script.
- The big refactors are **representation-only**: PR #5239 "Optimize costing by being lazier"
  (lazy `CostStream`/`CostRose`/`ExBudgetStream`, 2023-04) and PR #5215 "primarray step
  counter" (2023-03). Every numeric path was verified: `min_size`, `linear_on_diagonal`,
  `constant_cost`, the builtin charge fold (`spendBudgetStreamCek` sums to the single 2022
  `ExBudget`), step accounting (`stepAndMaybeSpend`, slippage), and `ExMemoryUsage` for
  Integer/ByteString/Data/`[a]`/`(a,b)` — all **byte-identical totals**.

**(2) The cost-model parameters are the true 2022 on-chain values, correctly assigned.**
`v1-e13-babbage.csv` (166 entries) is byte-equal to the vendored koios e13 segment and to
the on-chain ground truth. bean's V1 `ParamName` order is **append-only** — its first 166
names equal the 2022 Vasil order position-for-position (the V1 set ends at
`verifyEd25519Signature` at idx 164–166; every post-Vasil builtin — secp256k1, BLS,
keccak, … — sits at idx > 166). The 16 CEK machine-cost leaves at idx 18–33 receive
23000/100 from the vector, correctly. So every coefficient bean uses is the 2022 value at
the right name.

**(3) The cardano-ledger `toPlutusTxInfo` / ScriptContext translation is byte-identical for
Babbage PlutusV1 at PV7.** Diffing `IntersectMBO/cardano-ledger` between the Vasil node tag
`node/1.35.3` (`c7c63dabdb21`, 2022-07-28) and current master, every V1-SPEND-relevant
translation change is either **PV/era-gated so PV7 keeps the old behaviour** or a
representation-preserving refactor:
- Validity-interval upper bound: the open-bound change activates at **PV9** (Chang);
  current master keeps it as a *compile-time* era split (`Alonzo.transValidityInterval` =
  inclusive `PV1.to t` for Alonzo/**Babbage**; `Conway.transValidityInterval` = open). PV7 →
  `PV1.to t` then and now. (Verified directly in bean too: the fixture's validRange upper
  bound is `Finite t` **inclusive**, i.e. `upperExclusive = false` for pv≤8.)
- `txInfoMint` ada-front ordering (PR #3398), POSIXTime ms resolution, `transValue`
  ada-first asset ordering, addr/cred/datum/txid/input-ordering — all byte-identical for
  Babbage V1.
- The `EraPlutusTxInfo` instance is dispatched by **era type** and parameterised by the
  tx's **enacted PV** (`ltiProtVer = pp ^. ppProtocolVersionL`), so a **from-genesis replay
  is era-faithful** — it rebuilds the era-exact 2022 context, never a current-tip context.

## The logical consequence — it is NOT an evaluator-version drift

Evaluator + cost model + ledger context translation are *all* byte-identical 2022 → now.
Therefore a **correct reconstruction of the 2022 on-chain inputs must reproduce the 2022
declared budget.** bean computes 224044962 ≠ declared 223136341. Two facts force the
conclusion:

- If bean's reconstructed context equalled the real 2022 on-chain context, the 2022 node —
  running the *same* (now-proven-identical) evaluator on that context — would have computed
  224044962 > declared 223136341 and **rejected** the tx. But the chain marked it
  `is_valid=true`. Contradiction.
- So **bean's reconstructed ScriptContext (or its resolved spent-input data) is NOT
  byte-identical to the real 2022 on-chain one.** The over-count is a *reconstruction*
  residual, the very hypothesis the prior RCA's "FromProducers byte-identical" check claimed
  to rule out — that check is the suspect (it was a transient devx-shell `ctxdump` run, not
  preserved as a diff-able fixture, and its "node oracle = 224044962" would itself have
  rejected the tx in 2022, so it cannot have used the real on-chain context).

The constant per-dApp / per-language delta (+908621/+2266 for both V1 PixelCat txs;
+542489/+1102 for the V2 tx) is the fingerprint of a *structurally fixed* sub-term —
plausibly the resolved spent-output value/datum, or a Data sub-term bean encodes with a
fixed extra size — not of any evaluator version.

## Why this is still A7-safe (unchanged)

The class remains **safe-direction only** (`dangerous=0`): bean over-counts (conservative),
never under-accepts. The live enforce path validates *current-tip* blocks bean builds with
its *own* (current) context+evaluator, which it matches; the residual only surfaces when
*replaying historical txs* whose declared exUnits were produced from the real 2022 on-chain
context. The soak's `versionDrift` classification (a logically-valid pre-Conway script that
overran its historical declared budget, confirmed by counting-mode success) correctly
*excludes* the class from the byte-exact divergence count — the classification is right; only
its *name/explanation* ("evaluator-version drift") was wrong. It is a **reconstruction
drift**.

## What "versionDrift → 0 by byte-MATCH" would actually require

Not an era-exact evaluator (there is none to build). It requires finding the
reconstruction difference: **re-derive the real on-chain ScriptContext from the raw Babbage
block `a2bc547b` in the settled ImmutableDB and byte-diff it against bean's reconstruction**
(and against a real cardano-node's `toPlutusTxInfo`). That is the genuine
non-synthesizable residue — it needs the raw block + a node/ctxdump oracle on darwin-1
(`/Users/angerman/Projects/iohk/bean-enforce/db/preprod/db/immutable`); the `ctxdump`
binary the prior RCA used was a transient devx build and is gone. Until that diff is done,
the *correct, evidenced* posture is: classify the class as `versionDrift` (already
implemented), and **do not** claim an evaluator-version cause.

## Regression

`Regression_preconway_no_evaluator_drift` (ledger-conway) pins the three era-stability
facts that are CI-able from the vendored data: (a) the fixture's budget is **identical under
variants A, B, and D** (so the variant/`multiplyInteger` `added_sizes↔multiplied_sizes`
theory is falsified for this script — it uses neither `multiplyInteger` nor
`verifyEd25519Signature`); (b) the budget equals the documented 224044962/744230 (bean ==
current plutus); (c) it strictly exceeds the on-chain declared 223136341/741964. Together
these encode "the evaluator/variant is not the cause" so a future change that *did*
introduce a variant-sensitive divergence here would fail the test.
