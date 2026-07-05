---
type: Report
title: "bean-index RocksDB vs LSM profile 20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120"
---

# bean-index RocksDB vs LSM profile 20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120

- Run ID: `20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120`
- Run directory: `/home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120`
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

_No data captured._

## Reopen Startup

| label | backend | phase | health_seconds | backfill_seconds | disk_bytes | disk_human |
| --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | reopen | 6 |  | 4096 | 4.0K |
| serve-02-rocksdb | rocksdb | reopen | 8 |  | 3211083776 | 3.0G |
| serve-03-rocksdb | rocksdb | reopen | 9 |  | 3211358208 | 3.0G |

## Route Parity

_No data captured._

## Load Latency

| label | backend | concurrency | route | requests | errors | p50_ms | p95_ms | p99_ms | max_ms | bytes | statuses |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 1 | kupo-checkpoints | 15 | 0 | 0.888 | 0.986 | 0.986 | 0.986 | 1560 | 200:15 |
| serve-01-lsm | lsm | 1 | kupo-health | 15 | 0 | 1.000 | 1.204 | 1.204 | 1.204 | 795 | 200:15 |
| serve-01-lsm | lsm | 1 | kupo-metrics | 15 | 0 | 0.896 | 2.551 | 2.551 | 2.551 | 3900 | 200:15 |
| serve-01-lsm | lsm | 1 | kupo-patterns | 15 | 0 | 0.879 | 1.016 | 1.016 | 1.016 | 75 | 200:15 |
| serve-01-lsm | lsm | 1 | ogmios-health | 15 | 0 | 0.854 | 1.197 | 1.197 | 1.197 | 2400 | 200:15 |
| serve-01-lsm | lsm | 1 | ogmios-tip | 15 | 0 | 0.905 | 2.352 | 2.352 | 2.352 | 2685 | 200:15 |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-0 | 15 | 0 | 0.919 | 1.092 | 1.092 | 1.092 | 30 | 200:15 |
| serve-01-lsm | lsm | 1 | rich-cnt-tokens-limit-50 | 15 | 0 | 7744.519 | 8051.346 | 8051.346 | 8051.346 | 201435 | 200:15 |
| serve-01-lsm | lsm | 1 | utxorpc-readtip | 15 | 0 | 0.916 | 1.074 | 1.074 | 1.074 | 1200 | 200:15 |
| serve-01-lsm | lsm | 2 | kupo-checkpoints | 16 | 0 | 0.812 | 1.123 | 1.123 | 1.123 | 1664 | 200:16 |
| serve-01-lsm | lsm | 2 | kupo-health | 17 | 0 | 1.115 | 7733.335 | 7733.335 | 7733.335 | 901 | 200:17 |
| serve-01-lsm | lsm | 2 | kupo-metrics | 16 | 0 | 0.863 | 1.332 | 1.332 | 1.332 | 4160 | 200:16 |
| serve-01-lsm | lsm | 2 | kupo-patterns | 16 | 0 | 0.842 | 0.995 | 0.995 | 0.995 | 80 | 200:16 |
| serve-01-lsm | lsm | 2 | ogmios-health | 16 | 0 | 0.824 | 1.215 | 1.215 | 1.215 | 2560 | 200:16 |
| serve-01-lsm | lsm | 2 | ogmios-tip | 16 | 0 | 0.811 | 1.060 | 1.060 | 1.060 | 2864 | 200:16 |
| serve-01-lsm | lsm | 2 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.828 | 7539.828 | 7539.828 | 7539.828 | 32 | 200:16 |
| serve-01-lsm | lsm | 2 | rich-cnt-tokens-limit-50 | 16 | 0 | 7560.981 | 15427.828 | 15427.828 | 15427.828 | 214864 | 200:16 |
| serve-01-lsm | lsm | 2 | utxorpc-readtip | 16 | 0 | 0.810 | 0.967 | 0.967 | 0.967 | 1280 | 200:16 |
| serve-01-lsm | lsm | 4 | kupo-checkpoints | 18 | 0 | 0.765 | 7563.689 | 7563.689 | 7563.689 | 1872 | 200:18 |
| serve-01-lsm | lsm | 4 | kupo-health | 19 | 0 | 7523.853 | 22589.294 | 22589.294 | 22589.294 | 1007 | 200:19 |
| serve-01-lsm | lsm | 4 | kupo-metrics | 16 | 0 | 0.695 | 0.835 | 0.835 | 0.835 | 4160 | 200:16 |
| serve-01-lsm | lsm | 4 | kupo-patterns | 16 | 0 | 0.737 | 0.857 | 0.857 | 0.857 | 80 | 200:16 |
| serve-01-lsm | lsm | 4 | ogmios-health | 16 | 0 | 0.747 | 0.804 | 0.804 | 0.804 | 2560 | 200:16 |
| serve-01-lsm | lsm | 4 | ogmios-tip | 16 | 0 | 0.740 | 1.015 | 1.015 | 1.015 | 2864 | 200:16 |
| serve-01-lsm | lsm | 4 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.837 | 22683.365 | 22683.365 | 22683.365 | 32 | 200:16 |
| serve-01-lsm | lsm | 4 | rich-cnt-tokens-limit-50 | 16 | 0 | 15059.262 | 30061.199 | 30061.199 | 30061.199 | 214864 | 200:16 |
| serve-01-lsm | lsm | 4 | utxorpc-readtip | 16 | 0 | 0.761 | 1.000 | 1.000 | 1.000 | 1280 | 200:16 |
| serve-01-lsm | lsm | 8 | kupo-checkpoints | 16 | 0 | 0.822 | 2.148 | 2.148 | 2.148 | 1664 | 200:16 |
| serve-01-lsm | lsm | 8 | kupo-health | 23 | 0 | 15027.008 | 52770.603 | 53079.545 | 53079.545 | 1219 | 200:23 |
| serve-01-lsm | lsm | 8 | kupo-metrics | 16 | 0 | 0.851 | 1.716 | 1.716 | 1.716 | 4160 | 200:16 |
| serve-01-lsm | lsm | 8 | kupo-patterns | 16 | 0 | 0.891 | 2.921 | 2.921 | 2.921 | 80 | 200:16 |
| serve-01-lsm | lsm | 8 | ogmios-health | 16 | 0 | 0.864 | 2.854 | 2.854 | 2.854 | 2560 | 200:16 |
| serve-01-lsm | lsm | 8 | ogmios-tip | 16 | 0 | 0.925 | 2.945 | 2.945 | 2.945 | 2864 | 200:16 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-0 | 16 | 0 | 0.883 | 1.648 | 1.648 | 1.648 | 32 | 200:16 |
| serve-01-lsm | lsm | 8 | rich-cnt-tokens-limit-50 | 16 | 2 | 30362.338 | 60002.881 | 60002.881 | 60002.881 | 188006 | 000:2,200:14 |
| serve-01-lsm | lsm | 8 | utxorpc-readtip | 16 | 0 | 0.971 | 2.862 | 2.862 | 2.862 | 1280 | 200:16 |
| serve-01-lsm | lsm | 16 | kupo-checkpoints | 23 | 0 | 1.883 | 45850.758 | 53358.493 | 53358.493 | 2392 | 200:23 |
| serve-01-lsm | lsm | 16 | kupo-health | 32 | 10 | 5.867 | 60002.914 | 60002.968 | 60002.968 | 1166 | 000:10,200:22 |
| serve-01-lsm | lsm | 16 | kupo-metrics | 16 | 0 | 0.865 | 3.602 | 3.602 | 3.602 | 4160 | 200:16 |
| serve-01-lsm | lsm | 16 | kupo-patterns | 16 | 0 | 1.420 | 4.796 | 4.796 | 4.796 | 80 | 200:16 |
| serve-01-lsm | lsm | 16 | ogmios-health | 16 | 0 | 1.402 | 7.065 | 7.065 | 7.065 | 2560 | 200:16 |
| serve-01-lsm | lsm | 16 | ogmios-tip | 16 | 0 | 1.003 | 6.862 | 6.862 | 6.862 | 2864 | 200:16 |
| serve-01-lsm | lsm | 16 | rich-cnt-tokens-limit-0 | 16 | 0 | 1.769 | 52561.556 | 52561.556 | 52561.556 | 32 | 200:16 |
| serve-01-lsm | lsm | 16 | rich-cnt-tokens-limit-50 | 16 | 9 | 60001.788 | 60002.839 | 60002.839 | 60002.839 | 94003 | 000:9,200:7 |
| serve-01-lsm | lsm | 16 | utxorpc-readtip | 16 | 0 | 2.067 | 5.962 | 5.962 | 5.962 | 1280 | 200:16 |
| serve-01-lsm | lsm | 32 | kupo-checkpoints | 39 | 7 | 6.290 | 60002.709 | 60002.735 | 60002.735 | 3328 | 000:7,200:32 |
| serve-01-lsm | lsm | 32 | kupo-health | 63 | 31 | 19.405 | 60002.795 | 60003.680 | 60003.680 | 1696 | 000:31,200:32 |
| serve-01-lsm | lsm | 32 | kupo-metrics | 32 | 0 | 1.816 | 10.764 | 17.560 | 17.560 | 8320 | 200:32 |
| serve-01-lsm | lsm | 32 | kupo-patterns | 32 | 0 | 1.812 | 9.016 | 10.192 | 10.192 | 160 | 200:32 |
| serve-01-lsm | lsm | 32 | ogmios-health | 32 | 0 | 4.421 | 9.964 | 10.182 | 10.182 | 5120 | 200:32 |
| serve-01-lsm | lsm | 32 | ogmios-tip | 32 | 0 | 3.041 | 12.801 | 15.611 | 15.611 | 5728 | 200:32 |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-0 | 32 | 1 | 8.898 | 53237.178 | 60004.639 | 60004.639 | 62 | 000:1,200:31 |
| serve-01-lsm | lsm | 32 | rich-cnt-tokens-limit-50 | 32 | 25 | 60002.309 | 60003.516 | 60003.933 | 60003.933 | 94003 | 000:25,200:7 |
| serve-01-lsm | lsm | 32 | utxorpc-readtip | 32 | 0 | 3.998 | 8.314 | 8.651 | 8.651 | 2560 | 200:32 |
| serve-01-lsm | lsm | 64 | kupo-checkpoints | 64 | 0 | 12407.958 | 12627.654 | 12669.486 | 12669.486 | 6656 | 200:64 |
| serve-01-lsm | lsm | 64 | kupo-health | 69 | 69 | 60004.819 | 60013.891 | 60017.719 | 60017.719 | 0 | 000:69 |
| serve-01-lsm | lsm | 64 | kupo-metrics | 64 | 0 | 4.291 | 21.914 | 28.865 | 28.865 | 16640 | 200:64 |
| serve-01-lsm | lsm | 64 | kupo-patterns | 64 | 0 | 3.719 | 15.372 | 26.373 | 26.373 | 320 | 200:64 |
| serve-01-lsm | lsm | 64 | ogmios-health | 64 | 0 | 4.266 | 18.183 | 22.204 | 22.204 | 10240 | 200:64 |
| serve-01-lsm | lsm | 64 | ogmios-tip | 64 | 0 | 4.431 | 14.612 | 15632.395 | 15632.395 | 11456 | 200:64 |
| serve-01-lsm | lsm | 64 | rich-cnt-tokens-limit-0 | 55 | 27 | 38931.116 | 60005.872 | 60010.162 | 60010.162 | 56 | 000:27,200:28 |
| serve-01-lsm | lsm | 64 | rich-cnt-tokens-limit-50 | 28 | 21 | 60002.444 | 60005.326 | 60007.008 | 60007.008 | 94003 | 000:21,200:7 |
| serve-01-lsm | lsm | 64 | utxorpc-readtip | 64 | 8 | 7.176 | 60003.083 | 60008.209 | 60008.209 | 4480 | 000:8,200:56 |
| serve-02-rocksdb | rocksdb | 1 | kupo-checkpoints | 615 | 0 | 0.484 | 0.570 | 0.618 | 0.710 | 63960 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | kupo-health | 615 | 0 | 0.485 | 0.575 | 0.634 | 0.990 | 32595 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | kupo-metrics | 615 | 0 | 0.481 | 0.564 | 0.618 | 0.705 | 159285 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | kupo-patterns | 615 | 0 | 0.475 | 0.556 | 0.617 | 0.746 | 3075 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-health | 615 | 0 | 0.477 | 0.558 | 0.602 | 0.700 | 98400 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | ogmios-tip | 615 | 0 | 0.499 | 0.597 | 0.638 | 0.781 | 110085 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-0 | 615 | 0 | 0.480 | 0.564 | 0.613 | 0.682 | 1230 | 200:615 |
| serve-02-rocksdb | rocksdb | 1 | rich-cnt-tokens-limit-50 | 614 | 0 | 0.645 | 0.810 | 0.896 | 29.285 | 8569598 | 200:614 |
| serve-02-rocksdb | rocksdb | 1 | utxorpc-readtip | 615 | 0 | 0.499 | 0.605 | 0.644 | 0.735 | 49200 | 200:615 |
| serve-02-rocksdb | rocksdb | 2 | kupo-checkpoints | 1174 | 0 | 0.493 | 0.587 | 0.639 | 0.725 | 122096 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | kupo-health | 1174 | 0 | 0.516 | 0.622 | 0.659 | 2.435 | 62222 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | kupo-metrics | 1174 | 0 | 0.488 | 0.580 | 0.634 | 0.694 | 304066 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | kupo-patterns | 1174 | 0 | 0.485 | 0.574 | 0.608 | 0.695 | 5870 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | ogmios-health | 1174 | 0 | 0.491 | 0.580 | 0.623 | 0.676 | 187840 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | ogmios-tip | 1174 | 0 | 0.517 | 0.622 | 0.685 | 0.745 | 210146 | 200:1174 |
| serve-02-rocksdb | rocksdb | 2 | rich-cnt-tokens-limit-0 | 1172 | 0 | 0.497 | 0.599 | 0.671 | 2.092 | 2344 | 200:1172 |
| serve-02-rocksdb | rocksdb | 2 | rich-cnt-tokens-limit-50 | 1172 | 0 | 0.799 | 1.186 | 1.299 | 1.394 | 16357604 | 200:1172 |
| serve-02-rocksdb | rocksdb | 2 | utxorpc-readtip | 1172 | 0 | 0.514 | 0.624 | 0.695 | 0.842 | 93760 | 200:1172 |
| serve-02-rocksdb | rocksdb | 4 | kupo-checkpoints | 2147 | 0 | 0.430 | 0.563 | 0.801 | 1.568 | 223288 | 200:2147 |
| serve-02-rocksdb | rocksdb | 4 | kupo-health | 2147 | 0 | 0.428 | 0.569 | 0.682 | 2.003 | 113791 | 200:2147 |
| serve-02-rocksdb | rocksdb | 4 | kupo-metrics | 2146 | 0 | 0.441 | 0.577 | 0.821 | 1.422 | 555814 | 200:2146 |
| serve-02-rocksdb | rocksdb | 4 | kupo-patterns | 2146 | 0 | 0.423 | 0.541 | 0.627 | 1.082 | 10730 | 200:2146 |
| serve-02-rocksdb | rocksdb | 4 | ogmios-health | 2146 | 0 | 0.426 | 0.547 | 0.639 | 2.467 | 343360 | 200:2146 |
| serve-02-rocksdb | rocksdb | 4 | ogmios-tip | 2145 | 0 | 0.490 | 0.695 | 0.983 | 2.172 | 383955 | 200:2145 |
| serve-02-rocksdb | rocksdb | 4 | rich-cnt-tokens-limit-0 | 2145 | 0 | 0.434 | 0.562 | 0.842 | 2.096 | 4290 | 200:2145 |
| serve-02-rocksdb | rocksdb | 4 | rich-cnt-tokens-limit-50 | 2143 | 0 | 0.758 | 1.004 | 1.245 | 2.494 | 29909851 | 200:2143 |
| serve-02-rocksdb | rocksdb | 4 | utxorpc-readtip | 2145 | 0 | 0.497 | 0.683 | 0.912 | 1.844 | 171600 | 200:2145 |
| serve-02-rocksdb | rocksdb | 8 | kupo-checkpoints | 3128 | 0 | 0.529 | 1.610 | 2.563 | 4.551 | 325312 | 200:3128 |
| serve-02-rocksdb | rocksdb | 8 | kupo-health | 3129 | 0 | 0.529 | 1.694 | 2.638 | 4.745 | 165837 | 200:3129 |
| serve-02-rocksdb | rocksdb | 8 | kupo-metrics | 3128 | 0 | 0.528 | 1.625 | 2.576 | 3.928 | 810152 | 200:3128 |
| serve-02-rocksdb | rocksdb | 8 | kupo-patterns | 3128 | 0 | 0.524 | 1.614 | 2.667 | 5.741 | 15640 | 200:3128 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-health | 3127 | 0 | 0.524 | 1.331 | 2.218 | 3.694 | 500320 | 200:3127 |
| serve-02-rocksdb | rocksdb | 8 | ogmios-tip | 3126 | 0 | 0.605 | 1.474 | 2.467 | 3.987 | 559554 | 200:3126 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-0 | 3121 | 0 | 0.531 | 1.412 | 2.257 | 4.319 | 6242 | 200:3121 |
| serve-02-rocksdb | rocksdb | 8 | rich-cnt-tokens-limit-50 | 3121 | 0 | 0.866 | 1.898 | 2.857 | 4.722 | 43559797 | 200:3121 |
| serve-02-rocksdb | rocksdb | 8 | utxorpc-readtip | 3123 | 0 | 0.608 | 1.581 | 2.389 | 5.401 | 249840 | 200:3123 |
| serve-02-rocksdb | rocksdb | 16 | kupo-checkpoints | 3134 | 0 | 0.676 | 4.184 | 6.126 | 9.779 | 325936 | 200:3134 |
| serve-02-rocksdb | rocksdb | 16 | kupo-health | 3137 | 0 | 0.649 | 3.969 | 5.792 | 8.885 | 166261 | 200:3137 |
| serve-02-rocksdb | rocksdb | 16 | kupo-metrics | 3133 | 0 | 0.669 | 4.024 | 5.764 | 9.460 | 811447 | 200:3133 |
| serve-02-rocksdb | rocksdb | 16 | kupo-patterns | 3133 | 0 | 0.682 | 4.145 | 6.022 | 9.914 | 15665 | 200:3133 |
| serve-02-rocksdb | rocksdb | 16 | ogmios-health | 3132 | 0 | 0.572 | 3.744 | 5.946 | 10.035 | 501120 | 200:3132 |
| serve-02-rocksdb | rocksdb | 16 | ogmios-tip | 3128 | 0 | 0.672 | 3.766 | 5.763 | 9.589 | 559912 | 200:3128 |
| serve-02-rocksdb | rocksdb | 16 | rich-cnt-tokens-limit-0 | 3125 | 0 | 0.576 | 3.825 | 5.400 | 9.418 | 6250 | 200:3125 |
| serve-02-rocksdb | rocksdb | 16 | rich-cnt-tokens-limit-50 | 3123 | 0 | 0.925 | 4.217 | 6.002 | 13.614 | 43587711 | 200:3123 |
| serve-02-rocksdb | rocksdb | 16 | utxorpc-readtip | 3126 | 0 | 0.662 | 3.802 | 5.599 | 8.934 | 250080 | 200:3126 |
| serve-02-rocksdb | rocksdb | 32 | kupo-checkpoints | 3097 | 0 | 2.099 | 8.098 | 11.519 | 19.827 | 322088 | 200:3097 |
| serve-02-rocksdb | rocksdb | 32 | kupo-health | 3099 | 0 | 2.069 | 8.046 | 11.565 | 16.127 | 164247 | 200:3099 |
| serve-02-rocksdb | rocksdb | 32 | kupo-metrics | 3092 | 0 | 1.992 | 7.999 | 11.327 | 14.851 | 800828 | 200:3092 |
| serve-02-rocksdb | rocksdb | 32 | kupo-patterns | 3093 | 0 | 2.007 | 7.927 | 10.954 | 17.919 | 15465 | 200:3093 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-health | 3085 | 0 | 1.823 | 7.886 | 11.030 | 19.595 | 493600 | 200:3085 |
| serve-02-rocksdb | rocksdb | 32 | ogmios-tip | 3081 | 0 | 2.158 | 8.475 | 11.247 | 17.793 | 551499 | 200:3081 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-0 | 3074 | 0 | 1.877 | 7.968 | 11.281 | 19.675 | 6148 | 200:3074 |
| serve-02-rocksdb | rocksdb | 32 | rich-cnt-tokens-limit-50 | 3072 | 0 | 2.373 | 8.222 | 11.246 | 15.762 | 42875904 | 200:3072 |
| serve-02-rocksdb | rocksdb | 32 | utxorpc-readtip | 3077 | 0 | 2.035 | 8.095 | 11.228 | 21.482 | 246160 | 200:3077 |
| serve-02-rocksdb | rocksdb | 64 | kupo-checkpoints | 3086 | 0 | 4.114 | 14.870 | 20.224 | 33.811 | 320944 | 200:3086 |
| serve-02-rocksdb | rocksdb | 64 | kupo-health | 3091 | 0 | 3.982 | 14.529 | 19.161 | 41.496 | 163823 | 200:3091 |
| serve-02-rocksdb | rocksdb | 64 | kupo-metrics | 3074 | 0 | 4.134 | 14.501 | 19.731 | 32.318 | 796166 | 200:3074 |

