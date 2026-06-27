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

## Datum bytes

Koios `datum_info` was queried for the live-confirmed pool/request datum hashes on 2026-06-28.
All four sample UTxOs are hash-only in `utxo_info`; these bytes are the decoded datum evidence to
turn into durable fixtures before decoder implementation.

Constant-product ADA/WRT pool
`8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0`,
datum hash `cea20b26d407f1d67921b59bc7ec3c95034419881be9aae1338580dd364dcf87`:

```text
d8799f581c86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959d8799fd8799fd8799f4040ffd8799f581cc0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d50734a57696e67526964657273ffff1b0000019effbb52981a001a3a471a05b1dff6ffff
```

Stableswap pool
`b64806d29fe43676bd1f4ca7faea986bdd21a93b00450e2aa3340ef804f3a872#0`,
datum hash `caf4f1bc363ba76b6745ce325a19c20c371a119335a82efe83973df1e3ef3c76`:

```text
d8799f581cc5e0385012d5f010b1dc7ab42ba632944052de232051ec6ce3bfd72ed8799fd8799fd8799f581c8db269c3ec630e06ae29f74bc39edd1f87c819f1056206e879a1cd614c446a65644d6963726f555344ffd8799f581cc48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad480014df105553444dffff1b000001990a5ed0900000ffff
```

Constant-product request
`d849dc9a7d8b16730399d732a9c87e2e1283b863b3029651c002b2771fe73147#0`,
datum hash `f38cb27dd80cd77b9f6a28c3ac5b2c701fdf81147b6cce85f63a2400508762ac`:

```text
d8799fd8799fd8799fd8799f581cb3c8312b7cb9b4b449b08e2a7a18528a287d51a56da2b4fe877ca179ffd8799fd8799fd8799f581c723bb0d8d4cd78a0305348fec9cc11ea8a3c345b8d61e5b080a7e5b5ffffffff581cb3c8312b7cb9b4b449b08e2a7a18528a287d51a56da2b4fe877ca1791b00000185f7b51483d8799fd8799f4040ffd8799f581c751662cd83b23ab0294b3a9ce99a96cfb73e5e17a0bcb96a39c1cbf844444a4544ffffffd8799fd8798003ffff
```

Stableswap request
`676f8db9f96472ec9785ad800797111eb5eb16ade303e2171622931c310748bf#0`,
datum hash `58cd5c640f4fce7eeadca022430562c18869c24698add0a4bcee10a229aeef26`:

```text
d8799fd8799fd8799fd8799f581c5bbb044fa6619fa96f178fe3d07eb2cdcf8d1a0c323e0a4a02925c35ffd8799fd8799fd8799f581cc9be2e4c1aafe5cd54ebc4abbcee08a9d453d27dfa2741b92844ec44ffffffff581c5bbb044fa6619fa96f178fe3d07eb2cdcf8d1a0c323e0a4a02925c351b000001895a35b388d8799fd8799f581c8db269c3ec630e06ae29f74bc39edd1f87c819f1056206e879a1cd614c446a65644d6963726f555344ffd8799f581cf66d78b4a3cb3d37afa0ec36461e51ecbde00f26c8f0a68f94b698804469555344ffffffd8799fd87a8001ffff
```

## Swap/update pair seed

One live constant-product ADA/WRT pool update was captured as a decoder seed. The transaction is
`8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26` in block
`13596505` (`2fb53ba9687ce2e5a6edc5193c12675cb8cc2e8bb0a7c14f5d56d2a1bf615462`),
slot `190840643`, tx index `0`.

| item | ref | lovelace | WRT quantity | datum hash |
| --- | --- | ---: | ---: | --- |
| Old pool input | `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#0` | 43,096,673,574 | 1,964,421,297,774 | `d61ceac0a96bc902ae564edf0453ba78eaab06515ed75883004c173a963424fb` |
| New pool output | `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0` | 42,877,490,258 | 1,974,499,040,299 | `cea20b26d407f1d67921b59bc7ec3c95034419881be9aae1338580dd364dcf87` |
| Consumed request | `d9c4bf390966cb6e58834669150e75213250548166623e0a0895092d8e3ea1ab#1` | 4,000,000 | 10,077,742,525 offered | `261b5ee37a56f9d1371191653dcc5f9aa3ae4b127542959c2aaa1ae1e5fc1aec` |

