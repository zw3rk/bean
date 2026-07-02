---
type: PRD
title: "bean-index R interface - tidy analytics client for indexer and sentry data"
---

# bean-index R interface - tidy analytics client for indexer and sentry data

- **Status:** proposed PRD.
- **Date:** 2026-07-01.
- **Owner:** analytics / indexer / sentry API.
- **Related:** [bean-index README](../../bean-index/README.md),
  [sentry intelligence platform](bean-sentry-intelligence-platform.md),
  [DEX/CNT analytics ADR](../decisions/0028-dex-cnt-analytics-architecture.md),
  [Datalog interface PRD](bean-index-datalog-interface-prd.md).

## Decision

Build an R-facing interface as a **read-only analytics client**, not as a server
or a new hot-path query engine.

The recommended shape is:

1. public REST helpers returning tibbles for normal notebook and Shiny use;
2. optional read-only ClickHouse access for trusted/internal analysts;
3. bulk JSONEachRow/Parquet/Arrow readers for reproducible large analyses;
4. bounded streaming helpers for live views, explicitly not historical backfill.

This should be more useful to analysts than a Prolog/K-style query language and
should complement, not replace, the proposed Datalog-like advanced rule layer.

## Why Now

The repo already has three R-adjacent facts:

- R is used for report generation (`forge-metrics.R`,
  `bean-index-query-profile.R`).
- Sentry and DEX/CNT analytics are already shaped as ClickHouse tables and public
  REST endpoints.
- Operational evidence bundles already carry TSV/JSON/JSONEachRow artifacts that
  analysts can consume, but there is no stable R package or data contract.

An R interface gives data scientists and researchers a familiar path:

```r
cfg <- bean_config(network = "mainnet")
pools <- bean_dex_pools(cfg, dex = "MINSWAP_V2")
volume <- bean_dex_volume(cfg)
```

instead of requiring them to know route details, nested JSON shapes, ClickHouse
HTTP parameters, or indexer caveats.

## Current Local Grounding

Relevant existing surfaces:

- Public Cloudflare Worker routes for sentry, chain, DEX, CNT, validation, and
  block/tx details.
- `clickhouse.ts` centralizes read-only ClickHouse access and enforces a client
  timeout.
- `rest.ts`, `panels.ts`, and `chain-sql.ts` define bounded public query shapes.
- `schema.sql` defines ClickHouse tables/views such as `events`, `tx_id_seen`,
  `block_header_seen`, `block_contents`, `fork_events`, `tx_validation_result`,
  `dex_pool_state`, `dex_swap`, `dex_orderbook_fill`, `cnt_asset`, and
  `dex_volume_daily`.
- `bean-index` exposes local Rich/Kupo/Ogmios/UtxoRPC endpoints for direct node
  users.
- Existing R scripts consume files and produce plots/reports, but there is no R
  package, DBI layer, Shiny app, or R wrapper.

## Goals

1. Provide a stable R client package for public REST routes.
2. Return predictable tidy data frames/tibbles without silent precision loss.
3. Make large-number, hash, asset, and timestamp semantics explicit.
4. Support both hosted public analytics and local `bean-index` deployments.
5. Enable reproducible research from JSONEachRow/Parquet/Arrow exports.
6. Keep write paths, ingest tokens, tx submission, and raw public SQL out of
   scope.
7. Make index completeness caveats visible in returned metadata.

## Non-Goals

- No R service in the indexer hot path.
- No public raw SQL proxy.
- No transaction building/submission/evaluation.
- No mutation of ClickHouse or indexer state.
- No requirement that public users have ClickHouse credentials.
- No full-chain scans through REST helpers.
- No automatic numeric coercion that loses precision for `UInt64`, `UInt128`, or
  `UInt256` values.
- No attempt to expose every Kupo/Ogmios/UtxoRPC method in V0.

## Product Name and Location

Working package name: `kalxr`.

Preferred repo location:

```text
clients/r/kalxr/
```

Rationale:

- It is a client library, not a Gradle module.
- It should not complicate Java builds.
- It can have its own package checks, vignettes, and release cadence.

The existing `scripts/*.R` files remain report scripts. They may later depend on
the package, but the package should not depend on ad hoc report paths.

## Personas

