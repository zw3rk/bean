---
type: Research
title: "Splash/Spectrum - decoder research checklist"
---

# Splash/Spectrum - decoder research checklist

Reference for the open Splash/Spectrum decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). Treat Spectrum legacy and Splash
current contracts as related but versioned targets.

## Primary sources to pin

- Spectrum legacy contracts:
  <https://github.com/spectrum-finance/cardano-dex-contracts>
- Spectrum pool constants:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/PConstants.hs>
- Spectrum pool datum code:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/PContracts/PPool.hs>
- Spectrum proxy swap code:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/Contracts/Proxy/Swap.hs>
- Splash current contracts:
  <https://github.com/splashprotocol/splash-core>
- Splash/Spectrum SDK:
  <https://github.com/splashprotocol/protocol-sdk>
- Spectrum sunset notice:
  <https://spectrum.fi/sunset-notice>

Pinned source revisions (verified 2026-06-27):

- `spectrum-finance/cardano-dex-contracts` `master`
  `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`
- `splashprotocol/splash-core` `main`
  `f10d67840c62ef302cba1984c99ccc726a6456ae`
- `splashprotocol/protocol-sdk` `main`
  `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`
- Spectrum sunset notice page build id observed: `eSWuMBG76XCHfcZaBaspU`

Pinned source blobs:

- Spectrum `cardano-dex-contracts-onchain/ErgoDex/PConstants.hs`
  `aa0873d0bfefbc869a108d84198a397a5df5984e`
- Spectrum `cardano-dex-contracts-onchain/ErgoDex/PContracts/PPool.hs`
  `e1aa7f50b9d544acec58b613e1d9dff04423d860`
- Spectrum `cardano-dex-contracts-onchain/ErgoDex/Contracts/Proxy/Swap.hs`
  `42647a6658e8ca64b2f999e31a2764d8f8cbcbac`
- Splash `plutarch-validators/WhalePoolsDex/PConstants.hs`
  `dffde644590a6a2d1472e1cbf29fd700b45209bc`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PPool.hs`
  `bee3b254839950f2060a439ea0046c12a6e823c0`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PPoolBFee.hs`
  `692c5931051534e924284b7d5920070f8a514f21`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PBalancePool.hs`
  `047947d29d34d70796059efc7019ae07a6a08874`
- Splash `validators_v2/validators/stable_pool/pool.ak`
  `db5e4ccdf04e8438a2cdce371f74072a31e4ad2a`
- Splash `validators_v2/lib/splash/stableswap/types.ak`
  `99747cac83f40824e84a684eabe613fa61b5da30`
- Splash `validators_v2/validators/beacon.ak`
  `9c4ecd62440eac797138ea10a3a8a278de7645c7`
- Splash `validators_v3/plutus.json`
  `8d82ca115d07f278024dc8136cdc13906df084c9`
- SDK `packages/api/.../RawSplashPool.ts`
  `8368dd314387ea889962f3e38fe29185a1a7e06a`
- SDK `packages/api/.../mapRawPoolToPool.ts`
  `c5d88cd3837ee95c70374a0ac17e21463d9ee261`
- SDK `packages/core/src/models/pool/cfmm/common/CfmmPoolType.ts`
  `aa724107cf2c1b71ab096eb7454e3af4762afaf2`
- SDK `packages/core/src/models/pool/cfmm/CfmmPool.ts`
  `f44755e1a08bb26d889d9fedc4eb8de2c3abe403`
- SDK `packages/core/src/models/pool/stable/StablePool.ts`
  `2edf318d062132035e6ec58d2fa198e3f73e3f0d`
- SDK `packages/core/src/models/pool/weighted/WeightedPool.ts`
  `89a5c2216e8973feb44af2a8267ca7c35e0b5bc1`

Observed Spectrum legacy pool validator hash from source:
`e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf`.

## Datum and model notes

Spectrum legacy CFMM pool datum includes pool NFT, pool X, pool Y, pool LQ, fee numerator, and LQ
bound fields. This may fit the current two-reserve `PoolState` with a custom `DexDef`.

Pinned Spectrum facts:

- `PConstants.hs` confirms pool validator hash
  `e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf`.
- Pool datum/config fields: `poolNft`, `poolX`, `poolY`, `poolLq`, `feeNum`,
  `stakeAdminPolicy`, and `lqBound`.
- Reserves are derived from UTxO value, not stored directly in the datum; liquidity is
  `maxLqCap - poolLq quantity`.
- Pool redeemer action indexes: deposit `0`, redeem `1`, swap `2`, destroy `3`,
  change-staking-pool `4`.
- Legacy proxy swap datum/config fields: base, quote, pool NFT, fee numerator, execution-fee
  numerator/denominator, reward payment key hash, optional stake key hash, base amount, and minimum
  quote amount.

Splash appears broader: legacy CFMM, BFee, balance/weighted pools, stable pools, royalty/fee-switch
variants, order validators, and beacon policy all need classification. Stable, weighted, or
multi-asset pools do not fit two reserves, one fee, or simple reserve-delta swaps without a model
extension or a scoped exclusion.

Pinned Splash facts:

- Splash Plutarch pool hash constant:
  `cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1`; stake validator hash constant:
  `b2f6abf60ccde92eae1a2f4fdf65f2eaf6208d872c6f0e597cc10b07`.
- Splash Plutarch CFMM `PoolConfig` adds treasury and DAO fields (`treasuryFee`, `treasuryX/Y`,
  `DAOPolicy`, `treasuryAddress`, `nonce`); reserves are computed after treasury subtraction.
- `PPoolBFee` has bidirectional fees (`feeNumX`, `feeNumY`).
- `PBalancePool` is a separate weighted/balance-style two-asset validator, not plain Spectrum CFMM.
- Stable pool V2 datum is list-based and includes `n`, tradable assets, multipliers, protocol fees,
  invariant, fee numerators, and DAO witness; it does not fit a simple two-reserve decoder.
- Beacon policy mints token name `#01`; positive mint requires the first input to match the
  parameterized output reference, while burn is allowed.
