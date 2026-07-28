---
type: Runbook
title: "Kalxas kill-switch incident runbook"
date: 2026-07-04
---

# Kalxas kill-switch incident runbook

**When to use this:** cost spike, abuse/DoS, ClickHouse overload, live-feed storm,
coordinator misuse, or a bad deploy that needs surgical degradation _without_ a
full redeploy. All commands are copy-pasteable.

**References:** [kalxas-ddos-cost-latency-protection-prd.md](../plan/kalxas-ddos-cost-latency-protection-prd.md) §5.5 ·
[kalxas-infra-hardening-blueprint.md](../plan/kalxas-infra-hardening-blueprint.md) §G ·
[2026-07-03-kalxas-platform-state-of-the-union.md](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)

---

## 1. Triage — where is the fire?

### 1.1 Is the Worker API surface the problem?

```bash
# Basic health — should always be 200
curl -s https://sentry.kalxas.com/v1/health
curl -s https://sentry.kalxas.com/v1/status   # includes git_sha + deployed_at

# Check current degrade-flag state (fail-safe: 200 JSON when absent)
wrangler kv key get --namespace-id f8e408b4018e4b059f811a60503fc0f5 flags \
  --env production 2>/dev/null || echo "(no flags set — normal mode)"
```

Symptoms:
- 5xx rate spike on `/v1/*` → likely ClickHouse or a bad Worker deploy
- 503 with `{"error":"service temporarily degraded"}` on *all* routes → a degrade
  flag is active
- `/v1/stream` 429 → E1 admission cap hit (MAX_CLIENTS=256 per network DO)

### 1.2 Is ClickHouse the problem?

SSH to Box A (`ssh root@88.99.31.83`) and run:

```sql
-- Recent slow queries (any over 5 s is suspicious)
clickhouse-client --query "
  SELECT query_duration_ms, read_rows, read_bytes, memory_usage,
         substring(query, 1, 80) AS q
  FROM system.query_log
  WHERE type = 'QueryFinish'
    AND event_time > now() - INTERVAL 10 MINUTE
  ORDER BY query_duration_ms DESC
  LIMIT 20
  FORMAT PrettyCompact"

-- Is ClickHouse under memory pressure? (max is ~37 GiB at 0.6×RAM ratio)
clickhouse-client --query "
  SELECT metric, value
  FROM system.metrics
  WHERE metric IN ('MemoryTracking','CurrentMemoryUsage','QueryCacheCacheHits')
  FORMAT PrettyCompact"

-- Any currently-running long queries?
clickhouse-client --query "
  SELECT elapsed, read_rows, memory_usage, substring(query,1,100) AS q
  FROM system.processes
  ORDER BY elapsed DESC
  FORMAT PrettyCompact"
```

Symptoms:
- `/v1/pools`, `/v1/dex/trades`, `/v1/cnt/tokens` are the top three heaviest
  routes (see [2026-07-04-sentry-api-query-cost-profile.md](../reports/2026-07-04-sentry-api-query-cost-profile.md)):
  - `/v1/pools`: 13.9M rows, ~5 GB read, 77 MB memory
  - `/v1/dex/trades`: 5.85M rows, ~2.5 GB read, 135 MB memory (highest mem)
  - `/v1/cnt/tokens`: 10.3M rows, ~2 GB read (no time column; cannot be windowed)
- A runaway `sentry_ro` query saturating CH memory → use `clickhouse_protection`
  degrade flag (kills all new uncached CH reads within ~60 s)

### 1.3 Is the Cloudflare analytics dashboard showing an abuse pattern?

Check: CF dashboard → `bean-sentry-api` Worker → Analytics → Requests (filter
by 5xx, path). Also check DO invocations (spike = /v1/stream flood). No CF
WAF/rate-limit rules are deployed today — the in-Worker degrade flags and CH
limits are the primary in-service levers. Deploying CF rules is owner-gated
(needs a scoped CF API token; see blueprint B1/B2).

### 1.4 Is the coordinator being abused?

```bash
# Coordinator health
curl -s https://coordinator.kalxas.com/v1/health

# Check that the AUTH_TOKEN gate is active (should return 401, not 503)
INVALID_AUTH_TOKEN=bad-token
curl -s -o /dev/null -w "%{http_code}" \
  -X POST https://coordinator.kalxas.com/v1/bodies/claim \
  -H "Authorization: Bearer ${INVALID_AUTH_TOKEN}" \
  -H "Content-Type: application/cbor" --data ""
# Expected: 401 (bearer wrong). 503 = token unset (fail-closed). 200 = BAD.
```

