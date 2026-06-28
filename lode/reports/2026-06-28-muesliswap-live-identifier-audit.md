---
type: Report
title: "MuesliSwap live identifier audit"
---

# MuesliSwap live identifier audit

Date: 2026-06-28
Scope: close the MuesliSwap deployed-identifier research gap for the official source set already
pinned in [muesliswap.md](../research/dex/muesliswap.md). This does not claim decoder readiness;
golden vectors, datum bytes, redeemers, matched-order transactions, old/new pool pairs, and oracle
comparison rows remain separate open todos.

## Primary source pins

Official order-book source:

```text
repo: https://github.com/MuesliSwapTeam/muesliswap-cardano-contracts
revision: bdd5b2f344697b3d866d12918e1a03c9009bc3e9
order_validator_v1.addr: addr1w84psng20ejqcj6a4gljemu9re65waefct7cnahlhmtcwnq63kxyq
order_validator_v1.1.addr: addr1wy2mjh76em44qurn5x73nzqrxua7ataasftql0u2h6g88lc3gtgpz
```

Official AMM source:

```text
repo: https://github.com/MuesliSwapTeam/muesliswap-cardano-pool-contracts
revision: 19f5418d385f698b5caa758b5dc9804d52e89aed
dex/plutus/pool.addr: addr1z9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7rshnr04ple6jjfc0cvcmcpcxmsh576v7j2mjk8tw890vespzvgwd
dex/plutus/pool_without_stake_key.addr: addr1w9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7qkh3tzd
dex/plutus/batch_order.addr: addr1w9e7m6yn74r7m0f9mf548ldr8j4v6q05gprey2lhch8tj5gsvyte9
dex/plutus/nft_policyid: 909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f
dex/plutus/lp_policyid: af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f
dex/plutus/factory_policyid: de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f
```

## Live mainnet query

Command shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_info' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<addresses above>"]}' |
  jq -r '.[] | [.address, .script_address, (.utxo_set|length),
    (if (.utxo_set|length)>0 then .utxo_set[0].tx_hash+"#"+(.utxo_set[0].tx_index|tostring) else "-" end),
    (if (.utxo_set|length)>0 then (.utxo_set[0].value|tostring) else "-" end),
    (if (.utxo_set|length)>0 then (.utxo_set[0].datum_hash // "-") else "-" end),
    (if (.utxo_set|length)>0 then ((.utxo_set[0].asset_list // [])|length|tostring) else "-" end)] | @tsv'
```

Observed live rows:

| surface | address | script | live UTxOs | sample ref | sample lovelace | sample datum hash | sample asset count |
| --- | --- | --- | ---: | --- | ---: | --- | ---: |
| Order V1 | `addr1w84psng20ejqcj6a4gljemu9re65waefct7cnahlhmtcwnq63kxyq` | true | 31 | `76f3f1e5cd09910afe9135b08c2e94986c96e242ae505b836fbc9e410234dc03#0` | 5000000 | - | 0 |
| Order V1.1 | `addr1wy2mjh76em44qurn5x73nzqrxua7ataasftql0u2h6g88lc3gtgpz` | true | 3481 | `aa396017694d321766bb9d0e9015d641b198bcb80a3c8e77ea15cf5845467a9f#0` | 1900000 | `b82abf8810614349470af5f822217644f8e4ff7c6494b4bcbe3069331e301ed0` | 1 |
| AMM pool | `addr1z9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7rshnr04ple6jjfc0cvcmcpcxmsh576v7j2mjk8tw890vespzvgwd` | true | 33 | `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2` | 3566868 | `0963890ce6dbfe95ce46bfff69040806fc2ac61dda65b8d4ee5ee09d2b498b65` | 3 |
| AMM batch order | `addr1w9e7m6yn74r7m0f9mf548ldr8j4v6q05gprey2lhch8tj5gsvyte9` | true | 61 | `a6cfaa54d3dbe9b219ddf874f30fd48278e6c4009bdc30306dcf908576c07921#0` | 4000000 | `9584aacceeb2af339830dc5ae7037a44e399b57183e606a509043d6166c394b1` | 1 |
| AMM pool without stake key | `addr1w9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7qkh3tzd` | not returned | 0 | - | - | - | - |

For the AMM pool sample, the first returned UTxO includes:

- NFT policy `909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f`, quantity `1`.
- Liquidity-like asset policy `a8512101cb1163cc218e616bb4d4070349a1c9395313f1323cc58363`, quantity `684954`.
- Factory policy `de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f`, token name
  `4d7565736c69537761705f414d4d`, quantity `1`.

For the AMM batch-order sample, the first returned UTxO includes LP policy
`af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f`, quantity `242`.

## Decision

The known official MuesliSwap order-book V1/V1.1 addresses and AMM pool/batch-order addresses are
now source-pinned and live-confirmed on mainnet. The initial implementation scope remains AMM
constant-product pools only; legacy order-book support needs a separate tx-context row shape.

Remaining work:

- fetch datum bytes for hash-only order-book samples; AMM pool and batch-order datum bytes are now
  pinned under `bean-index/src/test/resources/dex/muesliswap/` and verified by
  `MuesliSwapFixtureSeedTest`;
- capture old/new AMM swap pool pairs and batch-order spend fixtures;
- capture matched and canceled order-book transactions;
- add malformed/wrong-address negatives;
- obtain an external app/API/oracle comparison row before public registration.
