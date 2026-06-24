---
type: Plan
title: "bean-sentry — intelligence platform (from capture to a queryable interface)"
---

# bean-sentry — intelligence platform

Status: **partially superseded** (2026-06-21; reconciled 2026-06-24). Capstone plan that sequences the
*already-built* sentry stack into a deployed intelligence pipeline + a public interface.

> **⚠️ Stale-status note (2026-06-24).** The "Where we are" snapshot below predates the live deploy.
> The authoritative current state is [bean-sentry-deploy.md](bean-sentry-deploy.md) (the two-box
> reality). In particular, since this was written: the keystone wire is **lit** (events → ClickHouse,
> Milestone I done); the **API + website (Milestones IV/V) are LIVE** — `cloud/sentry-api-cf` serves
> the observatory SPA at **`sentry.kalxas.com`** + a read-only ClickHouse API
> (`/v1/networks`,`/v1/sensors`,`/v1/pools`,`/v1/forks`,`/v1/fork-tree`,`/v1/diffusion`,`/v1/propagation`,
> `/v1/tx-validation`,`/v1/double-spends`,`/v1/blocks/<h>`,`/v1/tx/<id>`), with a 5-min reject-alert
> cron; and the **deep-enrichment workstreams A–F are code-complete** (deploy-gated), not "designed
> only" ([bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md)). **Pool attribution is
> the Box B indexer's job**, not a new Box A node (§4 / Milestone III below is corrected accordingly).

Companion to
[bean-sentry-design.md](bean-sentry-design.md) (the edge agent),
[bean-sentry-infrastructure.md](bean-sentry-infrastructure.md) (the central pipeline),
[bean-sentry-coordinator.md](bean-sentry-coordinator.md) (body dedup),
[bean-sentry-multi-network.md](bean-sentry-multi-network.md), and
[bean-sentry-componentize.md](bean-sentry-componentize.md). The deep-enrichment workstream
is split into its own doc: [bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md).

> **One-line thesis:** every component is built and tested in-repo; the graphs are not
> blocked by code, they are blocked by *one unconnected wire* (events never reach
> ClickHouse) plus genuinely-shallow enrichment. The first milestone is a deploy/wiring
> task, not a build.

---

## 1. Where we are

The edge is live and the body archive fills. Everything *behind* the edge is built but not
running, and ClickHouse — though stood up — is not being fed.

| Layer | Built in repo? | Deployed? | Evidence |
|---|---|---|---|
| **Capture** — sentry agent, full 7-event model + bodies | ✅ | ✅ 1 VM (`ams`), preview+preprod+mainnet, `global-dedup` | `cloud/sentry-fly/fly.toml`; modules `sentry-event`/`sentry-spool`/`sentry-protocol`/`sentry-agent` |
| **Coordinator** — CF Worker (bloom dedup + signed R2 PUTs) | ✅ | ✅ `coordinator.kalxas.com` | `cloud/coordinator-cf/`, `wrangler.toml` |
| **Body archive** — R2 content-addressed raw CBOR | ✅ | ✅ bucket `bean-sentry`, filling | coordinator `BUCKET` binding |
| **Event collection** — `sentry-ingest` (HTTP → JSONL + `events.cbor.log`) | ✅ | ❌ **not running** | `sentry-ingest/`; no central host provisioned |
| **Analytics store** — ClickHouse (schema + queries + loader) | ✅ schema written | 🟡 up, **not fed** | `config/sentry-clickhouse/{schema.sql,queries.sql,load.sh}` |
| **Structural enrichment** — `sentry-enricher` (block→tx-ids) | ✅ (shallow) | ❌ not running | `sentry-enricher/` |
| **Fork tracking** — `sentry-forktracker` (prev-hash DAG, rollbacks) | ✅ | ❌ not running | `sentry-forktracker/` → `fork_events.jsonl` |
| **Deep enrichment** — pool attribution, geo/ASN, fork winner/loser, validity | ✅ code-complete (A–F) | 🟡 deploy-gated (wire Box B → ClickHouse) | companion doc; pool attribution = Box B indexer's `PoolDimFeed`→`pool_dim` |
| **Serving API + website** | ✅ | ✅ **live** `sentry.kalxas.com` | `cloud/sentry-api-cf/` (observatory SPA + read-only ClickHouse API + reject-alert cron) |

