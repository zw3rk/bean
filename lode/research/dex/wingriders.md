---
type: Research
title: "WingRiders - decoder research checklist"
---

# WingRiders - decoder research checklist

Reference for the open WingRiders decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). This note is not a production
decoder spec yet; it records the primary-source trail, fixture needs, and model gaps to close before
adding a `DexDef`.

## Primary sources to pin

- WingRiders Cardano datum registry:
  <https://github.com/WingRiders/cardano-datum-registry/tree/main/projects/WingRidersDexV2>
- Pool datum CDDL:
  <https://github.com/WingRiders/cardano-datum-registry/blob/main/projects/WingRidersDexV2/pool.cddl>
- Request datum CDDL:
  <https://github.com/WingRiders/cardano-datum-registry/blob/main/projects/WingRidersDexV2/request.cddl>
- WingRiders Blockfrost adapter:
  <https://github.com/WingRiders/dex-blockfrost-adapter>
- WingRiders V2 contract source:
  <https://github.com/WingRiders/dex-v2-contracts>
- WingRiders datum serializer:
  <https://github.com/WingRiders/dex-serializer>

Pinned source revision (verified 2026-06-27): `WingRiders/cardano-datum-registry` `main`
`5b283330424a1b4a8a1a89d3e922f90a6c130679`.

- `projects/WingRidersDexV2/pool.cddl` blob
  `48048c4dee1fe030e14219ef9966057c0e1dbd45`
- `projects/WingRidersDexV2/request.cddl` blob
  `a6210f865c8410897a4fe690a474178a136f5ced`

Pinned deployed-identifier helper sources (verified 2026-06-28):

- `WingRiders/dex-blockfrost-adapter` `main` revision
  `99a1c7106dfcc2c32ff62345991608f222ad92a8`; `src/constants.ts` blob
  `5ff762895f4ee5a61628df4f69052234537a1100`.
- `WingRiders/dex-v2-contracts` `master` revision
  `280a9e895077ab746c2713880efba79038fea50f`; `src/DEX/Constants.hs` blob
  `3819eb6cfe007e7b233a30307d7b4f6569e6576d`, `scripts/ExportDEX.hs` blob
  `885dc8efa8e63aa21d57b928027faee14d61bd7d`.
- `WingRiders/dex-serializer` `main` revision
  `acc572a40acc498a8843db79e2d3afa409f509b1`.

Local background: [bean-index.md](../indexer/bean-index.md) describes WingRiders V2 as a pool/share
token protocol with reserves in the UTxO value and fee/asset pair fields in datum. Confirm that
against live mainnet UTxOs before implementation.

Pinned source read (2026-06-26, refreshed against the revision above on 2026-06-27): the official
CDDL encodes `Pool = Constr(0, [...])` with:

- `requestValidatorHash`
- asset A/B policy and token bytes
- `swapFeeInBasis`, `protocolFeeInBasis`, `projectFeeInBasis`, `reserveFeeInBasis`, and `feeBasis`
- `agentFeeAda`
- `lastInteraction`
- side-specific `treasury`, `projectTreasury`, and `reserveTreasury` balances
- optional project/reserve beneficiaries
- `poolSpecifics = ConstantProductPoolDatum / StableswapPoolDatum`

`ConstantProductPoolDatum = Constr(0, [])`; `StableswapPoolDatum = Constr(0,
[parameterD, scaleA, scaleB])`. The request datum encodes swap/add/withdraw/treasury actions;
`SwapAction = Constr(0, [swapDirection, minWantedTokens])`, with A-to-B/B-to-A directions as
constructors 0/1.

## Identifiers and live confirmations

Live mainnet audit (2026-06-28):
[WingRiders live identifier audit](../../reports/2026-06-28-wingriders-live-identifier-audit.md).

- Constant-product liquidity policy:
  `026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570`; validity token
  `026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.4c`.
- Stableswap liquidity policy:
  `980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93`; validity token
  `980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93.4c`.
- Constant-product request script hash:
  `86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959`; live script address
  `addr1wxr2a8htmzuhj39y2gq7ftkpxv98y2g67tg8zezthgq4jkg0a4ul4`.
- Stableswap request script hash:
  `c5e0385012d5f010b1dc7ab42ba632944052de232051ec6ce3bfd72e`; live script address
  `addr1w8z7qwzszt2lqy93m3atg2axx22yq5k7yvs9rmrvuwlawts2wzadz`.
