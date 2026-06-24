---
type: Plan
title: "bean-sentry — full deploy to-do (light the intelligence pipeline)"
---

# bean-sentry — full deploy to-do

Status: **Phase 1 (Milestone I) LANDED — 2026-06-23.** The keystone is lit: the 12-region edge fleet
ships its observation events to a central `sentry-ingest` on the `intelligence` box (caddy auto-TLS at
`intel.kalxas.com`), which a 2-min timer incrementally loads into ClickHouse — verified live (11k+
events, 12 sensors, multi-vantage block diffusion). **Phases 4–5 (serving API + observatory) are also
LIVE** at `sentry.kalxas.com` (`cloud/sentry-api-cf`); **Phases 2–3** (deploy the enricher/forktracker
units + wire the Box B indexer's `pool_dim`/`metadata_anchor` into ClickHouse) remain. The executable to-do list
that turns the *already-built* sentry stack + the *already-provisioned* boxes into a live intelligence
pipeline. Reconciles the (stale) capstone
[bean-sentry-intelligence-platform.md](bean-sentry-intelligence-platform.md) and the (stale, one-box)
runbook [bean-sentry-central-deploy.md](../runbooks/bean-sentry-central-deploy.md) with the **actual
two-box reality** codified in `zw3rk/infra/ops` (module `sentry-ingest.nix`).

**Owner legend:** 👤 = needs the operator (DNS, secrets, `colmena apply`, on-box shell) · 🤖 = I can do
it in-repo (code/config/docs) · ⚙ = shared (I prep, operator runs).

---

## State of the world (verified 2026-06-23)

| Piece | Where | State |
|---|---|---|
| Edge capture | fly `bean-sentry-preview`, **12 regions** | ✅ live + hardened (resets/upload fixes) |
| Coordinator + R2 bodies | CF `coordinator.kalxas.com` | ✅ live, archive filling |
| **idx** box (Box B) | `159.69.57.53` | ✅ `bean-index` ×3 nets (Kupo/Ogmios/utxorpc) at `{net}.idx.kalxas.com` |
| **intelligence** box (Box A) | `88.99.31.83` | ✅ **ClickHouse + `sentry-ingest`** (caddy TLS @ intel.kalxas.com) + 2-min CH load timer; bean node + enricher still to wire |
| Edge → ingest wire | `SENTRY_COLLECTOR_URL` | ✅ set (https://intel.kalxas.com/ + bearer token) → events reach ClickHouse |
| ClickHouse schema | `config/sentry-clickhouse/schema.sql` | ✅ complete (incl. `fork_events`/`fork_branch`/`tx_*` — the old "gap" is closed) |
| `sentry-ingest` / `enricher` / `forktracker` | built in-repo | ✅ built + tested, ❌ not deployed |
| DNS `intel.kalxas.com` | → `ingest.kalxas.com` → `88.99.31.83` | ✅ done (2026-06-23) |

**Verified wiring facts (so the steps below are exact):**
- Edge ships CBOR batches to **`<collector.url>v1/ingest/batch`** with `Authorization: Bearer <collector.token>`
  (`HttpEventUploader`). `collector.url` **must end in `/`** (the path is appended). Empty URL ⇒ the
  `LocalDirUploader` (current spool-only behaviour).
- `entrypoint.sh` **already** maps `SENTRY_COLLECTOR_URL`/`SENTRY_COLLECTOR_TOKEN` →
  `-Dsentry.collector.url`/`-Dsentry.collector.token`. **No edge code change needed** — pure secret/config.
- Ingest (`IngestConfig`) defaults to **`127.0.0.1:8666`**, dedups by `event_id`, writes `events.jsonl`
  + a content-addressed body buffer; `MetadataSink` is pluggable (`JsonlMetadataSink` now → a
  `ClickHouseSink` later). Run via the `sentry-dist` bundle: `sentry-ingest/bin/sentry-ingest`.
- `config/sentry-clickhouse/load.sh INGEST_DIR ENRICHED_DIR FORKS_DIR` applies the schema then
  `INSERT … FORMAT JSONEachRow` for events / block_contents / tx_identity / fork_events / fork_branch.
- Deploy mechanism (Box A/B): NixOS modules declare the *services + proxy*; the **app bundle is
  deployed out-of-band** under a `beanRoot` checkout (`make sentry-dist`), exactly like `bean-index.nix`.

---

## Phase 0 — Prerequisites

- [x] 👤 **DNS** `intel.kalxas.com` → box. *(done)*
- [ ] ⚙ **Bundle on Box A.** Ensure a `cardano-bean` checkout exists on `intelligence` (the perf box
  already has one) and build the deployable apps: `nix develop -c make sentry-dist` →
  `build/sentry-dist/{sentry-ingest,sentry-enricher,sentry-forktracker}/bin/*`. (Alternatively
  `make sentry-release` → tar + FOD hash → GitHub release the box fetches.)
- [ ] 👤 **Secrets** (use `zw3rk/infra/ops/secrets`, the repo's existing mechanism):
  - `sentry-collector-token` — one shared secret, used **both** as the fly `SENTRY_COLLECTOR_TOKEN`
    and the ingest `ingest.auth.token`.
  - `clickhouse-readonly` — a read-only ClickHouse user/password (consumed in Phase 4 by the CF Worker).

---

## Phase 1 — Light the pipeline (Milestone I, the keystone) — ✅ DONE 2026-06-23

The single highest-leverage phase: events flow edge → ingest → ClickHouse, and the 12-region fleet
makes fork/diffusion data real immediately. **All steps below landed** (`zw3rk/infra` commit
`intelligence: bean-sentry ingest …`; cardano-bean commit `sentry-event: fix stray leading comma …`).
One bug surfaced + fixed in flight: the ingest's events JSON had a stray leading comma
(`{,"schema_version"`) that ClickHouse rejected — `SentryEventJson.firstNum`, regression test added.

1. [ ] 🤖 **Write `ops/modules/sentry-ingest.nix`** (model on `bean-index.nix`):
   - `writeShellApplication` launcher that locates `…/sentry-dist/sentry-ingest/bin/sentry-ingest`
     under `beanRoot` and execs it with `-Dingest.port=8666 -Dingest.host=127.0.0.1`
     `-Dingest.data.dir=/var/lib/sentry-ingest` and the auth token from a systemd credential.
   - `systemd.services.sentry-ingest`: `ExecStart` = launcher, `StateDirectory=sentry-ingest`,
     `User`, `Restart=on-failure`, `LoadCredential`/`EnvironmentFile` for the token (never in the Nix store).
   - `services.caddy.virtualHosts."intel.kalxas.com"` → `reverse_proxy 127.0.0.1:8666`
     (caddy auto-ACME; the edge's `Authorization: Bearer` is the shared-secret check behind TLS).
   - `networking.firewall.allowedTCPPorts = [ 80 443 ];`
2. [ ] 🤖 **Import it** into `ops/hosts/x86_64-intelligence.nix`.
3. [ ] 👤 **Deploy Box A:** `colmena apply --on intelligence`.
4. [ ] ⚙ **Apply the ClickHouse schema:** on the box,
   `clickhouse-client --multiquery < config/sentry-clickhouse/schema.sql`
   (or just run `load.sh`, which applies it first). Confirm the gap is real:
   `clickhouse-client --query "SELECT count() FROM sentry.events"` → expect `0`.
5. [ ] 👤 **Flip the edge wire:**
   `fly secrets set -a bean-sentry-preview SENTRY_COLLECTOR_URL=https://intel.kalxas.com/ SENTRY_COLLECTOR_TOKEN=<token>`
   (URL **trailing slash**). Uncomment the doc line `cloud/sentry-fly/fly.toml:34` for clarity. Then
   `make sentry-fly-deploy` (rolls all 12).
6. [ ] ⚙ **Verify ingestion end-to-end:**
   - On the box: `tail -f /var/lib/sentry-ingest/events.jsonl` shows events arriving from all regions.
   - `make sentry-fly-events` should now show shipping, not just local spool.
7. [ ] ⚙ **Feed ClickHouse** (batch first): a `systemd.timer` (every 1–5 min) running
   `config/sentry-clickhouse/load.sh /var/lib/sentry-ingest …`. *(Later: a direct `ClickHouseSink`
   replacing `JsonlMetadataSink` for near-real-time — the interface is already pluggable.)*
8. [ ] ⚙ **Prove it:** run `config/sentry-clickhouse/queries.sql` — first-seen diffusion p50/p90/p99
   across regions + fork detection (`GROUP BY slot_no HAVING count(DISTINCT block_hash) > 1`).

**Exit criteria:** `SELECT count() FROM sentry.events` climbs; diffusion percentiles + any forks return.

---

## Phase 2 — Deploy the existing enricher + fork tracker (Milestone II)

Unlocks block↔tx joins ("which captured txs landed in which block, how long after first-seen") and a
clean prev-hash-linked fork feed.

1. [ ] 🤖 **Extend `sentry-ingest.nix`** (or a sibling `sentry-enrich.nix`) with two more services:
   - `sentry-enricher` — `…/sentry-enricher/bin/sentry-enricher` with
     `-Dsentry.enricher.data.dir=<R2-or-ingest bodies>` `-Dsentry.enricher.out.dir=/var/lib/sentry-enriched`
     `-Dsentry.enricher.interval.millis=…` (a periodic decode: block bytes → tx-ids, tx bytes → txid).
   - `sentry-forktracker` — `…/sentry-forktracker/bin/sentry-forktracker` with
     `…data.dir` (the `events.cbor.log`) `…out.dir=/var/lib/sentry-forks` → `fork_events.jsonl` + `fork_branch.jsonl`.
2. [ ] ⚙ **Point `load.sh` at all three dirs:**
   `load.sh /var/lib/sentry-ingest /var/lib/sentry-enriched /var/lib/sentry-forks` (the FORKS args are
   already wired). The `sentry.fork_events`/`fork_branch`/`block_contents`/`tx_identity` tables exist.
3. [ ] 👤 `colmena apply --on intelligence`; verify the enriched + fork tables fill.

---

## Phase 3 — Deepen enrichment (Milestone III, the real intelligence)

Detail in [bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md). Priority order:

1. [ ] 👤/🤖 **Pool attribution** (highest payoff). **No new Box A node needed** — the **Box B indexer**
   already tracks the registered pool set + metadata anchors (`LedgerProjection` → `cnt/PoolDimFeed`),
   and `/v1/pools` already LEFT JOINs `sentry.pool_dim`. The work is **wiring**: schedule the indexer's
   per-epoch `PoolDimFeed` → `sentry.pool_dim` dump (+ `metadata_anchor` via `--anchor-archive-clickhouse`)
   into Box A's ClickHouse over the private link, per
   [bean-sentry-indexer-box.md §1](../runbooks/bean-sentry-indexer-box.md), plus a nightly SMASH/koios
   ticker backfill. (A Box A bean node is only needed for **D** validity labelling — the quarantined
   dry-run validator — not for A/C/E, which the Box B indexer serves.)
2. [ ] 🤖 **Geo/ASN** — the capture-side coarse ASN/country label already exists (Workstream B in the
   `CaptureConnectionManager` geo path); confirm it lands in `sentry.peer_dim` and surfaces in queries.
3. [ ] 🤖 **Fork winner/loser + lost-tx fate** — extend the forktracker (`tx_lost_fate` table exists).
4. [ ] 🤖 **Validity labeling** — the quarantined accept/reject-at-tip validator
   (`tx_validation_result` table exists). Heaviest lift; last.

---

## Phase 4 — Serving API (Milestone IV) — ✅ DONE (live)

- [x] 🤖 A **read-only API** over ClickHouse (+ R2 for body fetch), shipped as
  **`cloud/sentry-api-cf`**: a **Cloudflare Worker** querying ClickHouse over its HTTP interface as the
  `sentry_ro` user (fronted by caddy on `intel.kalxas.com/clickhouse`), keeping the box off the public
  net. Live endpoints: `/v1/networks`, `/v1/sensors`, `/v1/pools`, `/v1/forks`, `/v1/fork-tree`,
  `/v1/diffusion`, `/v1/propagation`, `/v1/validation`, `/v1/tx-validation`, `/v1/double-spends`,
  `/v1/blocks/:hash`, `/v1/tx/:id`, `/v1/health`. (Raw bodies are served by the **coordinator**'s
  `GET /v1/bodies`, not this API.)

## Phase 5 — Website (Milestone V) — ✅ observatory live

- [x] 🤖 **Product path (live):** the static observatory SPA at **`sentry.kalxas.com`**, served from
  the `cloud/sentry-api-cf` Worker's `[assets]` (same origin as the API) — fork-tree, propagation
  waterfall, diffusion, pools, tx-validation over the live endpoints. Iterate the visuals here.
- [ ] ⚙ **Ops path (optional):** Grafana co-located on Box A over ClickHouse, only if an internal
  ops surface beyond the public observatory is wanted.

---

## Cross-cutting

- **Fleet** — already globe-spread (12 regions); `make sentry-fly-scale SENTRY_REGIONS=…` to adjust.
- **Retention** — ClickHouse hot TTL 30–90 d; cold partitions + raw CBOR → R2 (free egress).
- **Secrets to rotate** — `sentry-collector-token` (fly + ingest), coordinator `AUTH_TOKEN` (CF),
  `clickhouse-readonly` (CF Worker). The coordinator token + R2 are fleet-wide SPOFs.
- **Doc debt** — once Phase 1 lands, update the stale `intelligence-platform.md` "Where we are" table
  and retire the one-box framing in `bean-sentry-central-deploy.md`.

---

## Critical path (do these first)

**Phase 1, steps 1→8.** The only new code is one NixOS module (`sentry-ingest.nix`, ~`bean-index.nix`
shape); everything else is config/secrets/`colmena apply`/SQL. The 12-region fleet means the first
fork + diffusion graphs appear the moment step 7 runs.
