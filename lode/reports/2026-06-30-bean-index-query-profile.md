---
type: Report
title: "bean-index LSM vs RocksDB query profile"
---

# bean-index LSM vs RocksDB query profile

Run id: `20260629T213932Z-query2`

Host: `idx.kalxas.com`

Dataset: `preview`

Raw report directory:

- Remote: `/home/angerman/cardano-bean-rocksdb-profile/lode/reports/bean-index-query-profile/20260629T213932Z-query2/`
- Local: `lode/reports/bean-index-query-profile/20260629T213932Z-query2/`

## Files for R/ggplot2

- `bean-index-query-profile.pdf`: decision-grade 7-page R report. Page 1 is a data-derived verdict over the real-time read distribution; page 2 a paired median dumbbell (LSM vs RocksDB per route); page 3 the RocksDB/LSM ratio (effect size) with geometric mean; page 4 per-category ECDFs; page 5 the heavy routes on a log axis with timeouts drawn as right-censored; page 6 an efficiency scorecard (CPU/RSS/disk/startup as RocksDB-vs-LSM advantage factors, sourced from the companion backend-profile run `20260629T125424Z` via `backend-efficiency.tsv`); page 7 methodology + a heavy-route detail table. The two latency regimes (sub-target real-time reads vs seconds-level heavy routes) are never plotted on a shared axis, and p99 is omitted from charts because n=10 makes it noise (median + observed range is used instead).
- `backend-efficiency.tsv`: small scorecard (metric, LSM, RocksDB, unit, lower_is_better, note) feeding the efficiency page; resource/startup figures transcribed from the `20260629T125424Z` backend-profile report.
- `bean-index-query-profile.png`: page-1 verdict + headline distribution.
- `query-results.tsv`: tidy sample table, one row per backend/route/sample/phase.
- `query-statistics.tsv`: clean per backend/route statistics table with mean, sd, se, p50, p90, p95, p99, max, errors, slow count, status distribution, and full method/path.
- `query-summary.tsv`: per backend/route percentiles, status counts, bytes.
- `query-comparison.tsv`: side-by-side LSM vs RocksDB p50/p95/max/slow/error table.
- `query-catalog.tsv`: route id to category/surface/method/path mapping.
- `slow-samples.tsv`: measured requests over 10 ms or non-2xx.
- `slow-routes.tsv`: backend/route summaries with slow samples or non-2xx.

The run used 58 routes: 6 fast, 15 point lookups, 18 secondary lookups, 6 projection routes, 3 bounded wildcard scans, 9 suspect routes, and 1 known-heavy route. Each route has 2 warmups and 10 measured samples per backend.

Route ids with numeric suffixes use the suffix as the requested limit. For example, `rich_tokens_most_holders_1` is `GET /cnt/tokens?ranking=MOST_HOLDERS&limit=1`; the full route path/query is also embedded in the PDF labels and `query-statistics.tsv`.

## Successful normal reads

Excluding suspect, known-heavy, bounded wildcard scans, and expected non-2xx misses, there were 38 successful normal read routes.

| Metric | Value |
| --- | ---: |
| Max LSM p95 | 1.631 ms (`rich_transaction_existing`) |
| Max RocksDB p95 | 1.510 ms (`rich_transaction_existing`) |
| Average RocksDB/LSM p50 ratio | 0.988 |
| Lowest RocksDB/LSM p50 ratio | 0.839 (`ogmios_tip`) |
| Highest RocksDB/LSM p50 ratio | 1.130 (`kupo_match_asset_recent_desc`) |

Conclusion for normal point/secondary reads: RocksDB and LSM are effectively tied and comfortably below the 10 ms target in this local profile.

## Routes with samples over 10 ms

| Route | Category | Surface | LSM p50 ms | RocksDB p50 ms | LSM p95 ms | RocksDB p95 ms | LSM slow | RocksDB slow | LSM errors | RocksDB errors |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kupo_match_any_empty_filter` | suspect | Kupo | 10002.6 | 10002.6 | 10002.9 | 10004.1 | 10 | 10 | 10 | 10 |
| `kupo_match_any_recent` | bounded scan | Kupo | 10002.5 | 10002.4 | 10003.8 | 10003.5 | 10 | 10 | 10 | 10 |
| `kupo_match_any_recent_desc` | bounded scan | Kupo | 10002.8 | 10002.7 | 10003.0 | 10002.9 | 10 | 10 | 10 | 10 |
| `kupo_match_any_single_slot` | bounded scan | Kupo | 10002.7 | 10002.8 | 10003.0 | 10004.5 | 10 | 10 | 10 | 10 |
| `kupo_metrics` | suspect | Kupo | 10002.7 | 10002.7 | 10003.0 | 10002.9 | 10 | 10 | 10 | 8 |
| `rich_tokens_most_holders_1` | known heavy | Rich | 10002.6 | 10002.5 | 10002.8 | 10005.9 | 10 | 10 | 10 | 10 |
| `rich_tokens_top_supply_1` | suspect | Rich | 2414.3 | 4175.4 | 10002.3 | 4498.3 | 10 | 10 | 2 | 0 |
| `rich_tokens_top_supply_10` | suspect | Rich | 2709.8 | 4074.4 | 2901.1 | 4100.9 | 10 | 10 | 0 | 0 |
| `rich_tokens_alias_top_supply_10` | suspect | Rich | 2717.5 | 4117.9 | 2967.5 | 4174.6 | 10 | 10 | 0 | 0 |
| `rich_tokens_newest_1` | suspect | Rich | 7554.6 | 10002.6 | 7864.2 | 10002.8 | 10 | 10 | 0 | 10 |
| `rich_tokens_newest_10` | suspect | Rich | 7760.8 | 10002.2 | 8392.2 | 10002.8 | 10 | 10 | 0 | 10 |
| `rich_tokens_alias_newest_10` | suspect | Rich | 7492.7 | 10002.4 | 7946.2 | 10002.7 | 10 | 10 | 0 | 10 |

Interpretation:

- Kupo wildcard scans and `kupo_metrics` are not bounded enough for the 10 ms target; both backends hit the 10 s curl timeout.
- Rich token leaderboards are seconds-level on both backends. RocksDB is materially slower on `TOP_SUPPLY` and times out on `NEWEST`.
- The leaderboard routes are algorithmic/query-shape issues, not evidence that normal RocksDB point/secondary lookups are slow.

## Notes

- Expected 404 miss routes are present in `slow-routes.tsv` because the file tracks non-2xx status distribution too. Those misses were not slow; they are not in the over-10-ms table above.
- The profiler restarts a backend after any timed-out route so one long synchronized handler cannot contaminate later routes.
- DEX projection routes after RocksDB reopen are not a production parity verdict because the RocksDB projection persistence gap still exists.

Follow-up, 2026-07-01: the Leios-ready candidate no-`--leios` remote comparison on
`idx.kalxas.com` passed with `compared_routes=76` and `regressions=0`; see
[2026-07-01-bean-index-leios-remote-query-profile.md](2026-07-01-bean-index-leios-remote-query-profile.md).
