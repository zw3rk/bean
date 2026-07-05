---
type: Report
title: "bean-index RocksDB vs LSM profile 20260630Trocksdb-promotion-033327ff5-backend-c120"
---

# bean-index RocksDB vs LSM profile 20260630Trocksdb-promotion-033327ff5-backend-c120

- Run ID: `20260630Trocksdb-promotion-033327ff5-backend-c120`
- Run directory: `/home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120`
- Branch/commit: `unknown` / `unknown`
- Network: `preview`
- ImmutableDB: `/srv/bean-index/fg/preview-fg.db`
- LSM dir: `/srv/bean-index/lsm/preview/current`
- RocksDB dir: `/srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120`
- Java: `openjdk version "25.0.3" 2026-04-21 LTS`
- rocksdbjni: `10.10.1`

## Safety

The harness binds runtimes to `127.0.0.1`, targets `127.0.0.1`, does not probe public URLs, and excludes `/matches` unless `MATCHES_PATH` is set.

## Cold Construction

RocksDB cold construction is recorded as current operational behavior: it backfills while starting the serving runtime because there is no RocksDB build-only projection bundle mode yet.

| phase | backend | result | seconds | max_rss_kb | disk_bytes | disk_human | tip |
| --- | --- | --- | --- | --- | --- | --- | --- |
| cold-operational | rocksdb | 0 | 925 | 6170996 | 17436016640 | 17G | tip=Optional[IndexPoint[slot=115778452, hash=cc262c147c8752d66964d8288b5369be46bb70ef3f446a15a0e6cd9390ffdd74] |

## Reopen Startup

| label | backend | phase | health_seconds | backfill_seconds | disk_bytes | disk_human |
| --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | reopen | 6 |  | 4096 | 4.0K |
| serve-02-rocksdb | rocksdb | reopen | 133 |  | 3556110336 | 3.4G |
| serve-03-rocksdb | rocksdb | reopen | 9 |  | 3210809344 | 3.0G |

## Route Parity

_No data captured._

## Load Latency

| label | backend | concurrency | route | requests | errors | p50_ms | p95_ms | p99_ms | max_ms | bytes | statuses |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 1 | kupo-checkpoints | 16 | 0 | 0.874 | 1.010 | 1.010 | 1.010 | 1664 | 200:16 |
| serve-01-lsm | lsm | 1 | kupo-health | 16 | 0 | 0.945 | 1.118 | 1.118 | 1.118 | 848 | 200:16 |
| serve-01-lsm | lsm | 1 | kupo-metrics | 16 | 0 | 0.853 | 1.116 | 1.116 | 1.116 | 4160 | 200:16 |
| serve-01-lsm | lsm | 1 | kupo-patterns | 16 | 0 | 0.846 | 1.055 | 1.055 | 1.055 | 80 | 200:16 |
| serve-01-lsm | lsm | 1 | ogmios-health | 16 | 0 | 0.844 | 1.143 | 1.143 | 1.143 | 2560 | 200:16 |
| serve-01-lsm | lsm | 1 | ogmios-tip | 16 | 0 | 0.911 | 1.090 | 1.090 | 1.090 | 2864 | 200:16 |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.869 | 1.154 | 1.154 | 1.154 | 32 | 200:16 |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-50 | 16 | 0 | 7603.329 | 7690.770 | 7690.770 | 7690.770 | 214864 | 200:16 |
| serve-01-lsm | lsm | 1 | utxorpc-readtip | 16 | 0 | 0.912 | 1.169 | 1.169 | 1.169 | 1280 | 200:16 |
| serve-01-lsm | lsm | 2 | kupo-checkpoints | 16 | 0 | 0.851 | 1.189 | 1.189 | 1.189 | 1664 | 200:16 |
| serve-01-lsm | lsm | 2 | kupo-health | 17 | 0 | 1.168 | 7618.460 | 7618.460 | 7618.460 | 901 | 200:17 |
| serve-01-lsm | lsm | 2 | kupo-metrics | 16 | 0 | 0.809 | 1.093 | 1.093 | 1.093 | 4160 | 200:16 |
| serve-01-lsm | lsm | 2 | kupo-patterns | 16 | 0 | 0.838 | 1.122 | 1.122 | 1.122 | 80 | 200:16 |
| serve-01-lsm | lsm | 2 | ogmios-health | 16 | 0 | 0.806 | 1.004 | 1.004 | 1.004 | 2560 | 200:16 |
| serve-01-lsm | lsm | 2 | ogmios-tip | 16 | 0 | 0.803 | 1.002 | 1.002 | 1.002 | 2864 | 200:16 |
| serve-01-lsm | lsm | 2 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.927 | 7632.105 | 7632.105 | 7632.105 | 32 | 200:16 |
| serve-01-lsm | lsm | 2 | rich-cnt-tokens-limit-50 | 16 | 0 | 7620.522 | 15251.405 | 15251.405 | 15251.405 | 214864 | 200:16 |
| serve-01-lsm | lsm | 2 | utxorpc-readtip | 16 | 0 | 0.827 | 0.965 | 0.965 | 0.965 | 1280 | 200:16 |
| serve-01-lsm | lsm | 4 | kupo-checkpoints | 17 | 0 | 0.829 | 14899.657 | 14899.657 | 14899.657 | 1768 | 200:17 |
| serve-01-lsm | lsm | 4 | kupo-health | 19 | 0 | 7405.917 | 22408.030 | 22408.030 | 22408.030 | 1007 | 200:19 |
| serve-01-lsm | lsm | 4 | kupo-metrics | 17 | 0 | 0.808 | 22264.228 | 22264.228 | 22264.228 | 4420 | 200:17 |
| serve-01-lsm | lsm | 4 | kupo-patterns | 17 | 0 | 0.595 | 0.914 | 0.914 | 0.914 | 85 | 200:17 |
| serve-01-lsm | lsm | 4 | ogmios-health | 16 | 0 | 0.688 | 0.944 | 0.944 | 0.944 | 2560 | 200:16 |
| serve-01-lsm | lsm | 4 | ogmios-tip | 16 | 0 | 0.820 | 7465.883 | 7465.883 | 7465.883 | 2864 | 200:16 |
| serve-01-lsm | lsm | 4 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.725 | 22422.121 | 22422.121 | 22422.121 | 32 | 200:16 |
| serve-01-lsm | lsm | 4 | rich-cnt-tokens-limit-50 | 16 | 0 | 14852.832 | 29927.849 | 29927.849 | 29927.849 | 214864 | 200:16 |
| serve-01-lsm | lsm | 4 | utxorpc-readtip | 16 | 0 | 0.866 | 7485.634 | 7485.634 | 7485.634 | 1280 | 200:16 |
| serve-01-lsm | lsm | 8 | kupo-checkpoints | 19 | 0 | 1.124 | 7612.394 | 7612.394 | 7612.394 | 1976 | 200:19 |
| serve-01-lsm | lsm | 8 | kupo-health | 23 | 0 | 15076.224 | 45942.429 | 52212.451 | 52212.451 | 1219 | 200:23 |
| serve-01-lsm | lsm | 8 | kupo-metrics | 16 | 0 | 0.875 | 2.522 | 2.522 | 2.522 | 4160 | 200:16 |
| serve-01-lsm | lsm | 8 | kupo-patterns | 16 | 0 | 0.782 | 3.009 | 3.009 | 3.009 | 80 | 200:16 |
| serve-01-lsm | lsm | 8 | ogmios-health | 16 | 0 | 0.750 | 1.265 | 1.265 | 1.265 | 2560 | 200:16 |
| serve-01-lsm | lsm | 8 | ogmios-tip | 16 | 0 | 0.889 | 2.919 | 2.919 | 2.919 | 2864 | 200:16 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-0 | 16 | 0 | 1.054 | 30593.412 | 30593.412 | 30593.412 | 32 | 200:16 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-50 | 16 | 0 | 30593.413 | 59689.978 | 59689.978 | 59689.978 | 214864 | 200:16 |
| serve-01-lsm | lsm | 8 | utxorpc-readtip | 16 | 0 | 0.839 | 1.979 | 1.979 | 1.979 | 1280 | 200:16 |
| serve-01-lsm | lsm | 16 | kupo-checkpoints | 23 | 0 | 2.746 | 45278.688 | 52962.594 | 52962.594 | 2392 | 200:23 |
| serve-01-lsm | lsm | 16 | kupo-health | 32 | 8 | 8.979 | 60002.889 | 60002.939 | 60002.939 | 1272 | 000:8,200:24 |
| serve-01-lsm | lsm | 16 | kupo-metrics | 16 | 0 | 0.779 | 5.327 | 5.327 | 5.327 | 4160 | 200:16 |
| serve-01-lsm | lsm | 16 | kupo-patterns | 16 | 0 | 1.250 | 5.039 | 5.039 | 5.039 | 80 | 200:16 |
| serve-01-lsm | lsm | 16 | ogmios-health | 16 | 0 | 0.989 | 4.304 | 4.304 | 4.304 | 2560 | 200:16 |
| serve-01-lsm | lsm | 16 | ogmios-tip | 16 | 0 | 1.019 | 3.623 | 3.623 | 3.623 | 2864 | 200:16 |
| serve-01-lsm | lsm | 16 | rich-cnt-tokens-limit-0 | 16 | 0 | 6.638 | 23042.797 | 23042.797 | 23042.797 | 32 | 200:16 |
| serve-01-lsm | lsm | 16 | rich-cnt-tokens-limit-50 | 16 | 9 | 60001.762 | 60002.890 | 60002.890 | 60002.890 | 94003 | 000:9,200:7 |
| serve-01-lsm | lsm | 16 | utxorpc-readtip | 16 | 0 | 1.106 | 8.058 | 8.058 | 8.058 | 1280 | 200:16 |
| serve-01-lsm | lsm | 32 | kupo-checkpoints | 39 | 7 | 5.639 | 60002.479 | 60003.029 | 60003.029 | 3328 | 000:7,200:32 |
| serve-01-lsm | lsm | 32 | kupo-health | 64 | 32 | 15.770 | 60003.517 | 60004.530 | 60004.530 | 1696 | 000:32,200:32 |
| serve-01-lsm | lsm | 32 | kupo-metrics | 32 | 0 | 2.647 | 8.217 | 9.388 | 9.388 | 8320 | 200:32 |
| serve-01-lsm | lsm | 32 | kupo-patterns | 32 | 0 | 2.098 | 8.408 | 11.274 | 11.274 | 160 | 200:32 |
| serve-01-lsm | lsm | 32 | ogmios-health | 32 | 0 | 3.539 | 8.138 | 9.126 | 9.126 | 5120 | 200:32 |
| serve-01-lsm | lsm | 32 | ogmios-tip | 32 | 0 | 3.159 | 8.723 | 11.620 | 11.620 | 5728 | 200:32 |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-0 | 32 | 0 | 4.556 | 7539.910 | 52121.053 | 52121.053 | 64 | 200:32 |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-50 | 32 | 24 | 60002.363 | 60007.292 | 60008.323 | 60008.323 | 107432 | 000:24,200:8 |
| serve-01-lsm | lsm | 32 | utxorpc-readtip | 32 | 0 | 2.560 | 10.962 | 11.843 | 11.843 | 2560 | 200:32 |
| serve-01-lsm | lsm | 64 | kupo-checkpoints | 64 | 0 | 6143.136 | 6357.422 | 6380.540 | 6380.540 | 6656 | 200:64 |
| serve-01-lsm | lsm | 64 | kupo-health | 70 | 70 | 60005.800 | 60015.623 | 60017.322 | 60017.322 | 0 | 000:70 |
| serve-01-lsm | lsm | 64 | kupo-metrics | 64 | 0 | 4.014 | 14.768 | 19.577 | 19.577 | 16640 | 200:64 |
| serve-01-lsm | lsm | 64 | kupo-patterns | 64 | 0 | 2.848 | 12.735 | 18.201 | 18.201 | 320 | 200:64 |
| serve-01-lsm | lsm | 64 | ogmios-health | 64 | 0 | 5.336 | 15.464 | 19.712 | 19.712 | 10240 | 200:64 |
| serve-01-lsm | lsm | 64 | ogmios-tip | 64 | 0 | 5.617 | 19.922 | 26.198 | 26.198 | 11456 | 200:64 |
| serve-01-lsm | lsm | 64 | rich-cnt-tokens-limit-0 | 63 | 16 | 12.343 | 60008.908 | 60012.338 | 60012.338 | 94 | 000:16,200:47 |
| serve-01-lsm | lsm | 64 | rich-cnt-tokens-limit-50 | 46 | 38 | 60002.966 | 60008.663 | 60012.838 | 60012.838 | 107432 | 000:38,200:8 |
| serve-01-lsm | lsm | 64 | utxorpc-readtip | 64 | 1 | 6.498 | 21.361 | 60002.360 | 60002.360 | 5040 | 000:1,200:63 |
| serve-02-rocksdb | rocksdb | 1 | kupo-checkpoints | 614 | 0 | 0.470 | 0.556 | 0.604 | 0.709 | 63856 | 200:614 |
| serve-02-rocksdb | rocksdb | 1 | kupo-health | 614 | 0 | 0.472 | 0.561 | 0.624 | 31.314 | 32542 | 200:614 |
| serve-02-rocksdb | rocksdb | 1 | kupo-metrics | 613 | 0 | 0.471 | 0.548 | 0.607 | 0.703 | 158767 | 200:613 |
| serve-02-rocksdb | rocksdb | 1 | kupo-patterns | 614 | 0 | 0.464 | 0.546 | 0.588 | 1.510 | 3070 | 200:614 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-health | 613 | 0 | 0.476 | 0.565 | 0.600 | 0.702 | 98080 | 200:613 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-tip | 613 | 0 | 0.506 | 0.602 | 0.651 | 0.708 | 109727 | 200:613 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-0 | 613 | 0 | 0.472 | 0.564 | 0.625 | 0.689 | 1226 | 200:613 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-50 | 613 | 0 | 0.649 | 0.787 | 0.858 | 1.006 | 8555641 | 200:613 |
| serve-02-rocksdb | rocksdb | 1 | utxorpc-readtip | 613 | 0 | 0.500 | 0.605 | 0.668 | 0.722 | 49040 | 200:613 |
| serve-02-rocksdb | rocksdb | 2 | kupo-checkpoints | 1188 | 0 | 0.503 | 0.587 | 0.629 | 0.734 | 123552 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | kupo-health | 1188 | 0 | 0.521 | 0.617 | 0.669 | 0.774 | 62964 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | kupo-metrics | 1188 | 0 | 0.509 | 0.592 | 0.654 | 0.696 | 307692 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | kupo-patterns | 1188 | 0 | 0.496 | 0.581 | 0.624 | 0.687 | 5940 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | ogmios-health | 1188 | 0 | 0.502 | 0.587 | 0.621 | 1.870 | 190080 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | ogmios-tip | 1188 | 0 | 0.527 | 0.612 | 0.658 | 0.781 | 212652 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | rich-cnt-tokens-limit-0 | 1188 | 0 | 0.506 | 0.590 | 0.632 | 0.673 | 2376 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | rich-cnt-tokens-limit-50 | 1188 | 0 | 0.805 | 1.202 | 1.303 | 1.409 | 16580916 | 200:1188 |
| serve-02-rocksdb | rocksdb | 2 | utxorpc-readtip | 1188 | 0 | 0.527 | 0.616 | 0.665 | 0.755 | 95040 | 200:1188 |
| serve-02-rocksdb | rocksdb | 4 | kupo-checkpoints | 2146 | 0 | 0.420 | 0.554 | 0.736 | 1.418 | 223184 | 200:2146 |
| serve-02-rocksdb | rocksdb | 4 | kupo-health | 2146 | 0 | 0.421 | 0.552 | 0.692 | 2.002 | 113738 | 200:2146 |
| serve-02-rocksdb | rocksdb | 4 | kupo-metrics | 2145 | 0 | 0.430 | 0.581 | 0.757 | 1.171 | 555555 | 200:2145 |
| serve-02-rocksdb | rocksdb | 4 | kupo-patterns | 2145 | 0 | 0.416 | 0.547 | 0.607 | 1.230 | 10725 | 200:2145 |
| serve-02-rocksdb | rocksdb | 4 | ogmios-health | 2145 | 0 | 0.428 | 0.539 | 0.594 | 1.177 | 343200 | 200:2145 |
| serve-02-rocksdb | rocksdb | 4 | ogmios-tip | 2143 | 0 | 0.484 | 0.658 | 0.864 | 2.236 | 383597 | 200:2143 |
| serve-02-rocksdb | rocksdb | 4 | rich-cnt-tokens-limit-0 | 2142 | 0 | 0.425 | 0.561 | 0.809 | 1.705 | 4284 | 200:2142 |
| serve-02-rocksdb | rocksdb | 4 | rich-cnt-tokens-limit-50 | 2142 | 0 | 0.715 | 0.981 | 1.191 | 2.245 | 29895894 | 200:2142 |
| serve-02-rocksdb | rocksdb | 4 | utxorpc-readtip | 2143 | 0 | 0.490 | 0.693 | 0.930 | 2.337 | 171440 | 200:2143 |
| serve-02-rocksdb | rocksdb | 8 | kupo-checkpoints | 3109 | 0 | 0.532 | 1.741 | 2.675 | 4.268 | 323336 | 200:3109 |
| serve-02-rocksdb | rocksdb | 8 | kupo-health | 3109 | 0 | 0.535 | 1.671 | 2.658 | 4.844 | 164777 | 200:3109 |
| serve-02-rocksdb | rocksdb | 8 | kupo-metrics | 3108 | 0 | 0.533 | 1.731 | 2.754 | 4.832 | 804972 | 200:3108 |
| serve-02-rocksdb | rocksdb | 8 | kupo-patterns | 3108 | 0 | 0.524 | 1.735 | 2.771 | 5.255 | 15540 | 200:3108 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-health | 3107 | 0 | 0.523 | 1.437 | 2.379 | 4.118 | 497120 | 200:3107 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-tip | 3106 | 0 | 0.613 | 1.502 | 2.399 | 4.059 | 555974 | 200:3106 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-0 | 3102 | 0 | 0.532 | 1.339 | 2.196 | 3.844 | 6204 | 200:3102 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-50 | 3102 | 0 | 0.914 | 2.031 | 3.045 | 4.646 | 43294614 | 200:3102 |
| serve-02-rocksdb | rocksdb | 8 | utxorpc-readtip | 3105 | 0 | 0.614 | 1.556 | 2.548 | 5.047 | 248400 | 200:3105 |
| serve-02-rocksdb | rocksdb | 16 | kupo-checkpoints | 3139 | 0 | 0.649 | 4.020 | 6.038 | 8.998 | 326456 | 200:3139 |
| serve-02-rocksdb | rocksdb | 16 | kupo-health | 3142 | 0 | 0.688 | 4.067 | 6.117 | 9.445 | 166526 | 200:3142 |
| serve-02-rocksdb | rocksdb | 16 | kupo-metrics | 3135 | 0 | 0.623 | 4.152 | 6.008 | 8.851 | 811965 | 200:3135 |
| serve-02-rocksdb | rocksdb | 16 | kupo-patterns | 3136 | 0 | 0.663 | 4.035 | 5.781 | 8.899 | 15680 | 200:3136 |
| serve-02-rocksdb | rocksdb | 16 | ogmios-health | 3135 | 0 | 0.576 | 3.683 | 5.271 | 10.281 | 501600 | 200:3135 |
| serve-02-rocksdb | rocksdb | 16 | ogmios-tip | 3135 | 0 | 0.658 | 3.794 | 5.557 | 10.164 | 561165 | 200:3135 |
| serve-02-rocksdb | rocksdb | 16 | rich-cnt-tokens-limit-0 | 3127 | 0 | 0.576 | 3.653 | 5.466 | 9.868 | 6254 | 200:3127 |
| serve-02-rocksdb | rocksdb | 16 | rich-cnt-tokens-limit-50 | 3126 | 0 | 0.901 | 3.993 | 5.544 | 13.829 | 43629582 | 200:3126 |
| serve-02-rocksdb | rocksdb | 16 | utxorpc-readtip | 3131 | 0 | 0.684 | 4.005 | 5.673 | 9.164 | 250480 | 200:3131 |
| serve-02-rocksdb | rocksdb | 32 | kupo-checkpoints | 3106 | 0 | 2.088 | 8.005 | 10.577 | 17.053 | 323024 | 200:3106 |
| serve-02-rocksdb | rocksdb | 32 | kupo-health | 3109 | 0 | 1.944 | 8.310 | 11.703 | 18.208 | 164777 | 200:3109 |
| serve-02-rocksdb | rocksdb | 32 | kupo-metrics | 3099 | 0 | 2.074 | 8.265 | 11.825 | 20.387 | 802641 | 200:3099 |
| serve-02-rocksdb | rocksdb | 32 | kupo-patterns | 3101 | 0 | 2.150 | 8.343 | 11.370 | 25.087 | 15505 | 200:3101 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-health | 3097 | 0 | 1.791 | 7.730 | 9.792 | 16.345 | 495520 | 200:3097 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-tip | 3094 | 0 | 2.094 | 7.842 | 11.216 | 17.141 | 553826 | 200:3094 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-0 | 3083 | 0 | 1.813 | 7.682 | 10.838 | 17.938 | 6166 | 200:3083 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-50 | 3081 | 0 | 2.296 | 8.164 | 11.199 | 20.784 | 43001517 | 200:3081 |
| serve-02-rocksdb | rocksdb | 32 | utxorpc-readtip | 3088 | 0 | 2.014 | 8.077 | 10.800 | 18.653 | 247040 | 200:3088 |
| serve-02-rocksdb | rocksdb | 64 | kupo-checkpoints | 3101 | 0 | 4.259 | 14.932 | 19.705 | 36.573 | 322504 | 200:3101 |
| serve-02-rocksdb | rocksdb | 64 | kupo-health | 3109 | 0 | 4.014 | 14.620 | 19.709 | 33.761 | 164777 | 200:3109 |
| serve-02-rocksdb | rocksdb | 64 | kupo-metrics | 3086 | 0 | 4.080 | 14.792 | 19.408 | 42.099 | 799274 | 200:3086 |

## Resources

| label | backend | max_rss_kb | avg_cpu_percent | jfr_bytes | gc_log_bytes |
| --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 17320576 | 122.25 | 42575200 | 684009 |
| serve-02-rocksdb | rocksdb | 6166236 | 27.65 | 11691332 | 17814 |
| serve-03-rocksdb | rocksdb | 4821768 | 14.48 | 11260569 | 17552 |

## Disk Footprint

| stage | path | bytes | human |
| --- | --- | --- | --- |
| preflight | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| preflight | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 0 | missing |
| preflight | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |
| before-cold | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-cold | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 0 | missing |
| before-cold | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |
| before-reopen | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-reopen | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 17436016640 | 17G |
| before-reopen | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |
| serve-01-lsm | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-01-lsm | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 17436016640 | 17G |
| serve-01-lsm | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |
| serve-02-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-02-rocksdb | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206426624 | 3.0G |
| serve-02-rocksdb | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |
| serve-03-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-03-rocksdb | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206696960 | 3.0G |
| serve-03-rocksdb | /home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/cold/lsm-build | 0 | missing |

## JFR And Native Memory

Raw `.jfr`, GC logs, RSS samples, `jcmd VM.native_memory` snapshots, command lines, and route bodies are under `/home/angerman/cardano-bean-rocksdb-profile-033327ff5/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-033327ff5-backend-c120/runtime/`.

## Projection Persistence Gap

RocksDB reopen evidence shows `projections=empty/degraded`; DEX, handle, and ledger projection route parity after reopen is a readiness gap, not a fair performance verdict.

## Recommendation

Use RocksDB as a production-supported backend when `--rocksdb-dir` points at the intended persistent store; keep staged rollout controls in deployment config until parity and projection-persistence gates are explicitly signed off.
