---
type: Report
title: "WingRiders live identifier audit"
---

# WingRiders live identifier audit

Date: 2026-06-28
Scope: close the WingRiders deployed-identifier research gap for the official source set already
pinned in [wingriders.md](../research/dex/wingriders.md). This does not claim decoder readiness;
golden vectors, old/new pool pairs, request datum fixtures, non-swap spends, and external oracle rows
remain separate open todos.

## Primary source pins

Official datum schema source:

```text
repo: https://github.com/WingRiders/cardano-datum-registry
revision: 5b283330424a1b4a8a1a89d3e922f90a6c130679
projects/WingRidersDexV2/pool.cddl: 48048c4dee1fe030e14219ef9966057c0e1dbd45
projects/WingRidersDexV2/request.cddl: a6210f865c8410897a4fe690a474178a136f5ced
```

Official Blockfrost adapter source:

```text
repo: https://github.com/WingRiders/dex-blockfrost-adapter
revision: 99a1c7106dfcc2c32ff62345991608f222ad92a8
src/constants.ts: 5ff762895f4ee5a61628df4f69052234537a1100
src/adapter.ts: derives pool maps by scanning validity-token addresses and verifying datums
```

Official contract source:

```text
repo: https://github.com/WingRiders/dex-v2-contracts
revision: 280a9e895077ab746c2713880efba79038fea50f
src/DEX/Constants.hs: 3819eb6cfe007e7b233a30307d7b4f6569e6576d
scripts/ExportDEX.hs: 885dc8efa8e63aa21d57b928027faee14d61bd7d
src/DEX/Pool.hs: 59114a92f1a82c7dbca93f55ab5aff01bf78d550
src/DEX/Request.hs: c496307552609c472575f70ec63d573d13f7a5ef
```

Official serializer source:

```text
repo: https://github.com/WingRiders/dex-serializer
revision: acc572a40acc498a8843db79e2d3afa409f509b1
```

## Source-listed identifiers

`dex-blockfrost-adapter/src/constants.ts` lists:

| surface | identifier |
| --- | --- |
| Constant-product liquidity policy | `026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570` |
| Constant-product validity token | `026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.4c` |
| Stableswap liquidity policy | `980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93` |
| Stableswap validity token | `980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93.4c` |
| Constant-product request script hash | `86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959` |
| Stableswap request script hash | `c5e0385012d5f010b1dc7ab42ba632944052de232051ec6ce3bfd72e` |

The adapter README also includes a mainnet ADA/WRT pool map sample for LP asset name
`dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f` at address
`addr1z8nvjzjeydcn4atcd93aac8allvrpjn7pjr2qsweukpnaytvcg6zm2vds6mz9x3h3yalqmnf24w86m09n40q3tgqxjms9yu6v8`.

## Live mainnet queries

Asset-info query shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/asset_info' \
  -H 'content-type: application/json' \
  -d '{"_asset_list":[["<policy>","4c"]]}' |
  jq -r '.[] | [.policy_id, .asset_name, .fingerprint, .total_supply,
    .minting_tx_hash, .creation_time] | @tsv'
```

Observed validity-token rows:

| token | fingerprint | total supply | mint tx | creation time |
| --- | --- | ---: | --- | ---: |
| Constant-product `026a18d0...3a570.4c` | `asset17tnpuy77fazv5pl2q4u7yxexp34ap7y0nd3z0c` | 554 | `6f62794c8fda392914f1fb12024b7af89c65f5e432e501c4d43d765aeca84a5a` | 1648841182 |
| Stableswap `980e8c56...c5c93.4c` | `asset17tcs0kf5vsrhsuwqw6ytyfn3906cavpaupqcv4` | 3 | `82d31abd8c087c3fbeb24e1f092c08c01397c02334f95b2ee03ddd5d8617a49f` | 1675167425 |

Pool UTxO query shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_utxos' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<pool address>"],"_extended":true}' |
  jq -r '.[] | [.tx_hash+"#"+(.tx_index|tostring), .address, (.value|tostring),
    (.datum_hash // "-"), ((.asset_list // []) | map(.policy_id+"."+(.asset_name // "")+
    ":"+(.quantity|tostring)) | join(","))] | @tsv'
```