| Persona | Needs |
|---|---|
| R analyst / DeFi researcher | DEX pools, swaps, volume, OHLC, token tables |
| Network/SPO researcher | block propagation, forks, sensor coverage, pool attribution |
| Ledger/security researcher | tx validation rejects, double-spends, block/tx contents |
| Data engineer | bulk exports into Arrow/DuckDB/Parquet |
| Shiny/dashboard author | periodic REST snapshots plus bounded live stream |
| Indexer operator | quick local checks against a `bean-index` deployment |

## Interface Layers

### Layer 1 - Public REST

Default path for most users.

Characteristics:

- no ClickHouse credentials;
- bounded routes;
- stable JSON contracts;
- tibble coercion;
- retry/timeout support;
- cache-aware examples.

Representative functions:

```r
bean_status()
bean_networks()
bean_sensors()
bean_chain()
bean_forks()
bean_diffusion()
bean_propagation()
bean_tx_validation()
bean_double_spends()
bean_block()
bean_block_contents()
bean_tx()
bean_tx_detail()
bean_dex_coverage()
bean_dex_pools()
bean_dex_pairs()
bean_dex_volume()
bean_dex_trades()
bean_dex_orderbook_fills()
bean_cnt_tokens()
bean_cnt_token()
bean_mempool()
```

### Layer 2 - Local `bean-index` REST

For users running their own indexer:

```r
bean_index_client(base_url = "http://127.0.0.1:9090")
bean_address()
bean_transaction()
bean_asset()
bean_policy()
bean_output()
bean_handle()
bean_account_updates()
```

This layer wraps Rich/Kupo endpoints and returns tibbles/list objects. It must
not encourage broad live scans.

### Layer 3 - ClickHouse

For trusted/internal users with read-only credentials:

```r
con <- bean_ch_connect()
bean_ch_query(con, "SELECT ...")
bean_ch_table(con, "dex_swap")
```

Preferred implementation:

- support DBI through `ClickHouseHTTP` where available;
- keep direct `httr2` fallback for JSONEachRow queries if needed;
- never use public Worker as a raw SQL proxy;
- default timeout mirrors the Worker mindset.

### Layer 4 - Bulk Data

For large, repeatable research:

```r
bean_read_jsonl("dex_swap.jsonl")
bean_read_export("sentry-cnt-dex/")
bean_jsonl_to_parquet("dex_swap.jsonl", "dex_swap.parquet")
bean_open_dataset("exports/parquet/")
```

Bulk readers support:

- JSONEachRow;
- TSV evidence files;
- Parquet where available;
- Arrow datasets;
- schema detection and column typing.

### Layer 5 - Streaming

For live dashboards:

```r
bean_stream_chain(cfg, function(event) {
  print(event$type)
}, max_events = 100)
```

Streaming is not a backfill API. It is for live chain updates, pending DEX
orders, and Shiny dashboards.

## Configuration

### Default

```r
cfg <- bean_config(
  api_base = "https://sentry-api.kalxas.com",
  network = "mainnet",
  timeout = 12
)
```

### Environment Variables

- `CARDANOBEAN_API_BASE`
- `CARDANOBEAN_NETWORK`
- `CARDANOBEAN_INDEX_BASE`
- `CARDANOBEAN_COORDINATOR_URL`
- `CARDANOBEAN_CLICKHOUSE_URL`
- `CARDANOBEAN_CLICKHOUSE_USER`
- `CARDANOBEAN_CLICKHOUSE_PASSWORD`
- `CARDANOBEAN_TIMEOUT`
- `KALXAS_API_KEY`

`KALXAS_API_KEY` is optional and should represent a server-side entitlement
grant, not wallet custody. It may come from a subscription, Team contract,
manual grant, or future [Kalxas tokenized access pass](kalxas-tokenized-access-passes-prd.md).
The package should send it only as an authorization credential and must not
change its read-only behavior, query limit handling, or precision rules because
of the entitlement source.

### Validation

Mirror Worker validation:

- network: `^[a-z0-9_-]{1,32}$`;
- DEX id: `^[A-Z0-9_:-]{1,64}$`;
- tx/block hash: 64 lowercase/uppercase hex accepted, normalized lowercase;
- policy id: 56 hex;
- asset name: hex;
- limit: clamped by route-specific maximum;
- pair: route-specific validation and URL escaping.

Secrets must not appear in printed config objects. Provide `print()` methods that
redact credentials.

## Data Contracts