- Live constant-product ADA/WRT pool sample:
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0`, payment credential
  `e6c90a5923713af5786963dee0fdffd830ca7e0c86a041d9e5833e91`, datum hash
  `cea20b26d407f1d67921b59bc7ec3c95034419881be9aae1338580dd364dcf87`.
- Live stableswap pool sample:
  `b64806d29fe43676bd1f4ca7faea986bdd21a93b00450e2aa3340ef804f3a872#0`, payment credential
  `9868d58fbfcc2b14cfc7d9eec0b765e7e6fc4e950c9c2748ace9ce61`, datum hash
  `caf4f1bc363ba76b6745ce325a19c20c371a119335a82efe83973df1e3ef3c76`.

Captured fixture seeds:

- Full datum bytes for the live constant-product pool, stableswap pool, constant-product request, and
  stableswap request samples are recorded in the
  [WingRiders live identifier audit](../../reports/2026-06-28-wingriders-live-identifier-audit.md#datum-bytes)
  and pinned as durable resources under `bean-index/src/test/resources/dex/wingriders-v2/`.
- Two constant-product ADA/WRT old/new pool pairs are pinned under
  `bean-index/src/test/resources/dex/wingriders-v2/`: tx
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26` covers WRT-to-ADA, and tx
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181` covers ADA-to-WRT.
- Official WingRiders API oracle evidence for those two ADA/WRT swaps is pinned in
  [WingRiders official oracle comparison](../../reports/2026-06-29-wingriders-official-oracle.md)
  with the captured GraphQL response under `lode/research/dex/oracle-fixtures/`. It verifies the
  request refs, output tx hashes, locked/minimum/swapped quantities, combined volume window, and the
  `qtyPoolA + 3000000` reserve normalization caveat. The official app labels the pool version `V1`;
  local code keeps the source/deployment family name `WINGRIDERS_V2`.
- Official WingRiders API oracle evidence for the committed ADA/WRT add-liquidity and
  withdraw-liquidity fixtures is pinned in
  [WingRiders non-swap oracle comparison](../../reports/2026-06-29-wingriders-nonswap-state-oracle.md).
  It verifies the request refs, output tx hashes, add-liquidity token deposits, minimum/received LP
  shares, withdraw minimums, received ADA/WRT, issued-share delta, and the same `qtyPoolA + 3000000`
  reserve normalization caveat. The API exposes no transaction/UTxO/slot cursor for historical
  `poolInteractions`, so the captured response is a pinned subset and must not become a live-query
  test dependency.
- One constant-product ADA/WRT add-liquidity pool update is pinned from tx
  `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71`; it proves same-sign reserve
  deltas and the real add-liquidity request action remain non-swap rows.
- One constant-product ADA/WRT withdraw-liquidity pool update is pinned from tx
  `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d`; it proves same-sign negative
  reserve deltas and the real LP-token request action remain non-swap rows.
- One constant-product ADA/WRT treasury extraction update is pinned from tx
  `0c6de03fd8655e3eaadc4ee14ce9c5acd132a272e16b7479820824326e6badc2`; it proves protocol treasury
  `5409925`/`264119820` is removed from the datum and gross balances while adjusted reserves stay
  unchanged and no swap row is reconstructed.
- One constant-product ADA/WRT staking-reward update is pinned from tx
  `063b2bf5f84df33d833c739688d4f1f9246f40801c3a77f385f37d1a360a2d35`; it proves a real one-sided
  ADA reserve increase of `10202066` lovelace with unchanged WRT and treasury fields, and still no
  swap row reconstruction.
- Official WingRiders API oracle evidence for those real treasury/reward rows is pinned in
  [WingRiders treasury and reward vectors](../../reports/2026-06-29-wingriders-treasury-reward-vectors.md).
- One constant-product ADA-to-DJED request fixture is now promoted from seed to pending-order
  regression coverage, and the real stableswap pool/request seeds prove the initial
  constant-product registration stays fail-closed for stableswap.

Still to capture before production backfill/public coverage:

- Additional old/new pool pairs and request spends for future treasury/reward variants if new shapes
  are found.
- Additional non-swap pool spends and pending request/order variants beyond the covered WRT/ADA/DJED
  constant-product requests.
- Further real negative fixtures for treasury/reward path transactions. Local fail-closed regression
  coverage already covers wrong policy/stableswap, malformed/no inline datum, extra value assets,
  wrong request-validator hashes, invalid datum asset pairs, and reserve/treasury accounting failures.
- External adapter/app/API comparison is captured for the two ADA/WRT swap fixtures, the committed
  ADA/WRT add-liquidity/withdraw-liquidity fixtures, and the committed real treasury/reward fixtures.
  Any future fixture families still need their own comparison rows.

## Datum and model notes

The pool CDDL exposes fields for request validator hash, asset A/B, multiple fee buckets, treasury
or reward fields, and constant-product versus stableswap-specific data. The request CDDL exposes
swap, add-liquidity, withdraw-liquidity, treasury, and related actions.

Current bean DEX analytics assume:

- two reserve sides in `PoolState`
- one symmetric `feeNumerator`/`feeDenominator`
- spot price as a simple reserve ratio
- swaps reconstructed by reserve delta

Implemented local decoder scope:

- Initial production scope is constant-product pools only. The local decoder rejects stableswap
  fail-closed until `PoolState`, export rows, public API shape, and pricing tests can represent
  stable-swap math.
- The live constant-product fixtures use the compact serializer V1 pool/request datum shape, not the
  flat 21-field/13-field V2 CDDL shape. The local decoder treats this as a hard boundary and parses
  only the compact shape for the current WingRiders V2 public surface.
- The local decoder publishes the source-listed constant-product swap fee `35/10000` in the current
  symmetric `PoolState` fee fields. The compact live datum does not expose separate protocol/project
  fee buckets.
- Treat `agentFeeAda` as an order/batcher fee parameter, not a reserve quantity. Do not subtract it
  from pool reserves unless a live pool fixture proves it is held as a pool-side balance.
- For compact pending swap requests, ADA-offer intents subtract the pinned oil plus batcher fee from
  coin; native-token offer intents fail closed unless coin is exactly that pinned companion amount.
  The current live WRT-to-ADA fixture carries exactly `4,000,000` lovelace.
- For tradable reserves, the local decoder reads gross reserves from the UTxO value and subtracts
  same-side `treasuryA`/`treasuryB` from the compact pool datum before publishing reserves.
- If the UTxO has positive non-system assets outside datum asset A/B, if treasury subtraction would
  make either reserve non-positive, or if the datum shape is malformed, the decoder rejects
  fail-closed.

## Golden vectors needed

- One real constant-product pool UTxO with datum bytes. Captured as ADA/WRT pool
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0`.
- One real stableswap pool UTxO with datum bytes. Captured as
  `b64806d29fe43676bd1f4ca7faea986bdd21a93b00450e2aa3340ef804f3a872#0`, but stableswap remains
  out of initial decoder scope.
- One old/new pool pair from a swap tx. Captured as ADA/WRT WRT-to-ADA tx
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26`, with old pool
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#0`, new pool
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0`, and request
  `d9c4bf390966cb6e58834669150e75213250548166623e0a0895092d8e3ea1ab#1`.
- Add-liquidity, withdraw-liquidity, treasury/reward extraction, and other non-swap pool spends.
- Request UTxOs for the opposite swap direction, add liquidity, withdraw liquidity, and treasury
  paths.
- Negative fixtures for wrong policy, malformed/no inline datum, extra value assets, and unsupported
  stableswap if deferred.
- Additional external oracle rows only for future fixture families not covered by the pinned ADA/WRT
  official comparison.

## Code seams

- `WINGRIDERS_V2` is present in `Dex`.
- `WingRidersV2 implements DexDef` for constant-product pools and compact request swap intents.
- The mainnet registry includes WingRiders V2 locally; production public coverage still requires a
  backfill/load/deploy evidence run.
- `scripts/wingriders-v2-backfill-load.sh` is the guarded operator path for that future load. It
  filters or runs standard `--dex-only --dex=WINGRIDERS_V2` exports, validates non-empty pool/swap
  rows, rejects DEX leaks, wrong-network rows, duplicate pool/swap keys, and partial tmp exports, and
  stages ClickHouse writes before promotion.
- `DexGoldenVectorsTest`, `DexRegistryTest`, `WingRidersV2PoolDecoderTest`,
  `WingRidersV2OrderDecoderTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest` cover the local
  decoder path.
- If stableswap support exceeds the current model, update `PoolState`, `DexApi`,
  `DexCntEnricher`, ClickHouse schema, and public Worker responses before backfill.
