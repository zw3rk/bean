---
type: Report
title: "DEX parallel backlog batch - 2026-06-29"
---

# DEX parallel backlog batch - 2026-06-29

Scope: next DEX/CNT worker batch while mainnet-index-dependent Muesli evidence remains gated. This
plan does not claim new public coverage. Public coverage still requires implementation, export,
ClickHouse load, `/v1/status` and `/v1/dex/coverage` agreement, label evidence, and dashboard
evidence.

## Branch State

- Branch: `work/cnt-dex-followups`.
- Worktree: clean before this batch-plan edit.
- Current deployed Worker when this batch started: `0.1.0+220462deb1f7`.
- Current public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.

## Parallel Local Batch

- [x] MuesliSwap order-book API aggregate isolation.
  - Owner: worker `Turing the 4th` (`019f1395-4338-7730-ad52-45c7849d3e5c`).
  - Files: `bean-index/src/test/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookFillDecoderTest.java`.
  - Result: the existing real `FullMatch` fixture now proves order-book fills do not populate
    AMM-derived `DexApi` pools, pairs, volumes, trades, or OHLC.
  - Verification: `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests com.zw3rk.bean.index.dex.MuesliSwapOrderBookFillDecoderTest`.
  - Safe in parallel: yes; test-only, Muesli order-book scope.
- [x] SundaeSwap V3 exporter/non-swap guard.
  - Owner: worker `Ampere the 4th` (`019f1395-627f-7ba2-9a40-328398ee3fde`).
  - Files: `bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolSpendFixtureTest.java`.
  - Result: existing real non-swap pool-spend fixtures now prove pool-state export is emitted while
    `dex_swap` and `dex_orderbook_fill` rows stay empty.
  - Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolSpendFixtureTest`.
  - Safe in parallel: yes; test-only, Sundae/exporter scope.
- [x] Backlog assignment audit.
  - Owner: explorer `Cicero the 4th` (`019f1395-7dc4-77d0-91c3-0d731077f575`).
  - Files: none.
  - Result: confirmed no public/operator/source-authority gate can be closed locally; identified
    WingRiders production coverage, CNT/CIP-26 reload, deploy evidence, mempool proof, live
    pending/filled proof, Muesli/Genius/Splash/VyFinance source/index work, and final linear landing
    as the next assignable gated batches.
  - Safe in parallel: yes; read-only.

## Operator-Gated Batch

- [ ] WingRiders production coverage.
  - Needs Box B export/index paths, Box A ClickHouse staging/promotion, Worker/static deploy, and
    `--require-dex=WINGRIDERS_V2` public evidence.
  - Safe in parallel with local test work: yes, but requires operator access.
- [ ] CNT/CIP-26 recurring reload evidence.
  - Needs registry mirror refresh/provenance, `--cip26-dir`, staged ClickHouse swap, public CNT label
    evidence, and archived artifacts.
  - Safe in parallel with DEX decoder work: yes, but requires production access.
- [ ] Worker/static deploy evidence after every DEX/CNT route change.
  - Needs `/v1/status`, `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`,
    `/v1/dex/trades`, `/v1/dex/orderbook/fills`, `/v1/cnt/tokens`, label audits, and dashboard
    screenshot evidence.
  - Safe in parallel with protocol research: yes, but should run after the deploy target is known.
- [ ] Deterministic mainnet mempool and live pending/filled proof.
  - Needs controlled-node inbound feed, body capture, stream-frame evidence, and real pending/filled DEX
    order traffic.
  - Safe in parallel with DEX backfills: yes, but blocked on live input availability.

## Source/Index-Gated Batch

- [ ] MuesliSwap AMM `OneSideDeposit` public coverage gate.
  - Needs a real indexed-chain vector or equivalent oracle row; current bounded search did not find
    one.
- [ ] MuesliSwap and GeniusYield public order-book coverage.
  - Needs real fill/cancel vectors, transaction-context decoder proof, export/load, route evidence, and
    UI/status evidence.
- [ ] Splash/Spectrum public coverage.
  - Needs primary deployed-contract mapping/source authority, broader vectors, registered decoders,
    export/load, and public evidence.
- [ ] VyFinance public coverage.
  - Needs primary deployed-source/hash authority or a signed operator manifest before registration.
- [ ] Final linear landing.
  - Needs accepted local/operator commits and a fast-forward-only integration window; no merge commits.

## Already Complete - Do Not Reassign

- Current public DEX/CNT base URL and route map are known: `https://sentry-api.kalxas.com`.
- SundaeSwap V3 is already public coverage.
- Current mainnet CNT table is CIP-26-enriched; only recurring reload health remains open.
- Filtered DEX pairs, trades, and volume routes have current public deploy evidence at Worker
  `0.1.0+220462deb1f7`.
