---
type: Report
title: Sentry API performance profile and Cloudflare Workers Cache assessment
date: 2026-07-07
---

# Sentry API performance profile and Cloudflare Workers Cache assessment

## Landing state

- Branch: `sentry-api-performance-profile`
- Worktree: `/Users/angerman/Projects/iohk/bean-sentry-api-performance-profile`
- Scope: source-grounded investigation only. No runtime behavior was changed.
- User SLO from 2026-07-07: no public route should be above 100 ms ideally; below 200 ms is mandatory.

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

### `limit=5` is ignored by major list routes

`/v1/dex/trades` and `/v1/dex/orderbook/fills` parse and clamp `limit` at
`cloud/sentry-api-cf/src/rest.ts:196` and `cloud/sentry-api-cf/src/rest.ts:212`.

The expensive routes do not:

- `/v1/dex/pools` calls `dexPoolsSql(net, dex)` with no limit at `cloud/sentry-api-cf/src/rest.ts:182`.
- `/v1/dex/pairs` calls `dexPairsSql(net, dex)` with no limit at `cloud/sentry-api-cf/src/rest.ts:183`.
- `/v1/cnt/tokens` calls `cntTokensSql(net)` with no limit at `cloud/sentry-api-cf/src/rest.ts:235`.

Their builders hardcode:

- `dexPoolsSql`: `LIMIT 200` at `cloud/sentry-api-cf/src/panels.ts:229`.
- `dexPairsSql`: `LIMIT 200` at `cloud/sentry-api-cf/src/panels.ts:275`.
- `cntTokensSql`: `LIMIT 100` at `cloud/sentry-api-cf/src/panels.ts:400`.

The archived PF route proof requested `limit=5` but received large payloads:
`lode/reports/projection-foundation-metadata-20260707T020120Z/public-route-timings.tsv`.

### CNT leaderboard query shape is structurally expensive

`cntTokensSql` ranks the whole `sentry.cnt_asset FINAL` set by `holder_count DESC, supply DESC`, then joins
metadata for the selected keys: `cloud/sentry-api-cf/src/panels.ts:402`.

The table is a `ReplacingMergeTree(updated_at)` ordered by `(network, policy_id, asset_name)`, not by
holder rank: `config/sentry-clickhouse/schema.sql:481`. This means the public leaderboard query cannot
use the table order for the requested top-N ranking.

### DEX pair/pool summaries are also miss-expensive

`dexPoolsSql` reads `sentry.dex_pool_state FINAL`, orders by `reserve_a DESC`, and hard-limits to 200:
`cloud/sentry-api-cf/src/panels.ts:229`.

`dexPairsSql` scans `sentry.dex_pool_state FINAL`, groups by `(network, asset_a, asset_b)`, then does
bounded decimal lookup against `sentry.cnt_asset`: `cloud/sentry-api-cf/src/panels.ts:279`.

`sentry.dex_pool_state` is a `ReplacingMergeTree(slot_no)` ordered by `(network, dex, pool_id)`:
`config/sentry-clickhouse/schema.sql:384`. It is not ordered for public top pairs or reserve leaderboard
queries.

### Current guard budget is not the new SLO

The reload guard defaults to a 5000 ms route budget:
`scripts/projection-foundation-guard.sh:16`.

It probes the same `limit=5` list routes at `scripts/projection-foundation-guard.sh:458`, but those limits
are not honored by the current public SQL route path.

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

## Recommended implementation order

### P0: Make probes honest and shrink payloads

1. Add shared `parseLimit(url, default, max)` in the Worker route layer.
2. Thread limit through `cntTokensSql`, `dexPairsSql`, and `dexPoolsSql`.
3. Add tests proving `limit=5` reaches SQL and response fixtures return 5 rows where data exists.
4. Lower default list size where acceptable, likely 25 or 50 rather than 100/200.
5. Consider list/detail split for CNT metadata: list responses should not carry per-token slot/block/tx
   provenance unless explicitly requested; detail can.

### P1: Add performance instrumentation and a real route SLO guard

1. Add generic `Server-Timing` on Worker misses for ClickHouse elapsed time, without exposing SQL text.
2. Extend `scripts/projection-foundation-guard.sh` or add a dedicated route performance guard that records:
   HTTP code, bytes, `cache-control`, `cf-cache-status`, `age`, DNS/connect/TLS/TTFB/total, and first/second
   request on a reused connection.
3. Add a strict performance budget gate after P0/P2: target 100 ms, fail above 200 ms.
4. Keep the current correctness/deployment guard separate from the stricter performance guard until the
   route shapes are fixed.

### P2: Precompute expensive public summaries

1. Create a `sentry.cnt_asset_public_top` or `sentry.cnt_token_leaderboard` projection/table populated by
   the metadata/CNT reload path. It should be ordered by `(network, rank)` and include only list fields.
2. Keep `/v1/cnt/token` as an exact key lookup, but avoid broad `FINAL` scans where possible.
3. Create a `sentry.dex_pair_summary` projection/table for public pair summaries, including decimals/status
   needed for display. Avoid request-time grouping over all `dex_pool_state FINAL`.
4. Consider a `sentry.dex_pool_public_top` table if `/v1/dex/pools` remains miss-expensive after honoring
   limit.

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

Open a new implementation worktree from current local `master` and implement P0 test-first:

1. Worker/panel tests proving `limit` is honored for `/v1/cnt/tokens`, `/v1/dex/pairs`, and `/v1/dex/pools`.
2. Minimal route and SQL builder changes.
3. Re-run `make sentry-api-cf-test`.
4. Re-profile public routes and update this report or a follow-up handoff with measured bytes/TTFB/total.

