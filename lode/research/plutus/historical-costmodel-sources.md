---
type: Research
title: "Authoritative non-koios sources for the 7 historical pre-vanRossem Plutus V1/V2 cost models"
---

# Authoritative non-koios sources for the 7 historical pre-vanRossem cost models

**Bottom line.** The `cost-model/README-koios.md` claim that these seven pre-vanRossem
V1/V2 vectors are an *"irreducible koios residue … NO current upstream source carries
them"* is **wrong**. **All seven are byte-exact reproducible from at least one
authoritative non-koios source** — most of them from sources already on disk in this
repo set or in bean's own vendored data. Verified by full 166/175-int array byte-compare
against the frozen koios oracle (`node-app/src/test/resources/cost-model/koios-oracle/`).

This was produced as a **rule-11 cross-check**, independently of the README's slimming,
and reconciles two research passes (plutus-git + bean-vendored vs config-repos/db-sync/online).

## Reconciliation (rule 11, final — IMPLEMENTED in `31188437a`)

Two independent passes ran in parallel and **agreed**: all 7 vectors are byte-exact
reproducible from authoritative non-koios sources, and **koios is strictly downstream**
(node → db-sync → koios; koios's `epoch_params.sql` re-serves db-sync's `cost_model.costs`
verbatim, adding no values of its own). They differed only on *which* IOG source to vendor
for the 4 crypto-coefficient vectors:

- **This pass** found the **cardano-node in-repo db-sync dump** (`bench/cardano-profile/data/db-sync/cost_model.json`, ids 77/111/239) — a byte-exact primary, and the proof that koios is downstream.
- **The sibling pass** found the **cardano-playground SECP update-proposal fixtures** (`docs/resources/plutus-costmodels-secp256k1-*.json`, `cost-model-secp-preprod-mainnet.json` @ `3b3ebf8b06`) — the same IOG config repo bean already vendors genesis from.

**The implemented solution uses cardano-playground** (consistent provenance with the genesis
vendoring) for the crypto-coefficient vectors + **plutus `builtinCostModelB` flatten** for the
Chang V1/V2 — vendored verbatim under `cost-model/secp-update-proposals/` (byte-identical to
upstream, cmp-verified). The db-sync dump above stands as the confirmed **alternative primary
source / cross-check**. The koios inline residue is now **0** (`AuthoritativeCostModelsTest`
asserts the residue is empty; `SlimmedCostModelTableEqualsKoiosOracleTest` holds the byte-exact
gate vs the frozen oracle). The earlier "irreducible koios residue" claim is fully retired.

| # | vector (preprod / preview epoch) | best authoritative non-koios source | byte-exact (verified) |
|---|---|---|---|
| 1 | pv7 Vasil V1 (166) — e13 / e9 | cardano-node db-sync dump `cost_model.json` id=77 `.PlutusV1` | **YES** |
| 2 | pv7 Vasil V2 (175) — e13 / e9 | cardano-node db-sync dump id=77 `.PlutusV2` | **YES** |
| 3 | pv8 Valentine V1 (166) — e51 / e107 | **bean's vendored variant-A flatten** *and* db-sync id=111 `.PlutusV1` | **YES** |
| 4 | pv8 Valentine V2 (175) — e51 / e107 | cardano-node db-sync dump id=111 `.PlutusV2` | **YES** |
| 5 | pv9 Chang V1 (166) — e163 / e646 | **bean's vendored variant-B flatten** *and* db-sync id=239 `.PlutusV1` | **YES** |
| 6 | pv9 Chang V2 (175) — e163 / e646 | **bean's vendored variant-B flatten** *and* db-sync id=239 `.PlutusV2` | **YES** |
| 7 | preview-only intra-pv8 V2 (175) — e22 | plutus `node/1.35.4` blob *and* playground `plutus-costmodels-secp256k1-enabled.json` | **YES** |

So the inline koios residue can drop from **7 → 0**. Three (rows 3, 5, 6) need **no new
vendored data at all** — bean already ships the plutus variant JSONs that reproduce them.

---

## 0. The targets reduce to 7 distinct states (preview reuses preprod)

