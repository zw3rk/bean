---
type: Report
title: "Kalxas intelligence platform — state of the union (components, deployment, security, cost/DoW posture)"
date: 2026-07-03
---

# Kalxas intelligence platform — state of the union

**Date:** 2026-07-03 · **Author:** ops/infra review (6-agent code-grounded pass) · **Revision:** branch `cardanoscan-compat-surface` @ `575715e69` (master `f459856bd`).

**Scope.** The **Kalxas intelligence platform** only — the sentry capture fleet, the body-capture
coordinator, the central ingest → ClickHouse pipeline, the `bean-index` indexers, and the public API +
observatory. The **block-producing node and the relay fan-out swarm are explicitly out of scope**
(different owner) — the **sentries are in scope** (they are *not* managed by the block-production team).
Every non-obvious claim is cited to `file:line`. The control-framework this is scored against is
[kalxas-ddos-cost-latency-protection-prd.md](../plan/kalxas-ddos-cost-latency-protection-prd.md)
(imported 2026-07-03).

Companion / source documents this reconciles and supersedes-in-part: the older
[bean-sentry-intelligence-platform.md](../plan/bean-sentry-intelligence-platform.md) (marked "partially
superseded"), [bean-sentry-central-deploy.md](../runbooks/bean-sentry-central-deploy.md) (one-box design,
superseded by the two-box reality), and the authoritative
[bean-sentry-deploy.md](../plan/bean-sentry-deploy.md) +
[bean-sentry-indexer-box.md](../runbooks/bean-sentry-indexer-box.md). Prior security work:
[2026-06-25-kalxas-sentry-web-security-audit.md](2026-06-25-kalxas-sentry-web-security-audit.md) (KSW-01…14),
[2026-07-03-relay-sentry-code-security-audit.md](2026-07-03-relay-sentry-code-security-audit.md) (SEN/RLY/COORD/INFRA).

---

## 0. Executive summary

Kalxas is a **read-only Cardano network-and-market intelligence product** built on the cardano-bean
codebase. It captures mempool + block diffusion from many network vantage points (the sentries), dedups
raw bodies into R2, folds observations into ClickHouse, enriches with a first-party historical indexer
(`bean-index`), and serves it all through a Cloudflare Worker as a public observatory + REST API + MCP
endpoint. It is deliberately non-custodial: no keys, no trading, no tx construction
([kalxas-taptools-plus-roadmap.md](../plan/kalxas-taptools-plus-roadmap.md) §"Non-negotiable boundaries").

**The data plane is genuinely good.** ClickHouse is off the public internet (loopback + private VLAN
only); the one public-API write path fails closed; raw bodies are content-addressed and hard-cached;
SQL is injection-guarded by anchored regexes applied inside the query builders; read/write DB users are
separated in code; the 256 MB edge VMs are memory-governed and stable. Several controls **exceed** the
imported PRD's baseline.

> **2026-07-05 source refresh:** this report is a pre-hardening snapshot. Later source/tests fixed
> coordinator fail-closed auth and request bounds, stream admission, cache-key param rejects, pair
> self-guards, sanitized errors, coordinator fetch timeouts, scoped write CORS, XSS/CSP, KV degrade flags,
> and tokens-off-argv. The remaining code integrity gap is D3 beyond the enricher: no `hash_verified`
> propagation to ClickHouse/public API and no coordinator verify-on-write.

