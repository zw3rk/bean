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
  sh -c 'cd cloud/sentry-api-cf && wrangler deploy --dry-run --outdir /tmp/_b'   # bundles w/ the DO
```

The smoke (`test/stream-smoke.sh`) drives the **real** Worker+DO in the local workers runtime, so it
catches transport regressions before they reach production. It works without ClickHouse (resilient
empty `init`); the only thing it can't prove is *live data* — that's the post-deploy check.

## Deploy steps

### D1 — the Worker (done 2026-06-24, version `1c71f19a`)

```bash
nix develop -c make sentry-api-cf-deploy   # wrangler deploy → bean-sentry-api
```

First deploy applies the DO `v1` migration (`new_sqlite_classes = ["ChainHubDO"]` — the SQLite-backed
class that supports WebSocket Hibernation). Existing secrets persist (`CLICKHOUSE_PASSWORD` is already
set; the REST API used it). The custom domains `sentry.kalxas.com` + `sentry-api.kalxas.com` and the
reject-alert cron are unchanged. The deploy **replaces the old polling SPA** with the streaming one.

**Optional secret** (only for the B-v3 push, D4): `wrangler secret put STREAM_INGEST_TOKEN`. When
unset the push endpoint is closed (every push → 401); the hub's 2 s poll still drives the stream.

### D2 — the forktracker (Box A; for the fork strands)

The spine renders from `sentry.block_header_seen` (already flowing), but the **fork strands +
winner/loser roles + the reorg view** read `sentry.fork_branch` / `fork_events`, which only the
**forktracker** populates — *built but not deployed* (deploy-doc Phase 2). Until it runs, the chain
shows the spine only (all blocks "undecided", `settle_depth` falls back to 12) and the
forks/fork-tree/double-spends panels are empty. Deploy `sentry-forktracker` on Box A
([bean-sentry-deploy.md](../plan/bean-sentry-deploy.md) Phase 2).

### D3 — near-real-time freshness (Box A; for liveness)

Events land via a **2-min `load.sh` batch** today, so the streamed chain steps forward in ~2-min
bursts even though the hub polls every 2 s. Set `clickhouse.url` (+ db/table/user/password) in the
Box A `sentry-ingest` config so the existing **`ClickHouseSink`** (#19) streams events into ClickHouse
within seconds; then the chain feels live. NixOS module change + redeploy the ingest.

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
`/v1/*` fetches** (polling is gone). Once D2 is up, a fork shows strands above/below + the
track-switch reorg animation. **Verified at D1:** 59 spine blocks, SSE `init` (~23 KB layout), WS
`init` (58 blocks), SPA `setInterval` count 0.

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