### 1.5 Is fly sentry ingesting events abnormally?

```bash
fly logs -a bean-sentry-preview --no-tail | tail -50
fly status -a bean-sentry-preview
```

---

## 2. Levers table

### Lever G1 — KV degrade flags (primary kill switch; no redeploy needed)

**Source:** `cloud/sentry-api-cf/src/degrade.ts` · `cloud/sentry-api-cf/wrangler.toml`
**KV namespace id:** `f8e408b4018e4b059f811a60503fc0f5` · **KV key:** `flags`
**Propagation:** ≤60 s (cacheTtl=60 in `readDegradeFlags`). **Fail-safe:** KV
error or absent key → all flags false → normal serving. Cache hits are always
served regardless of degrade state. `/v1/health` and `/v1/status` are never
degraded.

#### Flag reference

| Flag key | What it 503s | Leaves alone |
|---|---|---|
| `cache_only_mode` | ALL uncached dynamic routes incl. `/v1/block-contents` + `/v1/tx-detail` | cache hits, `/v1/health`, `/v1/status` |
| `analytics_degraded` | Uncached ClickHouse-backed analytics (`/v1/networks`, `/v1/sensors`, `/v1/forks`, `/v1/pools`, `/v1/dex/*`, `/v1/cnt/*`, etc.) | R2-backed body routes (`/v1/block-contents`, `/v1/tx-detail`), cache hits, health/status |
| `clickhouse_protection` | Same as `analytics_degraded` (identical code path in `degradeRejects`) | Same exclusions |
| `live_feed_degraded` | NEW `/v1/stream` connects (SSE + WS). Checked at connect; existing clients keep streaming. | All REST routes, health/status |

Multiple flags may be combined in one JSON document.

#### Commands

All commands run from `cloud/sentry-api-cf/` in the nix dev shell
(`nix develop -c bash`). The `--namespace-id` form works from any directory.

```bash
# ── flip a single flag (replace the doc atomically) ──────────────────────────

# Broadest kill: serve only what is already in the edge cache
wrangler kv key put --namespace-id f8e408b4018e4b059f811a60503fc0f5 \
  flags '{"cache_only_mode":true}'

# Kill only ClickHouse reads (R2 body routes keep serving)
wrangler kv key put --namespace-id f8e408b4018e4b059f811a60503fc0f5 \
  flags '{"clickhouse_protection":true}'

# Stop new /v1/stream connections
wrangler kv key put --namespace-id f8e408b4018e4b059f811a60503fc0f5 \
  flags '{"live_feed_degraded":true}'

# Multiple flags together
wrangler kv key put --namespace-id f8e408b4018e4b059f811a60503fc0f5 \
  flags '{"cache_only_mode":true,"live_feed_degraded":true}'

# ── confirm ───────────────────────────────────────────────────────────────────
wrangler kv key get --namespace-id f8e408b4018e4b059f811a60503fc0f5 flags
# After ≤60 s, the affected route should return HTTP 503 with Retry-After: 30
curl -s -o /dev/null -w "%{http_code}" \
  "https://sentry.kalxas.com/v1/networks?network=preview"
# Expected 503 under cache_only_mode or clickhouse_protection (if not cached)
# Health must still be 200:
curl -s https://sentry.kalxas.com/v1/health

# ── revert (restore normal serving) ──────────────────────────────────────────
wrangler kv key delete --namespace-id f8e408b4018e4b059f811a60503fc0f5 flags
# Wait ≤60 s for the cache TTL to expire, then verify:
curl -s -o /dev/null -w "%{http_code}" \
  "https://sentry.kalxas.com/v1/networks?network=preview"
# Expected 200
```

Via the Cloudflare dashboard: Workers & Pages → KV → namespace
`f8e408b4018e4b059f811a60503fc0f5` → edit/delete the `flags` key.

---

### Lever C1 — ClickHouse sentry_readonly profile ceilings

**Source:** `~/Projects/zw3rk/infra/ops/modules/clickhouse-ro.nix` (external infra
repo; the `sentry_readonly` CH settings profile). **Deployed via:** `colmena apply
--on intelligence` from the infra repo.