The 7 are the cost-model change-point vectors in the koios ground truth. Cross-comparing
preview vs preprod (byte diff): **preview reuses preprod's pv7/pv8/pv9 V1/V2 vectors
byte-for-byte** (preview e9==preprod e13; e107==e51; e646==e163). The only preview-unique
residue is the **intra-pv8 V2 at e22**. So the actual search space is the 7 above (3 V1, 4 V2).

Distinguishing tails:
- pv7-V1 `…9462713,1021,10`; pv7-V2 `…20000000000,20000000000,9462713,1021,10,20000000000,0,20000000000`
- pv8-V1 `…57996947,18975,10`; pv8-V2 `…35892428,10,57996947,18975,10,38887044,32947,10`
- pv9-V1 `…53384111,14333,10`; pv9-V2 `…43053543,10,53384111,14333,10,43574283,26308,10`
- preview-e22-V2 `…35892428,10,9462713,1021,10,38887044,32947,10`

## 1. Every difference between the historical states is a *signature-verification* builtin

The deployed states form a chain that touches only `verifyEd25519Signature`,
`verifyEcdsaSecp256k1Signature`, `verifySchnorrSecp256k1Signature`:

- **pv7 → pv8 ("Valentine"): exactly 2 coefficients** — `verifyEd25519Signature` cpu
  intercept (9462713 → **57996947**) and slope (1021 → **18975**), in both V1 (idx 163/164) and
  V2 (idx 169/170). The Valentine intra-epoch re-cost of Ed25519 verification.
- **pv7-V2** carries the secp256k1 cost positions as the **`20000000000` "not-yet-benchmarked /
  prohibitively-high" placeholder** (SECP was on the V2 wire but uncosted at Vasil).
- **preview intra-pv8 V2 (e22)** = pv7-V2 with the 5 SECP placeholders replaced by real costs
  (35892428,10 / 38887044,32947,10) but `verifyEd25519` still pre-Valentine — the intermediate
  state captured by plutus `node/1.35.4`.
- **pv8-V2** = preview-e22-V2 + the Valentine Ed25519 bump; its secp256k1 costs are **frozen** to
  the `node/1.35.4` values. Current upstream variant A later **re-benchmarked** SECP to
  35190005 / 39121781,32260 with no matching on-chain re-cost — so pv7-V2/pv8-V2 are **hybrids no
  current plutus default produces**, but are preserved verbatim in the on-chain capture and its
  published mirrors.

This is why the *current* plutus variant JSONs reproduce only rows 3/5/6 exactly (their sig
leaves happen to coincide with the deployed value); the on-chain capture (db-sync / playground)
is needed for the frozen-sig vectors.

## 2. Sources, with exact citations (all byte-verified)

### 2a. cardano-node's own db-sync dump — covers rows 1–6, *in-repo, local*

`/Users/angerman/Projects/iohk/cardano-node/bench/cardano-profile/data/db-sync/cost_model.json`
(committed `ded8335a2`, 2025-03-14). A verbatim `psql COPY` of the db-sync `cost_model` table
(`id`, `hash`, `costs{PlutusV1,PlutusV2,PlutusV3}`) from `PGDATABASE=mainnet` (see the sibling
`db-sync.sql`). Cost-model arrays are **network-independent** (the same plutus-derived values are
deployed on preprod/preview/mainnet), so the mainnet rows byte-match our preprod/preview residue:

- **id=77** = pv7 (Vasil) → rows 1, 2 — **byte-exact**
- **id=111** = pv8 (Valentine) → rows 3, 4 — **byte-exact**
- **id=232 / 239 / 260** = pv9 (Chang; V1/V2 identical across all three; 239 is the mainnet-enacted
  Chang model) → rows 5, 6 — **byte-exact**

The sibling `epoch_param.json` ties them to mainnet epochs (e366→77, e394→111, e507→239),
confirming the per-era deployment. Row 7 is correctly **absent** (a preview-only intermediate that
never existed on mainnet).

### 2b. bean's already-vendored plutus variant JSONs — covers rows 3, 5, 6 with NO new data

bean vendors the plutus semantics-variant cost JSONs at
`plutus-uplc/src/main/resources/cost-model/builtinCostModel{A,B,…}.json` +
`cekMachineCosts{A,E}.json` (@ `252301c`) and the canonical ParamName order at
`…/cost-model/param-order/plutus-V{1,2}.txt`. Flattening (bean's `CostModelFromFlat.flatten` /
`collect{Machine,Builtin}Leaves`) onto the **per-language** ParamName order reproduces:

