---
type: Plan
title: "bean-sentry — central collection & infrastructure (separated from the edge design)"
---

# bean-sentry — central collection & infrastructure

Status: **proposed** (companion to [bean-sentry-design.md](bean-sentry-design.md)).
Scope: everything *behind* the edge agent — central ingestion, streaming, storage,
enrichment/validation, analytics, deployment economics, and provider placement. The
**edge agent** (the lightweight capture peer) is specified separately; read that first.

> Guiding constraint (carried from the discussion and from how bean already runs):
> **do not let a managed-serverless runtime become the Cardano peer.** Long-lived N2N
> TCP + local spooling + a JVM belong on cheap VPS/dedicated hosts. Cloud belongs at
> the front door, storage, and analytics. The cheapest serious MVP is *many cheap
> regional sentries → one beefy central box → cheap object storage*.

---

## 1. Architecture (capture breadth at the edge, semantics in the centre)

```text
Cardano P2P network
   ▲ outbound only (NAT-friendly)
   │
[ bean-sentry edge agents ]  ── batched protobuf + zstd, gRPC/mTLS ──►
   │
   ▼
Regional ingest gateway(s)          auth(mTLS) · schema/seq validation · dedupe · split raw↔meta
   ├── raw tx/block CBOR ───────────────────────────────► object store (R2 / Hetzner OS / S3)
   └── metadata events ─────────────────────────────────► durable stream / direct insert
                                                              │
                                                              ▼
                                                  metadata store (ClickHouse)
                                                              │
   ┌──────────────────────────────────────────────────────────┴─────────────┐
   ▼                          ▼                          ▼                    ▼
enricher(s)            validator adapter         fork tracker            query API + dashboards
hash verify,          dry-run / quarantined      block DAG, branches,    diffusion curves,
tx-id extraction      accept/reject @ tip        rollbacks, lost-tx fate forks, sensor health
from block bodies     (real bean full node)
```

The edge is optimised for **capture breadth**; correctness lives here. The two are never
mixed: an event is always tagged with *what it is* (observation vs validation vs
inference).

**Capture is exhaustive; validity is a label, not a filter.** The edge captures *every*
transaction it is offered — valid, malformed, conflicting, expired, and **adversarial** —
because the primary use case is network intelligence: tracing **where a bad transaction
first entered the public relay mesh** and how it diffused. The central validator therefore
*classifies* (accept/reject at a tip), it never *gates* what was captured, and a hash
mismatch or a reject is itself a signal — fed to the origin/fork analytics, never dropped.

---

## 2. Central services

| Service | Responsibility | MVP form |
|---|---|---|
| `bean-sentry-ingest` | mTLS auth, schema + per-sensor sequence validation, dedupe by `event_id`, split raw CBOR → object store and metadata → stream/DB, durable ack | one process on the central box (caddy/nginx TLS in front) |
| `bean-sentry-config` | sensor registry, client-cert issuance, **signed** config bundles, peer assignment, rate limits, HMAC-key rotation, emergency disable | small service + Postgres/SQLite; edges refuse unsigned config |
| `bean-sentry-peer-allocator` | spread sensors across ASNs/regions, per-peer connection budgets, denylist, avoid over-sampling one relay | part of `config` initially |
| `bean-sentry-enricher` | verify tx/block hashes, **extract tx-ids from block bodies** (`ConwayBlockBody`), normalise ASN/region, first-seen joins, derived events | **built (structural decode); `make sentry-enricher`** — see note below |
| `bean-sentry-validator` | classify captured txs accept/reject **at a tip**, in **dry-run** or **quarantined** mode (outbound disabled) — never normal local submission | a real **bean full node** + adapter |
| `bean-sentry-fork-tracker` | block DAG, competing tips, rollbacks, branch winner/loser, lost-branch tx fate | **built (forks + rollbacks); `make sentry-forktracker`** — replays events.cbor.log → `fork_events.jsonl`. Branch winner/loser + lost-tx fate are follow-ons. |
| `bean-sentry-api` | tx timeline / diffusion / block propagation / forks / sensor health, with public-aggregate vs research vs restricted access tiers | HTTP API + Grafana |

> **Built: `bean-sentry-ingest`** (module `sentry-ingest`, `make sentry-ingest`). JDK
> `HttpServer` (no framework/gRPC dep) — `POST /v1/ingest/batch` decodes the CBOR
> `IngestBatch`, stores raw CBOR content-addressed + deduped, writes decoded events to a
> metadata sink, and makes metadata durable *before* a 200 (a non-200 ⇒ the edge retries
> from its intact spool, idempotent via `event_id` dedup). Sinks are pluggable —
> `LocalFsObjectStore` + `JsonlMetadataSink` for the MVP, **R2 + ClickHouse slot in behind
> the same `RawObjectStore`/`MetadataSink` interfaces.** The edge `HttpEventUploader` is the
> client. Plain HTTP; caddy/nginx terminates TLS/mTLS in front, or an optional bearer token.

