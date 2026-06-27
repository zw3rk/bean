---
type: Research
title: "Pre-Conway V1/V2 phase-2 budget over-count — RESOLVED: the txInfoValidRange closure"
---

# Pre-Conway V1/V2 phase-2 budget over-count — RESOLVED (the `txInfoValidRange` upper-bound closure)

> **✅ RESOLVED (2026-06-27).** The residual is **not** a resolved-input difference — it is the
> single `txInfoValidRange` **upper-bound closure** field, and it is **already fixed** in the
> production `ScriptDataBuilder` (the `upperExclusive` PV gating, commit `2e07939ab`). The +908621
> cpu / +2266 mem over-count was an artifact of a **stale committed fixture** (`a2bc547b-v1spend.ctx`)
> captured *before* that fix: it carried the Conway **exclusive** upper bound (`Constr 0`) where a
> pre-Conway PV7 script must see the **inclusive** one (`Constr 1`, `PV1.to t`). On the corrected
> (current-production) context bean's budget is **223136341 / 741964 — exactly the on-chain declared
> exUnits** (a MATCH), confirmed two independent ways:
> 1. **Budget:** `ctxdump tallyv1v2 V1 7` on the stale ctx → 224044962/744230; on the current ctx →
>    223136341/741964 (Δ −908621/−2266 = the exact over-count) — and the two contexts differ by
>    **one nibble** (the closure tag).
> 2. **Structural field diff:** bean's `TxInfo` vs the node's `ctxdump v1info` built **FromProducers**
>    (the real on-chain producing txs, decoded node-side) — **every** field matches byte-identically
>    (inputs, outputs, fee, mint, dcert, wdrl, signatories, data, id); **only** `validRange` differed,
>    and there the *node oracle lags* (ctxdump runs at Conway PV10 → exclusive), while bean's PV7
>    inclusive form equals the real 2022 on-chain context. **There is NO resolved-input difference.**
>
> The fixture is regenerated; the three `Regression_preconway_*` tests now assert the **match**
> (budget == declared). The general validRange mechanism (V1 *and* V2) is pinned by
> `Regression_phase2_validrange_upperbound_preconway_inclusive` (a real Babbage V2 SPEND straggler).
> The text below — the "no evaluator drift" proofs — remains correct and is retained; only its final
> "resolved-input reconstruction residual" guess (now struck through inline) was wrong.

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
+542489/+1102 for the V2 tx) is the fingerprint of a *structurally fixed* sub-term — not of
any evaluator version. ~~plausibly the resolved spent-output value/datum~~ **(this guess was
wrong — see the RESOLVED banner: the sub-term is the `txInfoValidRange` upper-bound *closure*
flag, the same field/era-gating for every pre-Conway tx, so the delta is constant per
validator and differs only because each dApp's validator branches differently on it; the
resolved spent-output is byte-identical to the node's).**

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

## What "versionDrift → 0 by byte-MATCH" actually required (DONE)

Not an era-exact evaluator (there is none to build), and not a resolved-input fix. It required
**re-deriving the real on-chain ScriptContext from the raw Babbage block `a2bc547b` in the settled
ImmutableDB and diffing it against bean's reconstruction** — the genuine non-synthesizable residue.
Done on darwin-1 (preprod ImmutableDB at `/Users/angerman/bean-soak-data/preprod/immutable`) with a
freshly-rebuilt `ctxdump` (the cached `ghc96-minimal-iog` devx shell, minutes):

1. `V2CtxRcaMain lean` rebuilt bean's context for `a2bc547b` from the soak's carried UTxO (the same
   `LedgerValidator.entryOf` path) → bean's current ctx + the 4 producer txids.
2. `V2CtxRcaMain producers` captured the 4 producing txs' raw CBOR (chunks 498–499, Babbage arm 6).
3. `ctxdump v1info <target> <producers>` built the node's ground-truth `TxInfo` **FromProducers**
   (18 resolved UTxO entries, `IsValid True`). A field-by-field **structural** diff (normalising
   definite/indefinite Constr arrays) showed **9 of 10 fields byte-identical**; the lone difference
   was `validRange` — the upper-bound **closure** flag: node (PV10) `Constr 0` (open) vs bean (PV7)
   `Constr 1` (closed). Since the chain marked the tx `is_valid=true` at PV7 and bean's PV7 inclusive
   reconstruction yields **exactly** the declared exUnits, bean's context *is* the real 2022 context;
   the node oracle is the one that lags (ctxdump hard-codes Conway PV10, exclusive).
4. `ctxdump tallyv1v2 V1 7` on the stale (exclusive) ctx → 224044962/744230; on the current
   (inclusive) ctx → 223136341/741964. The two ctx hex strings differ by **one nibble** (the closure
   tag), and that single flip — making a `ttl`-checking validator take the in-range branch — accounts
   for the **entire** Δ −908621 cpu / −2266 mem (per-category `tallyv1v2` diff: spread across
   `EqualsInteger`/`FstPair`/`IfThenElse`/`UnConstrData` builtins and `BApply`/`BBuiltin`/`BForce`/
   `BLamAbs`/`BVar` steps — the fingerprint of a control-flow branch divergence, not a sizing one).

**HARNESS-only vs LIVE-bug:** **harness-only, and already mooted.** The bug was the *stale committed
fixture*, not the production builder: `ScriptDataBuilder.validityInterval` already PV-gates the
upper-bound closure (`upperExclusive = hasLower || protocolMajor > 8`; commit `2e07939ab`), and the
soak threads the real per-block `protocolMajor` into `Phase2Validator.evaluateScripts` →
`ScriptContextBuilder.buildContext`. So a *fresh* from-genesis soak with current code already builds
the inclusive PV7 form and the class is byte-exact; the 12092 figure came from a pre-fix soak log /
the never-regenerated fixture. The live deployed-tip path was always correct (it builds current-PV
contexts for current-tip blocks).

## Regression

`Regression_preconway_no_evaluator_drift` (ledger-conway) pins, on the **corrected (inclusive)
fixture**: (a) the budget is **identical under variants A, B, and D** (the variant/`multiplyInteger`
`added_sizes↔multiplied_sizes` theory is falsified — this script uses neither `multiplyInteger` nor
`verifyEd25519Signature`); (b) bean's budget **equals the on-chain declared 223136341/741964 exactly**
(== the canonical node `tallyv1v2`) — the over-count is a MATCH. `Regression_preconway_budget_version_drift`
pins that restricting at the declared budget now **succeeds** (fits exactly, no overrun) and counting
mode consumes exactly the declared budget. `Regression_preconway_v1v2_budget_node_byte_exact` pins the
same match. The validRange-closure *mechanism* itself (the root cause, V1 + V2) is pinned by
`Regression_phase2_validrange_upperbound_preconway_inclusive`. A change re-introducing the
Conway-exclusive upper bound for a pre-Conway script would push every one of these back to
224044962/744230 (red).

# The final 46-residual — duplicate redeemer pointers (the `Map.fromList` last-wins dedup)

> **✅ RESOLVED.** After the validRange fix took the residual 12092→46, the last **46** safe-direction
> over-counts (`dangerous=0`) were **two constant-delta classes**, both the **same root cause**: a
> transaction's wire redeemer *list* (the legacy Alonzo/Babbage array form) carrying the **same
> `RdmrPtr (tag, index)` more than once**. The node decodes redeemers as a `Map RdmrPtr (Data,
> ExUnits)` — `RedeemersRaw . Map.fromList <$> decodeList …` (cardano-ledger `Alonzo/TxWits.hs`), and
> `Data.Map.fromList` keeps the **last** value for a duplicate key. So duplicate pointers collapse, at
> the node, to a single redeemer. Bean's `ConwayTx.decodeRedeemers` kept **every** wire entry in a flat
> list, so it evaluated the discarded copies too. **Verdict: a LIVE bean bug** (the decoder), not a
> harness/stale-fixture artifact — fixed by deduplicating at decode, last-wins, mirroring the node.

## The two classes (ground-truth method)

Both were root-caused with the **soak-faithful per-tx repro** (`V2CtxRcaMain evalTx`): decode the
captured target tx + its producer txs *bean-side* (the producers the strict node `ctxdump` rejects on
the Conway/Babbage empty-list leniency decode the same in bean's lenient decoder), build the resolved
UTxO via the same `LedgerValidator.entryOf` the soak uses, and run the **production**
`Phase2Validator.evaluateScripts` against the exact per-epoch deployed cost model
(`EpochCostModelTable.forSlot`) at the block's protocol major. This reproduces the soak's classification
**byte-for-byte** offline — the authoritative answer, since `ctxdump`'s `v1info`/`v2info` FromProducers
path **cannot** decode these producers (the node-decoder's "Empty list found, expected non-empty" /
"Empty list of scripts is not allowed" strictness on real on-chain Babbage producer bytes).

- **V1 MINT — +5342 cpu** (mem under), 8 clauses. Headline txs
  `1e204f30b1f1daba5c4c94c01a5c9eff8522dac9cf03ae8e581414ec252a60db` and
  `999cfd75c2368f2877a115fa778861b32b856355c534751db02a1bd5492fabce` (both Babbage pv8). Each carries
  **six `(MINT, 0)` redeemers** on the wire, data `01,01,02,02,03,03`. The minting validator errors on
  the "wrong" redeemer value; the node keeps only the **last** (`03`, which succeeds within budget),
  but bean ran all six — the four `01/02` copies take the wrong-redeemer branch, which spends **+5342
  cpu** more and overruns the declared exUnits. The soak's actual divergence line: *redeemer 0..3 …
  spent ExBudget[cpu=286622999, memory=1081240] exceeds limit ExBudget[cpu=286617657, memory=1082108]*
  — `286622999 − 286617657 = +5342`, mem `1081240 < 1082108` (under). `evalTx` reproduces it exactly;
  after dedup the tx has **1** redeemer (`03`) → **MATCH**.
- **V2 SPEND — +66 mem** (cpu under), 88 clauses. Headline txs
  `936a2562ee730125f1fd1461757e4e439d3368d461a44b1ab123f64d5c14ba39` and
  `1ef639529fe766754392fa0dab5fe8aa77761c2ed3ae202ee0c926497d1cf4fe` (both Babbage pv8). Each carries
  redeemers `(SPEND,0), (SPEND,1), (SPEND,0)` — a **duplicate `(SPEND,0)` pointer**. The extra entry
  inflated the V2 `txInfoRedeemers` map the validator folds over **by one** (bean's `redeemersV2` over
  `sortedRedeemers(ws)` emitted 3 map entries where the node has 2), a constant **+66 mem** over the
  declared exUnits on the `(SPEND,0)` redeemer. The soak's divergence: *redeemer 0,2 … spent
  ExBudget[cpu=145126835, memory=370339] exceeds limit ExBudget[cpu=145284434, memory=370273]* —
  mem `370339 − 370273 = +66`, cpu `145126835 < 145284434` (under). After dedup the tx has **2**
  redeemers (SPEND-0 once + SPEND-1) → **MATCH**.

Both classes confirmed bean's CEK matches the canonical node `tallyv1v2` on the **same** context
byte-for-byte (the V1-MINT success redeemer `03` = `286617657/1082108` = the declared exUnits, on both
bean's CEK deployed-vector eval and `ctxdump tallyv1v2 V1 8`) — i.e. it was never a CEK or
ScriptContext-field reconstruction error: it was bean evaluating redeemers the node had **deduplicated
away**.

## The fix + regression

`ConwayTx.decodeRedeemers` now folds the wire entries into a `(tag,index) -> redeemer` map (last-wins),
emitting one redeemer per `RdmrPtr` — exactly the node's `Map.fromList`. This corrects **both** the
phase-2 eval loop (V1 MINT: only `03` survives) **and** the `ScriptContextBuilder` `txInfoRedeemers`
map (V2 SPEND: the duplicate map entry is gone). `Regression_duplicate_redeemer_pointer_dedup`
(ledger-conway) pins: six `(MINT,0)` pointers collapse to one with the **last** payload; a duplicate
`(SPEND,0)` collapses to two distinct redeemers (last-wins); and the V2 `txInfoRedeemers` map carries
one entry per distinct `(tag,index)`. (Reverting the dedup makes all three red.)