- **pv8-V1** == `flatten(V1order[:166], VARIANT_A)` (`builtinCostModelA` + `cekMachineCostsA`) — byte-exact
- **pv9-V1** == `flatten(V1order[:166], VARIANT_B)` and **pv9-V2** == `flatten(V2order[:175], VARIANT_B)`
  (`builtinCostModelB` + `cekMachineCostsE`) — both byte-exact

bean's `CostModelTemplate.forLanguageAndProtocol` already selects exactly these (V1/V2 → A for
PV<9, B for 9≤PV<11). `cekMachineCostsE.json` is verified byte-identical to upstream
`cekMachineCostsB.json`, so the variant-B machine costs are correctly represented. The deployed
pv9-V2 (175) is the first 175 of the 185-name V2 order; positions 175–184
(`integerToByteString`/`byteStringToInteger`) are the later intra-Conway growth, correctly excluded
— the same prefix-truncation bean already does for `v3-growth-297`.

**Pitfall that produced the README's wrong conclusion:** the V1 ParamName order is **not** the
166-prefix of the V2 order — V1's 166-name order ends at `verifyEd25519Signature`, while V2 continues
into the SECP + integer↔bytestring tail. Flattening V1 against the V2 prefix mismatches by ~28
positions and makes pv9-V1 look unreproducible. bean's `plutus-V1.txt[:166]` is the correct order
(verified byte-identical to upstream `1.32.0.0` `PlutusLedgerApi.V1.ParamName`).

### 2c. cardano-playground published resource files — covers all 7 (online, true flat or named)

`input-output-hk/cardano-playground`, `static/book.play.dev.cardano.org/resources/`:

- `cost-model-fork-conway.json` @ `184515cfdb…` (2024-07-30) — **true inline flat array**
  `{"PlutusV1":[…166…],"PlutusV2":[…175…]}` — byte-exact for rows 5, 6.
- `cost-model-secp-preprod-mainnet.json` @ `3b3ebf8b06…` (2023-11-17) — named map; flattened in
  ParamName order, byte-exact for rows 3, 4.
- `plutus-costmodels-secp256k1-3.json` @ `3b3ebf8b06…` — named map; byte-exact for rows 1, 2.
- `plutus-costmodels-secp256k1-enabled.json` @ `3b3ebf8b06…` — named map; PlutusV2 byte-exact for
  **row 7** (the preview intra-pv8 V2; tail `…9462713,1021,10,38887044,32947,10`).

(A WebFetch of `cost-model-fork-conway.json` mis-reports lengths 176/179 — a markdown-converter
artifact; the raw `curl`+`jq` file is exactly 166/175 and byte-matches.)

### 2d. plutus git history — corroborates rows 1, 7 verbatim; explains 2, 4

`IntersectMBO/plutus` (local checkout, tip 2024-01, ≤`1.19.0.0`; later tags fetched from GitHub):

- `defaultCostModelParams.json` / `builtinCostModel.json` @ **`node/1.35.4`** (2022-09; blob
  `cd5e09bb4…`) flattens **byte-exact to row 7** (preview intra-pv8 V2) over the full 175-array.
- The same era's golden's V1 prefix is byte-exact for **row 1** (pv7-V1).
- pv7-V2 / pv8-V2 (rows 2, 4) are off from *every* plutus tag only on the sig builtins — the
  `20000000000` placeholder and the frozen-secp256k1 values appear in no plutus golden, confirming
  they are an on-chain-frozen state, not a plutus-library default.
- Chang (rows 5, 6) post-date the local checkout; fetching `1.29.0.0`..`1.39.0.0` variant-B JSON
  from GitHub reproduces them byte-exact (variant B is content-stable across that range).

### 2e. Emurgo CSL — secondary corroboration for pv7

`Emurgo/cardano-serialization-lib` @ `11.0.0` ("Vasil"),
`rust/src/tx_builder_constants.rs` → `plutus_vasil_cost_models()` is byte-exact for rows 1, 2 (its
own test pins V1=166, V2=175). CSL ≥14.0.0 removed `TxBuilderConstants`; pin 11.x–13.x.

### Sources that do NOT carry the residue (checked, negative)

