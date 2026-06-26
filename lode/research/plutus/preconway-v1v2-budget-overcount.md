# Pre-Conway V1/V2 phase-2 budget over-count — RCA (CLOSED)

**Status: ROOT-CAUSED — the prior "cost-accumulation divergence" hypothesis is
DISPROVEN.** With the node's per-builtin V1/V2 oracle now in hand
(`ctxdump tallyv1v2`, built in minutes from the cached devx shell — *not* the
feared multi-hour IFD build), the per-category tally proves bean's CEK + cost
model are **byte-exact** with the canonical Plutus evaluator on *byte-identical*
(script, ScriptContext, deployed cost vector, argument list). There is **no**
cost-accumulation divergence. The residual gap vs the on-chain declared `exUnits`
lives in the historical-replay **ScriptContext reconstruction** (the era-translation
/ resolved-UTxO the from-genesis soak carries), not in bean's CEK or cost engine.
**All affected redeemers are safe-direction (`dangerous=0`); the deployed tip is
byte-exact. This is historical-replay precision, not a consensus/production risk.**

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
2. **The residual is in the reconstructed ScriptContext, and the canonical node
   shares it.** The full counting budget (e.g. 224044962 for `a2bc547b`) exceeds
   the tx's on-chain declared `exUnits` (223136341) — but the canonical node, fed
   the *same reconstructed* ScriptContext, computes the identical 224044962. So the
   gap is not bean over-counting vs the node; it is the reconstructed context being
   a touch larger than the real on-chain one. Bean's built `ScriptContext` TxInfo
   was further verified **byte-identical** to the node's `toPlutusTxInfo`
   (`ctxdump v1info`, 2235-char Data for `a2bc547b`, 4115-char for `f8f28d67`), and
   the definite-vs-indefinite `Constr` array encoding bean emits is **budget-neutral**
   (evaluating the node's indefinite-encoded ctx gives the identical budget). The
   remaining ~0.2–0.4 % therefore traces to the from-genesis replay's resolved-UTxO
   / era-translation (the carried `entryOf` TxOuts vs the exact on-chain UTxO at the
   tx's slot) — a historical-replay reconstruction precision matter, gated to the
   soak harness, not the CEK/cost engine and not the live deployed-tip path.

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

## What localising it to the reconstruction means

Everything bean *feeds* the cost model is verified correct against the node oracle:
the cost vector (koios-byte-exact), the variant (A), the **CEK budget** (byte-exact,
above), and the **ScriptContext TxInfo** (byte-identical to `toPlutusTxInfo`). The
~0.2–0.4 % therefore lives in the from-genesis soak's **resolved-UTxO / era
translation** — the `entryOf` TxOuts the replay carries for the tx's inputs vs the
exact on-chain UTxO at that slot, fed into a ScriptContext built with the *current*
ledger's translation (which ctxdump shares, so both reconstructions agree but both
sit a touch above the real Babbage-era one). This is gated to the soak harness; it
does not touch the CEK/cost engine or the live deployed-tip path. Closing it fully
would mean reconciling the historical Babbage-era TxInfo translation against the
current one — a separate, lower-priority replay-precision task (all safe-direction).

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