### General Rules

- Use snake_case column names from the API/schema where possible.
- Hashes and IDs are character vectors.
- Asset identifiers are character vectors:
  - `policy_id`;
  - `asset_name`;
  - `fingerprint`;
  - `asset` for compact `policy.asset_name` strings where routes use them.
- Large integers are character by default.
- Optional `integer64 = TRUE` may return `bit64::integer64` for safe `UInt64`
  fields.
- Never coerce token quantities or supplies to double by default.
- Timestamps are UTC `POSIXct` where available.
- Nanosecond values remain character or `integer64`.
- Nested arrays are list columns; helper functions provide long-form expansion.

### CNT Token Tibble

Columns:

- `network`;
- `policy_id`;
- `asset_name`;
- `fingerprint`;
- `supply`;
- `holder_count`;
- `first_mint_slot`;
- `ticker`;
- `decimals`;
- `name`;
- `logo`;
- `metadata_source`.

### DEX Pool Tibble

Columns:

- `network`;
- `dex`;
- `pool_id`;
- `asset_a`;
- `asset_b`;
- `reserve_a`;
- `reserve_b`;
- `fee_numerator`;
- `fee_denominator`;
- `bid_fee_numerator`;
- `bid_fee_denominator`;
- `ask_fee_numerator`;
- `ask_fee_denominator`;
- `slot_no`;
- `block_no`;
- `tx_id`.

### DEX Trade Tibble

Columns:

- `network`;
- `dex`;
- `pool_id`;
- `pair`;
- `asset_in`;
- `amount_in`;
- `asset_out`;
- `amount_out`;
- `ada_volume`;
- `slot_no`;
- `block_no`;
- `tx_id`;
- optional order-book fields: `order_ref`, `fill_index`, `redeemer_action`,
  `order_version`.

### Chain Object

Return a list with typed subframes:

```r
list(
  blocks = tibble(...),
  forks = tibble(...),
  layout = tibble(...),
  settle_depth = 2160,
  network = "mainnet",
  fetched_at = POSIXct
)
```

### Validation Object

Return:

```r
list(
  summary = tibble(network, accepted, rejected, unresolved, ...),
  rejects = tibble(network, tx_id, tip_slot, reject_reason, ...)
)
```

## Example Workflows

### Token Leaderboard

```r
library(kalxr)
library(dplyr)
library(ggplot2)

cfg <- bean_config(network = "mainnet")

tokens <- bean_cnt_tokens(cfg, limit = 100)

tokens |>
  mutate(holder_count = as.numeric(holder_count)) |>
  slice_max(holder_count, n = 20) |>
  ggplot(aes(reorder(fingerprint, holder_count), holder_count)) +
  geom_col() +
  coord_flip()
```

### DEX Volume

```r
vol <- bean_dex_volume(cfg, dex = "MINSWAP_V2")
trades <- bean_dex_trades(cfg, pair = vol$pair[[1]], limit = 500)
```

### Internal ClickHouse Query

```r
con <- bean_ch_connect()

diffusion <- bean_ch_query(con, "
  SELECT network, quantile(0.9)(span_ms) AS p90_ms
  FROM (
    SELECT network,
           (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS span_ms
    FROM sentry.block_header_seen
    WHERE observed_at > now() - INTERVAL 1 HOUR
    GROUP BY network, block_hash
    HAVING uniqExact(sensor_id) >= 2
  )
  GROUP BY network
")
```

### Bulk Export

```r
ds <- bean_open_dataset("sentry-cnt-dex/parquet")

top_pairs <- ds$dex_swap |>
  filter(network == "mainnet") |>
  group_by(pair) |>
  summarise(volume = sum(as.numeric(ada_volume)), trades = n()) |>
  collect()
```

### Live Stream

```r
bean_stream_chain(cfg, function(event) {
  if (event$type == "update") {
    message("tip: ", event$tip_hash)
  }
}, max_events = 100, timeout = 60)
```

## Package Dependencies

Required:

- `httr2` for REST;
- `jsonlite` for JSON parsing;
- `tibble` for tidy outputs;
- `rlang` for errors and input handling.

Suggested:

- `dplyr`;
- `tidyr`;
- `bit64`;
- `arrow`;
- `DBI`;
- `ClickHouseHTTP`;
- `duckdb`;
- `websocket`;
- `curl`;
- `testthat`;
- `httptest2` or `webfakes`.

