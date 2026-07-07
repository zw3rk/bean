---
type: Report
title: Sentry API performance profile and Cloudflare Workers Cache assessment
date: 2026-07-07
---

# Sentry API performance profile and Cloudflare Workers Cache assessment

## Landing state

- Branch: `sentry-api-performance-profile`
- Worktree: `/Users/angerman/Projects/iohk/bean-sentry-api-performance-profile`
- Scope: source-grounded investigation plus local implementation of P0-P2/P1 guard primitives.
- User SLO from 2026-07-07: no public route should be above 100 ms ideally; below 200 ms is mandatory.

## Local implementation status

This branch now implements the first four follow-up items from the investigation:

- `/v1/cnt/tokens`, `/v1/dex/pairs`, and `/v1/dex/pools` parse and clamp `limit`, defaulting to 25 and
  clamping at 100 in `cloud/sentry-api-cf/src/rest.ts`.
- CNT list responses read `sentry.cnt_asset_public_top` and no longer select per-token slot/block/tx or
  reference-UTxO provenance fields. `/v1/cnt/token` keeps exact metadata/provenance detail.
- DEX pair/pool list responses read `sentry.dex_pair_summary` and `sentry.dex_pool_public_top`, so request
  traffic no longer groups/ranks broad `dex_pool_state FINAL` or joins CNT decimals.
- ClickHouse schema/table contracts were added for `cnt_asset_public_top`, `dex_pair_summary`, and
  `dex_pool_public_top`.
- `scripts/sentry-public-summary-refresh.sh` materializes those tables from current ClickHouse state.
- `scripts/sentry-api-performance-guard.sh` records first/second request timings, cache headers, bytes, and
  enforces 100 ms TTFB / 200 ms total on the reused second pass by default.

Operator/deploy residue:

- Apply `config/sentry-clickhouse/schema.sql` to production/staging ClickHouse.
- Run `scripts/sentry-public-summary-refresh.sh --network=mainnet --top-limit=1000`.
- Deploy the Worker after the tables are populated.
- Run `scripts/sentry-api-performance-guard.sh` with `PUBLIC_API_AUTH=kalxas:beta` while stealth is enabled,
  then unauthenticated after launch.
- This branch does not enable Cloudflare Workers Cache; the beta-stealth caveat still applies.

## Summary

The previous PF-62/PF-63 public-route evidence proves deployment and metadata correctness, not the new
performance SLO. The archived route budget was 5000 ms and the observed max was 1317 ms:
`lode/reports/projection-foundation-metadata-20260707T020120Z/evidence.properties`.

Live profiling from this workstation on 2026-07-07 shows:

| Route | Single request TTFB | Single total | Reused-connection cached total | Bytes |
|---|---:|---:|---:|---:|
| `/v1/status` | 876 ms | 877 ms | not measured in second-pass table | 430 |
| `/v1/cnt/tokens?network=mainnet&limit=5` | 2088 ms | 2124 ms | 199 ms | 60481 |
| `/v1/cnt/token?...HOSKY` | 1377 ms | 1377 ms | 169 ms | 664 |
| `/v1/dex/pairs?network=mainnet&limit=5` | 2180 ms | 2331 ms | 222 ms | 95506 |
| `/v1/dex/pools?network=mainnet&limit=5` | 1922 ms | 2087 ms | 247 ms | 122925 |
| `/v1/dex/trades?network=mainnet&limit=5` | 718 ms | 718 ms | 167 ms | 3505 |

Interpretation:

- Cold misses are far above 200 ms on all public list routes.
- Current cache hits still execute Worker code and land around 160 ms TTFB from this client; large payloads
  then push total time above 200 ms for pairs/pools.
- Three probed list routes ignore `limit=5` in practice and return 100-200 rows, which is both a latency
  and cost issue.
- There is no `Cf-Cache-Status` header in the live responses, consistent with the current internal
  `caches.default` design rather than Cloudflare Workers Cache.

## Source-grounded findings

The latency findings below describe the live/pre-implementation baseline investigated from this worktree's
first commit, `96c9f6f7b`. The current branch has already changed the source shape for the three list
routes; the current source anchors are:

- list limit constants and parsing: `cloud/sentry-api-cf/src/rest.ts:49`, `cloud/sentry-api-cf/src/rest.ts:83`.
- DEX pair/pool limit threading: `cloud/sentry-api-cf/src/rest.ts:189`.
- CNT token list limit threading: `cloud/sentry-api-cf/src/rest.ts:242`.
- DEX pool list summary read: `cloud/sentry-api-cf/src/panels.ts:236`.
- DEX pair summary read: `cloud/sentry-api-cf/src/panels.ts:286`.
- CNT public-top read: `cloud/sentry-api-cf/src/panels.ts:379`.
- summary table schema: `config/sentry-clickhouse/schema.sql:480`,
  `config/sentry-clickhouse/schema.sql:506`, and `config/sentry-clickhouse/schema.sql:586`.

