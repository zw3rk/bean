---
type: Report
title: "bean-index RocksDB vs LSM profile 20260629T125424Z"
---

# bean-index RocksDB vs LSM profile 20260629T125424Z

- Run ID: `20260629T125424Z`
- Run directory: `/home/angerman/cardano-bean-rocksdb-profile/lode/reports/bean-index-backend-profile/20260629T125424Z`
- Branch/commit: `work/rocksdb-profile` / `7fa0aa9e321dde3e867429b7d3d03ed4bab1b342+rollback-order-fix`
- Network: `preview`
- ImmutableDB: `/srv/bean-index/fg/preview-fg.db`
- LSM dir: `/srv/bean-index/lsm/preview/current`
- RocksDB dir: `/srv/bean-index/rocksdb/preview/20260629T125424Z`
- Java: `openjdk version "25.0.3" 2026-04-21 LTS`
- rocksdbjni: `10.10.1`

## Safety

The harness binds runtimes to `127.0.0.1`, targets `127.0.0.1`, does not probe public URLs, and excludes `/matches` unless `MATCHES_PATH` is set.

## Rerun Summary

This rerun includes the RocksDB rollback-order fix that removes the per-block full rollback-journal iterator scan. The previous RocksDB run timed out after six hours before `/health`; this run reached tip and `/health` in `513s` (`8m33s`).

Key outcomes:

- RocksDB cold operational startup completed: `513s`, max RSS `5,484,800 KB`, disk `5.5G`, tip slot `115,778,452`.
- Prior LSM cold baseline remains `1201s` (`20m01s`) into `/srv/bean-index/lsm/preview/profile-20260629T034940Z`, disk `28G`.
- Reopen to `/health`: LSM `6s` / `6s`; RocksDB `32s` first reopen, `7s` second reopen.
- Reopen max RSS: LSM `25.9G` and `27.9G`; RocksDB `9.0G` and `8.5G`.
- RocksDB disk compacted from `5.5G` after cold build to about `3.0G` after reopen/load.

Interpretation: the original RocksDB cold-start blocker is fixed. The remaining performance report is useful for startup/RSS/disk evidence, but the default load route mix is too noisy for final latency claims: `/metrics`, Ogmios tip, UtxoRPC ReadTip, and rich CNT routes hit the harness' `30s` curl timeout in several LSM and RocksDB runs. Rerun latency with a narrower route set or longer per-request timeout before making a production read-latency verdict.

## Cold Construction

RocksDB cold construction is recorded as current operational behavior: it backfills while starting the serving runtime because there is no RocksDB build-only projection bundle mode yet.