Keep optional dependencies optional. Public REST helpers should work with the
small required set.

## Error Handling

Use structured R conditions:

- `bean_error_http`;
- `bean_error_timeout`;
- `bean_error_validation`;
- `bean_error_schema`;
- `bean_error_precision`;
- `bean_error_auth`;
- `bean_error_rate_limit`.

All errors include:

- route;
- status code if HTTP;
- redacted URL;
- request id if present;
- response excerpt;
- suggested next action when obvious.

## Implementation Plan

### Phase 0 - PRD and Contract Inventory

Deliverables:

- this PRD;
- route-to-function mapping;
- tibble schema document;
- fixture inventory from Worker tests and lode reports.

Acceptance:

- every proposed V0 function maps to an existing route or local endpoint;
- every large-number column has a declared type policy.

### Phase 1 - REST MVP

Create:

```text
clients/r/kalxr/
  DESCRIPTION
  NAMESPACE
  R/config.R
  R/http.R
  R/validate.R
  R/coerce.R
  R/sentry.R
  R/dex.R
  R/cnt.R
  R/chain.R
  tests/testthat/
  vignettes/
```

Functions:

- `bean_config`;
- `bean_request`;
- `bean_status`;
- `bean_networks`;
- `bean_chain`;
- `bean_forks`;
- `bean_diffusion`;
- `bean_tx_validation`;
- `bean_dex_pools`;
- `bean_dex_pairs`;
- `bean_dex_volume`;
- `bean_dex_trades`;
- `bean_cnt_tokens`;
- `bean_cnt_token`.

Acceptance:

- all functions work against recorded fixtures;
- public examples run without credentials;
- no precision loss in tests;
- `R CMD check` passes locally for package scope.

### Phase 2 - Local Indexer Helpers

Add wrappers for local Rich/Kupo endpoints:

- `bean_index_config`;
- `bean_address`;
- `bean_transaction`;
- `bean_asset`;
- `bean_policy`;
- `bean_output`;
- `bean_handle`;
- `bean_matches`.

Acceptance:

- tests run against in-process/mock HTTP fixtures;
- docs clearly warn against broad wildcard scans;
- result metadata includes index-origin caveats when endpoint returns them.

### Phase 3 - Bulk Readers

Add:

- `bean_read_jsonl`;
- `bean_read_tsv`;
- `bean_read_export`;
- `bean_jsonl_to_parquet`;
- `bean_open_dataset`.

Acceptance:

- can read sample `dex_pool_state`, `dex_swap`, `cnt_asset`,
  `dex_orderbook_fill`, and evidence TSVs;
- preserves large integers as character by default;
- supports Arrow if installed.

### Phase 4 - ClickHouse Integration

Add optional:

- `bean_ch_connect`;
- `bean_ch_query`;
- `bean_ch_table`;
- curated SQL helpers for common internal analytics.

Acceptance:

- no public raw SQL proxy is introduced;
- credentials are read from env vars and redacted;
- live tests are gated by env vars;
- query timeout is configurable and defaults conservatively.

### Phase 5 - Streaming

Add:

- `bean_stream_chain`;
- `bean_stream_pending_orders`;
- Shiny example.

Acceptance:

- handles `init`, `update`, `panels`, `pending_order`, `reset`, and heartbeat
  frames;
- supports max event count and timeout;
- reconnect behavior is explicit and bounded.

### Phase 6 - Release Hardening

Add:

- pkgdown site;
- CRAN-readiness review if desired;
- versioned schema snapshots;
- examples pinned to public evidence;
- CI job that runs R package tests separately from Gradle.

## Test Strategy

### Unit Tests

- config defaults/env vars;
- validation regexes;
- URL construction;
- HTTP error mapping;
- JSON coercion;
- large integer preservation;
- list-column handling;
- timestamp parsing.

### Fixture Tests

Use recorded JSON fixtures for:

- `/v1/status`;
- `/v1/networks`;
- `/v1/chain`;
- `/v1/dex/pools`;
- `/v1/dex/volume`;
- `/v1/dex/trades`;
- `/v1/cnt/tokens`;
- `/v1/tx-validation`;
- `/v1/block-contents`.

Use JSONEachRow fixtures for:

- `cnt_asset`;
- `dex_pool_state`;
- `dex_swap`;
- `dex_orderbook_fill`.