## Resources

| label | backend | max_rss_kb | avg_cpu_percent | jfr_bytes | gc_log_bytes |
| --- | --- | --- | --- | --- | --- |
| serve-01-lsm | lsm | 15957404 | 149.53 | 43262360 | 694840 |
| serve-02-rocksdb | rocksdb | 4588244 | 14.65 | 11340512 | 17552 |
| serve-03-rocksdb | rocksdb | 4673220 | 14.85 | 11303901 | 17555 |

## Disk Footprint

| stage | path | bytes | human |
| --- | --- | --- | --- |
| preflight | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| preflight | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206696960 | 3.0G |
| preflight | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |
| before-cold | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-cold | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206696960 | 3.0G |
| before-cold | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |
| before-reopen | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| before-reopen | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206696960 | 3.0G |
| before-reopen | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |
| serve-01-lsm | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-01-lsm | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206696960 | 3.0G |
| serve-01-lsm | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |
| serve-02-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-02-rocksdb | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3206971392 | 3.0G |
| serve-02-rocksdb | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |
| serve-03-rocksdb | /srv/bean-index/lsm/preview/current | 4096 | 4.0K |
| serve-03-rocksdb | /srv/bean-index/rocksdb/preview/20260630Trocksdb-promotion-033327ff5-backend-c120 | 3207245824 | 3.0G |
| serve-03-rocksdb | /home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/cold/lsm-build | 0 | missing |

## JFR And Native Memory

Raw `.jfr`, GC logs, RSS samples, `jcmd VM.native_memory` snapshots, command lines, and route bodies are under `/home/angerman/cardano-bean-rocksdb-profile-8a9743336/lode/reports/bean-index-backend-profile/20260630Trocksdb-promotion-8a9743336-backend-skipcold-c120/runtime/`.

## Projection Persistence Gap

RocksDB reopen evidence shows `projections=empty/degraded`; DEX, handle, and ledger projection route parity after reopen is a readiness gap, not a fair performance verdict.

## Recommendation

Use RocksDB as a production-supported backend when `--rocksdb-dir` points at the intended persistent store; keep staged rollout controls in deployment config until parity and projection-persistence gates are explicitly signed off.
