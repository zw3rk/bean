---
type: Report
title: "RocksDB mainnet bootstrap timing evidence"
---

# RocksDB mainnet bootstrap timing evidence

Date: 2026-07-01

Host: `idx.kalxas.com`

Build: `cardano-bean-index-83e20893-linux-x86_64`

Service: `bean-index-mainnet.service`

This records the timing evidence from the first successful mainnet RocksDB bootstrap after the
RocksDB promotion fixes. Query latency profiles already exist in
[`2026-06-30-bean-index-query-profile.md`](2026-06-30-bean-index-query-profile.md); this page covers
operational startup/bootstrap/restart timing that was previously only present in journald.

## Summary

| Metric | Value |
| --- | ---: |
| Fresh mainnet RocksDB bootstrap start | `2026-06-30 15:20:25 UTC` |
| First backfill marker | `2026-06-30 15:20:51 UTC` |
| Backfill finished | `2026-06-30 17:36:35 UTC` |
| Service log reports APIs serving | `2026-06-30 17:36:38 UTC` |
| Fresh bootstrap wall time to serving | `2h 16m 13s` |
| Applied Conway-tail blocks | `2,805,698` |
| Fresh bootstrap tip | slot `190,651,188` |
| Restart requested for seeded-reopen check | `2026-06-30 17:38:37 UTC` |
| Restarted process began | `2026-06-30 17:39:02 UTC` |
| Seeded reopen complete / APIs serving | `2026-06-30 17:47:11 UTC` |
| Seeded reopen wall time | `8m 09s` |
| Seeded reopen backfill | `0 blocks` |
| Seeded reopen tip | slot `190,653,615` |
| Projection bundle state after restart | `projections=seeded`, `snapshots=4` |

## Timeline

| UTC time | Evidence | Delta from fresh start |
| --- | --- | ---: |
| `15:20:24` | systemd stop requested for prior mainnet process | baseline |
| `15:20:25` | prior process stopped; systemd reported `50.4G` memory peak and `171.4G` read | +0s |
| `15:20:25` | new mainnet process started on `83e20893` | +0s |
| `15:20:51` | first marker: `250,000/13,587,204` scanned, `0 applied` | +26s |
| `15:37:42` | last pre-apply marker: `10,750,000/13,587,204`, `0 applied` | +17m17s |
| `15:43:24` | first applied marker: `11,000,000`, `218,493 applied` | +22m59s |
| `16:27:59` | `12,000,000`, `1,218,493 applied` | +1h07m34s |
| `17:18:10` | `13,500,000`, `2,718,493 applied` | +1h57m45s |
| `17:25:55` | sampled JVM stack in `RocksDbIndex.rebuildHolderProjection` | +2h05m30s |
| `17:36:35` | `backfilled 2805698 blocks`; tip slot `190,651,188` | +2h16m10s |
| `17:36:37` | persisted RocksDB projection bundle, `snapshots=4` | +2h16m12s |
| `17:36:38` | anchor archive opened after backfill; backend line emitted | +2h16m13s |
| `17:38:37` | restart requested for seeded-reopen check | +2h18m12s |
| `17:38:50` | shutdown persisted projection bundle at slot `190,653,615` | +2h18m25s |
| `17:39:02` | restarted process began | +2h18m37s |
| `17:47:07` | seeded reopen reported `backfilled 0 blocks` | restart +8m05s |
| `17:47:11` | projection bundle persisted; `projections=seeded`; APIs serving | restart +8m09s |

## Observations

- The archive gate behaved correctly. The `anchor archive on (mainnet)` log appears only after
  backfill completion, not during immutable backfill.
- The pre-Conway scan is fast at first and slows as the immutable store becomes heavier; no RocksDB
  growth occurred before the applied tail.
- The write-heavy tail begins around the `10.75M -> 11.0M` segment, where RocksDB starts growing and
  the first applied blocks are logged.
- A sampled JVM stack during the finish phase showed `RocksDbIndex.rebuildHolderProjection`, with
  the main thread in `RocksDB.get` through `decodeMatch`.
- The seeded-reopen check succeeded functionally, but took `8m09s`. A sampled stack during reopen
  showed the main thread inside native `RocksDB.open`, consistent with WAL/log recovery rather than
  Java-side projection rebuild.

## Current remote footprint

Read-only audit after deployment:

| Path | Size | Status |
| --- | ---: | --- |
| `/srv/bean-index/rocksdb/preview/current` | `3.1G` | keep, active |
| `/srv/bean-index/rocksdb/preprod/current` | `6.1G` | keep, active |
| `/srv/bean-index/rocksdb/mainnet/current` | `47G` | keep, active |
| `/srv/bean-index/rocksdb/mainnet/anchor-blocked-be715a10-20260630T150248Z` | `73G` | cleanup candidate |
| `/srv/bean-index/rocksdb/mainnet/slow-8452250f-20260630T134914Z` | `26G` | cleanup candidate |
| `/srv/bean-index/rocksdb/mainnet/pre-83e20893-20260630T152024Z` | `146M` | cleanup candidate |
| `/srv/bean-index/rocksdb/mainnet/failed-20260630T094829Z` | `146M` | cleanup candidate |
| `/srv/bean-index/rocksdb/mainnet/failed-20260630T101516Z` | `146M` | cleanup candidate |

Approximate reclaim from stale mainnet RocksDB directories: `~99G`.

Old non-active dist/release artifacts under `/home/angerman/cardano-bean` are also cleanup
candidates once rollback/provenance retention is decided:

- Dist dirs for `9d5ca4f9`, `b3fbdb6a`, `7723770c`, `36c0f5cc`, `8452250f`, `be715a10`,
  `111daa12`: approximately `2.8G`.
- Release checkouts/bundles for older test builds, excluding `83e208933`: approximately `7.0G`.

Do not delete the active `83e20893` dist, the `83e208933` release checkout/bundle, or the `dev`
dist while an older process still references it.

