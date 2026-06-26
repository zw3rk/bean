# Pre-Conway V1/V2 phase-2 budget over-count — RCA

**Status:** root cause *partially* localised; the prompt's central hypothesis
(wrong `VARIANT_A` shape / wrong koios values) is **disproven**. The residual is a
small, reproducible CEK cost-accumulation divergence whose *exact* diverging
builtin needs the node's per-builtin tally (the V1/V2 oracle) to name — and that
oracle rebuild triggers a multi-hour GHC IFD build that was not tractable in the
RCA session. **All affected redeemers are safe-direction (`dangerous=0`); the
deployed tip is byte-exact. This is historical-replay precision, not a
consensus/production risk.**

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

## What was PROVEN

bean over-counts both **cpu and mem** vs the on-chain `exUnits` by a small,
script-complexity-scaling amount:

| tx | lang/purpose | era | bean (counting) | node (on-chain) | Δcpu | Δmem |
|----|------|-----|-----------------|------------------|------|------|
| `a2bc547b` | V1 SPEND | Babbage pv7 | 224044962 / 744230 | 223136341 / 741964 | +908621 | +2266 |
| `f0737f6b` | V2 MINT | Babbage pv8 | 225928286 / 728110 | 225385797 / 727008 | +542489 | +1102 |

The soak log's "mem UNDER" was a **restricting-mode artifact**: bean's
cost model is built with the declared `exUnits` as a ceiling (`Phase2Validator`
passes `limit`), so it stops/reports the moment cpu crosses the limit — the
reported mem is then a partial sum *below* the true total. In **counting mode**
(no ceiling) bean over-counts mem too. The mem-over (~1102, ~2266) maps to ~11 /
~22 extra "step-equivalents" (`/100`); the cpu-over is consistent with those plus
the builtins they invoke. So bean's CEK is accumulating **slightly more budget**
than the node for the same logical program + ScriptContext + cost model.

## The remaining unknown (needs the oracle)

Everything bean *feeds* the cost model is verified correct, yet the accumulated
budget is ~0.2–0.4% high. The divergence is therefore inside the cost
*accumulation* (a per-builtin or per-step charge that differs from the node by a
small, consistent amount), and naming the exact builtin/step requires the node's
per-builtin tally for a V1/V2 Babbage cost model. The canonical `uplc`/`ctxdump`
`tally` mode is hardwired to **V3 / variant-E / PV11** — using it would reproduce
bean's own pre-Conway mistake (the wrong-oracle trap). The proper oracle is the new
`ctxdump tallyv1v2 <V1|V2> <pv> <script> <ctx> <vec>` mode (committed), which builds
the V1/V2 evaluation context via `PlutusLedgerApi.V{1,2}.mkEvaluationContext` at the
era PV — but ctxdump's rebuild requires the full haskell.nix dev shell (a ~4h GHC
9.6.7 IFD build), out of scope for the RCA session.

## RCA tooling added (diagnostic only)

- `V2CtxRcaMain` `lean` mode: scans the pre-Conway arms (Alonzo 5 / Babbage 6),
  not just Conway. New `evalV1V2dep` mode + `ScriptDataBuilderBridge.evalV1V2Deployed`:
  V1/V2 eval under the deployed koios vector + explicit variant + per-category tally.
  `-PrcaNetwork` wires SlotTime; dump emits the witness datum CBOR.
- `ctxdump tallyv1v2`: the V1/V2 budget oracle under a deployed cost vector + PV.

## Next step to close it

Rebuild ctxdump (full haskell.nix shell), run `tallyv1v2 V2 8 <f0737f6b script>
<bean ctx> <Babbage V2 vec>`, and diff the node's per-`BBuiltinApp`/`BStep` tally
against bean's (the tallies are now directly comparable). The single category with
the +Δ is the bug; the fix is then a conformance-safe correction to that builtin's
charge (analogous to the V3 variant-C fix), gated on conformance staying 999/999.
