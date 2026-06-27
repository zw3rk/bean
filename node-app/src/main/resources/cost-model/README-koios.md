# The slimmed koios cost-model tables — what stays, and why

`{preprod,preview}-epoch-cost-models.json` are the per-epoch Plutus `cost_models`
sources for the from-genesis phase-2 soak (ADR-0027, task #128). They were
**authoritative-first slimmed**: every vector a current authoritative upstream
source can reproduce **byte-exactly** is now a string **reference**, resolved at
load time by `AuthoritativeCostModels.forRef` — not a third-party koios value.

## Authoritative refs (no longer koios)

| ref string | source | covers |
|---|---|---|
| `alonzo-genesis` | cardano-playground `alonzo-genesis.json` (PlutusV1, flattened) @ `e18bf63` | Alonzo V1 166 — preprod e7 / preview e0 |
| `conway-genesis` | cardano-playground `conway-genesis.json` `plutusV3CostModel` @ `e18bf63` | Conway V3 251 — preprod e163 / preview e646 |
| `v3-growth-297` | `conway-genesis` V3-251 ++ plutus variant-E[251:296] | intra-pv9 V3 297 — preprod e180 / preview e736 |
| `vanRossem-V1` | plutus `builtinCostModelD.json` flattened (V1) @ `252301c` | PV11 V1 332 — preprod e289 / preview e1270 |
| `vanRossem-V2` | plutus `builtinCostModelD.json` flattened (V2) @ `252301c` | PV11 V2 332 — preprod e289 / preview e1270 |
| `vanRossem-V3` | plutus `builtinCostModelE.json` flattened (V3) @ `252301c` | PV11 V3 350 — preprod e289 / preview e1270 |

(These mirror upstream `defaultCostModelParamsForVariant`: V1/V2 → variant D, V3 →
variant E; cf. plutus `dump-cost-model-parameters/Main.hs`.)

## The irreducible koios residue (still inline integer arrays)

Seven **distinct** genuinely historical, version-pinned cost models remain inline
— they were deployed by **specific past plutus releases** and **no current
upstream source carries them**:

| vector | preprod | preview | why koios-only |
|---|---|---|---|
| Babbage-pv7 (Vasil) V1 | e13 | e9 | Vasil re-costed V1 (`205665, 812, …`); pinned to the Vasil-era plutus, gone from current source |
| Babbage-pv7 V2 | e13 | e9 | first V2; the Vasil-era V2 175 |
| pv8 "Valentine" V1 | e51 | e107 | the Valentine bump; pinned to that release |
| pv8 "Valentine" V2 | e51 | e107 | " |
| Conway-pv9 (Chang) V1 | e163 | e646 | the Chang-era V1 175→… deployed value |
| Conway-pv9 (Chang) V2 | e163 | e646 | the Chang-era V2 |
| intra-pv8 V2 (preview-only) | — | e22 | a preview-specific intermediate V2 with no preprod analogue |

Why these cannot be made authoritative from current upstream:

- The plutus **semantics-variant JSONs** (`builtinCostModel{A..E}.json`) carry only
  the **latest** default coefficients at their pinned commit; variant A at HEAD
  already contains the SECP/serialiseData additions, so it does **not** preserve
  the distinct Vasil-pv7 vs Valentine-pv8 historical states.
- **cardano-ledger** sources cost models as `costModelParamsForTesting` (from
  `PlutusLedgerApi`) — explicitly **"for testing", not the deployed values** — and
  hard-codes only the init param *counts* (166/175/251), no historical vectors.
- **cardano-node** benchmark fixtures (`bench/tx-generator/data/protocol-parameters-v{8,9,10}.json`)
  and `cardano-node-tests` proposal payloads DO contain deployed-family integer
  arrays, but they are **engineering/test fixtures** (not a ledger source of
  truth), they are **next-fork-leaning** (e.g. they carry V2 at length **185**, the
  Plomin growth, not the historical **175**), and they conflate the pv7/pv8 states
  — so they do not cleanly isolate these exact historical vectors.

So the canonical source for these deployed historical pre-vanRossem V1/V2 cost
models remains the on-chain capture (koios `epoch_params`, ground truth). Keeping
them inline preserves byte-exactness without forcing a wrong value.

## The byte-exact gate

`AuthoritativeCostModelsTest` proves every authoritative ref reproduces the koios
ground truth byte-exactly at each change point, and pins the residue to exactly
these seven vectors. `SlimmedCostModelTableEqualsKoiosOracleTest` proves the live,
slimmed table reproduces the **frozen full-inline koios oracle**
(`test/resources/cost-model/koios-oracle/`) byte-exactly at every change point —
so the slimming changed no value the soak phase-2 sees.