**Deployed state (C1 landed 2026-07-04):** `readonly=1`, `max_result_rows=1000000`,
`max_execution_time=30 s`, PLUS the C1 ceilings — `max_rows_to_read=20M`,
`max_bytes_to_read=6GB`, `max_memory_usage=256MB`, `max_result_bytes=50MB` — so a
runaway `sentry_ro` scan is already rejected (verified: the observatory panels still
200). For a DEEPER emergency tighten (post-C3 toward 5M rows / 500 MB, or during an
active cost spike), set them directly in ClickHouse (no NixOS/colmena needed):

#### Emergency tighten (direct SQL — immediate, survives until CH restart)

```bash
ssh root@88.99.31.83 clickhouse-client --query "
  CREATE SETTINGS PROFILE IF NOT EXISTS sentry_readonly SETTINGS
    max_rows_to_read   = 20000000   READONLY,
    max_bytes_to_read  = 6000000000 READONLY,
    max_memory_usage   = 256000000  READONLY,
    max_result_bytes   = 50000000   READONLY,
    max_execution_time = 10         READONLY;
  ALTER USER sentry_ro SETTINGS PROFILE 'sentry_readonly';"
```

Values are sized above the measured panel maxima so the observatory keeps working
while still rejecting a runaway scan (source:
[2026-07-04-sentry-api-query-cost-profile.md](../reports/2026-07-04-sentry-api-query-cost-profile.md)).

#### Kill a specific runaway query immediately

```bash
ssh root@88.99.31.83 clickhouse-client --query "
  -- find the query_id
  SELECT query_id, elapsed, read_rows, substring(query,1,80) FROM system.processes
  FORMAT PrettyCompact"

# Then kill it:
ssh root@88.99.31.83 clickhouse-client --query \
  "KILL QUERY WHERE query_id = '<id>'"
```

#### Durable fix via colmena (persists across CH restarts)

Edit `~/Projects/zw3rk/infra/ops/modules/clickhouse-ro.nix` to add the four
limits to the `sentry_readonly` profile, commit the infra branch, then:

```bash
cd ~/Projects/zw3rk/infra/ops
colmena apply dry-activate --on intelligence   # verify blast radius first
colmena apply switch --on intelligence
# Probe that /v1/networks still 200s (the limits must be above the legit panel max):
curl -s -o /dev/null -w "%{http_code}" \
  "https://sentry.kalxas.com/v1/networks?network=preview"
```

**Revert:** edit the profile back to the previous values + `colmena apply switch`.

---

### Lever E1 — /v1/stream admission control

**Source:** `cloud/sentry-api-cf/src/chain-hub-do.ts` line 38 — `const MAX_CLIENTS = 256`
**Scope:** per ChainHubDO instance (one DO per network). New connects beyond the
cap get HTTP 429 with `{"error":"stream at capacity","retry_after":30}` and
`Retry-After: 30`. Existing clients are never dropped.

#### Lower the cap (requires a Worker redeploy)

1. Edit `cloud/sentry-api-cf/src/chain-hub-do.ts`: change `MAX_CLIENTS = 256` to
   a lower value (e.g. `32` to shed a flood while investigation continues).
2. Deploy:
   ```bash
   cd cloud/sentry-api-cf
   npx wrangler deploy
   ```
3. Verify: a 429 appears on `/v1/stream?network=preview` when the new limit is
   reached. The Cloudflare dashboard → DO analytics shows active instances.
4. Revert: restore `MAX_CLIENTS = 256` and redeploy.

**NOTE:** The `live_feed_degraded` degrade flag (G1) is faster than a redeploy —
use it first to stop new stream connects immediately, then investigate.

---

### Lever D1/D2 — Coordinator fail-closed + size/count bounds

**Source:** `cloud/coordinator-cf/src/worker.ts` — `authGate(env)` function
**Status:** DEPLOYED. When `AUTH_TOKEN` is unset, every non-health route returns
503 "coordinator not configured". The claim/bloom/PUT routes also bearer-check
the token; a wrong bearer → 401.