### Current cache layer still runs the Worker

The Worker normalizes cache keys with a fixed allowlist at
`cloud/sentry-api-cf/src/worker.ts:41` and `cloud/sentry-api-cf/src/worker.ts:53`.
The actual cache hit path is `caches.default.match()` after the beta gate and after the Worker has already
started executing: `cloud/sentry-api-cf/src/worker.ts:327`. Misses call `handleRest()` and then
`cache.put()`: `cloud/sentry-api-cf/src/worker.ts:334`.

This protects ClickHouse on hot repeated requests, but it cannot remove Worker startup/edge execution from
the hit path.

### Beta stealth conflicts with top-level Workers Cache

Production config still has `BETA_STEALTH = "on"` at `cloud/sentry-api-cf/wrangler.toml:77`. The gate runs
inside the Worker at `cloud/sentry-api-cf/src/worker.ts:219`, with `/login` setting the unlock cookie at
`cloud/sentry-api-cf/src/worker.ts:233`.

Cloudflare Workers Cache sits in front of the Worker. A cache hit does not execute the Worker. Enabling
top-level Workers Cache while beta auth responses use public cache headers risks serving a cached beta
response without re-running the stealth gate.

### Cache freshness is globally short

Most JSON responses use `cache-control: public, max-age=5` from
`cloud/sentry-api-cf/src/rest.ts:400`. Immutable block/tx decoded body routes are the exception and use
`public, max-age=86400, immutable` at `cloud/sentry-api-cf/src/rest.ts:284` and
`cloud/sentry-api-cf/src/rest.ts:323`.

Five seconds is useful for live polling, but too short for expensive leaderboard and DEX summary routes
unless those routes are made cheap on miss.

### Baseline `limit=5` was ignored by major list routes

`/v1/dex/trades` and `/v1/dex/orderbook/fills` parse and clamp `limit` at
`cloud/sentry-api-cf/src/rest.ts:196` and `cloud/sentry-api-cf/src/rest.ts:212`.

Before this branch, the expensive routes did not:

- `/v1/dex/pools` calls `dexPoolsSql(net, dex)` with no limit at `cloud/sentry-api-cf/src/rest.ts:182`.
- `/v1/dex/pairs` calls `dexPairsSql(net, dex)` with no limit at `cloud/sentry-api-cf/src/rest.ts:183`.
- `/v1/cnt/tokens` calls `cntTokensSql(net)` with no limit at `cloud/sentry-api-cf/src/rest.ts:235`.

Their builders hardcode:

- `dexPoolsSql`: `LIMIT 200` at `cloud/sentry-api-cf/src/panels.ts:229`.
- `dexPairsSql`: `LIMIT 200` at `cloud/sentry-api-cf/src/panels.ts:275`.
- `cntTokensSql`: `LIMIT 100` at `cloud/sentry-api-cf/src/panels.ts:400`.

The archived PF route proof requested `limit=5` but received large payloads before this branch:
`lode/reports/projection-foundation-metadata-20260707T020120Z/public-route-timings.tsv`.

### Baseline CNT leaderboard query shape was structurally expensive

Before this branch, `cntTokensSql` ranked the whole `sentry.cnt_asset FINAL` set by
`holder_count DESC, supply DESC`, then joined metadata for the selected keys.

The table is a `ReplacingMergeTree(updated_at)` ordered by `(network, policy_id, asset_name)`, not by
holder rank: `config/sentry-clickhouse/schema.sql:481`. This means the public leaderboard query cannot
use the table order for the requested top-N ranking. The branch changes `/v1/cnt/tokens` to read
`sentry.cnt_asset_public_top FINAL` ordered by precomputed `rank`.

### Baseline DEX pair/pool summaries were also miss-expensive

Before this branch, `dexPoolsSql` read `sentry.dex_pool_state FINAL`, ordered by `reserve_a DESC`, and
hard-limited to 200.

Before this branch, `dexPairsSql` scanned `sentry.dex_pool_state FINAL`, grouped by
`(network, asset_a, asset_b)`, then did bounded decimal lookup against `sentry.cnt_asset`.

`sentry.dex_pool_state` is a `ReplacingMergeTree(slot_no)` ordered by `(network, dex, pool_id)`:
`config/sentry-clickhouse/schema.sql:384`. It is not ordered for public top pairs or reserve leaderboard
queries. The branch changes `/v1/dex/pairs` and `/v1/dex/pools` to read precomputed summary tables.

### Current guard budget is not the new SLO

The reload guard defaults to a 5000 ms route budget:
`scripts/projection-foundation-guard.sh:16`.

It probes the same `limit=5` list routes at `scripts/projection-foundation-guard.sh:458`; this branch adds a
separate performance guard with 100 ms / 200 ms defaults instead of changing the correctness guard budget.