> **Built: `bean-sentry-enricher`** (module `sentry-enricher`, `make sentry-enricher`) — the
> *structural decode* the lightweight edge defers. It walks the ingest's content-addressed
> object store and runs bean's ledger codec over each captured object (via `BlockView` +
> `ConwayBlockBody` + `ConwayTx`, native-free), emitting `block_contents.jsonl`
> (block_hash → tx-ids + tx_count) and `tx_identity.jsonl` (content hash → real Cardano txid).
> Incremental + idempotent (a `processed.txt` ledger). The remaining enricher duties —
> **first-seen joins, ASN/region normalisation** — are GROUP-BY/dimension work that belongs in
> ClickHouse SQL over the event tables, not in this decoder.

**Validator quarantine rule (critical):** captured transactions must **not** be fed into
a normally-connected node via ordinary local submission — that would accelerate
diffusion and destroy the signal we measure. Use offline ledger **dry-run** (best for
non-contamination) or a **quarantined mempool** with outbound propagation disabled. Every
validation result records `validator_node_id`, `tip_hash/slot`, `validation_mode`,
`protocol_params_hash`, `result`, `reject_reason`. "Rejected" always means *at this tip*.

bean is uniquely suited to the validator role: it already does N2C `LocalTxSubmission`,
`LocalStateQuery`, and quarantine-friendly mempool admission; a `full-backed` sensor (edge
agent + local bean node) additionally emits real `tx_mempool_accepted/rejected_local`,
`block_adopted_local`, `rollback_local` as a calibration set.

The central bean also doubles as the source for the optional **`ProxyChainReader`** (edge
design §3.2): it already serves whole followed blocks over **N2C `LocalChainSync`** (mux id
5), so — *only if edge sentries are demoted too often* — a sentry can consume that stream
and re-serve a bounded recent chain window to stay "hot" with its peers. This proxies
*blocks*, never transactions, so it does not distort the diffusion/origin measurement.

---

## 3. Pre-existing building blocks (don't build the boring parts)

| Concern | Use | Notes |
|---|---|---|
| Streaming backbone | **Kafka / Redpanda** (later) | only when one box outgrows direct insert; partition by `tx_id` / `block_hash` |
| Analytics store | **ClickHouse** | append-heavy, timestamped, high-cardinality — its sweet spot |
| Raw object store | **R2** (default) / Hetzner Object Storage / any S3 | content-addressed, deduped; free egress matters (§5) |
| Observability | **OpenTelemetry Collector** → Prometheus/Grafana | agent/collector/JVM metrics, traces, logs — **not** the domain-event carrier |
| Control plane | small custom service + Postgres | signed configs, registry |
| Dashboards | **Grafana** + a custom explorer | diffusion waterfall, fork tree |

Domain events (`tx_id_seen`, …) ride an explicit protobuf schema + object storage +
durable stream — **never** OpenTelemetry or a log pipeline.

### Topic / partition sketch (if/when a backbone is added)

```text
sentry.raw.{tx_id_seen,tx_body_seen,block_header_seen,block_body_seen,peer_event,sensor_health}.v1
sentry.enriched.{tx_first_seen,tx_validation_result,tx_inclusion,block_first_seen,fork_event,peer_quality}.v1
sentry.control.{sensor_config,peer_assignment}.v1
keys: tx_* → tx_id ; block_* → block_hash ; peer_event → sensor_id+peer_hmac ; health → sensor_id
```

### ClickHouse: the tables that matter first

`tx_observation` (ORDER BY `tx_id, observed_at, sensor_id, peer_id_hmac`), `tx_body`
(ReplacingMergeTree by `tx_id`), `block_observation` (ORDER BY `block_hash, observed_at,
sensor_id`), `fork_branch`, `tx_validation_result`. Object storage holds the CBOR;
ClickHouse holds keys + decoded metadata only. (DDL sketches in the source discussion;
finalise against real captured volumes.)

---

## 4. Cloud placement — what fits where

The recurring lesson: **edge = raw TCP host; cloud = front door + storage + analytics.**
Serverless runtimes (Cloudflare Workers, Cloud Run scale-to-zero, etc.) are wrong for a
persistent N2N peer (outbound-only/short-lived TCP, small isolate memory, no local
spool). They are right for ingest auth/routing and managed storage.

### If using Cloudflare (front door + storage + control plane)