- Generated Splash V2 hashes include stable pool
  `eb216127f690a1df987d90d222551c0384ea3a9ec37d1dfe7c6454ce`, limit order
  `ba7d2c5a39720d3e42e45cef60f0aea321bea0ead46f72d38552b67d`, and beacon
  `95c393d81a8c0bf94ea6226b2da4193a08bf71c1c6afb3c14e01ae58`.
- Caveat: top-level `plutus.json` and `validators_v2/plutus.json` disagree for
  `orders/instant_order.*` hashes; choose an authoritative artifact only after live/deployment
  confirmation.

Pinned SDK facts:

- SDK `AnyPool` is `CfmmPool | WeightedPool | StablePool`.
- Raw pool API exposes `poolType` as `cfmm`, `weighted`, or `stable`; CFMM versions are `v1` through
  `v6`.
- SDK maps CFMM `v3` to bidirectional fees, `v4`/`v5` to fee-switch, and other CFMM versions to the
  default shape.
- Fee denominators differ: default CFMM uses `1000`; bidirectional/fee-switch, stable, and weighted
  use `100000`.
- SDK still includes a legacy `spectrumSwapDatum` matching the Spectrum proxy swap fields.

Spectrum sunset notice facts:

- Notice date: August 7, 2025.
- SPF holder snapshot date stated by the notice: September 20, 2025.
- Smart-contract addresses, including ADA/SPF liquidity pools, are excluded from reimbursement
  snapshots.
- The notice says Spectrum is winding down while team focus shifts to Cardano trading tools and
  Splash-related work.

## Scope decision

Treat **Spectrum legacy CFMM** and **current Splash** as separate version families. The initial
implementation candidate is Spectrum legacy CFMM only, after deployed pool/order identifiers and live
fixtures are captured, because it may fit the current two-reserve `PoolState` and reserve-delta
`dex_swap` model.

Current Splash support remains out of initial decoder scope until live contract-family boundaries are
confirmed. Stable, weighted/balance, multi-asset, royalty/fee-switch, grid/auction, and other
non-CFMM families require either a new pool/trade model or an explicit per-family exclusion before any
public `/v1/dex/coverage` claim.

## Identifiers still to capture

- Deployed Spectrum pool, proxy/order, and LP/pool NFT policies.
- Deployed Splash pool families, order validators, beacon policy, and version boundaries.
- Which contract families are live and material on mainnet today.
- Which Splash generated artifact is authoritative for instant-order hashes.
- Whether SDK/API CFMM versions map one-to-one to on-chain validators in `splash-core`.

## Golden vectors needed

- Spectrum CFMM pool state, old/new swap pool pair, deposit, redeem, destroy/stake-change/fee-switch
  negatives, and proxy pending-order datum.
- Splash fixture family for each live supported pool type: CFMM, weighted/balance, stable,
  royalty/fee-switch if live.
- Splash instant/limit/grid/auction order fixtures and beacon-token cases.
- SDK/API oracle rows for reserves, trades, and coverage.

## Code seams

- A scoped Spectrum legacy CFMM `DexDef` may fit current `PoolState`.
- Splash stable/weighted/multi-asset pools likely need `PoolState`, `DexTrade`, ClickHouse, API, and
  Worker schema changes or explicit exclusion from initial coverage.
- Public `/v1/dex/coverage` must distinguish Spectrum legacy from Splash current coverage.
