# The per-epoch cost-model tables — fully authoritative, no koios residue

`{preprod,preview}-epoch-cost-models.json` are the per-epoch Plutus `cost_models`
sources for the from-genesis phase-2 soak (ADR-0027, task #128). They are now
**fully authoritative**: **every** vector is a string **reference**, resolved at
load time by `AuthoritativeCostModels.forRef` to a byte-exact upstream IOG/plutus
source — no third-party koios integer array remains inline.

## Authoritative refs

| ref string | source | covers |
|---|---|---|
| `alonzo-genesis` | cardano-playground `alonzo-genesis.json` (PlutusV1, flattened) @ `e18bf63` | Alonzo V1 166 — preprod e7 / preview e0 |
| `babbage-pv7-V1` | cardano-playground `plutus-costmodels-secp256k1-3.json` PlutusV1 (named, flattened) @ `3b3ebf8b06` | Babbage-pv7 (Vasil) V1 166 — preprod e13 / preview e9 |
| `babbage-pv7-V2` | cardano-playground `plutus-costmodels-secp256k1-3.json` PlutusV2 (named, flattened) | Babbage-pv7 (Vasil) V2 175 — SECP **disabled** (2e10) — preprod e13 / preview e9 |
| `pv8-secp-enabled-V2` | cardano-playground `plutus-costmodels-secp256k1-enabled.json` PlutusV2 (flattened) | intra-pv8 V2 175 — SECP **enabled**, Ed25519 still Vasil — preview e22 |
| `pv8-valentine-V1` | cardano-playground `cost-model-secp-preprod-mainnet.json` PlutusV1 (flattened) | pv8 Valentine V1 166 — preprod e51 / preview e107 |
| `pv8-valentine-V2` | cardano-playground `cost-model-secp-preprod-mainnet.json` PlutusV2 (flattened) | pv8 Valentine V2 175 — preprod e51 / preview e107 |
| `conway-pv9-V1` | plutus `builtinCostModelB.json` flattened (V1, prefix 166) @ `252301c` | Conway-pv9 (Chang) V1 166 — preprod e163 / preview e646 |
| `conway-pv9-V2` | plutus `builtinCostModelB.json` flattened (V2, prefix 175) @ `252301c` | Conway-pv9 (Chang) V2 175 — preprod e163 / preview e646 |
| `conway-genesis` | cardano-playground `conway-genesis.json` `plutusV3CostModel` @ `e18bf63` | Conway V3 251 — preprod e163 / preview e646 |
| `v3-growth-297` | `conway-genesis` V3-251 ++ plutus variant-E[251:296] | intra-pv9 V3 297 — preprod e180 / preview e736 |
| `vanRossem-V1` | plutus `builtinCostModelD.json` flattened (V1) @ `252301c` | PV11 V1 332 — preprod e289 / preview e1270 |
| `vanRossem-V2` | plutus `builtinCostModelD.json` flattened (V2) @ `252301c` | PV11 V2 332 — preprod e289 / preview e1270 |
| `vanRossem-V3` | plutus `builtinCostModelE.json` flattened (V3) @ `252301c` | PV11 V3 350 — preprod e289 / preview e1270 |

## The history sweep that removed the residue

The seven pre-vanRossem V1/V2 vectors (Babbage-pv7 V1/V2, the intra-pv8
SECP-enabled V2, pv8 "Valentine" V1/V2, Conway-pv9 "Chang" V1/V2) were previously
kept inline as the "irreducible koios residue", on the belief that no current
upstream source carried them. The `work/variant-ab-costmodels` sweep found a
byte-exact authoritative source for **every** one:

- **The deployed Vasil/Valentine crypto coefficients are the on-chain SECP
  cost-model UPDATE PROPOSALS.** When SECP was added at Vasil it was deployed
  *disabled* — the on-chain PlutusV2 `cost_models` set the SECP coefficients to a
  prohibitive `20000000000` placeholder; the Valentine PV8 intra-era hard fork
  un-gated SECP and a cost-model update replaced the placeholder with real costs.
  IOG published these exact proposals in `input-output-hk/cardano-playground`
  (`docs/resources/`), vendored under `cost-model/secp-update-proposals/` and
  flattened in the canonical `CostModelParamOrder`. The plutus *benchmark* defaults
  (`builtinCostModelA.json`) re-measured the SECP/Ed25519 costs after Vasil, which
  the test networks never re-deployed — which is why these vectors are NOT in the
  variant JSONs but ARE in the cardano-playground proposals.
- **The Chang V1/V2 are the variant-B flatten prefix.** The first 166/175 leaves of
  the vendored `252301c` `builtinCostModelB.json` flatten equal the deployed
  Conway-pv9 V1/V2 byte-exact (stable from plutus 1.29.0.0, the variant-split
  release).

So the earlier note (below, superseded) was wrong that "no current upstream source
carries them" — the gap was that the prior investigation only checked plutus
*master* + the current variant JSONs, missing the cardano-playground SECP proposals
and the plutus git history.

## The byte-exact gates

`AuthoritativeCostModelsTest` proves every ref reproduces the frozen koios ground
truth byte-exactly at each change point, and asserts the residue is now **empty**.
`SlimmedCostModelTableEqualsKoiosOracleTest` proves the live, fully-referenced table
reproduces the frozen full-inline koios oracle (`test/resources/cost-model/koios-oracle/`)
byte-exactly at every change point — so referencing changed no value the soak
phase-2 sees.
