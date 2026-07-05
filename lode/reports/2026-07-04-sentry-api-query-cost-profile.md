---
type: Report
title: "sentry-api ClickHouse query-cost profile (C2 → C1/C3)"
date: 2026-07-04
---

# sentry-api ClickHouse query-cost profile (C2)

Measured on Box A (`88.99.31.83`) via `system.query_log` (`type='QueryFinish'`). Feeds **C1** (ClickHouse
`max_*` limits) and **C3** (time-window the unbounded panels). Routes: `cloud/sentry-api-cf/src/rest.ts`
→ builders in `src/panels.ts` / `src/chain-sql.ts`.

## Top cost offenders (sorted)

| # | Route / builder | Scope | read_rows | read_bytes | memory | ms | Scan |
|---|---|---|---|---|---|---|---|
| 1 | `/v1/pools` `poolsSql` | global | 13.9M | **4.93 GB** | 77 MB | 1525 | FULL (block_header_seen + JSONExtract/row) |
| 2 | `/v1/dex/trades` `dexTradesSql` | global, limit=100 | 5.85M | **2.47 GB** | **135 MB** | 685 | FULL (dex_swap, no window; ORDER BY unusable w/o network+pair) |
| 3 | `/v1/cnt/tokens` `cntTokensSql` | global≡mainnet | 10.3M | **1.98 GB** | 104 MB | 550 | FULL (cnt_asset FINAL; **no time column**) |
| 4 | `/v1/networks` `networksSql` | global | 16.0M | 153 MB | 6 MB | 167 | FULL (all events, no WHERE) |
| 5 | `/v1/sensors` `sensorsSql` | global | 16.0M | 153 MB | 6 MB | 132 | FULL (all events) |
| 6 | `/v1/forks` `forksSql` | global | 783K | 180 MB | 21 MB | 54 | FULL (no network predicate → PK unused) |
| 7 | `/v1/dex/ohlc` `dexOhlcSql` | one pair, all-time | pair-all | — | — | 27+ | UNBOUNDED (no window) |

**Already bounded / cheap ✓** (no action): `/v1/diffusion`, `/v1/mempool`, `/v1/propagation`,
`/v1/chain`, `/v1/validation` (12K rows — the review's flag here was wrong), `/v1/tx-validation`,
`/v1/dex/{pools,pairs,volume}`, `/v1/double-spends`, `/v1/fork-tree`, `/v1/scripts`, `/v1/blocks/<h>`,
`/v1/cnt/token`, `/v1/tx/<hash>` (45 MB point-ish).

## C3 — time-window the unbounded panels (concrete bounds)

`sentry.events` is `PARTITION BY (network, toDate(observed_at))`, so a time predicate prunes partitions.

| Builder | Fix | Effect |
|---|---|---|
| `networksSql` | `WHERE observed_at > now() - INTERVAL 7 DAY` | "active in 7d" (what the selector needs); 153 MB → tiny |
| `poolsSql` | `AND observed_at > now() - INTERVAL 30 DAY` (+ recommend a `pool_block_count` SummingMergeTree MV as the real fix) | 4.93 GB → ~500 MB |
| `sensorsSql` | `AND observed_at > now() - INTERVAL 24 HOUR` | "recent fleet health"; 153 MB → tiny |
| `dexTradesSql` | `AND observed_at > now() - INTERVAL 7 DAY` (and/or require `network`) | 2.47 GB → current-month partitions |
| `dexOhlcSql` | add a `window` param (default 90d) → `AND observed_at > now() - INTERVAL <window> DAY` | bounds the all-time scan |
| `forksSql` | require `?network=` (all SPA callers pass it; `forksSql(net)` already accepts it) | uses the PK; 783K → seek |
| `cntTokensSql` | **cannot** be time-windowed (`cnt_asset` has no time column). Leave the 28 s route timeout + rely on `max_memory_usage` (C1). A pre-aggregated summary table is the real fix (follow-up). | — |

Do NOT narrow a panel the observatory needs full-history for without confirming the SPA still renders.

## C1 — `sentry_readonly` profile limits (currently ALL 0 = unlimited)

**Pre-C3 (conservative ceiling — apply now, above the legit max, bounds abuse):**
```sql
CREATE SETTINGS PROFILE IF NOT EXISTS sentry_readonly SETTINGS
  max_rows_to_read   = 20000000    READONLY,   -- covers poolsSql global (13.9M) +40%
  max_bytes_to_read  = 6000000000  READONLY,   -- covers poolsSql global (4.93 GB) +20%
  max_memory_usage   = 256000000   READONLY,   -- covers dexTrades (135 MB) + cnt FINAL (104 MB)
  max_result_bytes   = 50000000    READONLY,   -- results are 100-500 rows; blocks a SELECT * dump
  max_execution_time = 10          READONLY;   -- longest observed 1.5 s
ALTER USER sentry_ro SETTINGS PROFILE 'sentry_readonly';
```
**Post-C3 (tighten once the windows land):** `max_rows_to_read=5000000`, `max_bytes_to_read=500000000`,
`max_execution_time=5` (keep memory/result the same; cnt_asset FINAL 10.3M is the residual ceiling).

Apply on the intelligence host via `clickhouse-ro.nix` (scoped; NOT the shared fleet config).

## Architectural findings (for the durable fixes)
1. `block_header_seen`/`tx_id_seen` are plain VIEWs over `sentry.events` — fast only when the ORDER BY
   leading key `(network, event_kind, observed_at_*)` is fully specified.
2. `poolsSql` is structurally O(all events) — the real fix is a `pool_block_count` SummingMergeTree MV
   fed at ingest (query → µs); the 30-day window is the interim.
3. `cnt_asset` FINAL 10.3M has no time column → needs a summary table, not a TTL/window.
4. `dex_swap` ORDER BY `(network, pair, slot_no, tx_id)` → fast with network+pair, 2.47 GB scan without.
5. `sentry_ro` also holds broader-than-read grants (INSERT/ALTER/DDL on sentry.*) + 0 limits — see the
   A6 audit + task #55 (defense-in-depth).