### Contract Tests

Assert:

- stable column names;
- large integer fields are not doubles;
- limits are clamped;
- credentials are redacted;
- invalid inputs fail before HTTP;
- route response changes fail with actionable schema errors.

### Live Tests

Gated by env vars:

- `CARDANOBEAN_LIVE_TESTS=1`;
- public REST smoke;
- optional ClickHouse smoke;
- optional local indexer smoke.

Live tests must not be required for normal package checks.

## Documentation Requirements

Vignettes:

1. "Getting started with public Kalxas/Cardano Bean data".
2. "DEX and CNT analysis in R".
3. "Forks, propagation, and sentry observations".
4. "Working with large token quantities safely".
5. "Bulk exports with Arrow/DuckDB".
6. "Internal ClickHouse access".
7. "Local bean-index access".

Each vignette states whether it uses:

- public REST;
- local indexer;
- ClickHouse credentials;
- bulk files;
- live stream.

## Completeness and Correctness Copy

R users need the same caveats as API users:

- snapshot bootstrap gives complete current UTxO but weak pre-snapshot history;
- from-genesis Conway-only fold gives Conway provenance but misses pre-Conway
  surviving UTxOs on real networks;
- DEX/CNT export coverage is protocol-specific and not exhaustive;
- public sentry data may be sampled/multi-vantage rather than authoritative
  whole-chain totals unless explicitly sourced from `bean-index` exports;
- pending mempool/order data is not confirmed ledger state.

Each high-level function should either attach this metadata as attributes or
return a structured object with `data` and `meta`.

## Critical Review

### Arguments For

- R is a natural fit for analysts, visualizations, and reports.
- The repo already has ClickHouse, JSONEachRow, TSV, and R/ggplot workflows.
- A package is lower risk than adding another query language for analysts.
- REST-first access avoids credential distribution for most users.
- Bulk readers make large analysis reproducible and reduce pressure on live
  indexer APIs.

### Arguments Against

- Maintaining an R package adds release and dependency burden.
- Public REST routes may not expose every field analysts want.
- ClickHouse access can drift into unsupported raw SQL workflows.
- R numeric defaults can silently lose precision if not aggressively guarded.
- Streaming from R can be fragile and should not be oversold.
- A package may duplicate work users can already do with `httr2` and `jsonlite`.

### Verdict

Proceed, but keep the scope disciplined:

1. REST/tibble MVP first;
2. precision safety as a release blocker;
3. ClickHouse only as optional/trusted;
4. bulk exports for large scans;
5. streaming as a bounded dashboard helper;
6. no public raw SQL or write access.

The R interface should be the preferred analyst-facing surface. The Datalog
interface should remain an advanced rule/recipe surface for cases where the
existing REST and ClickHouse contracts do not compose cleanly.

## References

Local:

- [bean-index README](../../bean-index/README.md)
- [RichHttpServer.java](../../bean-index/src/main/java/com/zw3rk/bean/index/http/RichHttpServer.java)
- [sentry Worker](../../cloud/sentry-api-cf/src/worker.ts)
- [sentry REST dispatch](../../cloud/sentry-api-cf/src/rest.ts)
- [sentry ClickHouse client](../../cloud/sentry-api-cf/src/clickhouse.ts)
- [sentry SQL panels](../../cloud/sentry-api-cf/src/panels.ts)
- [sentry chain SQL](../../cloud/sentry-api-cf/src/chain-sql.ts)
- [sentry ClickHouse schema](../../config/sentry-clickhouse/schema.sql)
- [sentry ClickHouse loader](../../config/sentry-clickhouse/load.sh)
- [forge-metrics.R](../../scripts/forge-metrics.R)

External:

- [httr2](https://httr2.r-lib.org/)
- [jsonlite](https://cran.r-project.org/package=jsonlite)
- [DBI](https://dbi.r-dbi.org/)
- [ClickHouseHTTP](https://cran.r-project.org/package=ClickHouseHTTP)
- [Apache Arrow R package](https://arrow.apache.org/docs/r/)
- [testthat](https://testthat.r-lib.org/)
- [ClickHouse HTTP interface](https://clickhouse.com/docs/interfaces/http)
- [ClickHouse JSONEachRow](https://clickhouse.com/docs/interfaces/formats/JSONEachRow)