| phase | backend | result | seconds | max_rss_kb | disk_bytes | disk_human | tip |
| --- | --- | --- | --- | --- | --- | --- | --- |
| cold-operational | rocksdb | 0 | 513 | 5484800 | 5881933824 | 5.5G | tip=Optional[IndexPoint[slot=115778452, hash=cc262c147c8752d66964d8288b5369be46bb70ef3f446a15a0e6cd9390ffdd74] |

## Reopen Startup

| label | backend | phase | health_seconds | backfill_seconds | disk_bytes | disk_human |
| --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | reopen | 6 |  | 4096 | 4.0K |
| serve-02-rocksdb | rocksdb | reopen | 32 |  | 3313782784 | 3.1G |
| serve-03-rocksdb | rocksdb | reopen | 7 |  | 3137466368 | 3.0G |
| serve-04-lsm | lsm | reopen | 6 |  | 4096 | 4.0K |

## Route Parity

| route | status_left | status_right | status_verdict | shape_verdict | count_left | count_right | count_verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| kupo-health | 200 | 200 | pass | pass | n/a | n/a | skip |
| kupo-checkpoints | 200 | 200 | pass | pass | 1 | 1 | pass |
| kupo-patterns | 200 | 200 | pass | pass | 1 | 1 | pass |
| kupo-metrics | 000000 | 200 | fail | pass | n/a | n/a | skip |
| ogmios-health | 200 | 200 | pass | pass | n/a | n/a | skip |
| ogmios-tip | 000000 | 200 | fail | fail | n/a | n/a | skip |
| utxorpc-readtip | 000000 | 200 | fail | fail | n/a | n/a | skip |
| rich-cnt-tokens-limit-0 | 000000 | 200 | fail | fail | n/a | 0 | skip |
| rich-cnt-tokens-limit-50 | 000000 | 200 | fail | fail | n/a | 50 | skip |
| utxorpc-fetchblock | skipped | skipped | pass | fail | n/a | n/a | skip |

## Load Latency

| label | backend | concurrency | route | requests | errors | p50_ms | p95_ms | p99_ms | max_ms | bytes | statuses |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 1 | kupo-checkpoints | 1 | 1 | 30002.035 | 30002.035 | 30002.035 | 30002.035 | 0 | 000:1 |
| serve-01-lsm | lsm | 1 | kupo-health | 1 | 1 | 30002.930 | 30002.930 | 30002.930 | 30002.930 | 0 | 000:1 |
| serve-01-lsm | lsm | 1 | kupo-metrics | 1 | 1 | 30002.382 | 30002.382 | 30002.382 | 30002.382 | 0 | 000:1 |
| serve-01-lsm | lsm | 1 | kupo-patterns | 1 | 1 | 30002.863 | 30002.863 | 30002.863 | 30002.863 | 0 | 000:1 |
| serve-01-lsm | lsm | 1 | ogmios-health | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 1 | ogmios-tip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-50 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 1 | utxorpc-readtip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 8 | kupo-checkpoints | 8 | 0 | 1.371 | 2.692 | 2.692 | 2.692 | 832 | 200:8 |
| serve-01-lsm | lsm | 8 | kupo-health | 8 | 0 | 3.512 | 4.665 | 4.665 | 4.665 | 424 | 200:8 |
| serve-01-lsm | lsm | 8 | kupo-metrics | 8 | 8 | 30002.494 | 30002.695 | 30002.695 | 30002.695 | 0 | 000:8 |
| serve-01-lsm | lsm | 8 | kupo-patterns | 8 | 0 | 1.133 | 2.452 | 2.452 | 2.452 | 40 | 200:8 |
| serve-01-lsm | lsm | 8 | ogmios-health | 8 | 0 | 2.654 | 5.474 | 5.474 | 5.474 | 1280 | 200:8 |
| serve-01-lsm | lsm | 8 | ogmios-tip | 8 | 8 | 30002.788 | 30004.433 | 30004.433 | 30004.433 | 0 | 000:8 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-0 | 8 | 8 | 30002.786 | 30003.510 | 30003.510 | 30003.510 | 0 | 000:8 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-50 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 8 | utxorpc-readtip | 8 | 8 | 30002.377 | 30003.028 | 30003.028 | 30003.028 | 0 | 000:8 |
| serve-01-lsm | lsm | 32 | kupo-checkpoints | 32 | 32 | 30002.753 | 30007.735 | 30010.678 | 30010.678 | 0 | 000:32 |
| serve-01-lsm | lsm | 32 | kupo-health | 32 | 32 | 30003.161 | 30008.552 | 30010.889 | 30010.889 | 0 | 000:32 |
| serve-01-lsm | lsm | 32 | kupo-metrics | 32 | 32 | 30002.939 | 30009.722 | 30010.883 | 30010.883 | 0 | 000:32 |
| serve-01-lsm | lsm | 32 | kupo-patterns | 32 | 32 | 30003.332 | 30007.183 | 30008.302 | 30008.302 | 0 | 000:32 |
| serve-01-lsm | lsm | 32 | ogmios-health | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 32 | ogmios-tip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-50 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-01-lsm | lsm | 32 | utxorpc-readtip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-02-rocksdb | rocksdb | 1 | kupo-checkpoints | 11 | 0 | 0.832 | 1.089 | 1.089 | 1.089 | 1144 | 200:11 |
| serve-02-rocksdb | rocksdb | 1 | kupo-health | 11 | 0 | 0.901 | 1.022 | 1.022 | 1.022 | 583 | 200:11 |
| serve-02-rocksdb | rocksdb | 1 | kupo-metrics | 11 | 0 | 6706.336 | 6854.831 | 6854.831 | 6854.831 | 2849 | 200:11 |
| serve-02-rocksdb | rocksdb | 1 | kupo-patterns | 11 | 0 | 0.889 | 0.983 | 0.983 | 0.983 | 55 | 200:11 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-health | 10 | 0 | 0.987 | 1.193 | 1.193 | 1.193 | 1600 | 200:10 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-tip | 10 | 0 | 1.003 | 1.064 | 1.064 | 1.064 | 1790 | 200:10 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-0 | 10 | 0 | 0.917 | 1.220 | 1.220 | 1.220 | 20 | 200:10 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-50 | 10 | 0 | 4653.498 | 4839.717 | 4839.717 | 4839.717 | 137980 | 200:10 |
| serve-02-rocksdb | rocksdb | 1 | utxorpc-readtip | 10 | 0 | 0.926 | 1.001 | 1.001 | 1.001 | 800 | 200:10 |
| serve-02-rocksdb | rocksdb | 8 | kupo-checkpoints | 16 | 0 | 1.407 | 24151.210 | 24151.210 | 24151.210 | 1664 | 200:16 |
| serve-02-rocksdb | rocksdb | 8 | kupo-health | 16 | 0 | 2.453 | 24150.695 | 24150.695 | 24150.695 | 848 | 200:16 |
| serve-02-rocksdb | rocksdb | 8 | kupo-metrics | 15 | 5 | 20868.455 | 30003.001 | 30003.001 | 30003.001 | 2590 | 000:5,200:10 |
| serve-02-rocksdb | rocksdb | 8 | kupo-patterns | 16 | 0 | 1.764 | 13992.214 | 13992.214 | 13992.214 | 80 | 200:16 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-health | 11 | 0 | 1.029 | 1.444 | 1.444 | 1.444 | 1760 | 200:11 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-tip | 11 | 4 | 27537.715 | 30002.609 | 30002.609 | 30002.609 | 1253 | 200:7,000:4 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-0 | 8 | 0 | 9913.062 | 14758.442 | 14758.442 | 14758.442 | 16 | 200:8 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-50 | 8 | 0 | 14412.428 | 24151.060 | 24151.060 | 24151.060 | 110384 | 200:8 |
| serve-02-rocksdb | rocksdb | 8 | utxorpc-readtip | 9 | 1 | 1.543 | 30002.325 | 30002.325 | 30002.325 | 640 | 000:1,200:8 |
| serve-02-rocksdb | rocksdb | 32 | kupo-checkpoints | 32 | 0 | 3.353 | 7.522 | 11.981 | 11.981 | 3328 | 200:32 |
| serve-02-rocksdb | rocksdb | 32 | kupo-health | 32 | 0 | 3.524 | 14.940 | 15.413 | 15.413 | 1696 | 200:32 |
| serve-02-rocksdb | rocksdb | 32 | kupo-metrics | 32 | 28 | 30003.160 | 30010.326 | 30010.440 | 30010.440 | 1036 | 000:28,200:4 |
| serve-02-rocksdb | rocksdb | 32 | kupo-patterns | 32 | 0 | 4.085 | 6814.727 | 27005.645 | 27005.645 | 160 | 200:32 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-health | 32 | 0 | 3.067 | 117.290 | 142.614 | 142.614 | 5120 | 200:32 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-tip | 32 | 32 | 30002.688 | 30005.080 | 30007.852 | 30007.852 | 0 | 000:32 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-0 | 32 | 32 | 30002.606 | 30003.276 | 30003.543 | 30003.543 | 0 | 000:32 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-50 | 4 | 4 | 30002.531 | 30003.009 | 30003.009 | 30003.009 | 0 | 000:4 |
| serve-02-rocksdb | rocksdb | 32 | utxorpc-readtip | 32 | 32 | 30002.442 | 30004.458 | 30006.819 | 30006.819 | 0 | 000:32 |
| serve-03-rocksdb | rocksdb | 1 | kupo-checkpoints | 11 | 0 | 0.874 | 0.964 | 0.964 | 0.964 | 1144 | 200:11 |
| serve-03-rocksdb | rocksdb | 1 | kupo-health | 11 | 0 | 0.933 | 1.046 | 1.046 | 1.046 | 583 | 200:11 |
| serve-03-rocksdb | rocksdb | 1 | kupo-metrics | 11 | 0 | 6771.306 | 6830.383 | 6830.383 | 6830.383 | 2849 | 200:11 |
| serve-03-rocksdb | rocksdb | 1 | kupo-patterns | 11 | 0 | 0.854 | 1.172 | 1.172 | 1.172 | 55 | 200:11 |
| serve-03-rocksdb | rocksdb | 1 | ogmios-health | 10 | 0 | 0.933 | 1.090 | 1.090 | 1.090 | 1600 | 200:10 |
| serve-03-rocksdb | rocksdb | 1 | ogmios-tip | 10 | 0 | 0.959 | 1.154 | 1.154 | 1.154 | 1790 | 200:10 |
| serve-03-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-0 | 10 | 0 | 0.903 | 0.989 | 0.989 | 0.989 | 20 | 200:10 |
| serve-03-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-50 | 10 | 0 | 4710.042 | 4841.503 | 4841.503 | 4841.503 | 137980 | 200:10 |
| serve-03-rocksdb | rocksdb | 1 | utxorpc-readtip | 10 | 0 | 0.970 | 1.087 | 1.087 | 1.087 | 800 | 200:10 |
| serve-03-rocksdb | rocksdb | 8 | kupo-checkpoints | 16 | 0 | 1.470 | 2117.920 | 2117.920 | 2117.920 | 1664 | 200:16 |
| serve-03-rocksdb | rocksdb | 8 | kupo-health | 16 | 1 | 2.486 | 30002.300 | 30002.300 | 30002.300 | 795 | 000:1,200:15 |
| serve-03-rocksdb | rocksdb | 8 | kupo-metrics | 16 | 7 | 26838.864 | 30003.010 | 30003.010 | 30003.010 | 2331 | 000:7,200:9 |
| serve-03-rocksdb | rocksdb | 8 | kupo-patterns | 16 | 0 | 1.730 | 6605.619 | 6605.619 | 6605.619 | 80 | 200:16 |
| serve-03-rocksdb | rocksdb | 8 | ogmios-health | 12 | 0 | 1.043 | 1.510 | 1.510 | 1.510 | 1920 | 200:12 |
| serve-03-rocksdb | rocksdb | 8 | ogmios-tip | 12 | 6 | 26890.500 | 30002.737 | 30002.737 | 30002.737 | 1074 | 200:6,000:6 |
| serve-03-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-0 | 8 | 0 | 1.118 | 2.444 | 2.444 | 2.444 | 16 | 200:8 |
| serve-03-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-50 | 8 | 2 | 18643.375 | 30002.899 | 30002.899 | 30002.899 | 82788 | 000:2,200:6 |
| serve-03-rocksdb | rocksdb | 8 | utxorpc-readtip | 8 | 0 | 1.304 | 16896.761 | 16896.761 | 16896.761 | 640 | 200:8 |
| serve-03-rocksdb | rocksdb | 32 | kupo-checkpoints | 32 | 0 | 3.239 | 10.309 | 10.394 | 10.394 | 3328 | 200:32 |
| serve-03-rocksdb | rocksdb | 32 | kupo-health | 32 | 0 | 3.059 | 12.822 | 16.703 | 16.703 | 1696 | 200:32 |
| serve-03-rocksdb | rocksdb | 32 | kupo-metrics | 32 | 28 | 30003.942 | 30007.435 | 30010.633 | 30010.633 | 1036 | 000:28,200:4 |
| serve-03-rocksdb | rocksdb | 32 | kupo-patterns | 32 | 0 | 5.601 | 11.873 | 14.531 | 14.531 | 160 | 200:32 |
| serve-03-rocksdb | rocksdb | 32 | ogmios-health | 32 | 0 | 4.665 | 12.496 | 13.112 | 13.112 | 5120 | 200:32 |
| serve-03-rocksdb | rocksdb | 32 | ogmios-tip | 32 | 32 | 30002.998 | 30010.291 | 30010.612 | 30010.612 | 0 | 000:32 |
| serve-03-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-0 | 32 | 32 | 30002.362 | 30003.036 | 30003.205 | 30003.205 | 0 | 000:32 |
| serve-03-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-50 | 4 | 4 | 30002.503 | 30002.875 | 30002.875 | 30002.875 | 0 | 000:4 |
| serve-03-rocksdb | rocksdb | 32 | utxorpc-readtip | 32 | 32 | 30002.669 | 30004.920 | 30006.993 | 30006.993 | 0 | 000:32 |
| serve-04-lsm | lsm | 1 | kupo-checkpoints | 1 | 1 | 30002.979 | 30002.979 | 30002.979 | 30002.979 | 0 | 000:1 |
| serve-04-lsm | lsm | 1 | kupo-health | 1 | 1 | 30002.943 | 30002.943 | 30002.943 | 30002.943 | 0 | 000:1 |
| serve-04-lsm | lsm | 1 | kupo-metrics | 1 | 1 | 30002.494 | 30002.494 | 30002.494 | 30002.494 | 0 | 000:1 |
| serve-04-lsm | lsm | 1 | kupo-patterns | 1 | 0 | 20458.549 | 20458.549 | 20458.549 | 20458.549 | 5 | 200:1 |
| serve-04-lsm | lsm | 1 | ogmios-health | 1 | 0 | 1.657 | 1.657 | 1.657 | 1.657 | 160 | 200:1 |
| serve-04-lsm | lsm | 1 | ogmios-tip | 1 | 0 | 1.064 | 1.064 | 1.064 | 1.064 | 179 | 200:1 |
| serve-04-lsm | lsm | 1 | rich-cnt-tokens-limit-0 | 1 | 0 | 0.995 | 0.995 | 0.995 | 0.995 | 2 | 200:1 |
| serve-04-lsm | lsm | 1 | rich-cnt-tokens-limit-50 | 1 | 0 | 11207.192 | 11207.192 | 11207.192 | 11207.192 | 13334 | 200:1 |
| serve-04-lsm | lsm | 1 | utxorpc-readtip | 1 | 0 | 0.926 | 0.926 | 0.926 | 0.926 | 80 | 200:1 |
| serve-04-lsm | lsm | 8 | kupo-checkpoints | 8 | 0 | 1.412 | 3.834 | 3.834 | 3.834 | 832 | 200:8 |
| serve-04-lsm | lsm | 8 | kupo-health | 8 | 0 | 2.505 | 3.908 | 3.908 | 3.908 | 424 | 200:8 |
| serve-04-lsm | lsm | 8 | kupo-metrics | 8 | 8 | 30001.765 | 30002.768 | 30002.768 | 30002.768 | 0 | 000:8 |
| serve-04-lsm | lsm | 8 | kupo-patterns | 8 | 0 | 1.222 | 1.661 | 1.661 | 1.661 | 40 | 200:8 |
| serve-04-lsm | lsm | 8 | ogmios-health | 8 | 0 | 3.659 | 6.568 | 6.568 | 6.568 | 1280 | 200:8 |
| serve-04-lsm | lsm | 8 | ogmios-tip | 8 | 8 | 30002.564 | 30004.413 | 30004.413 | 30004.413 | 0 | 000:8 |
| serve-04-lsm | lsm | 8 | rich-cnt-tokens-limit-0 | 8 | 8 | 30002.941 | 30004.296 | 30004.296 | 30004.296 | 0 | 000:8 |
| serve-04-lsm | lsm | 8 | rich-cnt-tokens-limit-50 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-04-lsm | lsm | 8 | utxorpc-readtip | 8 | 8 | 30002.650 | 30004.949 | 30004.949 | 30004.949 | 0 | 000:8 |
| serve-04-lsm | lsm | 32 | kupo-checkpoints | 32 | 32 | 30003.108 | 30011.122 | 30011.396 | 30011.396 | 0 | 000:32 |
| serve-04-lsm | lsm | 32 | kupo-health | 32 | 32 | 30003.261 | 30011.202 | 30012.258 | 30012.258 | 0 | 000:32 |
| serve-04-lsm | lsm | 32 | kupo-metrics | 32 | 32 | 30003.066 | 30007.799 | 30008.689 | 30008.689 | 0 | 000:32 |
| serve-04-lsm | lsm | 32 | kupo-patterns | 32 | 32 | 30002.890 | 30005.700 | 30005.717 | 30005.717 | 0 | 000:32 |
| serve-04-lsm | lsm | 32 | ogmios-health | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-04-lsm | lsm | 32 | ogmios-tip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-04-lsm | lsm | 32 | rich-cnt-tokens-limit-0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-04-lsm | lsm | 32 | rich-cnt-tokens-limit-50 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |
| serve-04-lsm | lsm | 32 | utxorpc-readtip | 0 | 0 | 0 | 0 | 0 | 0 | 0 |  |

## Resources

| label | backend | max_rss_kb | avg_cpu_percent | jfr_bytes | gc_log_bytes |
| --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 25855320 | 461.49 | 11975422 | 497334 |
| serve-02-rocksdb | rocksdb | 9044040 | 132.67 | 9334018 | 268065 |
| serve-03-rocksdb | rocksdb | 8523548 | 146.61 | 9038149 | 269587 |
| serve-04-lsm | lsm | 27852104 | 474.89 | 13189531 | 514480 |

## Disk Footprint

| stage | path | bytes | human |
| --- | --- | --- | --- |
| preflight | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| preflight | /srv/bean-index/rocksdb/preview/20260629T125424Z | 0 | missing |
| preflight | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| before-cold | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-cold | /srv/bean-index/rocksdb/preview/20260629T125424Z | 0 | missing |
| before-cold | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| before-reopen | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-reopen | /srv/bean-index/rocksdb/preview/20260629T125424Z | 5881933824 | 5.5G |
| before-reopen | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| serve-01-lsm | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-01-lsm | /srv/bean-index/rocksdb/preview/20260629T125424Z | 5881933824 | 5.5G |
| serve-01-lsm | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| serve-02-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-02-rocksdb | /srv/bean-index/rocksdb/preview/20260629T125424Z | 3133100032 | 3.0G |
| serve-02-rocksdb | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| serve-03-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-03-rocksdb | /srv/bean-index/rocksdb/preview/20260629T125424Z | 3133288448 | 3.0G |
| serve-03-rocksdb | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |
| serve-04-lsm | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-04-lsm | /srv/bean-index/rocksdb/preview/20260629T125424Z | 3133288448 | 3.0G |
| serve-04-lsm | /srv/bean-index/lsm/preview/profile-20260629T034940Z | 29069500416 | 28G |

## JFR And Native Memory

Raw `.jfr`, GC logs, RSS samples, `jcmd VM.native_memory` snapshots, command lines, and route bodies are under `/home/angerman/cardano-bean-rocksdb-profile/lode/reports/bean-index-backend-profile/20260629T125424Z/runtime/`.

## Projection Persistence Gap

RocksDB reopen evidence shows `projections=empty/degraded`; DEX, handle, and ledger projection route parity after reopen is a readiness gap, not a fair performance verdict.

## Recommendation

Keep RocksDB behind `--experimental-rocksdb` until this report has passing parity, acceptable reopen/load resource deltas, and projection persistence is implemented or explicitly scoped out for production.