| Component | Cloudflare fit | Use |
|---|---|---|
| Edge capture agent | ✗ weak | cheap VPS, **not** Workers/Containers |
| Ingest endpoint auth | ✓ strong | **API Shield mTLS** (per-sensor client cert; supports gRPC/protobuf) |
| Ingest protection | ✓ strong | **WAF + Rate Limiting** by `sensor_id`/path/body-size |
| Regional routing | ✓ strong | **Load Balancing** (pools per region; edges keep their own fallback list) |
| Raw CBOR archive | ✓✓ very strong | **R2** — S3-compatible, **free egress**, content-addressed keys |
| Metadata lake (MVP) | ✓ | **Pipelines → R2 Iceberg → R2 Data Catalog → R2 SQL** (low-ops; not for live stateful analytics) |
| Small metadata buffering | ✓ (with care) | **Queues** (128 KB cap → metadata only, never raw CBOR; batch ≥1000/msg or costs explode) |
| Control plane | ✓ | **D1** (registry, source of truth) + **KV** (cached signed configs) + **Durable Objects** (per-sensor ack cursor / peer-budget leases) |
| Fleet health metrics | ✓ | **Workers Analytics Engine** (high-cardinality op metrics, not domain events) |
| Platform logs | ✓ | **Logpush** (ingest/WAF/mTLS logs, not `tx_id_seen`) |
| bean validators / heavy analytics | ✗ | normal VMs / the Hetzner box |

Two Cloudflare-fronted shapes: **(A) Cloudflare-native MVP** (Workers ingest → Pipelines
→ R2 lake; lowest ops, weaker live stateful analytics) and **(B) Cloudflare-fronted
serious pipeline** (CF for DNS/TLS/mTLS/WAF/LB/R2 only; Kafka/Redpanda + ClickHouse +
bean validators on real VMs). Start with the lean box (§5); add (A)/(B) when volume
demands.

### GCP / Azure

Cleaner *managed* pipelines (GCP: Cloud Run → Pub/Sub → BigQuery → GCS + Compute Engine
bean node; Azure: Container Apps → Event Hubs → Blob → ADX/ClickHouse-on-VM), but
**unlikely to beat Hetzner+R2 on price**. Watch the traps: Pub/Sub bills a 1 KB minimum
per message (batch!) and BigQuery/ADX are not cheap dashboard backends; GCS/Blob charge
internet egress, which bites every time the central box re-reads raw CBOR.

---

## 5. The recommended MVP: cheap regional sentries + one Hetzner core + R2

```text
Edge:    25–50 lightweight sentries on cheap, ASN-diverse VPS (see §7). 1 vCPU / 512 MB–1 GB.
Central: ONE Hetzner dedicated/auction box — 64–128 GB RAM, 1–4 TB NVMe, 1 Gbit/s:
           caddy/nginx (TLS/mTLS) · bean-sentry-ingest · a bean full node (validator)
           · ClickHouse (7–30 d hot) · local append-only queue (no Kafka yet)
Archive: R2 for raw tx/block/event CBOR + ClickHouse cold exports + backups.
```

A single central box is fine for an MVP **because diffusion timestamps are generated at
the edge** — global upload latency to one box does not corrupt timing as long as each
sentry signs and uploads its own edge timestamps. Add Redpanda/replicas later when one
box is outgrown or a second validator perspective is wanted.

**R2 vs Hetzner Object Storage:** R2 is the cloud-neutral default (free internet egress —
the central box can re-read/reprocess from anywhere at no egress cost; S3-compatible).
Hetzner Object Storage can be cheaper if you accept EU-only and keep compute on Hetzner.
Start with R2.

### Cost-control rules that dominate the bill

```text
1. Keep edge nodes light (no full node, no chain DB).
2. Batch uploads aggressively (NEVER one event per Queue message / per object).
3. Content-address + dedupe raw CBOR (don't store the same tx body from 50 sensors).
4. Keep full-backed nodes rare.
5. One compressed segment per sensor per minute; one object per unique tx/block body.
6. ClickHouse hot only; TTL-export cold partitions to R2.
```

Why raw chain data is *not* the cost driver: worst-case block bodies ≈ 4,240 blocks/day
× 90,112 B × 30 ≈ **~11.5 GB/month**. The real costs are **edge-node count**,
**full-backed validators**, and **small-object write amplification** (Class-A ops /
per-message Queue ops) — all controllable by batching + dedup.

---

## 6. Cost model (planning ranges, not quotes)

Lean architecture (cheap regional sentries + one Hetzner core + R2):

| Fleet | Edge sentries | Central Hetzner | Object storage | **Total / mo** |
|---:|---:|---:|---:|---:|
| 25 | $150–$350 | $70–$180 | $5–$30 | **$225–$560** |
| 50 | $350–$800 | $70–$180 | $10–$50 | **$430–$1,030** |
| 100 | $800–$1,700 | $100–$250 | $20–$100 | **$920–$2,050** |

