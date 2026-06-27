# Vendored SECP256k1 cost-model update-proposal fixtures

These three files are the **on-chain Plutus cost-model update proposals** for the
SECP256k1 builtins (`verifyEcdsaSecp256k1Signature`, `verifySchnorrSecp256k1Signature`),
vendored **verbatim** from **`input-output-hk/cardano-playground`** (the IOG
network-config repository — Apache-2.0), commit `3b3ebf8b06`, paths under
`docs/resources/`:

| vendored file | upstream path | what it carries |
|---|---|---|
| `secp256k1-disabled.json` | `docs/resources/plutus-costmodels-secp256k1-3.json` | The **Vasil / Babbage-pv7** PlutusV1 + PlutusV2 cost model: SECP builtins present in the parameter order but **disabled** — their cost coefficients set to the prohibitive placeholder `20000000000` (2e10), keeping them non-functional at the Vasil HF. |
| `secp256k1-enabled.json` | `docs/resources/plutus-costmodels-secp256k1-enabled.json` | The intra-pv8 PlutusV2 with SECP **enabled** at the real benchmarked costs (ecdsa cpu `35892428`, schnorr cpu `38887044`/`32947`), Ed25519 still at the Vasil value `9462713`/`1021`. |
| `secp-preprod-mainnet.json` | `docs/resources/cost-model-secp-preprod-mainnet.json` | The pv8 **"Valentine"** PlutusV1 + PlutusV2 cost model — SECP enabled **and** Ed25519 re-benched to `57996947`/`18975`; the cost-model update that accompanied the Valentine PV8 intra-era hard fork that un-gated SECP. |

## What they're for

They are the **authoritative upstream source** for five of the from-genesis
phase-2 soak's historical pre-vanRossem per-epoch V1/V2 cost-model vectors —
the vectors previously kept inline as the "irreducible koios residue". Each file's
`PlutusV1` / `PlutusV2` value is a **named** cost-model object (`{param-name:
value}`); `AuthoritativeCostModels.flattenSecpFixture` flattens it into the
canonical `CostModelParamOrder` wire order (the same `zip(order, values)` the
ledger applies, taking the prefix of names the proposal carries), reproducing the
on-chain vector **byte-exact**:

| `AuthoritativeCostModels` ref | source file + language | covers (koios change point) |
|---|---|---|
| `babbage-pv7-V1` | `secp256k1-disabled.json` PlutusV1 | preprod e13 / preview e9 |
| `babbage-pv7-V2` | `secp256k1-disabled.json` PlutusV2 | preprod e13 / preview e9 |
| `pv8-secp-enabled-V2` | `secp256k1-enabled.json` PlutusV2 | preview e22 |
| `pv8-valentine-V1` | `secp-preprod-mainnet.json` PlutusV1 | preprod e51 / preview e107 |
| `pv8-valentine-V2` | `secp-preprod-mainnet.json` PlutusV2 | preprod e51 / preview e107 |

The remaining historical vectors (Conway-pv9 "Chang" V1/V2) are the variant-B
flatten of the vendored plutus `builtinCostModelB.json` @ `252301c` — see
`AuthoritativeCostModels` and `cost-model/README-koios.md`.

## The 2e10 disable convention

`20000000000` is a deliberately prohibitive placeholder cost written into the
on-chain SECP positions at Vasil to keep the builtins non-functional (a validation
flaw was found in the SECP bindings just before Vasil, so rollout was postponed to
the Valentine PV8 intra-era HF). It is **not** plutus's code-level missing-parameter
default (which is `maxBound :: Int64`); it lives purely in the cost-model /
governance data. Upstream references: IntersectMBO/plutus
`plutus-ledger-api/src/PlutusLedgerApi/Common/ProtocolVersions.hs`
(`vasilPV = 7`, `valentinePV = 8`, "Valentine … enabled") +
`.../Common/Versions.hs` (`builtinsIntroducedIn` maps the two SECP funcs at
`valentinePV`); and the cardano-playground fixtures above carry the exact disabled
and enabled values.

Every value is gated byte-exact vs the frozen koios oracle by
`AuthoritativeCostModelsTest` and `SlimmedCostModelTableEqualsKoiosOracleTest`.