- IOG `book.world.dev.cardano.org/environments/{net}/conway-genesis.json` and
  `cardano-configurations` / archived `cardano-world` genesis configs carry **only** the
  initial-Alonzo V1 (head 197209) and the Conway V3-251 — the pv7/pv8/pv9 **V1/V2** were carried
  into Conway from Babbage *chain state*, not re-specified in any deployed genesis/config file.
- cardano-ledger sources cost models as `costModelParamsForTesting` (explicitly *not* deployed
  values) and hard-codes only param *counts* — confirmed in the local 2023-10 checkout.
- The plutus repo's `defaultCostModelParams.json` test golden is a **static engineering fixture**:
  byte-identical from `node/1.35.4` (2022-09) through `1.9.0.0` (2023-07), then jumps to 223 keys —
  it never carried the distinct pv7-V2/pv8-V2 deployed states.

## 3. The true PRIMARY source + provenance chain

Two source classes:

1. **The cost-function *shape* + benchmark-fitted coefficients** (everything but the frozen sig
   leaves) are authoritative from **`IntersectMBO/plutus`** — the `defaultCostModelParamsForVariant`
   flatten of `builtinCostModel{A,B}.json`, exactly what bean vendors @ `252301c`. This is why
   rows 3/5/6 reproduce from bean's own data.
2. **The signature-builtin states** (the `20000000000` placeholder, the Valentine Ed25519 bump, the
   frozen secp256k1 costs) are **not a plutus default** — they are values *frozen on-chain*. The
   authoritative carrier is the **deployed ledger state** (`cost_models[langId]`), set by the era HF
   config / on-chain pparam-update proposals (Babbage genesis-key-signed updates for Vasil/Valentine;
   Conway HF for Chang).

**Provenance chain (verified): node → db-sync → koios.**
1. The **node** holds the enacted `costmdls` per epoch in ledger state (flat `[*int]` keyed by
   language id 0/1/2). cardano-ledger flattens the plutus per-builtin model into the fixed ParamName
   order (pre-v9: V1=166, V2=175; variable from Conway/v9).
2. **cardano-db-sync** ingests it into the `cost_model` table (`id`, `hash` blake2b-256, `costs`
   jsonb) + `epoch_param.cost_model_id` FK. The local `cost_model.json` dump *is* these rows.
3. **koios** is a thin REST layer over db-sync: `epoch_params.sql` does
   `LEFT JOIN cost_model cm ON cm.id = ep.cost_model_id` and returns `cm.costs AS cost_models`
   verbatim — it adds no cost-model values of its own.

So koios is strictly downstream. The most direct non-koios byte-exact paths: (a)
`cardano-cli query protocol-parameters` against a synced node; (b) the db-sync `cost_model.costs`
jsonb (exactly the in-repo `cost_model.json`); (c) the published `cardano-playground` files; (d) for
the shape+non-sig coefficients, bean's vendored plutus variant JSONs.

## 4. Recommendation for `AuthoritativeCostModels` / the koios table

The inline koios residue can be eliminated entirely. Lowest-risk, highest-value first:

- **Rows 3, 5, 6 (pv8-V1, pv9-V1, pv9-V2)** → authoritative refs from **bean's existing vendored
  variant JSONs**, no new data: `flatten(PLUTUS_V1[:166], VARIANT_A)`, `flatten(PLUTUS_V1[:166],
  VARIANT_B)`, `flatten(PLUTUS_V2[:175], VARIANT_B)`. `CostModelFromFlat.flatten` already exists; it
  needs only a length-truncated name list (or a `flatten(language, template, count)` overload) to
  emit the 166/175 deployed prefix instead of the full 332.
- **Rows 1, 2, 4 (pv7-V1/V2, pv8-V2)** → vendor the **db-sync `cost_model.json`** ids 77/111
  (already a verbatim on-chain capture, in the cardano-node repo) — a node-derived, non-koios source
  for the frozen-sig states. Or keep inline (they remain valid on-chain ground truth).
- **Row 7 (preview intra-pv8 V2)** → recoverable verbatim from plutus `node/1.35.4` or playground
  `plutus-costmodels-secp256k1-enabled.json`; or keep inline.

This preserves the byte-exact gate (`AuthoritativeCostModelsTest` /
`SlimmedCostModelTableEqualsKoiosOracleTest`) while removing the "irreducible koios residue" framing,
which the evidence above contradicts.
