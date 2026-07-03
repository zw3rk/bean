---
type: PRD
title: "DDoS, Denial-of-Wallet, and Latency Protection Guide"
status: "Draft v0.1"
created: 2026-07-03
last_verified: "2026-07-03"
product_area: "Kalxas intelligence platform — cost/abuse/latency hardening (Cloudflare + Hetzner + Fly + Caddy + Java + RocksDB + ClickHouse)"
owners:
  engineering: "TODO"
  infrastructure: "TODO"
  security: "TODO"
  product: "TODO"
review_cycle: "Monthly, and immediately after provider pricing/plan changes"
---

> **Scope note (added on import to `lode/`, 2026-07-03).** This guide is the control
> framework for the **Kalxas intelligence platform** stack — the two Cloudflare Workers
> (`bean-sentry-api`, `bean-sentry-coordinator`), R2, the fly.io `bean-sentry` edge fleet,
> the two Hetzner boxes (`intelligence`/Box A = ClickHouse + ingest + enrichers + Caddy,
> `idx`/Box B = per-network `bean-index` + Caddy), and the `sentry_ro`/`sentry_anchor`
> ClickHouse users. It is scored requirement-by-requirement against the *deployed* reality
> in the platform state-of-the-union review —
> [`lode/reports/2026-07-03-kalxas-platform-state-of-the-union.md`](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
> §6 (conformance scorecard: R1–R10 Present/Partial/Absent, cost classes, 0/6 kill switches,
> §18 acceptance criteria). Treat the R1–R10 requirements and the kill-switch /
> acceptance-criteria tables as the target.

# DDoS, Denial-of-Wallet, and Latency Protection Guide

This document defines the architecture, controls, monitoring, and runbooks needed to reduce bandwidth cost, denial-of-wallet exposure, and overload risk for our blockchain intelligence platform.

The current stack is:

- **Cloudflare**: DNS/proxy, CDN/cache, WAF/rate limiting, Workers, Durable Objects.
- **Hetzner root servers**: primary origin capacity and bulk serving candidate.
- **Fly.io**: regional/edge application hosting for selected services.
- **Caddy**: reverse proxy in front of Java services.
- **Java application**: blockchain following, indexing, analytics APIs.
- **RocksDB**: local index backend.
- **ClickHouse**: OLAP/cache layer for repeated analytics and dashboard-like queries.

The core product shape is favorable: most blockchain data is append-only, read-only, or immutable once indexed. The architecture should exploit that property aggressively.

## 1. Executive summary

The system should be designed so that every request is handled by the cheapest safe layer possible:

```text
Bad traffic           -> Cloudflare DDoS/WAF/rate-limit/challenge/block
Repeat public traffic -> Cloudflare cache hit
Large immutable data  -> Cloudflare cache / R2 / Hetzner, not Fly or Java hot path
Small live state      -> short TTL, stale allowed, bounded origin calls
Live feeds            -> authenticated or sharply rate-limited, bounded fanout
Expensive analytics   -> auth, quotas, precomputation, query templates, hard limits
Overload              -> early rejection; never unbounded queues or autoscaling
```

Primary design rule:

> Make every expensive path opt-in, authenticated, metered, bounded, and kill-switchable.

## 2. Goals

1. Prevent attackers, scrapers, or unexpected viral traffic from creating unbounded egress, compute, or database bills.
2. Keep public read-only and immutable data fast by default through CDN caching and cacheable URL design.
3. Ensure origin services degrade safely instead of failing catastrophically.
4. Provide operational alerts before cost, latency, or error rates become severe.
5. Give operators simple emergency switches for cache-only mode, live-feed protection, analytics protection, and origin protection.
6. Make ClickHouse useful as an accelerator/cache without exposing it as an unbounded public query engine.
7. Make RocksDB and Java performance visible enough to detect compaction stalls, cache misses, queue saturation, and slow iterators.

## 3. Non-goals

This document does not define:

- General application security controls such as authorization model, secret rotation, or dependency scanning.
- Full incident response policy.
- Full ClickHouse schema design.
- Full blockchain indexer correctness model.
- Legal or compliance decisions around data retention.

## 4. Threat model

| Threat | Example | Primary risk | Primary controls |
|---|---|---:|---|
| Volumetric DDoS | Large HTTP or network flood | Availability | Cloudflare proxy, DDoS protection, origin lockdown |
| Application-layer flood | High request rate to dynamic endpoints | Java/DB overload | WAF rate limits, route quotas, Caddy/Java backpressure |
| Cache-busting | Random query strings or headers on cacheable URLs | Origin egress and compute | Canonical cache keys, reject unknown params, cache rules |
| Scraping | Crawling address/entity pages at high speed | Egress, origin load | CDN cache, bot/WAF rules, IP/API-key quotas |
| Live-feed exhaustion | Many WebSocket/SSE connections or slow consumers | Memory, FD, CPU | Auth, per-IP/key connection caps, slow-client eviction |
| Expensive analytics abuse | Wide block ranges, high-cardinality filters, repeated scans | ClickHouse/Java overload | Query templates, cost estimation, quotas, hard query limits |
| Origin bypass | Direct traffic to Hetzner/Fly origin IP | Bypasses Cloudflare protections | Firewall allowlist, Authenticated Origin Pulls, tunnels where appropriate |
| Denial-of-wallet | Traffic that is legitimate-looking but billable | Provider bills | Budgets, egress alerts, route placement, kill switches |
| Autoscaling bill spike | Dynamic traffic starts too many machines | Compute bill | Hard caps, bounded autoscaling, explicit machine count limits |

## 5. System principles

### 5.1 Classify every route by cost class

Every externally reachable route must have a declared cost class.

| Cost class | Examples | Default policy |
|---|---|---|
| `immutable_public` | Block-range snapshots, decoded transaction files, index segments, versioned address snapshots | Cache for months/year; no Worker or Java invocation on hit |
| `small_mutable_public` | Latest indexed block, chain head, manifest pointers | Cache for seconds; allow stale; small payloads only |
| `live_feed` | WebSocket/SSE feed, mempool/head updates, alert streams | Auth or strict limits; connection caps; bounded fanout |
| `expensive_analytics` | Graph queries, clustering, broad scans, exports, ClickHouse queries | Auth required; query templates; quotas; hard limits; often async/precomputed |
| `admin_internal` | Metrics, health, debug, admin APIs | Not public; private network/VPN/Cloudflare Access only |

### 5.2 Prefer immutable, versioned URLs

For blockchain-derived data, use versioned or content-addressed paths that are safe to cache forever.

Examples:

```text
/index/v3/chain/1/blocks/22000000-22000999.zst
/address/v2/chain/1/0xabc.../snapshot/block-22000999.json.br
/entity/v2/chain/1/entity-123/snapshot/block-22000999.json.br
/manifests/chain/1/latest.json
```

Large objects should be immutable. Small manifests should point to the latest immutable object.

### 5.3 Reject before doing work

The request path should look like this:

```mermaid
flowchart LR
    U[Client] --> CF[Cloudflare DNS/Proxy]
    CF --> DDoS[DDoS/WAF/Bot/Rate Rules]
    DDoS --> Cache[Cloudflare Cache]
    Cache -->|hit| U
    Cache -->|miss allowed| Edge[Optional Worker]
    Edge -->|cheap allow/reject| Origin[Caddy Origin]
    Origin --> App[Java API]
    App --> R[(RocksDB)]
    App --> CH[(ClickHouse)]
```

Do not spend Worker, Durable Object, Java, RocksDB, or ClickHouse resources when Cloudflare WAF/cache can make the decision first.

### 5.4 Do not serve bulk traffic from high-egress-cost paths

Fly.io should not be the default bulk egress path. Use it for latency-sensitive control plane or selected dynamic APIs only. Serve large immutable artifacts from Cloudflare cache/R2/static assets or from Hetzner behind Cloudflare.

### 5.5 Everything expensive must have a kill switch

At minimum, operators need these toggles:

| Switch | Effect |
|---|---|
| `cache_only_mode` | Serve immutable/static and small cached manifests; reject analytics/search/live-feed connects |
| `analytics_readonly_degraded` | Only serve cached/precomputed analytics; reject ad hoc/uncached expensive requests |
| `live_feed_degraded` | Lower max connections/messages; require auth; disable unauthenticated streams |
| `origin_protection_high` | Stricter WAF/rate limits; challenge unknown clients; bypass Worker where possible |
| `fly_egress_protection` | Route or redirect bulk traffic away from Fly; scale down noncritical Fly apps |
| `clickhouse_protection` | Lower query concurrency; kill long queries; serve only cached panels |

## 6. Provider role model

### 6.1 Cloudflare

Cloudflare is the public blast shield and cache layer.

Use Cloudflare for:

- DNS proxying for public hostnames.
- DDoS protection.
- WAF custom rules.
- Rate limiting rules.
- Bot/scraper filtering where available.
- Cache rules and cache key normalization.
- Edge redirects to canonical URLs.
- Workers only where logic is needed after WAF/cache.
- Durable Objects only where coordination/state is truly needed.

Avoid:

- Invoking Workers for requests that can be served as static assets or CDN cache hits.
- Using Durable Objects as a global per-request dependency for all public traffic.
- Allowing arbitrary query strings to turn cacheable resources into origin misses.

### 6.2 Hetzner root servers

Hetzner root servers are suitable for predictable origin capacity and bulk serving behind Cloudflare.

Use Hetzner for:

- Java origin services.
- RocksDB-backed index serving.
- Bulk immutable data origin when R2/static assets are not used.
- Internal ClickHouse if self-managed.

Required controls:

- Firewall HTTP/HTTPS so only Cloudflare IP ranges, trusted admin IPs, and private networks can reach public origins.
- Enable traffic warning emails in Hetzner Robot with hourly, daily, and monthly thresholds.
- Export host metrics: CPU, memory, disk latency, disk fullness, network throughput, TCP retransmits.

### 6.3 Fly.io

Fly.io should be used selectively.

Use Fly for:

- Low-egress regional API endpoints.
- Control plane or latency-sensitive services.
- Services with strict concurrency and machine-count caps.

Avoid:

- Serving large immutable datasets from Fly by default.
- Putting cache-miss-heavy routes on Fly.
- Unbounded autoscaling.
- Treating provider free usage as a billing cap.

Required controls:

- Set `soft_limit` and `hard_limit` concurrency in `fly.toml`.
- Cap machine count.
- Alert on outbound bytes and projected egress burn.
- Keep a manual or automated route-away mechanism for bulk endpoints.

### 6.4 Caddy

Caddy is the origin guardrail and reverse proxy.

Use Caddy for:

- Prometheus metrics.
- Structured access logs.
- Request body limits.
- Upstream health checks.
- Upstream timeouts.
- Compression.
- Clear separation of public, internal, and admin routes.

Caddy must not be the first line of defense against public abuse; Cloudflare should reject obvious abuse before Caddy sees it.

### 6.5 Java application

Java services should be bounded and instrumented.

Required controls:

- Route-level concurrency limits.
- Bounded executor queues.
- Request deadlines.
- Bulkheads per dependency: RocksDB, ClickHouse, external RPCs, live-feed fanout.
- Circuit breakers for ClickHouse and slow internal dependencies.
- Early `429` for quota/limit exhaustion.
- Early `503 Retry-After` for overload.
- Max response sizes.
- Request cancellation propagation.

### 6.6 RocksDB

RocksDB is the local index store. It must be observed as an active performance dependency, not as a black box.

Export at least:

- Block cache hit ratio.
- Bloom filter usefulness.
- Iterator seek count and latency.
- Read amplification / files touched per read.
- Compaction pending bytes.
- Level-0 slowdown/stall time.
- Write stalls.
- Disk read/write bytes.
- Open file count.
- Cache capacity and usage.

### 6.7 ClickHouse

ClickHouse is an internal OLAP/cache accelerator, not a public database.

Use ClickHouse for:

- Precomputed dashboards.
- Repeated analytics panels.
- Materialized views.
- Address/entity time series.
- Cached query-template results.

Never expose:

- Arbitrary SQL.
- Unbounded date/block ranges.
- Unbounded joins.
- Unbounded result sets.
- Direct public ClickHouse HTTP/TCP ports.

Required controls:

- Read-only users for serving APIs.
- Query templates only.
- Query cost estimation before execution.
- Per-user/API-key quotas.
- `max_execution_time`.
- `max_memory_usage`.
- `max_rows_to_read` and/or `max_bytes_to_read`.
- `max_result_rows` and/or `max_result_bytes`.
- Query cache enabled only on selected deterministic repeated `SELECT` queries.
- Query logs and cache hit/miss metrics exported.

## 7. Functional requirements

### R1. Origin lockdown

**Requirement:** Public origin services must not be reachable except through Cloudflare or explicitly trusted networks.

Acceptance criteria:

- All public DNS records are proxied through Cloudflare.
- Direct requests to Hetzner/Fly origin IPs fail from the public internet.
- Origin firewall allowlists Cloudflare IP ranges and trusted admin/VPN ranges.
- Authenticated Origin Pulls or equivalent mTLS check is enabled where supported.
- Historical DNS records and accidental exposed hostnames are reviewed.

Validation:

```bash
# Should succeed through public hostname.
curl -I https://api.example.com/healthz

# Should fail when targeting the origin IP directly.
curl -I --resolve api.example.com:443:ORIGIN_IP https://api.example.com/healthz
```

### R2. Route inventory

**Requirement:** Every public route must be registered with owner, cost class, cache policy, auth requirement, and limits.

Template:

| Route | Owner | Cost class | Auth | Cache policy | Rate limit | Origin | Notes |
|---|---|---|---|---|---|---|---|
| `/index/v3/chain/:id/blocks/:range.zst` | TODO | `immutable_public` | No | 1 year immutable | High/global | R2/Hetzner | Versioned artifact |
| `/manifests/chain/:id/latest.json` | TODO | `small_mutable_public` | No | 2-10s + stale | Medium | Java/Hetzner | Tiny response |
| `/api/search` | TODO | `expensive_analytics` | Prefer yes | 0-60s if deterministic | Strict | Java/ClickHouse | Query template only |
| `/api/analytics/*` | TODO | `expensive_analytics` | Yes | Cached/precomputed | Strict | Java/ClickHouse | Cost estimate required |
| `/live/*` | TODO | `live_feed` | Prefer yes | No | Conn/msg caps | Java/Fly | Degraded mode required |
| `/admin/*` | TODO | `admin_internal` | Yes | No | N/A | Private only | Not public |

### R3. Cacheable immutable artifacts

**Requirement:** Immutable public artifacts must be safe to cache for a long duration.

Recommended headers:

```http
Cache-Control: public, max-age=31536000, s-maxage=31536000, immutable
ETag: "content-hash-or-version"
Vary: Accept-Encoding
```

Rules:

- URLs must include a version, block height/range, content hash, or dataset generation ID.
- Do not mutate objects at immutable URLs.
- Do not use cookies on immutable artifact responses.
- Do not vary cache by high-cardinality headers.
- Serve compressed variants where possible: `.br`, `.zst`, or `.gz`.

### R4. Small mutable manifests

**Requirement:** Small mutable state must be cacheable briefly and safe to serve stale during origin trouble.

Recommended headers:

```http
Cache-Control: public, max-age=2, s-maxage=5, stale-while-revalidate=30, stale-if-error=300
ETag: "manifest-version"
```

Examples:

- Latest indexed block.
- Current dataset version pointer.
- Chain sync status.
- Latest immutable artifact pointer.

### R5. Cache key normalization and cache-busting defense

**Requirement:** Cacheable routes must not allow arbitrary query parameters or headers to create unbounded cache keys.

Rules:

- Define an allowlist of accepted query parameters per route.
- Reject unknown parameters with `400`, or redirect to the canonical URL.
- Strip tracking parameters such as `utm_*`, `fbclid`, `gclid`, etc.
- Sort query parameters for canonical URLs if query parameters are allowed.
- Avoid cache variation by user agent unless necessary.
- Avoid cookies on public cacheable routes.

Example canonicalization policy:

```text
/index/*                       -> no query parameters allowed
/address/*/snapshot/*          -> no query parameters allowed
/manifests/*/latest.json       -> no query parameters allowed
/api/search                    -> allow q, chain, limit only; reject all others
/api/analytics/*               -> allow documented template parameters only
```

### R6. WAF and rate limits before Worker/app

**Requirement:** Abuse-prone routes must have Cloudflare WAF/rate limiting rules before Worker, Java, RocksDB, or ClickHouse cost is incurred.

Initial rule classes:

| Rule | Match | Action |
|---|---|---|
| Block unknown params on immutable routes | `/index/*`, `/snapshot/*` with query string | Block or redirect canonical |
| Protect analytics | `/api/analytics/*` | Require auth; strict per-IP/key rate limit |
| Protect search | `/api/search` | Per-IP/key rate limit; challenge suspicious clients |
| Protect live feeds | `/live/*` | Auth or strict connection limits |
| Protect exports | `/api/export/*` | Auth required; low concurrency; async preferred |
| Cache-only mode | Dynamic route classes | Return `429`/`503`, bypass origin |

Example WAF expression sketch:

```text
starts_with(http.request.uri.path, "/api/analytics/")
```

Example outcomes:

- `429 Too Many Requests` for rate limits.
- Managed challenge for suspicious but possibly legitimate traffic.
- `403 Forbidden` for clearly invalid traffic.
- `503 Service Unavailable` with `Retry-After` during degraded mode.

### R7. API-key quotas and user-level limits

**Requirement:** Expensive routes must be authenticated and metered by user/API key, not only by IP.

Minimum quota dimensions:

- Requests per minute.
- Requests per day.
- Concurrent requests.
- Maximum block/date range.
- Maximum entities per request.
- Maximum result rows/bytes.
- Maximum ClickHouse read rows/bytes.
- Maximum live-feed connections.
- Maximum export jobs.

Return shape:

```http
HTTP/1.1 429 Too Many Requests
Retry-After: 60
Content-Type: application/json

{
  "error": "rate_limited",
  "limit": "analytics_requests_per_minute",
  "retry_after_seconds": 60
}
```

### R8. Bounded Java execution

**Requirement:** Java must fail fast under overload.

Implementation requirements:

- One bulkhead/concurrency limiter per route class.
- Separate pools for cheap reads, expensive analytics, live feeds, background jobs, and admin work.
- Bounded queue sizes; no unbounded `ExecutorService` queues.
- Request deadline propagated to RocksDB/ClickHouse calls.
- Slow clients and cancelled HTTP requests should cancel backend work.
- Maximum response body size enforced.
- Backpressure signals exported as metrics.

Suggested route behavior:

| Condition | Response |
|---|---|
| User quota exceeded | `429 Retry-After` |
| Route concurrency full | `429` or `503 Retry-After` |
| Origin dependency slow/down | `503 Retry-After`; serve stale if possible |
| Request too large/broad | `400` or `422` with limit details |
| Query timeout | `504` or app-specific timeout error |

### R9. ClickHouse guarded caching

**Requirement:** ClickHouse must only execute bounded, deterministic, known query templates from public APIs.

Public API should perform:

1. Parse route and parameters.
2. Validate parameter allowlist.
3. Estimate query cost.
4. Check user quota.
5. Check app cache / HTTP cache / ClickHouse query cache.
6. Execute only if below limits and concurrency is available.
7. Cap result rows/bytes.
8. Record cost metrics.

Example cost estimate:

```text
cost_units = chain_count
           * requested_block_range_days
           * max(1, entity_count)
           * selected_dimension_count
           * query_template_weight
```

Decision table:

| Estimated cost | Action |
|---:|---|
| 0-10 | Serve immediately if concurrency available |
| 11-100 | Serve if authenticated and quota available |
| 101-1000 | Serve only if cached/precomputed or paid tier allows |
| >1000 | Reject, require narrower query, or enqueue offline job |

Example self-managed ClickHouse profile sketch:

```xml
<profiles>
  <public_api_readonly>
    <readonly>1</readonly>
    <max_execution_time>5</max_execution_time>
    <max_memory_usage>2000000000</max_memory_usage>
    <max_rows_to_read>50000000</max_rows_to_read>
    <max_bytes_to_read>5000000000</max_bytes_to_read>
    <max_result_rows>100000</max_result_rows>
    <max_result_bytes>50000000</max_result_bytes>
    <use_query_cache>0</use_query_cache>
  </public_api_readonly>
</profiles>
```

For selected repeated deterministic queries, enable query cache at the query level rather than globally:

```sql
SELECT ...
FROM ...
WHERE ...
SETTINGS
  use_query_cache = true,
  query_cache_ttl = 60,
  enable_writes_to_query_cache = true,
  enable_reads_from_query_cache = true;
```

### R10. Observability and alerting

**Requirement:** The platform must expose enough metrics to answer these questions within minutes:

1. Is traffic being served from Cloudflare cache or origin?
2. Which routes are causing origin misses?
3. Is egress growing faster than budget?
4. Are Workers/Durable Objects being invoked unexpectedly?
5. Is Java queueing, saturating, or rejecting?
6. Is RocksDB compaction/cache/IO causing latency?
7. Is ClickHouse executing too many, too broad, or too slow queries?
8. Are users seeing elevated latency/errors?
9. Which emergency switch should be turned on?

## 8. Cloudflare implementation guide

### 8.1 DNS and origin protection

Tasks:

- Ensure all public hostnames are proxied through Cloudflare.
- Remove public DNS records that reveal origin IPs.
- Firewall Hetzner/Fly origins to accept HTTP/HTTPS only from Cloudflare IP ranges and trusted admin/VPN ranges.
- Enable Authenticated Origin Pulls or equivalent mTLS where applicable.
- Move admin endpoints behind Cloudflare Access, VPN, or private networking.

### 8.2 Cache policy by route

| Route class | Cloudflare cache policy | Origin behavior |
|---|---|---|
| `immutable_public` | Cache everything; long TTL; ignore/reject query params | Serve immutable bytes only |
| `small_mutable_public` | Short TTL; stale allowed | Generate tiny response |
| `live_feed` | No normal cache | Authenticate and cap connections |
| `expensive_analytics` | Cache deterministic GETs; bypass or no-store for user-private data | Enforce auth/quota/cost |
| `admin_internal` | No public access | Private only |

### 8.3 Worker usage policy

Workers are useful, but should not be the default path for all traffic.

Use Workers for:

- Canonical redirects when Cloudflare rules are insufficient.
- API-key extraction/verification for selected APIs.
- Small edge decisions that prevent origin work.
- Signed URL checks for protected artifacts.
- Lightweight request shaping.

Avoid Workers for:

- Every static asset request.
- Every immutable object request.
- Global per-request Durable Object coordination.
- Large response generation when R2/static/origin cache can serve it.

### 8.4 Durable Object usage policy

Durable Objects are coordination/state tools, not free global rate-limit magic.

Use Durable Objects for:

- Per-customer coordination when the customer is authenticated.
- Live-feed room coordination when necessary.
- Low-cardinality quota state.

Avoid Durable Objects for:

- Anonymous per-IP counters for all traffic at high volume.
- Cacheable static traffic.
- Anything Cloudflare WAF/rate limiting can handle before Worker invocation.

## 9. Fly.io implementation guide

### 9.1 Route placement

Routes that should normally avoid Fly:

- Large immutable artifacts.
- High-cardinality cache-miss routes.
- Large exports.
- Anonymous high-volume public endpoints.

Routes that may fit Fly:

- Low-egress control plane APIs.
- Region-sensitive API endpoints with bounded response sizes.
- Authenticated live-feed gateways with strict caps.

### 9.2 Concurrency limits

Set `soft_limit` and `hard_limit` based on load tests, not guesses.

Example `fly.toml` sketch:

```toml
[http_service]
  internal_port = 8080
  force_https = true
  auto_stop_machines = true
  auto_start_machines = true
  min_machines_running = 1

  [http_service.concurrency]
    type = "requests"
    soft_limit = 50
    hard_limit = 75
```

Operational rules:

- Keep `hard_limit` below the point where p95/p99 latency collapses.
- Keep `soft_limit` below `hard_limit` so Fly can route/start capacity before saturation.
- Cap total machines for cost safety.
- Alert on egress and request rate, not just CPU.

## 10. Caddy implementation guide

### 10.1 Metrics

Enable Caddy metrics.

```caddyfile
{
    metrics {
        per_host
    }
}
```

Prometheus scrape example:

```yaml
scrape_configs:
  - job_name: caddy
    static_configs:
      - targets: ['localhost:2019']
```

### 10.2 Reverse proxy guardrails

Example Caddyfile sketch:

```caddyfile
{
    metrics {
        per_host
    }
}

api.example.com {
    encode zstd gzip

    log {
        output file /var/log/caddy/access.log
        format json
    }

    request_body {
        max_size 1MB
    }

    @exports path /api/export/*
    handle @exports {
        request_body {
            max_size 10MB
        }
        reverse_proxy 127.0.0.1:8080 {
            health_uri /healthz
            transport http {
                dial_timeout 3s
                response_header_timeout 60s
            }
        }
    }

    reverse_proxy 127.0.0.1:8080 {
        health_uri /healthz
        transport http {
            dial_timeout 3s
            response_header_timeout 15s
        }
    }
}
```

Adjust syntax and timeout names to the exact Caddy version in use before deploying.

## 11. Java application implementation guide

### 11.1 Route-level controls

Each route class should have separate limits.

| Route class | Concurrency | Queue | Timeout | Notes |
|---|---:|---:|---:|---|
| `immutable_public` | High | Small | 1-2s | Should usually be cache hit before Java |
| `small_mutable_public` | Medium | Small | 1s | Tiny responses; stale accepted |
| `live_feed` | Connection cap | N/A | Heartbeat | Drop slow clients |
| `expensive_analytics` | Low | Very small | 5-30s | Auth/quota/cost required |
| `admin_internal` | Very low | Small | 5s | Private only |

### 11.2 Recommended libraries/patterns

- Micrometer metrics for JVM and route metrics.
- OpenTelemetry traces with request IDs.
- Resilience4j or equivalent for bulkheads, rate limiters, time limiters, and circuit breakers.
- Bounded `ThreadPoolExecutor` with explicit rejection policy.
- Per-dependency semaphores for RocksDB and ClickHouse.
- Deadline propagation using request-scoped context.

### 11.3 Required application metrics

| Metric | Type | Labels |
|---|---|---|
| `http.server.requests` | histogram/counter | route, method, status, cost_class |
| `app.route.inflight` | gauge | route, cost_class |
| `app.route.rejected_total` | counter | route, reason |
| `app.route.queue_depth` | gauge | pool |
| `app.quota.rejected_total` | counter | quota, api_key_tier |
| `app.degraded_mode` | gauge | switch |
| `app.clickhouse.query_cost_units` | histogram | template, tier |
| `app.rocksdb.read_duration` | histogram | operation |
| `app.live.connections` | gauge | feed, tier |
| `app.live.dropped_clients_total` | counter | reason |

## 12. RocksDB implementation guide

### 12.1 Export statistics

Enable RocksDB statistics and periodically export selected tickers/histograms to Prometheus/Micrometer.

Java sketch:

```java
Statistics statistics = new Statistics();
statistics.setStatsLevel(StatsLevel.EXCEPT_DETAILED_TIMERS);

Options options = new Options()
    .setCreateIfMissing(false)
    .setStatistics(statistics);
```

Export metrics such as:

```text
rocksdb.block.cache.hit
rocksdb.block.cache.miss
rocksdb.bloom.filter.useful
rocksdb.compaction.pending.bytes
rocksdb.l0.slowdown.micros
rocksdb.l0.num.files.stall.micros
rocksdb.write.stall.duration
rocksdb.iterator.seek.duration
rocksdb.bytes.read
rocksdb.bytes.written
```

### 12.2 Alert-worthy conditions

- Block cache hit ratio drops sharply.
- Pending compaction bytes rise continuously.
- Level-0 stalls occur.
- Iterator read latency spikes.
- Disk read/write latency or iowait rises.
- Read amplification increases after a deploy or data load.

## 13. ClickHouse implementation guide

### 13.1 Query templates only

Public API must map requests to named templates.

Example:

```text
template_id: address_activity_timeseries_v2
params:
  chain_id: 1
  address: 0x...
  start_block: 22000000
  end_block: 22010000
  bucket: 1h
limits:
  max_block_span: 100000
  max_rows: 10000
  max_runtime_ms: 5000
```

Reject any request that cannot be mapped to a known template.

### 13.2 Query cache policy

Use ClickHouse query cache only for deterministic, repeated `SELECT` queries where slight staleness is acceptable.

Good candidates:

- Dashboard cards.
- Popular address/entity summaries.
- Top-N lists over recent fixed windows.
- Repeated time-series panels.

Poor candidates:

- Highly unique ad hoc queries.
- User-private data unless cache isolation is explicit.
- Non-deterministic functions.
- Queries where stale results are unacceptable.

### 13.3 Required ClickHouse monitoring queries

Slow and expensive queries:

```sql
SELECT
    event_time,
    user,
    query_id,
    query_duration_ms,
    read_rows,
    read_bytes,
    result_rows,
    result_bytes,
    memory_usage,
    query
FROM system.query_log
WHERE event_time > now() - INTERVAL 15 MINUTE
  AND type = 'QueryFinish'
ORDER BY query_duration_ms DESC
LIMIT 50;
```

Query cache usage:

```sql
SELECT
    event_time,
    query_id,
    query_cache_usage,
    query_duration_ms,
    read_rows,
    read_bytes,
    query
FROM system.query_log
WHERE event_time > now() - INTERVAL 15 MINUTE
  AND query_cache_usage != 'None'
ORDER BY event_time DESC
LIMIT 100;
```

Query cache counters:

```sql
SELECT event, value
FROM system.events
WHERE event IN ('QueryCacheHits', 'QueryCacheMisses');
```

Current query cache size:

```sql
SELECT metric, value
FROM system.metrics
WHERE metric IN ('QueryCacheEntries', 'QueryCacheBytes');
```

## 14. Observability architecture

Recommended stack:

```text
Cloudflare Analytics/Logs/Notifications
        +
Prometheus-compatible metrics
        +
Grafana dashboards
        +
Alertmanager / Grafana Alerting
        +
structured logs with request IDs
        +
OpenTelemetry traces for sampled dynamic requests
```

### 14.1 Dashboard overview

Create one top-level dashboard named **Public Traffic Risk**.

Panels:

| Panel | Source | Purpose |
|---|---|---|
| Request rate by route class | Cloudflare + Caddy + Java | Detect spikes |
| Cache hit ratio | Cloudflare | Detect cache-busting/origin leaks |
| Origin requests/bytes | Cloudflare + Caddy | Cost and overload predictor |
| Worker invocations/CPU | Cloudflare | Denial-of-wallet predictor |
| Durable Object ops/storage | Cloudflare | Stateful edge cost predictor |
| Fly egress GB/hour | Fly/app metrics | Direct cost predictor |
| Hetzner traffic | Hetzner Robot/app metrics | Bulk traffic visibility |
| Caddy p95/p99 latency | Caddy metrics | Origin proxy health |
| Java p95/p99 by route | Micrometer | User-facing SLO |
| Java queue depth/rejections | Micrometer | Overload detection |
| RocksDB cache/compaction | App/RocksDB stats | Index backend health |
| ClickHouse query cost | system.query_log/exporter | Analytics health |
| Degraded mode state | App config metric | Incident context |

### 14.2 SLOs

Initial suggested SLOs. Replace with product-specific targets after measuring baseline.

| Route class | Availability | Latency target | Notes |
|---|---:|---:|---|
| `immutable_public` | 99.9% | p95 < 100ms from edge | Should be CDN hit |
| `small_mutable_public` | 99.5% | p95 < 250ms | Stale allowed |
| `live_feed` | 99.0% | event lag < 2s typical | Degrade by dropping noncritical feeds |
| `expensive_analytics` | 99.0% | p95 < 2-10s by template | Auth/quota only |
| `admin_internal` | 99.0% | p95 < 1s | Private only |

### 14.3 Alert list

#### Cost and traffic

| Alert | Condition | Severity | Action |
|---|---|---|---|
| Fly egress spike | GB/hour > 3x baseline for 10m | Critical | Enable `fly_egress_protection` |
| Projected monthly egress over budget | Forecast > budget | Critical | Route bulk away from Fly; tighten WAF |
| Worker invocation spike | Worker requests/hour > 3x baseline | Warning | Check cache bypass and routing |
| Durable Object spike | DO ops/hour > 3x baseline | Warning | Check quota/live-feed paths |
| Hetzner traffic warning | Hourly/daily/monthly warning fires | Warning/Critical | Inspect top routes and cache hit ratio |

#### Cache and origin shield

| Alert | Condition | Severity | Action |
|---|---|---|---|
| Immutable cache hit ratio low | < 95% for 10m | Critical | Check query params/cache rules |
| Origin requests spike | > 2x baseline for 10m | Critical | Enable origin protection; inspect top misses |
| Cache-miss URL cardinality spike | Unique miss URLs > threshold | Critical | Reject/normalize params |
| Unknown query params spike | > threshold | Warning | Deploy canonicalization/WAF rule |

#### User-facing SLO

| Alert | Condition | Severity | Action |
|---|---|---|---|
| 5xx rate high | > 1% for 5m | Critical | Check dependency dashboard |
| p95 latency high | > SLO for 10m | Warning | Check Caddy/Java/DB layers |
| p99 latency very high | > 2x SLO for 5m | Critical | Shed load or enable degraded mode |
| Synthetic probe fail | 2+ regions failing | Critical | Incident response |

#### Overload

| Alert | Condition | Severity | Action |
|---|---|---|---|
| Java queue depth high | > threshold for 5m | Critical | Reject dynamic routes; inspect dependency |
| Java rejections high | > threshold | Warning/Critical | Determine if expected protection or outage |
| JVM GC pause high | p99 > threshold | Warning | Heap/allocation investigation |
| ClickHouse concurrency high | > 80% limit for 5m | Warning | Lower route concurrency; serve cached only |
| ClickHouse memory high | > 80% limit | Critical | Kill long queries; tighten settings |
| RocksDB compaction pressure | pending bytes rising 15m | Warning | Reduce writes/expensive reads |
| Disk latency high | p95 > threshold | Critical | Shed load; investigate host/disk |

#### Abuse/security

| Alert | Condition | Severity | Action |
|---|---|---|---|
| WAF blocks spike | > baseline x N | Info/Warning | Check if attack is mitigated |
| 429 ratio spike | > threshold | Warning | Confirm protection is working |
| Live connections spike | > threshold | Critical | Enable `live_feed_degraded` |
| Auth/API-key failures spike | > threshold | Warning | Investigate abuse |

### 14.4 Example PromQL sketches

Caddy p95 latency:

```promql
histogram_quantile(
  0.95,
  sum by (le, handler) (rate(caddy_http_request_duration_seconds_bucket[5m]))
)
```

Caddy 5xx ratio:

```promql
sum(rate(caddy_http_requests_total{code=~"5.."}[5m]))
/
sum(rate(caddy_http_requests_total[5m]))
```

Java p95 latency with Micrometer-style metrics:

```promql
histogram_quantile(
  0.95,
  sum by (le, uri, method) (rate(http_server_requests_seconds_bucket[5m]))
)
```

Java rejection rate:

```promql
sum by (route, reason) (rate(app_route_rejected_total[5m]))
```

Degraded mode state:

```promql
app_degraded_mode == 1
```

## 15. Load testing plan

Run these tests in staging and periodically in production-safe form.

| Scenario | Goal | Expected result |
|---|---|---|
| Warm-cache immutable reads | Confirm CDN hit performance | Origin stays near zero |
| Cold-cache immutable reads | Confirm origin can fill cache safely | Origin load bounded |
| Cache-busting attempt | Random query params on immutable routes | Requests rejected/redirected before origin |
| Search burst | High rate to `/api/search` | Rate limits and Java bulkheads work |
| Analytics heavy query | Max allowed query params | Cost estimator and ClickHouse limits work |
| Analytics too broad | Above allowed block/date/entity range | Rejected before ClickHouse |
| Live-feed connection surge | Many connects from test clients | Connection caps work |
| Slow consumer live feed | Clients read slowly | Slow clients dropped |
| Origin unavailable | Stop Java origin in staging | Edge serves stale where possible; dynamic returns controlled errors |
| ClickHouse slow/down | Disable or delay ClickHouse | Circuit breaker opens; cached/precomputed only |
| RocksDB compaction pressure | Controlled write/index load | Alerts fire before user impact |

Tools:

- `k6`, `wrk`, `hey`, `Locust`, or equivalent for HTTP tests.
- Synthetic probes from multiple regions.
- Provider dashboards and Prometheus/Grafana during tests.

Do not perform uncontrolled DDoS testing against public infrastructure. Use controlled load tests and provider-approved methods only.

## 16. Emergency runbooks

### 16.1 Cost spike / denial-of-wallet

Symptoms:

- Fly egress spike.
- Worker/DO usage spike.
- Origin bytes spike.
- Cache hit ratio drops.
- Unknown query strings increase.

Actions:

1. Enable `cache_only_mode` if spend is critical.
2. Enable `fly_egress_protection` if Fly egress is involved.
3. Inspect top cache-miss URLs and query parameters.
4. Add/enable WAF rule to reject unknown params on cacheable routes.
5. Tighten rate limits on `/api/search`, `/api/analytics/*`, `/live/*`, and `/api/export/*`.
6. Confirm immutable/static routes are still available from cache/R2/Hetzner.
7. Preserve logs and metrics for postmortem.

### 16.2 DDoS or L7 flood

Symptoms:

- Cloudflare WAF/DDoS events spike.
- High request rate from many IPs/ASNs.
- Caddy/Java sees elevated traffic if WAF is insufficient.

Actions:

1. Confirm public traffic is going through Cloudflare.
2. Enable stricter Cloudflare WAF/rate-limit profile.
3. Challenge suspicious traffic on dynamic routes.
4. Block or challenge obvious abusive ASNs/countries/user agents if business-safe.
5. Turn on `origin_protection_high`.
6. Turn on `cache_only_mode` if origin saturation occurs.
7. Keep immutable/static data available.

### 16.3 Cache miss storm

Symptoms:

- Cache hit ratio falls.
- Origin requests and bytes rise.
- Many unique URLs with small variations.

Actions:

1. Identify top miss patterns.
2. Reject unknown query parameters.
3. Normalize cache keys.
4. Redirect to canonical URLs.
5. Increase TTL for immutable routes.
6. Prewarm only the small set of critical hot objects if needed.

### 16.4 ClickHouse overload

Symptoms:

- Query duration, concurrency, memory, read rows/bytes spike.
- Java analytics routes slow or timeout.

Actions:

1. Enable `clickhouse_protection`.
2. Serve only cached/precomputed analytics.
3. Kill long-running abusive queries.
4. Lower app-level analytics concurrency.
5. Tighten per-user/API-key quotas.
6. Review `system.query_log` for templates causing load.
7. Add materialized views or precomputation for repeated expensive paths.

### 16.5 RocksDB pressure

Symptoms:

- Block cache hit ratio drops.
- Compaction pending bytes rises.
- Level-0 stalls occur.
- Disk iowait/latency increases.

Actions:

1. Shed expensive iterator-heavy routes.
2. Lower analytics/search concurrency.
3. Prefer precomputed snapshots over live RocksDB scans.
4. Reduce write/indexing pressure if possible.
5. Investigate recent deploys, data loads, compaction settings, and disk health.

### 16.6 Live-feed overload

Symptoms:

- Connection count spikes.
- Slow client count rises.
- Event lag increases.
- Memory or file descriptors rise.

Actions:

1. Enable `live_feed_degraded`.
2. Require auth for live-feed connects if not already required.
3. Lower max connections per IP/API key.
4. Drop slow consumers aggressively.
5. Reduce message frequency or coalesce updates.
6. Disable noncritical feeds first.

## 17. Implementation phases

### Phase 0: Inventory and emergency safety

- [ ] Inventory all public routes.
- [ ] Assign each route a cost class.
- [ ] Create Cloudflare `cache_only_mode` WAF switch.
- [ ] Create Cloudflare protection rules for analytics/search/live/export.
- [ ] Confirm all public DNS records are proxied through Cloudflare.
- [ ] Block direct origin access except Cloudflare/trusted networks.
- [ ] Configure Hetzner Robot traffic warnings.
- [ ] Create Fly egress and machine-count alerts.

### Phase 1: Cache and route redesign

- [ ] Move large immutable data to versioned URLs.
- [ ] Add long-lived immutable cache headers.
- [ ] Add small mutable manifests with stale support.
- [ ] Reject or canonicalize unknown query parameters.
- [ ] Move bulk immutable traffic away from Fly.
- [ ] Evaluate R2/static assets for high-volume immutable artifacts.

### Phase 2: Application guardrails

- [ ] Add Java route-level bulkheads.
- [ ] Add bounded executors and queues.
- [ ] Add per-route deadlines.
- [ ] Add API-key/user quotas.
- [ ] Add ClickHouse query templates and cost estimator.
- [ ] Add ClickHouse query limits and query cache policy.
- [ ] Export RocksDB statistics.

### Phase 3: Observability and testing

- [ ] Enable Caddy metrics and logs.
- [ ] Add Micrometer/OpenTelemetry to Java.
- [ ] Build Public Traffic Risk dashboard.
- [ ] Add cost, cache, latency, overload, and abuse alerts.
- [ ] Run warm-cache, cold-cache, cache-bust, analytics, and live-feed load tests.
- [ ] Run incident game days for cost spike, DDoS, ClickHouse overload, and origin outage.

## 18. Acceptance criteria

This initiative is complete when:

- [ ] Direct origin access fails from the public internet.
- [ ] Every public route has a cost class and owner.
- [ ] Immutable routes have long-lived cache headers and reject unknown query params.
- [ ] Immutable route cache hit ratio is consistently above the internal target, initially 95%+.
- [ ] Expensive analytics routes require auth or have explicit public limits.
- [ ] ClickHouse cannot be reached publicly and cannot run unbounded public queries.
- [ ] Java rejects overload with bounded queues and clear `429`/`503` responses.
- [ ] Fly is not serving bulk immutable traffic by default.
- [ ] Cost alerts exist for Fly egress, Cloudflare billable usage, Durable Objects, and Hetzner traffic.
- [ ] Operators can enable cache-only/degraded modes without deploying code.
- [ ] Dashboards answer: cache hit ratio, origin bytes, top miss URLs, route latency, Java saturation, RocksDB pressure, ClickHouse pressure, and projected spend.

## 19. Open questions

- Which routes must remain unauthenticated for product reasons?
- What is the monthly egress budget per provider?
- What are the p95/p99 latency targets by customer tier?
- Which analytics should be precomputed versus run live?
- What is the maximum acceptable staleness for dashboards and address/entity pages?
- Should large immutable artifacts live in R2, Workers Static Assets, Hetzner, or a mix?
- What is the expected normal traffic baseline by route class?
- Which Cloudflare plan features are available on the current account?
- Which Fly apps can be scaled to zero, and which must keep one machine warm?

## 20. Provider notes and references

Provider capabilities, billing language, and product names change. Re-check these links during each review cycle and before making financial assumptions.

- Cloudflare DDoS FAQ: https://developers.cloudflare.com/ddos-protection/frequently-asked-questions/
- Cloudflare WAF rate limiting rules: https://developers.cloudflare.com/waf/rate-limiting-rules/
- Cloudflare IP/origin protection guidance: https://developers.cloudflare.com/fundamentals/concepts/cloudflare-ip-addresses/
- Cloudflare Authenticated Origin Pulls: https://developers.cloudflare.com/ssl/origin-configuration/authenticated-origin-pull/
- Cloudflare Workers pricing: https://developers.cloudflare.com/workers/platform/pricing/
- Cloudflare R2 pricing: https://developers.cloudflare.com/r2/pricing/
- Fly.io cost management: https://fly.io/docs/about/cost-management/
- Fly.io metrics and alerting: https://fly.io/docs/monitoring/metrics/
- Fly.io concurrency limits: https://fly.io/docs/blueprints/setting-concurrency-limits/
- Hetzner Robot traffic docs: https://docs.hetzner.com/robot/general/traffic/
- Caddy metrics docs: https://caddyserver.com/docs/metrics
- ClickHouse quotas: https://clickhouse.com/docs/operations/quotas
- ClickHouse query cache: https://clickhouse.com/docs/operations/query-cache
- RocksDB statistics: https://github.com/facebook/rocksdb/wiki/Statistics