## Cloudflare Workers Cache assessment

The Cloudflare research lane used official Cloudflare sources:

- Workers Cache overview: https://developers.cloudflare.com/workers/cache/
- Workers Cache configuration: https://developers.cloudflare.com/workers/cache/configuration/
- Workers pricing: https://developers.cloudflare.com/workers/platform/pricing/
- Cloudflare release blog, 2026-07-06: https://blog.cloudflare.com/workers-cache/

Findings:

- Workers Cache is different from `caches.default`: a hit returns before Worker execution, so it can remove
  Worker CPU and ClickHouse from hot GET/HEAD requests.
- Hits still count as Worker requests, but do not bill CPU time. This can help cost and latency for hot
  public list/detail routes.
- It requires Wrangler `4.69.0+` for `cache.enabled`. Cross-version cache and finer controls need newer
  Wrangler; do not start with cross-version cache.
- Only cache public GET/HEAD responses. Keep `/login`, stealth responses, POST routes, `/v1/stream`, MCP,
  and errors `no-store`.
- Do not enable top-level Workers Cache while `BETA_STEALTH` is on in the same monolithic Worker. The safe
  options are to flip stealth off for launch before enabling, or split/cache only an inner public API
  entrypoint after auth has been resolved.
- Workers Cache uses the request URL/query as the front cache key. Our normalized cache key currently exists
  only inside Worker code, so random unknown query strings can bypass Workers Cache unless we reject unknown
  query params or move normalization in front of the cached entrypoint.

## Implementation order

### P0: Make probes honest and shrink payloads

Done locally:

1. Added shared list-limit parsing in the Worker route layer.
2. Threaded limit through `cntTokensSql`, `dexPairsSql`, and `dexPoolsSql`.
3. Added tests proving `limit=5` reaches SQL and `limit=100000` clamps to 100.
4. Lowered default public list size to 25.
5. Split CNT list/detail metadata: list stays compact, detail keeps provenance.

### P1: Add performance instrumentation and a real route SLO guard

Done locally:

1. Added a dedicated performance guard, keeping the PF correctness/deployment guard separate.
2. The guard records HTTP code, bytes, `cache-control`, `cf-cache-status`, `age`, DNS/connect/TLS/TTFB/total,
   and first/second requests in one curl process.
3. The guard defaults to 100 ms TTFB and 200 ms total on the reused second pass.

Still open:

1. Add optional generic `Server-Timing` on Worker misses for ClickHouse elapsed time, without exposing SQL
   text.

### P2: Precompute expensive public summaries

Done locally:

1. Added `sentry.cnt_asset_public_top` ordered by `(network, rank)`.
2. Kept `/v1/cnt/token` as the exact metadata/provenance lookup.
3. Added `sentry.dex_pair_summary` for pair summaries and decimal-adjusted price fields.
4. Added `sentry.dex_pool_public_top` for ranked pool list responses.
5. Added `scripts/sentry-public-summary-refresh.sh` as the operator refresh entrypoint.

### P3: Roll out Workers Cache safely

1. Upgrade Wrangler in the dev shell/deploy path to at least `4.69.0`.
2. Do not enable Workers Cache while `BETA_STEALTH = "on"` for the same entrypoint.
3. Start with no `cross_version_cache`.
4. Use route-specific cache headers:
   - immutable block/tx body-derived routes: keep long immutable TTL.
   - hot public summaries: `public, max-age=30-60, stale-while-revalidate=300` after query shapes are cheap.
   - live stream, beta/login, writes, MCP, errors: `no-store`.
5. Collect evidence with unauthenticated public requests after launch: first request `MISS`, second `HIT`,
   `Age` present on hit, and both under the SLO.

## Not enough by itself

Workers Cache is not a substitute for the P0/P2 fixes. It helps hot repeat traffic, but:

- Cold misses still run the current expensive ClickHouse queries.
- Query-string cache busting remains a risk unless handled before the cached entrypoint.
- Large JSON payloads can exceed 200 ms total time even when TTFB is acceptable.
- Beta Basic-auth/cookie behavior makes top-level pre-Worker caching unsafe until launch/auth architecture is
  changed.

## Next safe move

Operator/deploy sequence:

1. Apply `config/sentry-clickhouse/schema.sql`.
2. Refresh public summaries:
   `scripts/sentry-public-summary-refresh.sh --network=mainnet --top-limit=1000 --apply-schema -- <clickhouse-client args>`.
3. Deploy the Worker.
4. Run the performance guard:
   `PUBLIC_API_AUTH=kalxas:beta scripts/sentry-api-performance-guard.sh --network=mainnet --api-base=https://sentry-api.kalxas.com`.
5. Archive the performance guard output under `lode/reports/` and compare first/second TTFB/total/bytes
   against the 100 ms / 200 ms SLO.
