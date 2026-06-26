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

Observed Spectrum legacy pool validator hash from source:
`e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf`.

## Datum and model notes

Spectrum legacy CFMM pool datum includes pool NFT, pool X, pool Y, pool LQ, fee numerator, and LQ
bound fields. This may fit the current two-reserve `PoolState` with a custom `DexDef`.

Splash appears broader: legacy CFMM, BFee, balance/weighted pools, stable pools, royalty/fee-switch
variants, order validators, and beacon policy all need classification. Stable, weighted, or
multi-asset pools do not fit two reserves, one fee, or simple reserve-delta swaps without a model
extension or a scoped exclusion.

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