Observed live pool samples:

| surface | payment credential | sample ref | address | lovelace | datum hash | selected assets |
| --- | --- | --- | --- | ---: | --- | --- |
| Constant-product ADA/WRT pool | `e6c90a5923713af5786963dee0fdffd830ca7e0c86a041d9e5833e91` | `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0` | `addr1z8nvjzjeydcn4atcd93aac8allvrpjn7pjr2qsweukpnaytvcg6zm2vds6mz9x3h3yalqmnf24w86m09n40q3tgqxjms9yu6v8` | 42877490258 | `cea20b26d407f1d67921b59bc7ec3c95034419881be9aae1338580dd364dcf87` | validity token `026a18d0...3a570.4c:1`, LP token `026a18d0...3a570.dec347...de72f`, WRT `c0ee29a8...d5073.57696e67526964657273` |
| Stableswap pool | `9868d58fbfcc2b14cfc7d9eec0b765e7e6fc4e950c9c2748ace9ce61` | `b64806d29fe43676bd1f4ca7faea986bdd21a93b00450e2aa3340ef804f3a872#0` | `addr1wxvx34v0hlxzk9x0clv7as9hvhn7dlzwj5xfcf6g4n5uucg4tkd7w` | 3000000 | `caf4f1bc363ba76b6745ce325a19c20c371a119335a82efe83973df1e3ef3c76` | validity token `980e8c56...c5c93.4c:1`, stableswap LP token `980e8c56...c5c93.8a6d...1c36`, DJED/iUSD-like stable assets |

The constant-product sample comes from the official adapter README map and is still live. The
stableswap sample comes from the live holder address for the stableswap validity token.

Request UTxO query shape:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/credential_utxos' \
  -H 'content-type: application/json' \
  -d '{"_payment_credentials":["<request script hash>"],"_extended":true}' |
  jq -r '.[0:10] | .[] | [.payment_cred, .tx_hash+"#"+(.tx_index|tostring), .address,
    (.value|tostring), (.datum_hash // "-"), ((.asset_list // [])|length|tostring)] | @tsv'
```

Observed request-script samples:

| surface | request credential | script address | sample ref | lovelace | datum hash | asset count |
| --- | --- | --- | --- | ---: | --- | ---: |
| Constant-product request | `86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959` | `addr1wxr2a8htmzuhj39y2gq7ftkpxv98y2g67tg8zezthgq4jkg0a4ul4` | `d849dc9a7d8b16730399d732a9c87e2e1283b863b3029651c002b2771fe73147#0` | 4400000 | `f38cb27dd80cd77b9f6a28c3ac5b2c701fdf81147b6cce85f63a2400508762ac` | 0 |
| Stableswap request | `c5e0385012d5f010b1dc7ab42ba632944052de232051ec6ce3bfd72e` | `addr1w8z7qwzszt2lqy93m3atg2axx22yq5k7yvs9rmrvuwlawts2wzadz` | `676f8db9f96472ec9785ad800797111eb5eb16ade303e2171622931c310748bf#0` | 3500000 | `58cd5c640f4fce7eeadca022430562c18869c24698add0a4bcee10a229aeef26` | 1 |

## Decision

WingRiders V2 deployed identifiers are now source-pinned and live-confirmed enough to seed decoder
fixtures:

- constant-product and stableswap validity-token policies are source-listed and live;
- representative constant-product and stableswap pool UTxOs are live;
- request script hashes from the adapter constants match live request script addresses and UTxOs;
- the initial decoder scope remains constant-product pools only, with stableswap rejected
  fail-closed until the pool/trade model represents stableswap math.

Remaining work:

- persist full datum bytes for the pool and request samples;
- capture old/new pool pairs from swap transactions;
- capture add-liquidity, withdraw-liquidity, treasury/reward, and other non-swap spends;
- add wrong-policy, malformed/no-inline-datum, extra-value, unsupported-stableswap, and treasury
  subtraction negative fixtures;
- obtain an external adapter/app/API comparison row for reserves, price, and trade reconstruction.