The gross pool delta is `-219,183,316` lovelace and `+10,077,742,525` WRT. The compact pool datum
also carries same-side treasury balances: old `treasuryA=1,718,855`, old
`treasuryB=90,504,415`, new `treasuryA=1,718,855`, and new `treasuryB=95,543,286`. The
treasury-adjusted reserve delta is therefore `-219,183,316` lovelace and `+10,072,703,654` WRT. The
request minimum receive is `208,224,150` lovelace, and the observed payout output is `222,333,316`
lovelace. These values are pinned in
`bean-index/src/test/resources/dex/wingriders-v2/scoops/ada-wrt-8c09.properties` and verified by
`WingRidersV2FixtureSeedTest`, `WingRidersV2PoolDecoderTest`, `DexTradeTrackerTest`, and
`DexCntEnricherTest`.

The opposite ADA-to-WRT direction was later captured from tx
`9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181` in block `13596418`
(`bfa2bdc1d25fd1a57e67eae8201bee251f9333660025eddcbf1a03e5c772ce9f`), slot `190838711`, tx
index `4`.

| item | ref | lovelace | WRT quantity | datum hash |
| --- | --- | ---: | ---: | --- |
| Old pool input | `5c91c486fd4741d4206b9d7c267ac2865d3defb1354d1889649036a4c2c8bb5b#0` | 42,537,248,350 | 1,990,167,306,006 | `146a487fdea84acd1fca103e4cd6fec61e76c2dfe0bd9bea7ad8c920fed5d036` |
| New pool output | `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#0` | 43,096,673,574 | 1,964,421,297,774 | `d61ceac0a96bc902ae564edf0453ba78eaab06515ed75883004c173a963424fb` |
| Consumed request | `5b3f2eddab7f8fb01ec7973ed5a9b2da3b74d7ee4f22b287db3c26470d81048c#0` | 563,425,224 | ADA offered | `4e91b36dc85016e6c153adc9f8abf5a17cb8768dd126cd80f5a0d146ac568f55` |
| Payout output | `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#1` | 2,000,000 | 25,746,008,232 | none |

The request datum is an ADA/WRT `A_TO_B` swap with minimum receive `24,458,707,820` WRT. Its request
coin is `563,425,224` lovelace, so subtracting WingRiders oil plus batcher fee (`4,000,000`
lovelace) gives a gross ADA offer of `559,425,224` lovelace. The gross pool delta is `+559,425,224`
lovelace and `-25,746,008,232` WRT. The compact pool datums carry old `treasuryA=1,439,143`, old
`treasuryB=90,504,415`, new `treasuryA=1,718,855`, and new `treasuryB=90,504,415`, so the
treasury-adjusted reserve delta is `+559,145,512` lovelace and `-25,746,008,232` WRT. These values
are pinned in `bean-index/src/test/resources/dex/wingriders-v2/scoops/ada-wrt-9ab50.properties` and
verified by `WingRidersV2FixtureSeedTest`, `WingRidersV2OrderDecoderTest`,
`WingRidersV2PoolDecoderTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest`.

A withdraw-liquidity non-swap update was captured from tx
`1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d` in block `11404620`
(`c2127ce43f9febad0b60a6999a099e2aa75035271a8ceeef08194518ff11dddc`), slot `146380438`, tx
index `6`.