The NixOS module for the central box already exists (`nix/bean-sentry-module.nix`) and the
bring-up procedure is written (`lode/runbooks/bean-sentry-central-deploy.md`).

---

## 2. The keystone gap — events never reach ClickHouse

Bodies and events leave the edge by **different paths**:

- **Bodies** (raw block/tx CBOR) → CF coordinator → **R2** (`global-dedup` profile is the
  deployed setting; working).
- **Observation events** (`block_header_seen`, `tx_id_seen`, `peer_chain_rollback`, … with
  per-sensor timestamps — *the exact data the fork/diffusion queries run on*) → **spool
  locally on the fly VM** at `/data/out/events.jsonl` and are lost on redeploy.

Why: `SENTRY_COLLECTOR_URL` is **commented out** (`cloud/sentry-fly/fly.toml:30`), and
`entrypoint.sh:60` only wires `-Dsentry.collector.url` when it is set — so the agent never
ships events to an ingest. And no `sentry-ingest` is deployed for them to ship *to*.

> **This is a wiring/deploy problem, not a code or design one.** The schema, the loader,
> and the analytics queries already exist (`config/sentry-clickhouse/`). Connect the wire
> and the data flows.

Second constraint: **propagation/diffusion timing is meaningless from one vantage point.**
We run a single sentry (`ams`). Fork *detection* (competing block hashes at one slot) works
single-vantage; *propagation* needs ≥2 sentries in different regions. Scaling is already
scripted (`make sentry-fly-scale`).

---

## 3. Can we produce graphs/forks now?

Honest answer, per milestone:

- **Now:** no — ClickHouse holds no events. R2 has bodies (raw material), but the
  observation stream that powers every graph is stranded on the edge VM.
- **After Milestone I** (events → ClickHouse): **yes, forks single-vantage** — the
  fork-detection query (`GROUP BY slot_no HAVING count(DISTINCT block_hash) > 1`,
  `queries.sql`) returns immediately; and **propagation curves once the fleet spreads**
  across regions (same milestone).
