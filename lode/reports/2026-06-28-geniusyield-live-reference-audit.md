---
type: Report
title: "GeniusYield live reference audit"
---

# GeniusYield live reference audit

Date: 2026-06-28
Scope: close the GeniusYield V1/V1.1 live reference/config verification gap for the official source
set pinned in [geniusyield.md](../research/dex/geniusyield.md). This does not claim decoder
readiness; V2 deployment refs/config, order datum fixtures, redeemers, fills/cancels, and external
oracle rows remain separate open todos.

## Primary source pins

Official source:

```text
repo: https://github.com/geniusyield/dex-contracts-api
revision: 421b673bab0d0b3970aa1f30d475384416b87b74
geniusyield-dex-api/src/GeniusYield/Api/Dex/Constants.hs: lines 21-35 pin V1/V1.1 mainnet refs
geniusyield-dex-api/src/GeniusYield/Api/Dex/Constants.hs: lines 55-61 pin V1/V1.1 mainnet config addresses
```

Pinned blobs:

```text
geniusyield-dex-api/src/GeniusYield/Api/Dex/Constants.hs: 09f6e3b98510615a92faa56845e3dcaaf9c8348a
geniusyield-onchain/src/GeniusYield/OnChain/DEX/PartialOrder/Types.hs: ec68c85ea4f917adac22ad96b968039a0d3d3af9
dex-v2-contracts/plutus.json: 51d236189d9f66f3d0f7ca09a2b944cd47ff8122
dex-v2-contracts/lib/geniusyield/dex_v2/types/order.ak: 800445380528529c7ae6c75b1687d11995b57451
```

V2 script hashes from `dex-v2-contracts/plutus.json` at the pinned revision:

| validator | hash |
| --- | --- |
| order mint | `757fbf9389a9d65b5a6d5174614080afa6007e43614bf990fc2404b2` |
| order spend | `b3d5336486b95c0111e21acb79b03363f33313c03b0cf82b9d0a71f4` |
| stake cancel | `bdbd054ac6fdc478fdaa42952214752183dd99defed59be2c29cc4cf` |
| stake fill | `4cdd598594717af96c8629a43f87538b664a9997bd078e45b64a3bf8` |

`plutus.json` provides V2 script hashes and schema, but not a complete mainnet deployment record with
config address, reference inputs, or ref NFT.

Follow-up fixture work persists these four unique V2 hashes under
`bean-index/src/test/resources/dex/geniusyield/v2/plutus-script-hashes.properties`, including the 10
manifest title entries that map onto them. The fixture deliberately records
`mainnet_deployment_refs_verified=false`, `mainnet_config_ref_verified=false`, and
`mainnet_ref_nft_verified=false`.

## Live mainnet queries

Reference input query shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/utxo_info' \
  -H 'content-type: application/json' \
  -d '{"_utxo_refs":["<source-listed refs>"]}' |
  jq -r '.[] | [.tx_hash+"#"+(.tx_index|tostring), .address, (.value|tostring),
    (.datum_hash // "-"), (.inline_datum.present // false), (.reference_script // false),
    ((.asset_list // [])|length|tostring)] | @tsv'
```

Observed live reference inputs:

| surface | ref | address | lovelace | datum hash | inline datum | reference script | assets |
| --- | --- | --- | ---: | --- | --- | --- | ---: |
| V1 mint ref | `062f97b0e64130bc18b4a227299a62d6d59a4ea852a4c90db3de2204a2cd19ea#1` | `addr1w9gexmeunzsykesf42d4eqet5yvzeap6trjnflxqtkcf66g5740fw` | 20688000 | - | false | false | 0 |
| V1 validator ref | `062f97b0e64130bc18b4a227299a62d6d59a4ea852a4c90db3de2204a2cd19ea#2` | `addr1w9gexmeunzsykesf42d4eqet5yvzeap6trjnflxqtkcf66g5740fw` | 22351660 | - | false | false | 0 |
| V1.1 mint ref | `c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#1` | `addr1w9gexmeunzsykesf42d4eqet5yvzeap6trjnflxqtkcf66g5740fw` | 20688000 | - | false | false | 0 |
| V1.1 validator ref | `c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#2` | `addr1w9gexmeunzsykesf42d4eqet5yvzeap6trjnflxqtkcf66g5740fw` | 22351660 | - | false | false | 0 |

Koios confirms the source-listed refs are live UTxOs, but reports `reference_script=false`; do not
infer script bytes from these rows without a second source.

Config-address query shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_info' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<source-listed config addresses>"]}' |
  jq -r '.[] | [.address, (.script_address|tostring), (.balance|tostring),
    ((.utxo_set // [])|length|tostring), .utxo_set[0].tx_hash+"#"+(.utxo_set[0].tx_index|tostring),
    (.utxo_set[0].value|tostring), (.utxo_set[0].datum_hash // "-"),
    ((.utxo_set[0].asset_list // []) | map(.policy_id+"."+.asset_name+":"+(.quantity|tostring)) | join(","))] | @tsv'
```

Observed live config UTxOs:

| surface | address | script | UTxOs | sample ref | lovelace | datum hash | asset |
| --- | --- | --- | ---: | --- | ---: | --- | --- |
| V1 config | `addr1w9zr09hgj7z6vz3d7wnxw0u4x30arsp5k8avlcm84utptls8uqd0z` | true | 1 | `18722887e72afbb28dd4f24b401ea95af7c178148a3488d03adf582e0a0879ff#0` | 2133450 | `8aacd7703f99506ba57035dcc5f8eb7d62efce97f0cf34b2388d7ac286f6b123` | `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2.4aff78908ef2dce98bfe435fb3fd2529747b1c4564dff5adebedf4e46d0fc63d:1` |
| V1.1 config | `addr1wxcqkdhe7qcfkqcnhlvepe7zmevdtsttv8vdfqlxrztaq2gge58rd` | true | 1 | `c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#0` | 2133450 | `eb5c57f92ac451f74921628c3300896391cb4457c60893485d382ac39ec432cc` | `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2.682fd5d4b0d834a3aa219880fa193869b946ffb80dba5532abca0910c55ad5cd:1` |

Both config UTxOs have inline datum payloads in the Koios response. Follow-up fixture work now persists
the full datum bytes under `bean-index/src/test/resources/dex/geniusyield/config/` and verifies them in
`GeniusYieldFixtureSeedTest`, including datum hashes, ref NFTs, signer fields, fee fields, and the
guard that config seeds do not imply public `GENIUSYIELD` registry coverage.

Follow-up fixture work also persists the four source-listed V1/V1.1 mint/validator reference UTxOs
under `bean-index/src/test/resources/dex/geniusyield/references/` and verifies their shared address
credential, coin values, block metadata, and Koios-reported no-datum/no-reference-script/no-asset
shape. This records the live UTxO shape only; script bytes still require a second source if future
decoder work needs them.

## Decision

The GeniusYield V1/V1.1 mainnet config addresses, ref NFTs, mint refs, and validator refs are
source-pinned and live-confirmed. GeniusYield remains an order-book / partial-order decoder target,
not a pool-reserve decoder target.

Remaining work:

- obtain V2 mainnet deployment refs/config/ref NFT from a primary or live-confirmed source;
- capture live V1/V1.1/V2 order UTxOs with full datum bytes and order NFTs;
- capture partial-fill, complete-fill, cancel, multi-order fill, fee-payout, and oracle-priced fill
  transactions;
- add malformed/wrong-ref/missing-config negatives;
- decide the order-book trade schema/API shape before public registration;
- obtain an external GeniusYield app/API/oracle comparison row.