| item | ref | lovelace | WRT quantity | datum hash |
| --- | --- | ---: | ---: | --- |
| Old pool input | `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71#0` | 67,118,645,892 | 1,905,153,019,565 | `ce4051de22d570319bdb8ae7acf261f70533de699bf20fb061e8823114d229d2` |
| New pool output | `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d#0` | 64,862,925,379 | 1,841,124,697,064 | `b67ce8571d76714127cd4b6bd5ac16d6260ed9435e0af77f2f34896fbac9de15` |
| Consumed request | `260b6a88ed647e8303739845381f659752e63967f02ac25e69dcea743084b890#0` | 4,000,000 | 11,116,688,682 LP | `bfc779593ebc86242cc9dd9bd50d0b46cf17663e124d5582bc7ea25c6405c41c` |
| Returned payout | `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d#1` | 2,257,720,513 | 64,028,322,501 | `3f51d671e681f93926d414b064b1b9341e352a0e96bb85f740921798b732608b` |

The withdraw-liquidity request datum uses non-swap action constructor `2` with minimum receive
`2,210,606,103` lovelace and `62,747,756,051` WRT. Pool treasury values are unchanged across the
update (`treasuryA=12,151,230`, `treasuryB=429,375,599`), so the gross and treasury-adjusted reserve
deltas are the same: `-2,255,720,513` lovelace and `-64,028,322,501` WRT. These values are pinned in
`bean-index/src/test/resources/dex/wingriders-v2/scoops/withdraw-liquidity-ada-wrt-1e39.properties`
and verified by `WingRidersV2FixtureSeedTest`, `WingRidersV2OrderDecoderTest`,
`WingRidersV2PoolDecoderTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest`.

An add-liquidity non-swap update was captured from tx
`61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71` in block `11399305`
(`b0af9113c9294dc0e2ba9ccdd03b810ac8fc6f6dd81159c16cf7c0e0a2f64eda`), slot `146272786`, tx
index `3`.

| item | ref | lovelace | WRT quantity | datum hash |
| --- | --- | ---: | ---: | --- |
| Old pool input | `9cd7c67608ea33a0034123ffaf54fc8c253bb134cb2b3da017fb7d13d5fb3e05#0` | 66,679,704,915 | 1,892,693,739,146 | `854419572f1185344307c1595ab904b22dc27f7d0266b9ef13a7364de2d2a236` |
| New pool output | `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71#0` | 67,118,645,892 | 1,905,153,019,565 | `ce4051de22d570319bdb8ae7acf261f70533de699bf20fb061e8823114d229d2` |
| Consumed request | `c1757c89eecb1fa0380a662c555e96d90b80aaea20e095db4d081bb5ef3ec794#0` | 442,940,977 | 12,459,280,419 offered | `e7e1d3fb62af2a4930f72e07966bc03fd3d17b4342c84d478e5c0849c6afb413` |
| LP payout | `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71#1` | 2,000,000 | 2,163,198,038 LP | none |

The add-liquidity request datum uses non-swap action constructor `1` with requested LP quantity
`2,157,783,266`. Pool treasury values are unchanged across the update (`treasuryA=12,151,230`,
`treasuryB=429,375,599`), so the gross and treasury-adjusted reserve deltas are the same:
`+438,940,977` lovelace and `+12,459,280,419` WRT. These values are pinned in
`bean-index/src/test/resources/dex/wingriders-v2/scoops/add-liquidity-ada-wrt-61d6.properties` and
verified by `WingRidersV2FixtureSeedTest`, `WingRidersV2OrderDecoderTest`,
`WingRidersV2PoolDecoderTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest`.

## Decision

WingRiders V2 deployed identifiers are now source-pinned and live-confirmed enough to seed decoder
fixtures:

- constant-product and stableswap validity-token policies are source-listed and live;
- representative constant-product and stableswap pool UTxOs are live;
- request script hashes from the adapter constants match live request script addresses and UTxOs;
- the initial decoder scope remains constant-product pools only, with stableswap rejected
  fail-closed until the pool/trade model represents stableswap math.
- the local bean-index decoder is now implemented for the compact constant-product pool/request datum
  shape, but production WingRiders public coverage still requires backfill/load/deploy evidence.

Remaining work:

- capture more old/new pool pairs for treasury/reward and other non-swap spends;
- add wrong-policy, malformed/no-inline-datum, extra-value, unsupported-stableswap, and treasury
  subtraction negative fixtures;
- obtain an external adapter/app/API comparison row for reserves, price, and trade reconstruction.