**D2 bounds (also deployed):**
- PUT body: max 512 KiB (`MAX_BODY_BYTES = 524288`); excess → 413
- Claim request: max 64 KiB (`MAX_CLAIM_BYTES = 65536`); excess → 413
- Claim item count: max 256 (`MAX_CLAIM_ITEMS`); excess → 400

#### Hard-stop body ingestion (token rotation)

If the coordinator is being abused (R2 fill, bloom manipulation, or a valid
token is compromised):

```bash
# OPTION A: delete the token → every claim/bloom/PUT → 503 immediately
#   (no redeploy; sentries fail-open: their spool holds bodies locally)
wrangler secret delete AUTH_TOKEN --name bean-sentry-coordinator

# Confirm: claim attempt → 503 "coordinator not configured"
UNSET_AUTH_TOKEN_PROBE=any-token
curl -s -o /dev/null -w "%{http_code}" \
  -X POST https://coordinator.kalxas.com/v1/bodies/claim \
  -H "Authorization: Bearer ${UNSET_AUTH_TOKEN_PROBE}" --data ""
# Expected: 503

# OPTION B: rotate to a new token (restores service with a new secret)
wrangler secret put AUTH_TOKEN --name bean-sentry-coordinator
# <enter the new token when prompted>
# Then update the same token on the fly sentry fleet:
fly secrets set SENTRY_COORDINATOR_TOKEN="<new-token>" -a bean-sentry-preview
# Redeploy the fly app so sentries pick up the new token:
fly deploy -a bean-sentry-preview
```

**Revert Option A:** set a new token via Option B.

---

### Lever (ops) — Origin protection and edge rules

**Status: NOT YET DEPLOYED.** CF WAF/rate-limit rules (blueprint B1, B2, A4x)
are operator-gated — they require a scoped Cloudflare API token and are not
in the Worker code. Today's primary levers are:
- **G1 degrade flags** (in-Worker, immediate, no CF account access needed)
- **C1 ClickHouse limits** (infra colmena, or emergency SQL)

Until B1/B2 land, sustained request-rate abuse against `/v1/*` can only be
mitigated by the degrade flags (serve nothing uncached) or by rotating the
ClickHouse password (`CLICKHOUSE_PASSWORD` wrangler secret), which takes the
whole analytics API offline. The `/v1/bodies/*` R2 reads are origin-protected
by Cloudflare's edge cache (`max-age=31536000, immutable`) and are unaffected
by degrade flags unless `cache_only_mode` is set.

Refer to blueprint workstreams A/B for the permanent fix:
[kalxas-infra-hardening-blueprint.md](../plan/kalxas-infra-hardening-blueprint.md).

---

### Lever (fleet) — Box A pipeline services and fly sentry

#### Stop a runaway Box A service (forktracker, enricher, ingest)

```bash
# Immediate (survives until next colmena apply):
ssh root@88.99.31.83 systemctl stop bean-sentry-forktracker
ssh root@88.99.31.83 systemctl stop bean-sentry-enricher
# (stopping ingest = sentries spool locally — no data loss if spool stays intact)
ssh root@88.99.31.83 systemctl stop bean-sentry-ingest

# Durable (survives colmena apply — the #51/#52 pattern):
# In ~/Projects/zw3rk/infra/ops/hosts/x86_64-intelligence.nix:
#   systemd.services.bean-sentry-forktracker.wantedBy = lib.mkForce [];
# Then: colmena apply switch --on intelligence
```

**HARD CONSTRAINT (active as of 2026-07-04):** `sentry-forktracker` is already
intentionally stopped (`wantedBy = lib.mkForce []` in infra commit `07e2652`).
Do NOT start it until task #52 (bounded forktracker replay) is complete.

#### Per-table ClickHouse resilience

Each sentry table has a TTL / is independently loaded. A single table growing
uncontrolled (as `sentry.fork_branch` did at ~260 GB) does not cascade to other
tables. To truncate an out-of-control table:

```bash
ssh root@88.99.31.83 <<'EOF'
# Only for a deliberate large-table drop — set the bypass flag first:
touch /var/lib/clickhouse/flags/force_drop_table
clickhouse-client --query "TRUNCATE TABLE sentry.fork_branch"
rm /var/lib/clickhouse/flags/force_drop_table
EOF
```

#### Stop all fly sentries (capture blackout)

This stops all mempool/block observation globally. Data already in R2 is
unaffected; the ClickHouse event log keeps serving historical queries. Sentries
spool locally if ingest is still up when they restart.

