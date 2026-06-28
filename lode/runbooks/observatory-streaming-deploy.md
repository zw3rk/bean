---
type: Runbook
title: "Runbook — observatory streaming chain view (deploy + verify the SSE/WS hub)"
---

# Observatory streaming deploy

Stand up the live-chain streaming observatory: the Cloudflare Worker + `ChainHubDO`
([ADR-0026](../decisions/0026-observatory-streaming-transport.md)) that streams the chain spine + the
aggregate panels over **one SSE/WS connection** instead of polling. Design:
[lode/plan/bean-sentry-live-chain-view.md](../plan/bean-sentry-live-chain-view.md). The whole client
+ hub lives in `cloud/sentry-api-cf/`.

## Topology

```
browser ── EventSource / WebSocket  ──►  CF Worker (bean-sentry-api)  ──►  ChainHubDO[network]
   sentry.kalxas.com (SPA)                sentry-api.kalxas.com            (per-network hub)
                                                                              │ polls every 2s
                                          ┌── ingest PUSH (B-v3, optional) ──►│ (or is pushed to)
                                          │   POST /v1/stream/ingest          ▼
sentry-ingest (Box A) ────────────────────┘                          ClickHouse (caddy, sentry_ro)
```

The hub reaches ClickHouse via the **same caddy/`sentry_ro`** path as the REST API, so Box A stays
off the public net (the locked hosting decision).

## Pre-deploy gate (all green before any deploy)

```bash
nix develop -c make sentry-api-cf-test    # 70 unit tests (model, sql, hub, render, stream, panels)
nix develop -c make sentry-api-cf-smoke   # live miniflare: SSE init · push→update · auth 401 · WS init
nix develop --accept-flake-config .#coordinator-cf -c \
  bash scripts/sentry-api-cf-deploy.sh --dry-run --outdir /tmp/_b   # bundles w/ the DO
```

The smoke (`test/stream-smoke.sh`) drives the **real** Worker+DO in the local workers runtime, so it
catches transport regressions before they reach production. It works without ClickHouse (resilient
empty `init`); the only thing it can't prove is *live data* — that's the post-deploy check.

## Deploy steps

### D1 — the Worker (done 2026-06-24, version `1c71f19a`)

```bash
nix develop -c make sentry-api-cf-deploy   # wrangler deploy → bean-sentry-api
```

The deploy target runs `scripts/sentry-api-cf-deploy.sh`, which passes public status metadata to
Wrangler as deploy vars: `WORKER_VERSION`, `WORKER_GIT_SHA`, `WORKER_DEPLOYED_AT`, and
`WORKER_BUILD_ID`. Operators may override any of those environment variables, but the default uses the
current git SHA plus a UTC deploy timestamp. Post-deploy evidence should reject `/v1/status` responses
with `version_source=default` or empty git/deploy/build fields.

First deploy applies the DO `v1` migration (`new_sqlite_classes = ["ChainHubDO"]` — the SQLite-backed
class that supports WebSocket Hibernation). Existing secrets persist (`CLICKHOUSE_PASSWORD` is already
set; the REST API used it). The custom domains `sentry.kalxas.com` + `sentry-api.kalxas.com` and the
reject-alert cron are unchanged. The deploy **replaces the old polling SPA** with the streaming one.

**Optional secret** (only for the B-v3 push, D4): `wrangler secret put STREAM_INGEST_TOKEN`. When
unset the push endpoint is closed (every push → 401); the hub's 2 s poll still drives the stream.

### D2 — the forktracker (Box A) — ✅ already deployed (verified 2026-06-24)