- **After Milestone II** (enricher + forktracker deployed): **block↔tx joins** ("which
  captured txs landed in which block, how long after first-seen") and an authoritative
  prev-hash-linked fork feed.
- **After Milestone III** (deep enrichment): pool-attributed forks, geographic propagation,
  fork winner/loser + lost-tx fate.

---

## 4. Why enrichment is lacking

Two distinct problems:

1. **Not deployed.** `sentry-enricher` and `sentry-forktracker` are built and tested but
   not running anywhere.
2. **Shallow scope.** `sentry-enricher` does only **structural decode** — block bytes → list
   of tx-ids, tx bytes → real Cardano txid. The intelligence-grade enrichment is unbuilt:
   - **Pool/issuer attribution** — headers carry only `issuer_vkey_hash`; "which pool
     produced this branch / won this slot battle" needs a `vkey_hash → pool_id → ticker`
     mapping (principled source: the co-located bean full node).
   - **Geo/ASN** — peers are HMAC'd for privacy, so the centre cannot geolocate; topology
     needs the *sentry* to emit a coarse ASN/country label.
   - **Fork resolution** — forktracker reports *that* a fork happened, not which branch won
     or the fate of the losing branch's txs.
   - **Validity labeling** — the quarantined-validator (accept/reject-at-tip) is designed,
     unbuilt; the adversarial-detection payoff and the heaviest lift.

The four workstreams are designed in detail in
[bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md) (companion).

---

## 5. Target architecture (6 layers)

```text
Capture (✅) → Collection (deploy) → Enrichment (deploy + deepen) → ClickHouse (feed) → API (build) → Website (build)
 sentries       sentry-ingest          structural + pool/geo/fork      analytics store     read layer     dashboards/graphs
   │ bodies
   └────────────→ CF coordinator ──→ R2 (✅ body archive; API fetches bodies on demand)
```

- **Capture** — exhaustive observations + bodies; correctness is a *label*, never a filter
  (carried from the infra doc §1).
- **Collection** — `sentry-ingest` over mTLS (caddy front), `event_id` dedup, splits raw↔meta;
  writes `events.jsonl` + `events.cbor.log` + a content-addressed object buffer.
- **Enrichment** — structural (built) + the four deep workstreams (§4).
- **ClickHouse** — append-heavy `sentry.events` (network×day partitions) + enriched tables.
- **API** — read-only layer over ClickHouse (+ R2 for body fetch); the contract the site consumes.
- **Website** — Grafana (ops) then a custom public observatory.

---

## 6. Phased plan

### Milestone I — Light the pipeline (the keystone)

Get events into ClickHouse and prove forks/diffusion on live data.

- Apply the schema: `clickhouse-client --multiquery < config/sentry-clickhouse/schema.sql`.
- Deploy `sentry-ingest` as a systemd unit behind **caddy** (TLS + auth token) — use the
  existing **NixOS module** (`nix/bean-sentry-module.nix`) and the procedure in
  `lode/runbooks/bean-sentry-central-deploy.md`.
- Point the edge at it: `fly secrets set SENTRY_COLLECTOR_URL=https://intel.…` (+ a
  collector token) → `make sentry-fly-deploy`.
- Feed ClickHouse: start with the **batch loader** (`config/sentry-clickhouse/load.sh` on a
  cron); plan a direct **`ClickHouseSink`** later for near-real-time graphs (the
  `MetadataSink` interface in `sentry-ingest` is already pluggable — replace
  `JsonlMetadataSink`).
- Spread the fleet: `make sentry-fly-scale` (e.g. `ams,fra,lhr,iad,sjc,nrt,…`) so
  propagation curves are real.
- **Verify** with `config/sentry-clickhouse/queries.sql` (first-seen diffusion, p50/p90/p99
  spread, fork detection).

*Make targets that exist:* `sentry-dist`, `sentry-fly-deploy`, `sentry-fly-scale`,
`sentry-fly-logs`, `sentry-fly-events`, `sentry-ingest`.

### Milestone II — Deploy the existing enricher + fork tracker

- Run `sentry-enricher` (object-store/R2 bodies → `block_contents.jsonl` + `tx_identity.jsonl`
  → ClickHouse `sentry.block_contents` / `sentry.tx_identity`). Unlocks the block↔tx join.
- Run `sentry-forktracker` (replays `events.cbor.log` → `fork_events.jsonl`). **Schema gap:**
  add a `sentry.fork_events` table (the only thing missing in `schema.sql`) and load it via
  `load.sh`.

*Make targets that exist:* `sentry-enricher`, `sentry-forktracker`.

### Milestone III — Deepen enrichment (the real intelligence)

Defer the detail to [bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md).
Priority order of the four workstreams:

1. **Pool attribution** via the **Box B indexer** (its `LedgerProjection` already tracks the registered
   pool set + metadata anchors → `PoolDimFeed` → `sentry.pool_dim`) → `vkey_hash → pool` join
   (highest payoff: pool-level fork/propagation leaderboards). `/v1/pools` already serves this join;
   the remaining work is wiring the indexer's per-epoch `pool_dim` dump into Box A's ClickHouse — **not**
   a separate bean node on Box A.
2. **Geo/ASN** coarse, privacy-preserving capture-side label → topology + world-map.
3. **Fork winner/loser + lost-tx fate** (forktracker extension).
4. **Validity labeling** via quarantined validator — heaviest lift; last.

### Milestone IV — Serving API — ✅ LIVE

Read-only over ClickHouse (+ R2 for body fetch), shipped as the **`cloud/sentry-api-cf` Cloudflare
Worker** querying ClickHouse as the `sentry_ro` user via caddy on `intel.kalxas.com/clickhouse`.
Live endpoints: `/v1/networks`, `/v1/sensors`, `/v1/pools`, `/v1/forks`, `/v1/fork-tree`,
`/v1/diffusion`, `/v1/propagation`, `/v1/validation`, `/v1/tx-validation`, `/v1/double-spends`,
`/v1/blocks/:hash` (propagation spread + tx-ids), `/v1/tx/:id`, `/v1/health`. (Raw block/tx **bodies**
are *not* served here — the coordinator's public `GET /v1/bodies` serves those, content-addressed.)
This is the contract the website consumes (see §7 for where it runs).

### Milestone V — The website — ✅ observatory LIVE

- **Product path (LIVE):** the static observatory SPA is served at **`sentry.kalxas.com`** from the
  `cloud/sentry-api-cf` Worker's `[assets]` (same origin as the API, no CORS) — purpose-built visuals
  over the live endpoints (fork-tree, propagation waterfall, diffusion, pools, tx-validation). Iterate
  the visuals here.
- **Ops path (optional):** **Grafana** co-located on Box A over ClickHouse — for internal
  diffusion/fork/sensor dashboards + query validation, if/when an ops surface beyond the public
  observatory is wanted.

### What you get at each milestone

I → "is there a fork right now?" + propagation percentiles · II → block↔tx join, inclusion
timing, clean fork feed · III → pool-attributed/geographic/resolved forks · IV–V → the
interactive site.

---

## 7. Decisions locked (2026-06-21)

- **Audience: both, phased.** Grafana for ops/validation now; a polished public observatory
  (pooltool.io spirit) once data + enrichment prove out.
- **Hosting: hybrid.**
  - **Grafana co-located** on the intelligence box (reads ClickHouse locally).
  - **Public API + site on Cloudflare** — a **Worker** queries ClickHouse over its **HTTP
    interface** (auth'd, read-only user), the **site on Pages**. This keeps the intelligence
    box off the public internet (only the Worker's egress reaches ClickHouse, fronted by
    caddy/allowlist), reuses the existing CF footprint, and gives edge caching + TLS for free.

---

## 8. Immediate next actions (Milestone I, command-level)

1. **Confirm the gap:** `clickhouse-client --query "SELECT count() FROM sentry.events"` →
   expected `0` (settles the "events(?) in ClickHouse" question).
2. `clickhouse-client --multiquery < config/sentry-clickhouse/schema.sql`.
3. Deploy `sentry-ingest` behind caddy (NixOS module + central-deploy runbook).
4. `fly secrets set SENTRY_COLLECTOR_URL=https://intel.… SENTRY_COLLECTOR_TOKEN=…`.
5. `make sentry-fly-deploy` → watch `make sentry-fly-logs` / `make sentry-fly-events`.
6. `make sentry-fly-scale` across regions.
7. Cron `config/sentry-clickhouse/load.sh` → run `queries.sql` → first forks + diffusion.

---

## 9. Cross-cutting

- **Fleet expansion** — one sentry per region (`sentry-fly-scale`); propagation realism scales
  with breadth. Compute price is uniform across fly regions.
- **Retention** — ClickHouse hot data TTL 30–90 d; export cold partitions to **R2**; R2 also
  holds the raw CBOR archive + nightly backups (free egress ⇒ cheap re-reads). Per
  `bean-sentry-central-deploy.md` and `bean-sentry-infrastructure.md`.
- **Secrets** — `SENTRY_COORDINATOR_TOKEN` (fly), coordinator `AUTH_TOKEN` (CF), the new
  collector token (ingest), and a read-only ClickHouse user for the CF Worker. Establish
  rotation; the coordinator token + R2 are fleet-wide single points of failure.