```bash
# Spin down all instances in all regions:
fly scale count 0 --region ams,fra,iad,sjc,sin,nrt,gru,syd,bog,lax,ord,sea \
  -a bean-sentry-preview
# Verify:
fly status -a bean-sentry-preview   # should show 0 running

# Restore (12 regions, 1 VM each):
fly scale count 1 --region ams,fra,iad,sjc,sin,nrt,gru,syd,bog,lax,ord,sea \
  -a bean-sentry-preview
```

---

## 3. Break-glass hard-stops

Ordered from surgical to nuclear.

| # | Surface on fire | Hard-stop command | Effect | Revert |
|---|---|---|---|---|
| 1 | ClickHouse overload from analytics | `wrangler kv key put --namespace-id f8e408b4018e4b059f811a60503fc0f5 flags '{"clickhouse_protection":true}'` | All uncached CH analytics → 503; R2 body routes and cache hits keep serving | `wrangler kv key delete ...` |
| 2 | Live-feed SSE/WS flood | Same KV put with `{"live_feed_degraded":true}` | New `/v1/stream` connects → 503; existing clients unaffected | delete flags key |
| 3 | Everything dynamic on fire | Same KV put with `{"cache_only_mode":true}` | ALL uncached dynamic routes → 503; cache hits still served | delete flags key |
| 4 | Coordinator R2 abuse | `wrangler secret delete AUTH_TOKEN --name bean-sentry-coordinator` | Claim/bloom/PUT → 503; public GET `/v1/bodies` unaffected (no auth) | `wrangler secret put AUTH_TOKEN` + fly secrets + redeploy |
| 5 | Box A ClickHouse runaway query | `ssh root@88.99.31.83 clickhouse-client --query "KILL QUERY WHERE query_id='<id>'"` | Terminates the specific query | N/A |
| 6 | Box A pipeline disk/memory crisis | `ssh root@88.99.31.83 systemctl stop bean-sentry-forktracker` (or enricher/ingest) | Stops the specific service; sentries spool; analytics degrade gracefully | `systemctl start <service>` |
| 7 | Entire sentry fleet misbehaving | `fly scale count 0 --region ... -a bean-sentry-preview` | Zero capture VMs; observation stops; analytics still serve from CH | `fly scale count 1 --region ...` |
| 8 | Worker analytics completely offline | `wrangler secret delete CLICKHOUSE_PASSWORD --name bean-sentry-api` | All ClickHouse queries → 500/timeout; R2 routes unaffected | `wrangler secret put CLICKHOUSE_PASSWORD` |

---

## 4. Known gaps (not yet wired)

The following controls are documented in the PRD and blueprint but are **not
yet deployed** — an operator cannot trigger them via the levers above:

- **CF WAF/rate-limit rules (B1/B2):** No per-IP rate limits on `/v1/*`, `/mcp`,
  or Box B APIs. Requires a scoped CF API token (owner-gated). Until deployed,
  a sustained request flood can only be stopped with G1 degrade flags (serves
  nothing) or by taking CH offline (lever 8 above). Blueprint tasks: B1, B2.

- **Cloudflare origin lockdown (A1 done; A4 pending):** Box A `/clickhouse` is now
  CF-egress-IP-only (A1 landed 2026-07-04 — a direct non-CF probe gets 403). Still
  open: Box A port 443 (the ingest path) and Box B port 443 are reachable directly
  from the internet, bypassing CF — a direct-origin attack there still bypasses
  CF-level protections and the G1 flags. Blueprint tasks: A4 (a/c/d) for Box B.

- **ClickHouse `max_*` server-side limits (C1 done):** C1 landed 2026-07-04 — the
  `sentry_readonly` profile now caps rows (20M) / bytes (6 GB) / memory (256 MB), so
  a runaway `sentry_ro` scan is rejected, and `/clickhouse` is A1-locked to CF egress.
  For a deeper tighten during a cost spike, use the emergency SQL in lever C1 above.

- **`analytics_degraded` flag is a synonym of `clickhouse_protection`** in the
  current code (`degrade.ts:62`). Both test `flags.analytics_degraded ||
  flags.clickhouse_protection`. There is no separate "analytics only" vs
  "ClickHouse" granularity today — both flags have identical effect.
