---
type: Report
title: "PKG-08B pending-DEX extraction at b9de906ab"
date: 2026-07-26
status: implementation-complete
---

# PKG-08B pending-DEX extraction at `b9de906ab`

## Result

PKG-08B now has a narrow Kalxas layer-4 library named `dex-pending`. The production package is
`com.zw3rk.bean.dex.pending`. `sentry-ingest` consumes that library directly and no longer
depends on the Bean Index application or its Helidon exclusions.

The accepted PKG-08A closure moved exactly these 18 production types:

1. `Dex`
2. `DexOrderDef`
3. `DexOrderIntent`
4. `DexOrderLookup`
5. `DexOrderRegistry`
6. `MinswapV1OrderDef`
7. `MinswapV2OrderDef`
8. `MinswapV2PoolPair`
9. `MinswapV2PoolPairContext`
10. `MinswapV2PoolPairResolver`
11. `PendingDexOrder`
12. `PendingOrderAddress`
13. `PendingOrderDetector`
14. `PendingOrderOutput`
15. `PendingOrders`
16. `PendingPlutusData`
17. `SundaeSwapV3OrderDef`
18. `WingRidersV2OrderDef`

Bean Index retains `DexDef`, `DexRegistry`, pool/index adapters, query resolution, audit, backfill,
HTTP, and storage behavior. Its test-only `PendingOrderTransactionDetector` adapts ledger
transactions to the new neutral output contract without widening the production API.

## Boundary decisions

The artifact domain is JSON-free. `PendingOrders` retains stable keys and reconciliation only.
Transport event rendering moved to the sentry-local `PendingOrderEventJson`. The former Bean Index
HTTP parser leak was replaced by sentry-local `PoolPairSnapshotJson`, bounded to 1 MiB, depth 16,
100,000 values, and 512-character strings.

The obsolete convenience bridges were deleted:

- `PendingOrderDetector(DexRegistry)`
- `PendingOrderDetector.detect(Transaction, String)`
- `PendingOrders.key(Transaction.Input)`

`sentry-ingest` owns the ledger-transaction/output adapter and event JSON. It uses
`DexOrderRegistry`, not Bean Index `DexRegistry`. Sentry test fixtures also use a local Bech32
decoder, so their test closure does not pull Bean Index back in.

## TDD and verification

The red test was committed first as `5dfb22600`. It proved the missing module/package, stale sentry
edge, and three forbidden bridges before implementation.

The implementation commit is `b9de906ab`. After the source-layout cleanup, these focused gates
passed with one worker:

- `:dex-pending:check`
- `:bean-index:check`
- `:sentry-ingest:check`
- `Pkg08bExtractionTest`
- dependency-direction, Helidon-boundary, and native-access checkers
- `:sentry-ingest:dependencies --configuration runtimeClasspath`

The runtime graph contains `dex-pending`, `ledger-conway`, and `sentry-event`; it contains no
`bean-index`, Helidon, or RocksDB.

An earlier full Bean Index run executed 1,712 tests and had only the pre-existing
`ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` environmental failure. The exact
DEX-focused rerun passed, and the final clean-tip combined
`:dex-pending:check :sentry-ingest:check :bean-index:check --max-workers=1` rerun passed in full.

Google Java Format 1.35.0 was found to drift from the repository baseline. Existing tracked Java
files were restored to their prior layout and only package imports plus deliberate logic changes
were replayed. Only new or moved files retain the current formatter's layout.

## Graph change

The main graph changes from 29 projects and 82 direct production edges to 30 projects and 85 edges:

- add `dex-pending -> ledger-conway`
- add `dex-pending -> cbor`
- add `bean-index -> dex-pending`
- add `sentry-ingest -> dex-pending`
- remove `sentry-ingest -> bean-index`

The PKG-08B temporary exception is therefore retired. The test/integration edge count remains 9,
and the live temporary exception count decreases from 7 to 6.

## Integration residue

The branch intentionally does not regenerate the supported-API census or final three-owner source
manifests. Those are global post-forge operations after all concurrent structural packages rebase
onto one accepted tip.

Before fast-forward integration, rebase the implementation stack, rerun all focused checks, refresh
the authoritative project inventory, and verify the dependency-direction fixture. After the full
structural train lands, regenerate the global API census and owner manifests once.