**At snapshot time, the perimeter and cost-control plane was effectively greenfield, and that was the headline risk.**
There is no origin lockdown (the two Hetzner boxes answer `:80/:443` — and `:9100` node-exporter — to
the whole internet), no WAF, no rate-limiting anywhere in code or edge config, no API quotas, and **zero
of the six operator kill switches** the PRD requires. A public, unauthenticated *expensive-analytics*
surface (the Worker `/v1/*` + `/mcp`, plus Box B's `*.idx.kalxas.com` Kupo/Ogmios) is the concrete
denial-of-wallet exposure. On security, no new committed secret and no new active SQL injection were
found. The then-current **coordinator fail-open auth + unverified content-address** pair and XSS/CSP gap
are partly superseded by later hardening: fail-open auth and XSS/CSP are fixed; content-address
verification remains partial as described in the 2026-07-05 note above.

**The five highest-leverage fixes are all config-only, no app deploy:** (1) firewall the Hetzner origins
to Cloudflare IP ranges + bind node-exporter to the VLAN; (2) Cloudflare rate-limit rules on `/mcp` and
the heavy `/v1` routes; (3) a Cloudflare cache-key-on-path rule for the immutable body routes; (4) the
four missing `max_*` limits + a real quota on the `sentry_ro` ClickHouse user; (5) Caddy
`request_body`/timeout guards in front of the Box B indexer APIs. The two must-fix *code* items are the
coordinator fail-closed auth + content-address verification, and finishing the observatory HTML escaping
+ a CSP.

---

## 1. What Kalxas is and what it offers

Two intelligence surfaces on one product, plus an agent interface:

**A. Network / consensus observatory** (`sentry.kalxas.com`). Live per-network chain spine with forks
rendered as strands; click-through block and transaction detail decoded from raw CBOR; block-propagation
diffusion percentiles (p50/p90/p99); quarantined + deep dry-run validator verdicts; observed-unconfirmed
mempool; double-spend tallies (fork-contention vs adversarial); a sensor world-map. This is the
"pooltool.io / mempool.space for Cardano intelligence" surface — the differentiator is capturing where a
transaction (including adversarial ones) *first entered* the relay mesh and how it diffused.

**B. Market intelligence (TapTools-plus)** — DEX + CNT analytics: pool state/reserves/fees, pairs,
7-day volume, recent swaps, OHLC candles, top tokens by holders/supply, order-book fills. Implemented
DEX decoders today: Minswap V1/V2, SundaeSwap V3, WingRiders V2 (`rest.ts:39-45` `DEX_COVERAGE`), with a
broader pending-order overlay (Muesli/Genius/Spectrum/Splash variants) staged ahead of public rows. The
ambition ([kalxas-taptools-plus-roadmap.md](../plan/kalxas-taptools-plus-roadmap.md)) is a full read-only
token/DEX/NFT/wallet-profiler product with row-level provenance and confidence labels.

**C. Agent / programmatic access** — a read-only **MCP** endpoint at `/mcp` (`sentry-api.kalxas.com/mcp`,
`sentry.kalxas.com/mcp`) exposing ~20 tools, 4 resources, 4 prompts over the same validated REST
dispatcher ([2026-07-01-kalxas-mcp-endpoint.md](2026-07-01-kalxas-mcp-endpoint.md)); Box B additionally
serves **Kupo / Ogmios / UtxoRPC / a Cardanoscan-compatible REST** surface per network.

**PRD-stage extensions (not built):** Telegram intelligence bot + Stars monetization
([kalxas-telegram-intelligence-bot-prd.md](../plan/kalxas-telegram-intelligence-bot-prd.md)), tokenized
access passes ([kalxas-tokenized-access-passes-prd.md](../plan/kalxas-tokenized-access-passes-prd.md)),
event-agent platform ([kalxas-event-agent-platform-prd.md](../plan/kalxas-event-agent-platform-prd.md)),
and an R analytics client (`kalxr`).

### Domains

| Domain | Fronted by | Role |
|---|---|---|
| `sentry.kalxas.com` | Cloudflare Worker | observatory SPA (assets) + REST API + `/mcp` (same origin) |
| `sentry-api.kalxas.com` | Cloudflare Worker | API alias (same worker); the SPA's hardcoded `API` base + WS endpoint |
| `coordinator.kalxas.com` | Cloudflare Worker | body dedup + R2 write broker; public `GET /v1/bodies/…` |
| `intel.kalxas.com` | Caddy on Box A | event ingest (`/` → `:8666`) **and** ClickHouse read proxy (`/clickhouse/*` → `:8123`, `sentry_ro`) |
| `ingest.kalxas.com` | — (A record) | canonical A-record for Box A (`88.99.31.83`); `intel` CNAMEs here |
| `idx.kalxas.com` | — (A record) / SSH | Box B base host (`159.69.57.53`) |
| `{preview,preprod,mainnet}.idx.kalxas.com` | Caddy on Box B | per-network Kupo / Ogmios / UtxoRPC / Rich / Cardanoscan |
| `*.kalxas.rest` (`{net}.kalxas.rest`) | Caddy on Box B | public Cardanoscan-compat `/api/v1` REST (DNS **not yet created** — gated) |

---

## 2. Components & repository layout

The intelligence platform is **not** in the CLAUDE.md module list (doc drift, §9). It is:

**9 `sentry-*` Gradle modules** (package `com.zw3rk.bean.sentry.*`): `sentry-event`,
`sentry-spool`, `sentry-protocol`, `sentry-agent`, `sentry-ingest`, `sentry-enricher`,
`sentry-forktracker`, `sentry-validator`, `sentry-coordinator` (a Cloudflare-free JDK twin of the
coordinator). Plus **`bean-index`** (523 Java files, ADR-0011) — the historical indexer.

**Cloud deployments** under `cloud/`: `sentry-fly` (the fly.io edge app), `coordinator-cf` +
`sentry-api-cf` (two Cloudflare Workers). (`relay-fly` is the out-of-scope relay swarm.)

**External infra repo** (ground truth for the boxes): `~/Projects/zw3rk/infra/ops` — the NixOS host
definitions, Caddy, ClickHouse config, firewall, systemd units, and agenix secrets for Box A/B, deployed
with **colmena**. The cardano-bean repo holds the ClickHouse *schema*, the Workers, the fly config, and
the deploy scripts — **not** the box system config.

---

## 3. Deployment topology

### 3.1 Box inventory

| Host / role | Public IP | VLAN IP | Provider | Effective specs | Runs |
|---|---|---|---|---|---|
| **Box A** `intelligence` (= `ingest.kalxas.com` / `intel.kalxas.com`) | `88.99.31.83` | `10.0.40.1/30` (vlan4000) | Hetzner EX, DE | ~8 vCPU / 62 GiB, 2× NVMe RAID1 (XFS) | ClickHouse + `sentry-ingest` + `sentry-enricher` + `sentry-forktracker` + `sentry-validator` + `sentry-dryrun-validator` + Caddy + Grafana (loopback) + pool-dim/alerts timers |
| **Box B** `idx` (= `idx.kalxas.com`) | `159.69.57.53` | `10.0.40.2/30` (vlan4000) | Hetzner auction, FSN1-DC14 | ~8 vCPU / 62 GiB, 2× SSD RAID1 (XFS) + 1× 5.5–6 TB HDD (btrfs+zstd, single) | 3× `bean-index` (preview/preprod/mainnet) + Caddy + token-registry sync timer |
| **Cloudflare edge** | anycast | — | Cloudflare | Workers + R2 + KV + DO | `bean-sentry-coordinator`, `bean-sentry-api`, R2 bucket `bean-sentry`, KV, Durable Objects |
| **fly.io edge fleet** | anycast; app IPs `137.66.56.242` / `2a09:8280:1::12f:d029:0` | — | fly.io, 12 regions (primary `ams`) | `shared-cpu-1x`, 256 MB | `bean-sentry` capture agents (preview+preprod+mainnet+leios, one VM) |
| **Build host** | `x86_64-linux-1.zw3rk.com` | — | zw3rk fleet | NixOS x86_64 builder | builds the `bean-index` dist bundle (`deploy-index.sh`) |

Note: the *runbooks* describe an idealized Box B (4c/8t, 6 TB HDD, RAID1 SSD) that does not match the
real box — see the drift ledger (§9).

### 3.2 Network & data-flow topology

```
                 CARDANO P2P (preview 2 / preprod 1 / mainnet 764824073 / leios 164)
                     ▲ outbound follow (blocks)     ▼ inbound dial (mempool, TxSubmission2)
                     │                               │
              ┌──────┴───────────────────────────────┴──────┐
              │  fly.io "bean-sentry" edge fleet — 12 regions │ 256MB VMs, dedicated anycast IPs
              │  inbound ports 3000/3001/3002/3003 per net    │
              └───────┬───────────────────────────────┬──────┘
     raw bodies (CBOR)│ HTTPS+Bearer                   │ observation events (CBOR batch) HTTPS+Bearer
                      ▼                                 ▼
        ┌──────────────────────────┐   ┌───────────────────────────────────────────────┐
        │ CF Worker                │   │ Box A "intelligence" 88.99.31.83               │
        │ coordinator.kalxas.com   │   │  Caddy :443 intel.kalxas.com                   │
        │  bloom dedup (KV + DO)   │   │   ├ /clickhouse/* → 127.0.0.1:8123 (sentry_ro)  │  ← public arbitrary read-SQL surface
        │  signed PUT → R2         │   │   └ /*           → sentry-ingest :8666 (Bearer) │
        │  bucket "bean-sentry"    │   │  ClickHouseSink → sentry.events (loopback)     │
        └─────────┬────────────────┘   │  enricher / forktracker / validators (systemd) │
       enricher   │ GET /v1/bodies     │  ClickHouse :8123 (loopback + 10.0.40.1 VLAN)  │
       fetches ───┤ (public, immutable)│  Grafana :3000 (loopback / SSH tunnel)         │
                  │                     └───────────────▲──────────────────────────────┘
                  │                                     │ INSERT metadata_anchor / pool_dim (sentry_anchor)
                  │        PRIVATE Hetzner vSwitch VLAN 4000 (10.0.40.x/30, MTU 1400) — the only cross-box link
                  │                                     │
        ┌─────────┴─────────────────────────────────────┴─────────┐
        │ Box B "idx" 159.69.57.53                                 │
        │  Caddy :443 {net}.idx.kalxas.com + {net}.kalxas.rest      │
        │  bean-index ×3 (loopback: Kupo/Ogmios/UtxoRPC/Rich/       │
        │    Cardanoscan) ; follows PUBLIC relays :3001            │
        │  anchor archive → Box A ClickHouse over VLAN (10.0.40.1) │
        └──────────────────────────────────────────────────────────┘

 PUBLIC READ:  browser/agent → CF Worker bean-sentry-api (sentry[-api].kalxas.com, /mcp)
                              → https://intel.kalxas.com/clickhouse (sentry_ro) → Box A ClickHouse
                              → coordinator.kalxas.com/v1/bodies (R2) for raw CBOR
```

Two egress paths leave every sentry and are **decoupled** (a collector outage just grows the bounded
local spool): **metadata events** → `intel.kalxas.com` ingest → ClickHouse `sentry.events`, and **raw
bodies** → coordinator → R2 `raw/<net>/<kind>/<idhex>`. The **only** cross-box internal link is Box B's
anchor-archive `INSERT` into Box A's ClickHouse over the private VLAN.

---

## 4. Component deep-dives

### 4.1 Sentry edge capture (fly.io `bean-sentry`)

A sentry is a lightweight **non-validating** N2N peer — no ledger, UTxO, chain DB, mempool, or script
engine; it observes and forwards, and correctness is a *label* applied centrally, never a capture filter
(`sentry-protocol/.../CapturingTxConsumer.java`; `lode/plan/bean-sentry-design.md`).

**Directional-capture keystone.** TxSubmission2 is directional — the *dialer pushes* its mempool, the
*acceptor receives*. So outbound following sees **blocks only, zero txs**; **inbound capture is
mandatory** for mempool. Each sentry therefore runs, per network, both an outbound follower and an
inbound `RelayServer` (`SentryInbound.java:29-80`) whose `EmptyChainReader` keeps the dialing peer's
connection alive while its tx-submission drives txs into the capturing consumer.
`CapturingTxConsumer` emits `tx_id_seen` on every announcement and `tx_body_seen` on each body, and
**never throws** (an exception would tear down the mux bearer and lose the adversarial sample).

**Deployment.** Source refresh, 2026-07-05: `cloud/sentry-fly/fly.toml` deliberately declares
`app = "bean-sentry-preview"` to match the live app. The earlier rename concern is superseded by the
2026-07-04 decision to keep the existing app name unless product requirements change.
One 256 MB VM per region × 12 regions, one JVM capturing all four networks. Ports 3000/3001/3002/3003
(mainnet on 3000 to join the ZW3RK registered relay round-robin without a re-registration ADA spend).
Memory is the whole game on a 256 MB Firecracker VM (~207 MiB real): `-Xmx64m`, SerialGC, aggressive
free-ratios, jemalloc `LD_PRELOAD`, `MALLOC_ARENA_MAX=1`, `ExitOnOutOfMemoryError`, plus an in-app
`MemoryGovernor` that sheds outbound peers to a floor of 3/net under RSS pressure (`entrypoint.sh:56-84`,
`SentryAgent.java:324-336`). Deploy = `make sentry-fly-deploy` (one agent); regional spread = a *separate*
`make sentry-fly-scale` that must be re-run after every rebuild or coverage collapses to the primary
region.

**Capture policy** `GLOBAL_DEDUP` (production): fetch a body only when new to this sensor **and** absent
from the fleet bloom.

### 4.2 Body-capture coordinator (Cloudflare Worker) + R2

`coordinator.kalxas.com` is the body-dedup + R2 write broker and the **only** component with R2 access.
Fleet captures every *id* everywhere; each unique *body* is fetched/stored **once fleet-wide**. Routes
(`coordinator-cf/src/worker.ts`): `GET /v1/known.bloom` (rolling known-bodies bloom, bearer-gated),
`POST /v1/bodies/claim` (R2 `.head()` is authority → SKIP or UPLOAD + short-lived signed PUT URL,
bearer-gated), `PUT /v1/bodies/put` (HMAC-capability-checked), `GET /v1/bodies/<net>/<kind>/<idhex>`
(**public**, edge-cached `max-age=31536000, immutable`). Dedup is an `O(1)` per-network `BloomDO` Durable
Object mirrored to KV — replacing an earlier per-minute full-bucket R2 list. Secret: `AUTH_TOKEN` doubles
as the claim/bloom bearer **and** the HMAC key for PUT capabilities. R2 lifecycle expires `raw/` after 30
days.

### 4.3 Central ingest → ClickHouse (Box A)

`sentry-ingest` (`intel.kalxas.com` → `:8666` behind Caddy) decodes each CBOR `IngestBatch`, stores raw
CBOR content-addressed + deduped, and makes metadata **durable before a 200** (a non-2xx ⇒ the edge
retries from its intact spool, idempotent via `event_id`). Sinks are composite: `events.jsonl` (backfill),
`events.cbor.log` (replay), and `ClickHouseSink` — one `INSERT INTO sentry.events FORMAT JSONEachRow` per
flush (`sentry-ingest/.../ClickHouseSink.java`). `sentry.events` is a `ReplacingMergeTree` keyed on
`event_id`, partitioned `(network, day)`, so re-sends are idempotent. `sentry-enricher` replays the cbor
log, fetches bodies from the coordinator's public `GET /v1/bodies`, and structurally decodes block→tx-ids
+ real txids → `block_contents` / `tx_identity`. `sentry-forktracker` replays the event log → fork DAG.
Two validators (quarantined + deep dry-run, ADR-0025) label validity at the tip and feed
`tx_validation_result`; a `*/3-min` timer posts genuine rejects to Telegram.

**ClickHouse** runs on Box A only, capped `max_server_memory_usage_to_ram_ratio = 0.6` (~37 GiB), bound
to `127.0.0.1`/`::1`/`10.0.40.1` (VLAN) with `:8123` firewalled to the VLAN interface only —
**never on public eth0**. Users: `sentry_ro` (readonly, `allow_ddl=0`, 30 s server cap),
`sentry_anchor` (writer, over VLAN and over the public caddy `/clickhouse` path), `default` (loopback
loaders). Schema (`config/sentry-clickhouse/schema.sql`): `events`, `block_contents`, `tx_identity`,
`metadata_anchor`, `pool_dim`, `peer_dim`, `fork_events`, `fork_branch`, `tx_lost_fate`,
`tx_validation_result`, `block_validation_result`, `tx_double_spend`, plus DEX/CNT tables.

### 4.4 bean-index indexers (Box B)

`bean-index` is the optional first-party **history + analytics** indexer (the node tracks *state*,
bean-index tracks *history + derived facts*). Four tiers: a multi-key `Match` index (Kupo model), CNT
enrichment (CIP-14/25/67/68/26, `$handle`), a ledger-accounting projection (pools/stake/rewards/gov +
metadata anchors), and DeFi/NFT adapters (58 files). Serving surfaces: Kupo HTTP, Ogmios JSON-RPC + WS
firehose, UtxoRPC, a Rich entity API, and a Cardanoscan-compatible REST — on Helidon Níma (virtual-thread
HTTP/2). The **"3 indexers"** = one JVM per network (preview/preprod/mainnet), NixOS+systemd, colmena.

**Four in-process backends** (`--backend`): `snapshot`/`InMemoryIndex`, `lsm`/`LayeredLsmIndex`,
`rocksdb`/`RocksDbIndex`, and the from-genesis `OffHeapIndex`. ClickHouse is **not** an index backend —
it is the external analytics sink. RocksDB is the current deployed target (lowest RSS ~8.5 GB) but guards
**every public method with `synchronized(this)`** to prevent native use-after-close — correct, but it
**serializes all reads onto one core** (the InMemory/LSM backends get concurrent reads via a
`ReentrantReadWriteLock`; RocksDB does not).

**Anchor archive = Koios retirement.** bean-index folds each block into a `LedgerProjection` and archives
every new pool/DRep/gov metadata anchor: hardened fetch (SSRF/scheme/size/no-redirect), fail-closed
Blake2b-256 verify, content-addressed blob, and a `sentry.metadata_anchor` row streamed to Box A over the
VLAN (`10.0.40.1:8123`, `sentry_anchor`). An hourly reconcile re-pushes the full set so a lost INSERT or
CH outage self-heals. `pool-dim.mjs` is anchor-only (`koios=0`); `USE_KOIOS=1` is a manual emergency
override only.

**Projection-repair gap (partially closed).** A RocksDB reopen showed `projections=empty/degraded`; a
`RocksDbProjectionRepair` path + fail-closed manifest checks now exist and were exercised live 2026-07-02,
but the fix is **operational/manual** (reflink-clone + resume + replay), and a runtime systemd drop-in
override (`BEAN_BACKEND=lsm`) that a reboot could revert must be removed by hand after a repair.

### 4.5 Public API worker + observatory + MCP (Cloudflare `bean-sentry-api`)

One Worker does three jobs: serve the observatory SPA (`[assets] ./public`), the read-only REST API
(`/v1/*` via `src/rest.ts`), and `/mcp` (`src/mcp.ts`); plus a per-network live-chain streaming hub
Durable Object `ChainHubDO` (SSE + WebSocket hibernation). Backends: ClickHouse (`sentry_ro` via
`intel.kalxas.com/clickhouse`) and the coordinator (R2 bodies).

**Endpoint families:** health/status; network/consensus intelligence (`/v1/networks`, `/sensors`,
`/pools`, `/scripts`, `/validation`, `/tx-validation`, `/forks`, `/fork-tree`, `/diffusion`,
`/propagation`, `/double-spends`, `/chain`, `/mempool`); block/tx inspection that fetches raw CBOR from
the coordinator and decodes edge-side with a bounded reader (`/block-contents`, `/tx-detail`, cached
`max-age=86400, immutable`); DEX/CNT market analytics (`/dex/*`, `/cnt/*`); streaming (`/v1/stream`
GET SSE/WS, `/v1/stream/ingest` + `/pending-order` POST, bearer-gated); and `/mcp` (20 tools, path
allowlist, stricter CORS). **Everything except the two POST stream-ingest paths is public and
unauthenticated by design.** Input validation is consistent anchored regexes/clamps applied before every
SQL interpolation; the transport uses a client-side 12 s `AbortSignal` because `sentry_ro` (readonly)
rejects per-query `max_execution_time`.

---

## 5. Security posture (adversarial)

Read-only static review against four attacker models: (a) no access, (b) malicious N2N peer dialing a
sentry, (c) curious internet user on the public API, (d) compromised low-privilege position (a leaked/
omitted CF secret, one rogue sentry with the fleet token, a Fly co-tenant). **No new committed secret and
no new active SQL injection.** The material risk is unchanged from the prior audits and **still open in
the current tree.** Severity-ordered:

### Critical
- **C-1 — Coordinator fail-open unauthenticated R2 write** (`coordinator-cf/src/worker.ts:52-58,66-70,
  129-133,205-206`; prior KSW-02/SEN-01, **confirmed still present**). Every auth gate is
  `if (env.AUTH_TOKEN)`; `sign()` returns the constant `"dev"` when the secret is unset. A deploy that
  forgets `wrangler secret put AUTH_TOKEN` turns `coordinator.kalxas.com` into an open claim/PUT/bloom
  endpoint. **Fix:** fail closed (503) when the token is unset; gate any dev path behind an explicit
  `ALLOW_INSECURE_DEV=1`; add a deploy preflight.
- **C-2 — Uploaded body never verified against its content-address key** (`worker.ts:135`; prior COORD-1).
  The PUT capability HMACs only `key\nexp`, never the body; nothing checks `blake2b256(body) == idHex`.
  Any capability holder (or anyone, under C-1) stores arbitrary CBOR under a legitimate hash, which the
  public `GET /v1/bodies` then serves `immutable` for a year. **Fix:** buffer (bounded), compute the
  Cardano hash, reject 422 on mismatch (`blake2b.ts` already exists in `sentry-api-cf`).

### High
- **H-1 — `/v1/stream` (SSE+WS) has no admission control** (`chain-hub-do.ts:293,331-372,592`; prior
  KSW-05, **not remediated**). Unauthenticated; no per-IP/per-DO client cap; while any client is present
  the DO alarm polls ClickHouse (10 parallel queries every 15 s). **Fix:** per-DO max clients, per-IP CF
  rate rule, KV-cache the panel snapshot.
- **H-2 — Coordinator claim/put accept unbounded bodies & item counts** (`worker.ts:104,135`,
  `claim.ts:36-40`; prior COORD-3/KSW-03). No `Content-Length` cap, attacker-declared array count. **Fix:**
  hard byte caps before `arrayBuffer()`, cap `items.length ≤ 256`, per-token rate limit.
- **H-3 — Persistent XSS on `sentry.kalxas.com`, reachable with no poisoning** (NEW synthesis; partial
  KSW-01). The shared `escapeHtml` helper exists and is applied on *some* paths, but `public/index.html`
  still concatenates unescaped attacker-influenceable strings into `innerHTML`: mint asset `t.name`
  (`:482-483`), `pinfo.pool_name` (`:403`), validator `reject_reason` (`:289`), `sensor_id` (`:305`). A
  Cardano asset name is arbitrary bytes — anyone can mint a token named `<img src=x onerror=…>`; opening
  that tx in the observatory executes it. It *also* chains off C-1/C-2 (poisoned, edge-cached body →
  persistent). There is **no CSP** and the page uses a large inline `<script>`, so a strict CSP needs a
  refactor. **Fix:** route every dynamic field through `esc()`/`textContent`; escape quotes in
  `escapeHtml`; move inline JS to an asset + add `default-src 'self'; script-src 'self'; object-src
  'none'; base-uri 'none'; frame-ancestors 'none'`.

### Medium
- **M-1 — ClickHouse HTTP surface is public via caddy** (`sentry-api-cf/wrangler.toml:50`,
  `clickhouse.ts:26-69`; NEW/refined — *confirmed* by the infra pass). The ClickHouse *port* is
  VLAN/loopback-only (good), but the Caddy `/clickhouse/*` passthrough (`sentry-ingest.nix:502-504`)
  exposes **arbitrary read SQL** to any holder of the `sentry_ro` password over public HTTPS, and the
  `sentry_anchor` *writer* credential is presented over that same public path (the Worker cron's registry
  write). Hetzner 80/443 have **no Cloudflare-IP allowlist**, so brute-force against `sentry_anchor` is an
  internet-facing surface. **Fix:** allowlist Cloudflare ranges (or add mTLS/bearer) on `/clickhouse`;
  confirm the CH `default` user is disabled/passworded; scope `sentry_anchor` to INSERT on its tables.
- **M-2** — wildcard `Access-Control-Allow-Origin: *` with `Allow-Headers: authorization` on a worker
  that also has (bearer-gated) write routes (`rest.ts:61-65`); no CSRF today but scope write-route CORS.
- **M-3** — sentry bearer/collector tokens reflected onto the JVM command line (`entrypoint.sh:86-97`) —
  readable via `/proc/<pid>/cmdline`; pass via the 0600 properties file instead (prior KSW-07).
- **M-4** — public API leaks upstream ClickHouse/coordinator error text (`rest.ts:333`, `clickhouse.ts:38`,
  coordinator `:75`); return generic errors + a request id (prior KSW-06).
- **M-5** — coordinator `fetch()`es and the cron have no timeout (`rest.ts:249,284`, `worker.ts:201`);
  wrap in `AbortSignal.timeout`.
- **M-6** — latent ClickHouse injection: `pair` interpolated with no in-builder validation in
  `dexOhlcSql` (`panels.ts:296`) and `dexOrderbookFillsSql` (`:272`) — safe only because callers validate
  `/^[0-9a-f.|]+$/` first; add `validateDexPair` inside both builders.

### Low / info
- **L-1** — sentry runs 4 networks on a 256 MB VM; unauth mainnet inbound shares a DNS-registered relay
  IP (a capture OOM degrades the pool's relay DNS). **L-2** — CF KV id, R2 bucket name, sentry IPs are
  committed (identifiers, not secrets; a broad grep found **no committed production secrets**). **L-3** —
  DNS/subdomain-takeover check needed on the hand-provisioned `intel`/`idx`/`ingest` records +
  `*.kalxas.rest` (not code-confirmable). **L-4** — Docker images run as root, base pinned by mutable tag.
  **L-5** — sentry HMAC peer-id secret has a public default (`"bean-sentry-default-secret"`); Telegram bot
  token in the request URL path.

### Done right (do not re-litigate)
Constant-time comparisons on both auth surfaces; the one public-API write path fails closed; read/write
DB user separation enforced in code; injection well-contained by anchored regexes inside the builders;
R2 key construction is traversal-safe (the integrity gap is *content*, C-2, not the key); push/ingest
events structurally validated with cycle guards; ClickHouse queries client-side-timeout-bounded; MCP
stricter than REST CORS; no committed production secrets; fly build context excludes key material.

**Recommended fix order:** C-1 → C-2 → H-3 (escaping + CSP) → H-1/H-2 (bounds & stream admission) →
M-1 (verify/allowlist caddy) → the rest.

---

## 6. Cost / denial-of-wallet / DDoS posture — PRD conformance

Scored against [kalxas-ddos-cost-latency-protection-prd.md](../plan/kalxas-ddos-cost-latency-protection-prd.md).
**The data plane meets or exceeds the PRD; the perimeter/cost plane is greenfield.**

| Req | Status | One-line |
|---|---|---|
| R1 origin lockdown | **Absent** | Hetzner `:80/:443` + node-exporter `:9100` world-open (`basics.nix:65-70`, `monitoring.nix:10`); no CF-IP allowlist, no Authenticated Origin Pulls |
| R2 route inventory | **Partial** | route enumeration exists (`mcp.ts` allowlist); no cost-class/owner/cache/limit columns |
| R3 immutable cache headers | **Present** | `max-age=31536000/86400, immutable` on bodies + decoded views; missing `ETag`/`Vary`/compressed variants |
| R4 mutable manifests | **Partial** | `max-age=5` only; no `stale-while-revalidate`/`stale-if-error` (can't serve stale during CH trouble) |
| R5 cache-key normalization | **Absent** | unknown query params ignored not rejected; no CF cache-key-on-path → cheapest cache-bust DoW |
| R6 WAF + rate-limits | **Absent** | none in code or edge; the `/mcp` rate-limit follow-up is **not deployed** |
| R7 API-key quotas | **Absent** | no API-key concept; expensive analytics fully unauthenticated |
| R8 bounded Java | **Partial/N-A** | public hot path is TS Workers (deadlines exist); Box B Kupo/Ogmios Java APIs are unbounded |
| R9 ClickHouse guarded caching | **Partial** | `sentry_ro` readonly + off public net + fixed templates ✓; **but** no `max_memory_usage`/`max_rows_to_read`/`max_bytes_to_read`/`max_result_bytes`, `max_result_rows=1000000`, and a **public arbitrary-SQL passthrough** |
| R10 observability/alerting | **Partial** | Grafana + Telegram alerts only; no Prometheus/rules, no Caddy metrics, **no cost/egress alerts** |

**Cost classes:** the immutable body routes are model citizens; the ClickHouse-backed `/v1/*` +
`/mcp` + Box B Kupo/Ogmios are `expensive_analytics` served **unauthenticated with no quota** (the
denial-of-wallet core); `/v1/stream` is a `live_feed` with no connection cap. **Kill switches: 0 of 6
present** — an operator cannot degrade to cache-only/analytics-off/live-feed-off without a code/config
deploy or a blunt secret rotation. **Acceptance criteria (§18): 1 met / 2 partial / 7 unmet / 1
unverifiable.**

**Top DoW/DDoS exposures (ranked), all closable config-only:** (1) world-open Hetzner origins → nftables
Cloudflare-IP allowlist + node-exporter VLAN-bind; (2) unauthenticated expensive analytics + `/mcp` →
Cloudflare rate-limit rules; (3) Box B `*.idx.kalxas.com`/`*.kalxas.rest` Kupo/Ogmios unbounded → Caddy
`request_body`/timeout + concurrency cap + CF rate-limits; (4) cache-busting → CF cache-key-on-path +
`400` unknown params on `/v1/bodies/*`,`/v1/block-contents`,`/v1/tx-detail`; (5) missing ClickHouse
`max_*` → add the four limits + a real quota to `clickhouse-ro.nix`.

**Where the PRD mis-fits this platform:** its "bounded Java / Resilience4j / Fly `http_service`
concurrency" prescriptions largely miss — the public hot path is TS Workers + ClickHouse, and the fly app
is raw-TCP mempool capture, not HTTP egress (its real gap is a missing machine-count + inbound-connection
cap, which the HTTP-centric §9.2 doesn't name). It also under-specifies two platform-specific risks: the
**password-gated public arbitrary-SQL `/clickhouse` passthrough**, and the **unverified content-address
PUT** (an *integrity*/cache-poisoning risk, which the DoW-framed PRD treats only as cost).

---

## 7. Consolidated risk register

| # | Risk | Class | Severity | Anchor |
|---|---|---|---|---|
| 1 | Coordinator fail-open unauth R2 write | Security | Critical | C-1 — fixed after this snapshot |
| 2 | Uploaded body not content-address-verified → cache poisoning | Security/Integrity | Critical | C-2 — partial; still open beyond enricher |
| 3 | Persistent XSS (no CSP; malicious asset name) | Security | High | H-3 — fixed after this snapshot |
| 4 | Both Hetzner boxes are single machines (no HA); ClickHouse has no replica | Availability | High | §3.1; follow-up [kalxas-ha-standby-r2-restore-drill.md](../plan/kalxas-ha-standby-r2-restore-drill.md) |
| 5 | World-open Hetzner origins + node-exporter; no WAF/rate-limit/quota | DoW/DDoS | High | R1/R6/R7 |
| 6 | `/v1/stream` + expensive analytics unauthenticated, uncapped | DoW | High | H-1 fixed in repo; edge quotas still open |
| 7 | Public arbitrary-SQL `/clickhouse` passthrough; missing CH `max_*` limits | Security/DoW | Medium-High | M-1 / R9 |
| 8 | App bundles hand-`scp`'d out-of-band, not reproducible from `colmena apply` | Ops fragility | Medium | §8 |
| 9 | Fleet-wide token SPOFs (`AUTH_TOKEN`, collector token reused 3 ways, single R2 bucket) | Security/Ops | Medium | §5, §4.2 |
| 10 | RocksDB projection-repair is manual; `BEAN_BACKEND=lsm` drop-in reverts on reboot | Ops fragility | Medium | §4.4 |
| 11 | 0/6 operator kill switches; can't degrade without a deploy | Ops/DoW | Medium | §6 — repo KV flags landed; edge switches operator-gated |
| 12 | Body ref published before storage confirmed (phantom R2 misses) | Data integrity | Medium | SEN-02 |
| 13 | `bean-sentry` app rename incomplete (live = `bean-sentry-preview`) | Ops | Low | decided: keep app name |
| 14 | No cost/egress observability or alerts | Ops | Medium | R10 |

---

## 8. Prioritized recommendations

> **Execution plan:** these recommendations are sequenced into a dependency-ordered, quality-gated work
> plan — [kalxas-infra-hardening-blueprint.md](../plan/kalxas-infra-hardening-blueprint.md) (workstreams
> A–K, no new Hetzner boxes; Tier 0/1/2 below map to its Waves 0/1/2).

**Tier 0 — config-only, no app deploy (do first; highest leverage/lowest risk):**
1. **Firewall the Hetzner origins** to Cloudflare IP ranges + admin IPs on 80/443 (`basics.nix`); bind
   node-exporter to the VLAN (`listenAddress=10.0.40.x`, `openFirewall=false`); enable Caddy Authenticated
   Origin Pulls. (Closes R1 + risk #5.)
2. **Cloudflare rate-limit rules** on `/mcp`, `/v1/dex/*`, `/v1/cnt/*`, `/v1/chain`, `/v1/blocks/*`,
   `/v1/stream` (per-IP + managed challenge). (R6/R7.)
3. **Cloudflare cache-key-on-path** for `/v1/bodies/*`, `/v1/block-contents`, `/v1/tx-detail`, and a WAF
   `400` on unknown params. (R5.)
4. **Add the four `max_*` limits + a real per-user quota** to `clickhouse-ro.nix`; allowlist/mTLS the
   caddy `/clickhouse` path or drop the public passthrough. (R9/M-1.)
5. **Caddy `request_body{max_size}` + `dial_timeout`/`response_header_timeout` + a concurrency cap** in
   front of the Box B Kupo/Ogmios vhosts. (R8.)

**Tier 1 — code (must-fix security):**
6. Coordinator: fail-closed auth and byte/item caps are done; **verify-on-write / verified-status
   propagation remains open**. (C-2/D3.)
7. Observatory XSS/CSP hardening is done; keep regression tests live. (H-3.)
8. `/v1/stream` repo admission control is done; edge per-IP rate limits remain operator-gated. (H-1/B1.)
9. Pair self-guards, coordinator timeouts, generic errors, and tokens-off-argv are done; keep deploy
   preflight/regressions live. (M-6/M-5/M-4/M-3.)

**Tier 2 — resilience/ops:**
10. Add the **6 kill switches** as in-band env/flag toggles (cache-only, analytics-degraded,
    live-feed-degraded, origin-protection-high, clickhouse-protection) so an operator can degrade without
    a deploy. (§6.)
11. Stand up **Prometheus + a "Public Traffic Risk" dashboard** + Cloudflare/Hetzner cost-and-traffic
    alerts (Caddy `metrics{per_host}` first). (R10.)
12. Make app-bundle deploys **reproducible** (bring bean-index/sentry bundles under a declarative
    build+publish so `colmena apply` reproduces the running version). The `bean-sentry` rename is no
    longer a recommendation; current source keeps `bean-sentry-preview`.
13. Consider **HA for ClickHouse / Box A** (the sole analytics store + public-API backend) — even a warm
    standby + R2 restore drill; document the RPO. **→ tracked in the follow-up plan
    [kalxas-ha-standby-r2-restore-drill.md](../plan/kalxas-ha-standby-r2-restore-drill.md)** (protect the
    non-re-derivable event stream first; prove a restore before building a standby).
14. **Rotate + split the fleet-wide tokens** (coordinator `AUTH_TOKEN`, the thrice-reused collector token);
    separate the sentry capture IP from the registered production relay round-robin.

---

## 9. Doc / reality drift ledger

- **CLAUDE.md module list omits the entire intelligence platform** — the 9 `sentry-*` modules and the
  `cloud/` Workers are not listed. (The old audit's `io.papermoon.*` package path is stale; current code
  is `com.zw3rk.bean.sentry.*`.)
- **`bean-sentry-central-deploy.md`** frames a one-box design (validator+ClickHouse+ingest together) —
  superseded by the two-box reality; **`bean-sentry-intelligence-platform.md`** is self-marked "partially
  superseded." Trust `bean-sentry-deploy.md` + `bean-sentry-indexer-box.md` + the infra `.nix` files.
- **Box specs drift:** the indexer-box runbook says 4c/8t + 6 TB HDD + RAID1 SSD; the real box is ~8c/62
  GiB with a 5.5 TB btrfs HDD. The `x86_64-intelligence.nix` header still calls Box A a "mainnet bean node
  + ClickHouse" with the node "TO BE ADDED" — it is the sentry-ingest pipeline host.
- **bean-index packaging:** the runbook says "no `installDist`, launched via gradle `indexServe`"; prod
  actually ships self-contained `cardano-bean-index-*-linux-x86_64` bundles via `deploy-index.sh`.
- **Backend default:** `configurable-backend-bean-index.md` calls LSM "production-complete"; prod moved to
  RocksDB (lower RSS). README still says serving is "Conway-only" while from-genesis all-era indexing is
  implemented + tested.
- **fly app name:** current source deliberately keeps `bean-sentry-preview`; rename is not pending unless
  product requirements change.
- **`SENTRY_COLLECTOR_URL`:** declared in `fly.toml [env]` but live machines still read a shadowing fly
  *secret* — deploy `[env]` first, then unset the secret, or the live URL is lost.
- **Infra repo** was last seen on a teammate's dirty WIP branch (`wg-userspace-darwin2`) — a `colmena
  apply` from it would deploy unfinished work; pending infra changes are gated on a clean branch.

---

## 10. Appendix — key source anchors

- **Sentry:** `sentry-agent/.../SentryAgent.java`, `sentry-protocol/.../{SentryInbound,CapturingTxConsumer,BodyCaptureCoordinator,HttpCoordinatorClient,CapturePolicy}.java`, `sentry-event/.../{BodyKeys,SentryEventJson}.java`; `cloud/sentry-fly/{fly.toml,Dockerfile,entrypoint.sh,scale.sh}`.
- **Coordinator:** `cloud/coordinator-cf/src/{worker.ts,bloom-do.ts,claim.ts}`, `cloud/coordinator-cf/wrangler.toml`; JDK twin `sentry-coordinator/.../CoordinatorServer.java`.
- **Ingest/ClickHouse:** `sentry-ingest/.../{IngestServer,IngestMain,ClickHouseSink}.java`, `config/sentry-clickhouse/{schema.sql,load.sh,pool-dim.mjs}`.
- **bean-index:** `bean-index/.../BeanIndexMain.java`, `.../backend/{RocksDbBackendFactory,IndexBackend,ProjectionBundleStore}.java`, `.../RocksDbIndex.java`, `.../anchor/{ClickHouseAnchorSink,AnchorArchiveJob,MetadataArchive}.java`; `scripts/deploy-index.sh`.
- **Public API/observatory:** `cloud/sentry-api-cf/src/{worker,rest,panels,clickhouse,chain-hub-do,mcp,block-contents}.ts`, `cloud/sentry-api-cf/public/{index.html,chain-stream.js,panel-format.js}`, `cloud/sentry-api-cf/wrangler.toml`.
- **Infra (external repo `~/Projects/zw3rk/infra/ops`):** `hosts/x86_64-{intelligence,idx}.nix`, `modules/{sentry-ingest,bean-index,clickhouse-ro,grafana,basics,monitoring}.nix`, `modules/hetzner/{INTELLIGENCE,IDX}/{network,disko}.nix`, `secrets/secrets.nix`.
- **Docs:** `lode/plan/bean-sentry-{design,coordinator,infrastructure,deploy,intelligence-platform}.md`, `lode/runbooks/bean-sentry-{central-deploy,indexer-box,rename-migration}.md`, `lode/plan/kalxas-ddos-cost-latency-protection-prd.md`, prior audits (§preamble).