Recommended first real deployment (≈50 light sentries, 1 regional-body per major region,
0–2 full-backed/validators, one Hetzner core + R2, ClickHouse Basic or self-hosted, no
Kafka): **~$450–$1,100/mo**, comfortably under the "$1–3k practical budget."

Per-component planning numbers: light edge node **$4–$12/mo** (DO droplets from $4 incl.
500 GiB out; Lightsail/Linode ~$5–$12 with 1–2 TB transfer); central Hetzner
dedicated/auction **€60–€180/mo** (EX44-class: i5-13500, 64 GB, 2×NVMe, unlimited
traffic — size disk first, RAM second, CPU third); R2 storage **~$1–$15/mo** at these
fleet sizes (storage is cheap; **Class-A writes** are the risk — one segment/sensor/min
≈ 8.64M writes/mo ≈ ~$34 at 200 sensors). The pathological design (200 full nodes, every
body from every peer, one Queue msg + one object per event, managed Kafka + managed
ClickHouse + Enterprise CF from day one) reaches **$25k–$75k+/mo** — avoided entirely by
§5's rules.

---

## 7. Provider placement for a small fleet (10–20 sentries)

With a tight budget, **buy provider/ASN diversity first, then geography, then price.**
A 20-node fleet from one provider looks global but samples one routing universe.

```text
Allocation caps:
  10-node fleet: max 3 nodes/provider (ideally ≤2 each of Hetzner/DO/Akamai/OVH;
                 Vultr may be 3–4 only because it covers São Paulo/Joburg/Seoul/Mexico).
  20-node fleet: max 5 nodes/provider; max 2/country (except intentional US/EU dupes);
                 max 1 per provider+datacenter pair.
```

| Provider | Best for |
|---|---|
| **Vultr** | hard geography: São Paulo, Johannesburg, Seoul/Tokyo, Mexico City, Melbourne/Sydney |
| **DigitalOcean** | stable global: NYC/SFO/AMS/FRA/LON/SGP/BLR/SYD |
| **Akamai/Linode** | alternate backbone: Newark/Chicago/Dallas/Toronto/London/Frankfurt/Mumbai/Singapore/Sydney/Tokyo |
| **Hetzner** | one cheap EU baseline (DE/FI) — don't overload, esp. if the central box is also Hetzner |
| **OVH / Leaseweb / Scaleway** | extra non-hyperscaler EU peering diversity (mind APAC bandwidth caps) |
| **AWS Lightsail / Oracle free** | opportunistic hyperscaler comparison point, not the backbone |

**Recommended starting 12** (better cost-to-signal than 10): 2 North America, 2 Europe,
4 APAC/Oceania, 1 India, 1 South America (São Paulo — don't approximate LATAM from
Miami), 1 Africa (Johannesburg — don't approximate from Europe), 1 rotating scout. Keep
**2 nodes as monthly-rotating scouts** for exploration on top of a stable baseline.

---

## 8. Privacy, safety & security (build guardrails into the data model)

```text
Peer identity:  upload peer_id_hmac = HMAC(daily_secret, ip:port:magic), never raw IP by default.
                Exact IP only in a restricted, short-retention, access-logged table with legal basis.
Public API:     aggregate by region/ASN/sensor-class/time-bucket only.
                NEVER publish single-peer origin claims, wallet/user identity, or "tx came from IP x".
Origin output:  observed (sensor/peer-group/region/ASN first-seen) vs inferred (candidate set +
                confidence + clock/request-interval uncertainty) vs unknown (true submitter). Label all three.
Edge security:  mTLS client cert/sensor; signed configs (refuse unsigned); no inbound admin API;
                least-privilege user; bounded disk; NO block/stake/wallet keys ever.
Collector:      mTLS + sensor allowlist + rate limits + schema validation + batch checksums +
                dedupe + per-service IAM + audit logs.
Abuse:          rate limits + non-propagation defaults in CODE, not just config (see edge design §4.3).
```

Respect Cardano's peer-sharing consent model (node-level enablement + per-peer
advertisement + remote consent) and do not advertise private infrastructure.

---

## 9. Relationship to the edge design

This document owns everything central: ingest, storage, streaming, enrichment,
validation, fork tracking, analytics, cost, and placement. The
[edge design](bean-sentry-design.md) owns the lightweight capture agent and its staged
gates (S0–S6). The handoff point is **S5** (edge ships batched protobuf + raw objects to
`bean-sentry-ingest` over gRPC/mTLS) and **S6** (central peer assignment + a first
diffusion waterfall across ≥3 vantage points). The `full-backed` calibration profile and
the full analytics surface are intentionally deferred until the lightweight fleet proves
capture works.