The fork strands + winner/loser roles read `sentry.fork_branch` / `fork_events`, populated by the
**forktracker** — which the `sentry-ingest.nix` module *already defines and runs* (`sentry-forktracker.service`
`active/enabled`). Verified: `fork_branch` has 148,898 rows (34,610 preview), and the live
`/v1/chain?network=preview` surfaces **200 forks** in the window. (The deploy-doc "built but not
deployed" line was stale — the module was ahead of the doc.) `settle_depth` stays at the 12 fallback
because the fork_events carry no `settle_depth`-named rows yet; harmless.

### D3 — near-real-time freshness (Box A) — ✅ already working (verified 2026-06-24)

The ingest's `ClickHouseSink` (#19) streams each batch into ClickHouse — the module's launcher already
sets `clickhouse.url=http://127.0.0.1:8123`, the running ingest logs `clickhouse=on` (since Jun 23),
and the live jar contains `ClickHouseSink` (confirm with `jar tf …`, NOT `unzip` — the host has no
`unzip`, so an `unzip` check falsely reports 0). Verified real-time: event freshness stays **~2 s**
across a 30 s gap (a 2-min batch would grow to ~32 s). The 2-min `ch-load` timer remains a backstop.

> **Lesson:** the `ClickHouseSink` *bundle refresh* is **not** needed — the running bundle already has
> it. Before swapping the production ingest bundle, check `journalctl -u sentry-ingest | grep clickhouse=`
> and the freshness delta; do not trust an `unzip` class check on the host (no `unzip` installed).

### D4 — ingest→hub push (optional, sub-second, poll-free)

`ChainHubPushSink` (sentry-ingest) POSTs each `block_header_seen` to `…/v1/stream/ingest` in parallel
with the ClickHouse write — set `chainhub.url` + `chainhub.token` in the ingest config (the token must
equal the Worker's `STREAM_INGEST_TOKEN`). The push carries `sensors=1` for latency (the block appears
on the spine immediately); the hub's poll reconciles the true aggregate within its interval.

## Post-deploy verification (live)

```bash
curl -sf https://sentry-api.kalxas.com/v1/health                              # {"status":"ok"}
curl -sf "https://sentry-api.kalxas.com/v1/chain?network=preview" \           # the spine: real blocks
  | tr ',' '\n' | grep -c '"block_hash"'                                       #   → N>0 (e.g. 59)
timeout 3 curl -Ns "https://sentry-api.kalxas.com/v1/stream?network=preview" \ # SSE: an `init` frame
  | grep -aoE '^event: [a-z]+' | sort -u                                       #   → event: init
# WebSocket (Node 24 global WebSocket):
node -e 'const w=new WebSocket("wss://sentry-api.kalxas.com/v1/stream?network=preview");
  w.onmessage=e=>{console.log("WS",JSON.parse(e.data).event);w.close();process.exit(0)};
  setTimeout(()=>process.exit(1),8000)'                                        #   → WS init
```

In a browser at `https://sentry.kalxas.com`: the **live chain** panel renders the spine with new
blocks entering on the right; DevTools → Network shows **one EventSource** and **zero repeated
`/v1/*` fetches** (polling is gone). A fork shows strands above/below + the track-switch reorg
animation (D2 is live → fork data flows). **Verified 2026-06-24:** 59–63 spine blocks, **200 forks**
in the window, SSE `init` (~23 KB layout), WS `init` (58 blocks), SPA `setInterval` 0, events
real-time (~2 s). The full stack — D1 (Worker) + D2 (forktracker) + D3 (real-time ingest) — is live.

## Rollback

The REST routes are behaviour-identical to the pre-streaming Worker, so a bad SPA/stream is a clean
revert: `wrangler rollback` (to the prior version id) or redeploy the previous commit
(`make sentry-api-cf-deploy` from it). The DO migration is additive (no existing DO data to lose).

## Watch list

- **DO ClickHouse reachability** — the hub uses the same `sentry_ro` creds as the REST API; if the
  REST panels work, the stream's data path does too. A blip yields an empty `init` (resilient), not an
  error.
- **Per-network DO** — one DO id per network; the SPA is fixed to `preview` today (a selector is a
  later nicety). Each network is a separate hub + separate spine.
- **Cost** — the alarm lapses at zero clients (zero cost unwatched); one ClickHouse poll per network
  regardless of viewer count. WS at scale uses Hibernation (idle sockets don't keep the DO loaded).
```
