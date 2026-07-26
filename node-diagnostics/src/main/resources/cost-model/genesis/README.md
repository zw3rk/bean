# Vendored authoritative genesis cost-model sources

These per-network `alonzo-genesis.json` and `conway-genesis.json` files are
vendored **verbatim** from **`input-output-hk/cardano-playground`** (the IOG
network-config repository — Apache-2.0), commit
`e18bf6327fa9956c907739d049e9b3ec0c6a7dd6`, paths
`docs/environments/{preview,preprod}/{alonzo,conway}-genesis.json`.

They are the **authoritative upstream source** for two of the from-genesis
phase-2 soak's per-epoch Plutus cost-model vectors (task #128 — replacing the
third-party koios-vendored tables with authoritative IOG/ledger sources where
those sources cover them):

| genesis field | flattened cost model | covers (koios change point) |
|---|---|---|
| `alonzo-genesis.json` → `costModels.PlutusV1` (named) | PlutusV1 166 (the Alonzo HF seed) | preprod e7 / preview e0 |
| `conway-genesis.json` → `plutusV3CostModel` (flat 251) | PlutusV3 251 (the Conway/Chang HF seed) | preprod e163 / preview e646 |

`AuthoritativeCostModels` flattens the alonzo `PlutusV1` named object into the
canonical wire order (via `AlonzoGenesisCostModels`) and reads the conway
`plutusV3CostModel` flat array directly. Both were verified **byte-identical** to
the koios-captured vectors at those change points (the `AuthoritativeCostModelsTest`
gate) — so the koios tables no longer carry them.

The **vanRossem** V1/V2/V3 (332/332/350) cost models are NOT here: they are the
*current* deployed defaults and are flattened directly from the vendored upstream
`plutus` semantics-variant cost-model JSONs (`plutus-uplc/.../builtinCostModel{D,E}.json`
@ `252301c`) via `CostModelFromFlat.flatten`. The genuinely *historical*
intra-Babbage / Conway-pv9 V1/V2 vectors are sourced from the cardano-playground
SECP cost-model update proposals (vendored under `cost-model/secp-update-proposals/`)
and the variant-B flatten — there is no longer any inline koios residue; see
`cost-model/README-koios.md`.
