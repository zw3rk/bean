---
type: Plan
title: "bean-sentry — deep enrichment design (Milestone III: pool / geo / fork-resolution / validity)"
---

# bean-sentry — deep enrichment (Milestone III)

Status: **built** — Milestone III enrichment is code-complete + unit-tested (deploy infra-gated; see
*Implementation status* below).
Owner: networking / intelligence stream.
Scope of *this* document: the **deep-enrichment** layer that turns the captured raw
observations into *intelligence*. The capture edge ([bean-sentry-design.md](bean-sentry-design.md))
and the collection/storage pipeline ([bean-sentry-infrastructure.md](bean-sentry-infrastructure.md))
are prerequisites; the platform-level sequencing lives in
[bean-sentry-intelligence-platform.md](bean-sentry-intelligence-platform.md) (this doc is its
Milestone III, expanded).

> **Why this doc exists.** Today's `sentry-enricher` does **structural decode only**:
> block bytes → tx-ids (`BlockEnricher`, `sentry-enricher/.../BlockEnricher.java:43`) and
> tx bytes → real Cardano txid (`TxEnricher`). That is necessary but shallow — it answers
> *"what txs were in this block"* but none of the questions the platform exists to answer:
> *which pool* forged a block, *where* a peer is, *which fork branch won* and *what happened
> to the losing branch's txs*, and *would a real node have accepted this tx*. Those are four
> distinct enrichment workstreams (A–D below), each adding a ClickHouse **dimension/fact
> table** the API and website (M4/M5) join against. None require re-capturing — every input
> is already in R2 (bodies) or the `sentry.events` stream (observations).

> **Implementation status (2026-06-22).** Workstreams **E (off-chain metadata archive)** and **F
> (entity labelling)** are **built + unit-tested**:
>
> - **E — anchor archive:** the `sentry.metadata_anchor` table; the hardened `AnchorResolver`
>   (fail-closed `Blake2b-256` verify + SSRF / scheme / size / no-redirect guards); `MetadataArchive`
>   (verify → content-addressed `BlobStore` → `metadata_anchor` row, OK/MISMATCH/UNFETCHABLE) with
>   pool/DRep **ticker/name parsing** (CIP-6 / CIP-119) into the row's convenience fields;
>   **anchor capture in `ledger-conway`** for **pool, DRep, and governance** (proposal-rationale /
>   new-constitution / vote anchors — all golden-safe, the Plutus ScriptContext still drops them);
>   `AnchorFeed.{poolAnchors,drepAnchors,govAnchors,all}` feeding them rollback-aware from
>   `LedgerProjection`; and the **live wiring** — `MetadataAnchorSink` (`JsonlAnchorSink` +
>   `ClickHouseAnchorSink`), the dedup'd per-block `AnchorArchiveJob`, and a `ChainEventBus`
>   subscriber in `BeanIndexMain` (`--anchor-archive-clickhouse=<url>` / `--anchor-archive-jsonl=<file>`,
>   blobs via `FsBlobStore`) driving it over the `--immutabledb` backfill tail + the live follow.
> - **F — entity labelling:** `Cip26Archive` durably snapshots CIP-26 token-registry entries through
>   the same archive; the rollback-aware **`HandleIndex`** gives point-in-time `$handle`→address
>   resolution (`resolveAt` / `historyOf`), folded live in `BeanIndexMain` and served at
>   `/handle/{name}?at_slot=<slot>` alongside the existing current-holder `/handle` (`HandleResolver`).
>
> **Workstream B (geo / ASN) is now also built + unit-tested** (edge-side, fully independent of the
> bean node) — see the §B status note below. The privacy-safe peer-location labels (ASN, ASN org,
> 2-letter country) + the sensor's own region ride additively on `peer_handshake_complete`; the
> resolver is an offline bundled-CSV `BundledGeoResolver` (the production MaxMind `.mmdb` path stays
> infra-gated).
>
> **Workstream D (validity labelling) is now also built + unit-tested** (the quarantined dry-run core;
> the live capture loop is infra-gated) — see the §D status note below. The phase-1 validity labeller
> `DryRunValidator` + the sealed `ValidationResult` (Accept / Reject) live in **bean-index**
> (`com.zw3rk.bean.index.validation`), replaying each captured tx through `ledger-conway`'s real
> `LedgerValidator` over an ephemeral, non-propagating `OverlayUtxoMap` (quarantine), and the
> `sentry.tx_validation_result` table is in the schema.
>
> **Workstreams A (pool_dim) and C (fork resolution) are now also built + unit-tested** — see the §A
> and §C status notes below; with this all six deep-enrichment workstreams (A–F) are code-complete.
> **A — issuer→pool attribution:** `Cert.PoolRegister` carries the registration's economic + topology
> params additively (golden-safe — the Plutus ScriptContext still encodes only operator + VRF key),
> decoded in `ConwayTx`; `LedgerProjection` tracks rollback-aware `PoolParams`; `PoolDimFeed` projects
> them to `sentry.pool_dim` (CIP-5 `pool1…`), and the `sentry.block_header_attributed` view joins
> observed headers → `pool_dim` → the verified `metadata_anchor` archive (so a raw `issuer_vkey_hash`
> resolves to a bech32 pool id + ticker/name). **C — fork resolution:** `BlockDag.resolveForks(K)`
> walks the passive header DAG to pick a winner/loser past a settle-depth gate (corroborated by
> rollback observations), `ForkEvent` gains a `fork_resolved` kind, the pure `LostTxFateClassifier`
> labels lost txs reincluded / orphaned / conflicting, and `sentry.fork_events` / `sentry.fork_branch`
> / `sentry.tx_lost_fate` are in the schema — the header-DAG winner is a passive *"winner so far"*
> heuristic, never a consensus verdict.
>
> **Still infra-gated / separately-scoped:** the actual cross-box **deploy** (bean-index on Box B →
> Box A's ClickHouse + an R2 `BlobStore`, per [bean-sentry-indexer-box.md](../runbooks/bean-sentry-indexer-box.md));
> seeding the `LedgerProjection` / `HandleIndex` from the snapshot's pre-snapshot pool/DRep/gov state
> (a **Mithril-fallback-only** concern — the default genesis sync, [ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md),
> captures pool/DRep/gov state from its first on-chain appearance, so no seeding is needed);
> the production MaxMind `.mmdb` resolver for **B**; the **D** live capture loop (N2C tip/pparams fetch
> + a synced real UTxO snapshot + the continuous capture→validate→spool); the **A** per-epoch
> `PoolDimFeed`→ClickHouse dump scheduling + the nightly SMASH/koios ticker backfill; and the **C**
> live per-block tx-id/input-set feed from block bodies (R2 / enricher `block_contents`) into
> `LostTxFateClassifier` + cross-checking the heuristic winner against a real bean node's
> chain-selection oracle.

---

## 0. The workstreams, at a glance

| # | Workstream | Adds | Source of truth | Runs | Effort | Priority |
|---|---|---|---|---|---|---|
| **A** | Pool / issuer attribution | "*which pool forged this block*" | co-located bean node (on-chain) + SMASH/koios (ticker) | central | M | **highest** |
| **B** | Geo / ASN | "*where is this peer / where did it propagate*" | sentry-side offline GeoIP (MaxMind mmdb) | **edge** | S–M | high |
| **C** | Fork resolution | "*which branch won; what happened to the loser's txs*" | extend `sentry-forktracker` + bean node as chain oracle | central | M | high |
| **D** | Validity labeling | "*would a node accept this tx at this tip*" | bean node in **quarantine** mode | central | L | lowest (defer) |
| **E** | Off-chain metadata **archive** | "*durable ticker/DRep/gov labels that survive URL rot*" | on-chain anchor `{url,hash}` → fetch+verify → R2 | central | M | high |
| **F** | Entity labelling | "*$handle / native-token names on addresses & assets*" | bean-index `AdaHandle`/`HandleResolver`/`Cip26Fetcher` (ADR-0011) + on-chain | central | M–L | later |

> **The keystone dependency is one bean full node, co-located on the intelligence box.** It
> is *already* in the central-deploy runbook ([bean-sentry-central-deploy.md](../runbooks/bean-sentry-central-deploy.md))
> as the "validator". Standing it up read-only unlocks **A** (authoritative pool set) and
> **C** (authoritative chain-selection oracle) immediately; **D** additionally needs its
> quarantined dry-run mempool. **B** is fully independent (edge-only, no node).
>
> **E** and **F** reuse what already exists. **E** rides the existing body-dedup **coordinator +
> R2** — the on-chain anchor hash *is* the content address — and generalises bean-index's
> `PoolMetadataResolver` (fail-closed `Blake2b-256` verify). **F** reuses bean-index's
> `AdaHandle` / `HandleResolver` / `Cip26Fetcher` (ADR-0011), which already exist but are wired
> to the indexer, not the platform, and **persist nothing**.

---

## A. Pool / issuer attribution — highest value, near-free linkage

### A.1 The linkage is direct (no opcert indirection)

The Conway/Praos `header_body`'s third field is the **issuer cold verification key**. The
edge already decodes it and stores its hash:

```
issuer_vkey_hash = Blake2b-224(issuer_vkey)        // BlockHeader.java:163-164,178
```

That 28-byte hash **is the pool ID** — identical to the on-chain `pool_keyhash` in a
stake-pool registration certificate (`Blake2b-224` of the operator's cold vkey; cardano-ledger
`PoolParams`/`Cardano.Ledger.Keys`). The code comment says as much: *"the pool id / issuer
identity"* (`BlockHeader.java:178`). The edge captures it on every header
(`CapturePeerConnection.java:255` → `SentryPayload.BlockHeaderSeen.issuerVkeyHash`,
`SentryPayload.java:113`), and it is already serialised into the payload JSON under the key
**`issuer_vkey_hash`** (`SentryEventJson.java:78`).

So attribution is a **join**, not a computation:

```
block_header_seen.issuer_vkey_hash  ==  pool_dim.pool_id        (both = hex Blake2b-224 cold-key hash)
```

To present a pool to humans, bech32-encode the 28-byte hash with HRP `pool` → `pool1…`
(CIP-5). Resolve ticker/name from off-chain metadata.

> **Opcert hot-key rotation is a non-issue for identity.** The header also carries the
> operational-cert hot KES vkey + counter (`BlockHeader.opcertCounter`,
> `consensus/.../PraosHeader.java`). The opcert binds a *rotating hot KES key* to the
> *stable cold key* — but the **identity field we attribute on is the cold key**, which never
> rotates over a pool's life. So no rotation handling is needed for "which pool". The
> `opcert_counter` is itself a *signal* worth surfacing (see A.5): a counter that goes
> backwards or duplicates across blocks at the same identity is a misconfig / key-compromise
> tell. *(Historical caveat: pre-Shelley-decentralisation TPraos blocks had a genesis
> delegate as issuer, not a pool. Irrelevant for tip-following Conway sentries; note only for
> backfill of old ranges.)*

### A.2 Where it runs & the source of truth

Two layers, both **central**:

1. **On-chain pool set (authoritative, no external dep)** — the co-located bean node already
   tracks pool registrations/retirements in its ledger state. bean exposes the active set as
   `PoolDistribution` (`ledger-conway/.../PoolDistribution.java:30`), whose `PoolStake` record
   already carries exactly the join key + crypto identity + stake:
   `poolId` (= the cold-key hash), `vrfKeyHash`, and the active-stake fraction
   (`PoolDistribution.java:41-46`). A small **per-epoch dump job** reads the node's pool set
   (the registered `PoolParams`: pledge, fixed cost, margin, reward account, owners, relays,
   metadata anchor `{url, hash}`, plus registered/retired epoch) and writes `pool_dim` rows.
   This is read-only — **no quarantine needed** for workstream A.
2. **Off-chain metadata (best-effort ticker/name)** — the registration cert carries only a
   *metadata anchor* (a URL + a `Blake2b-256` hash of the JSON at that URL). The human-facing
   `ticker`/`name`/`homepage`/`description` live in that JSON. Resolve via either:
   - **fetch + verify**: GET the anchor URL, check `Blake2b-256(body) == metadata_hash`, parse
     (CIP-6 fields). Self-contained, but many URLs are dead → coverage gaps.
   - **SMASH / koios import** (recommended primary for ticker): SMASH is the canonical
     aggregator that already does fetch+verify+dedup; koios `/pool_list` + `/pool_metadata`
     give `{pool_id_bech32, ticker, name, homepage}` over plain REST. Import nightly.

   Recommendation: **on-chain dump = authoritative for everything except ticker/name**; layer
   SMASH/koios on top for the human label, marked `metadata_source` so the UI can show
   "unverified" where it came from an aggregator.

   > **Do not treat SMASH/koios as the durable store.** They are third-party caches that delist
   > and prune, and the anchor URLs themselves rot. Fetch-and-**verify-and-archive** the bytes
   > ourselves at first sight — see **Workstream E**, which makes the verified pool-metadata blob
   > a permanent, content-addressed R2 object. `pool_dim.ticker/name` then *sources from that
   > archive*; SMASH/koios degrade to a **backfill** for anchors we could not fetch.

### A.3 Data model

```sql
-- Slowly-changing pool dimension. Versioned by valid_from_epoch so param changes are visible;
-- ReplacingMergeTree collapses re-dumps of the same (pool_id, epoch).
CREATE TABLE IF NOT EXISTS sentry.pool_dim
(
    network          LowCardinality(String),
    pool_id          String,                 -- hex Blake2b-224 cold-key hash == issuer_vkey_hash
    pool_id_bech32   String,                  -- pool1… (CIP-5)
    valid_from_epoch UInt32,                  -- the epoch this row's params took effect
    vrf_key_hash     String,
    pledge           UInt64,
    fixed_cost       UInt64,
    margin           Float64,
    reward_account   String,
    relays           Array(String),           -- "host:port" / dns, for topology cross-check
    metadata_url     String,
    metadata_hash    String,
    ticker           String,                   -- off-chain (SMASH/koios), may be ''
    pool_name        String,
    homepage         String,
    metadata_source  LowCardinality(String),   -- 'onchain_fetch' | 'smash' | 'koios' | ''
    retired_epoch    Nullable(UInt32),
    updated_at       DateTime
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, pool_id, valid_from_epoch);

-- Step 1 (the gap fix): surface issuer_vkey_hash from the payload. The current
-- sentry.block_header_seen view (schema.sql:50-59) omits it — add this one line:
--     JSONExtractString(payload, 'issuer_vkey_hash') AS issuer_vkey_hash
-- Step 2: the pool-attributed view = block headers LEFT JOIN the pool dimension.
CREATE VIEW IF NOT EXISTS sentry.block_header_attributed AS
SELECT
    h.observed_at, h.observed_at_unix_nanos, h.sensor_id, h.network,
    h.block_hash, h.prev_hash, h.slot_no, h.block_no,
    h.issuer_vkey_hash                                        AS pool_id,
    p.pool_id_bech32, p.ticker, p.pool_name
FROM sentry.block_header_seen AS h
LEFT JOIN sentry.pool_dim AS p
       ON p.network = h.network AND p.pool_id = h.issuer_vkey_hash;
-- (ClickHouse picks the latest pool_dim row per (network, pool_id) after ReplacingMergeTree
--  merge; for point-in-time params, join on valid_from_epoch <= the header's epoch instead.)
```

> **Impl note (do this first, it is one line):** extend `sentry.block_header_seen`
> (schema.sql:50-59) with `JSONExtractString(payload, 'issuer_vkey_hash') AS issuer_vkey_hash`.
> The data has been captured since day one; only the view omits it. The `pool_dim` join then
> works against real history retroactively.

### A.4 Refresh cadence

- **On-chain dump**: at each **epoch boundary** (the pool set changes there — a registration in
  epoch *n* is active from *n+1*). One dump per network per epoch (~5 days Preview/Preprod,
  ~5 days mainnet). Cheap; ~3k pools mainnet.
- **Off-chain ticker**: **nightly** SMASH/koios import (tickers change rarely).

### A.5 Small edge add-on (optional, additive)

Surface `opcert_counter` (already decoded, `BlockHeader.opcertCounter`) into
`BlockHeaderSeen` + the JSON, so per-pool opcert-counter anomalies (regressions / clashes —
a key-compromise or duplicate-node tell) are queryable. Additive payload field; bump
`SCHEMA_VERSION` only if the CBOR layout changes (append → no bump needed if the codec is
length-prefixed; confirm in `SentryEventCodec`).

### A.6 Open questions
- Multi-pool operators share a cold key per pool (1:1), so no ambiguity — but **multi-instance**
  pools (same cold key, many block-producers) all attribute to one `pool_id` (correct).
- Backfill: do we attribute the historical range already in `sentry.events`? Yes — the join is
  retroactive once the view surfaces `issuer_vkey_hash`; `pool_dim` just needs the right
  `valid_from_epoch` rows (dump can walk the node's history or accept "current-epoch-only" to
  start).

**Effort: M.** Mostly the per-epoch dump job + SMASH import + table; the linkage itself is free.

---

## B. Geo / ASN enrichment — edge-side, privacy-preserving

> **Implementation status (2026-06-22).** Workstream **B** is **code-complete + unit-tested** (the
> deploy-time production dataset is infra-gated; see below):
>
> - **`PeerEvent` (sentry-event)** carries four additive geo/region fields — `peerAsn`,
>   `peerAsnOrg`, `peerCountry`, `sensorRegion` — populated only on `peer_handshake_complete`
>   (defaulted `0/""/""/""` elsewhere). A 6-arg convenience constructor keeps all existing call
>   sites unchanged.
> - **`SentryEventCodec` is append-only / version-tolerant — NO `SCHEMA_VERSION` bump.** The
>   `PeerEvent` payload grew from a 7-element to an 11-element CBOR array; the decoder reads the
>   array arity and reads the four new fields only when present (`arity >= 11`), so an **old
>   arity-7 sensor and a new arity-11 sensor both decode against the same ingest**. sentry-ingest
>   reuses this codec, so the tolerance is automatic there. (Resolves the §9 schema-version
>   question: length-prefixed append, mixed-fleet safe.)
> - **`SentryEventJson`** renders `peer_asn` / `peer_asn_org` / `peer_country` / `sensor_region`
>   (snake_case, matching the `sentry.peer_dim` columns).
> - **`GeoResolver` + `GeoData` + `BundledGeoResolver` (sentry-protocol)** — an offline, in-process,
>   zero-dependency longest-prefix CIDR resolver over a **bundled SAMPLE classpath CSV**
>   (`sentry-protocol/src/main/resources/geoip/asn-country.csv`, `CIDR,ASN,ORG,CC`). Private /
>   reserved ranges (10/8, 172.16/12, 192.168/16, 127/8, 169.254/16, ::1, fe80::/10, fc00::/7)
>   resolve to `(0,"","ZZ")`; no-match public addresses to `GeoData.UNKNOWN`. The resolver runs at
>   dial inside `PeerContext.forPeer` (where the raw host is already in-memory for the HMAC), and
>   is wired through `CaptureConnectionManager` (default `BundledGeoResolver.load()`) and
>   `SentryFollower`; the sensor's own region threads from the `region` property / `SENTRY_REGION`
>   env (`SentryConfig.region`). **The raw host never leaves the process** — only the HMAC + the
>   coarse `{asn, asn_org, country}` labels do.
> - **`sentry.peer_dim`** table + a `peer_dim_mv` materialized view aggregating
>   `peer_handshake_complete` events into it (config/sentry-clickhouse/schema.sql).
>
> **The bundled CSV is a NON-AUTHORITATIVE sample (a few dozen well-known public ranges) for
> buildability and tests only — it is NOT production data.** Production accuracy is the
> **infra-gated MaxMind path**: a `MaxMindGeoResolver` behind the same `GeoResolver` interface,
> reading a `GeoLite2-ASN` + `GeoLite2-Country` `.mmdb` mounted at deploy (with attribution),
> refreshed monthly. That resolver and the coordinated **ingest-before-sensors** rollout (so a new
> arity-11 sensor is only ever read by a codec-updated ingest — which is already
> arity-tolerant, so this is a safety ordering, not a hard gate) are deliberately **not built
> here**.

### B.1 The plug point

Every peer connection is built through `PeerContext.of(network, host, port, magic,
dailySecret, hmacKeyId)` (`sentry-protocol/.../PeerContext.java:48-51`), which **immediately
HMACs** the address (`PeerHmac.of`, `PeerHmac.java:37`) so the raw IP never leaves the sentry
(design §8). That same call site is the natural enrichment point: the sentry **has the raw
host in-process**, so resolve a **coarse, non-identifying label there** and emit it alongside
the HMAC — the raw IP is still discarded.

```
host (raw, in-memory only)
   ├─ PeerHmac.of(...)                  → peer_id_hmac        (unchanged)
   └─ GeoResolver.resolve(host)         → { asn, asn_org, country_code }   (NEW, offline lookup)
```

`GeoResolver` is an **offline** MaxMind `GeoLite2-ASN` + `GeoLite2-Country` `.mmdb` lookup
(no per-connection network call; the mmdb is bundled into the sentry image / refreshed
monthly). DNS hostnames resolve to the connecting IP first (we already have it from the socket).

### B.2 Where the label travels

Emit **once per connection** on the `peer_handshake_complete` `PeerEvent`
(`SentryPayload.PeerEvent`, `SentryPayload.java:182`) — not on every observation (would bloat
every row). Join everything else to it by `connection_id` (already in the envelope,
`SentryEvent.java:54`) or by `(sensor_id, peer_id_hmac, peer_hmac_key_id)`.

Add three fields to `PeerEvent` (additive; populated only on `handshake_complete`):
`peerAsn` (uint32), `peerAsnOrg` (string), `peerCountry` (2-letter). The **sensor's own**
region is already known from its identity (`SensorIdentity`) and the fly region — carry it as
`sensor_region` so propagation can be measured *source-region → observing-region*.

> **Privacy constraints (hold the §8 line).** Emit **ASN + country only** — never city,
> lat/long, or raw IP. ASN+country is the standard granularity for network-topology research
> and does not de-anonymise a home/relay node beyond what the HMAC already scopes. The raw IP
> stays in sensor memory for the lifetime of the socket and is never spooled. Because
> `peer_id_hmac` rotates daily, the derived `peer_dim` is inherently per-key-window (acceptable —
> topology is analysed within a window).

### B.3 Data model

```sql
-- Derived per (sensor, peer-window) from peer_handshake_complete events.
CREATE TABLE IF NOT EXISTS sentry.peer_dim
(
    network          LowCardinality(String),
    sensor_id        LowCardinality(String),
    peer_id_hmac     String,
    peer_hmac_key_id LowCardinality(String),
    peer_asn         UInt32,
    peer_asn_org     String,
    peer_country     LowCardinality(String),
    sensor_region    LowCardinality(String),
    first_seen       DateTime,
    last_seen        DateTime
)
ENGINE = ReplacingMergeTree(last_seen)
ORDER BY (network, sensor_id, peer_hmac_key_id, peer_id_hmac);
```

### B.4 Unlocks (M5 visuals)
- **World map** of the observed relay mesh (ASN/country dots, edge = "sensor S saw peer P").
- **ASN diversity** of the relay set per network (centralisation signal).
- **Propagation-by-geography**: join `block_header_seen`/`tx_id_seen` spread to `peer_dim` →
  "blocks reach EU sensors N ms before APAC", "which ASNs relay first".

### B.5 Open questions
- mmdb licensing/redistribution in the image (MaxMind GeoLite2 is free with attribution; or
  use the IPinfo/DB-IP free tiers). Bundle vs mount.
- `SCHEMA_VERSION` 2→3 if the `PeerEvent` CBOR layout is positional (confirm `SentryEventCodec`
  appends safely). Ingest must tolerate old + new (it already dedups on `event_id`).

**Effort: S–M.** A `GeoResolver` + mmdb in the image + three additive fields + the derived table.

---

## C. Fork resolution — winner/loser + lost-tx fate

> **Implementation status (2026-06-22).** Workstream **C** is **code-complete + unit-tested** in
> `sentry-forktracker` (the live tx-set feed + the node oracle are infra-gated; see below):
>
> - **`BlockDag` winner/loser resolution** — `resolveForks(int settleDepth)` walks each competing
>   child's maximal descendant chain and returns a `ForkResolution` per fork: the furthest-ahead
>   branch (greater `block_no` / longer chain) is the heuristic **winner**, the siblings are
>   **losers** (whose `block_hashes` are the orphaned set), gated on a configurable **settle-depth K**
>   (`ForkTracker.DEFAULT_SETTLE_DEPTH = 3`, `forktracker.settle.depth`). Below K the fork is
>   `undecided`. `recordRollback(tip)` feeds `RollBackward` corroboration — a rollback off a losing
>   tip resolves a fork at a lead of ≥1 (shortening the gate) but never resolves a zero-lead,
>   depth-less fork on a lone sparse-vantage rollback. The rolled-back tip can never be the winner.
> - **`ForkEvent` kinds** — additive third kind `fork_resolved` (`anchor_hash` = fork anchor,
>   `related` = `[winner, losers…]`, `value` = K, `value_name` = `settle_depth`) alongside the
>   existing `fork_created` / `rollback_observed`. The MVP two-kind consumers and JSON keys are
>   unchanged.
> - **`LostTxFateClassifier`** — a **pure function** classifying each lost tx as `reincluded` /
>   `orphaned` / `conflicting` (reinclusion of the same id wins over an apparent input conflict; a
>   same-id self-spend is reinclusion, not a conflict). Fully unit-tested on synthetic tx-id /
>   input sets; returns a structured `TxFate` row each.
> - **`ForkTracker` wiring** — emits `fork_resolved` events into `fork_events.jsonl` and one row per
>   branch into `fork_branch.jsonl` (role `winner` / `loser` / `undecided`), idempotent over the
>   replayed feed.
> - **Schema** — `sentry.fork_events`, `sentry.fork_branch`, `sentry.tx_lost_fate`
>   (`config/sentry-clickhouse/schema.sql`); `load.sh` gained a `FORKS_DIR` arg + the two
>   fork JSONL loaders.
>
> **The winner is a PASSIVE HEURISTIC, never an authoritative consensus verdict** — the sentry never
> runs chain-selection; it observes headers from a sparse vantage. "Winner" means *winner so far, at
> the observed depth*. **Infra-gated, deliberately NOT built here:**
> (a) the **live per-block tx-id / input-set feed** from the block bodies (R2 / the enricher's
>     `block_contents`) into `LostTxFateClassifier` — the header feed this module replays carries no
>     bodies, so `tx_lost_fate` / the `fork_branch.txs_*` tallies are populated only once that body
>     feed is wired (the classifier + tables are the buildable seam; the feed is the follow-on);
> (b) **cross-checking the heuristic winner against a real cardano-bean node's chain-selection** —
>     the node's `ChainOrder`/`SelectView` fork-choice is the eventual oracle; use the DAG heuristic
>     as the standalone fallback when the node is absent, and the node as the oracle when present.

### C.1 What exists vs what's missing

`BlockDag` (`sentry-forktracker/.../BlockDag.java`) already builds the per-network prev-hash
tree and emits `fork_created` when a parent gains a 2nd distinct child
(`BlockDag.java:57-74`); `ChainRollback` events feed `rollback_observed`
(`ForkEvent.java:53`). What it never computes: **which competing branch the chain kept**
(winner/loser) and **the fate of the losing branch's transactions**. Those are the actual
intelligence.

### C.2 Winner/loser algorithm (over the prev-hash DAG)

Augment `BlockDag` with longest-sustained-extension + two corroborating signals:

1. **DAG depth (primary):** from a fork anchor with children `{A, B, …}`, follow each child's
   maximal descendant chain in the DAG (max reachable `block_no`). The branch that keeps being
   extended is the winner; siblings that stop extending are losers.
2. **Rollback corroboration:** a `rollback_observed` to ancestor `C` abandoning tip `T` is a
   direct vote that `T`'s branch **lost** (peers rewound off it). Aggregate across sensors.
3. **Settlement gate:** mark a branch `winner`/`loser` only after the winner extends by **k
   blocks** beyond the anchor (Cardano security param; the loser has gone ≥k behind and is
   unrecoverable) **or** after the competing branch stops extending for *N* slots. Until then,
   `undecided`.

> **Authoritative oracle once the bean node is up (workstream A/D dependency, reused):** the
> co-located bean node runs `bean`'s own chain selection (`consensus/.../SelectView.java`,
> `ChainOrder`) and *has a canonical selected chain*. The cleanest winner signal is therefore:
> for each competing tip the forktracker found, ask the node "is this hash on your selected
> chain?". This sidesteps the sparse-coverage inference problem (C.5) entirely. Use the DAG
> heuristic as the standalone fallback when the node isn't available, and the node as the
> oracle when it is.

### C.3 Lost-tx fate

The enricher already gives `block_contents.tx_ids` per block (canonical *and* orphaned). For
each tx in a **loser** block, classify its fate by query:
- **reincluded** — the same `tx_id` later appears in a **winner-chain** `block_contents`.
- **orphaned** — never reincluded within a window (W blocks/slots).
- **conflicting** — never reincluded *and* a winner-chain tx spends one of its inputs (a
  double-spend the loser branch lost). *(Needs input-set extraction in the enricher — a small
  add to `BlockEnricher`: emit per-tx input outrefs; flag as a follow-on if not already
  available.)*

### C.4 Data model

```sql
-- Load the existing fork_events.jsonl (today it has NO table — the one schema gap).
-- Extended with a new kind 'fork_resolved'.
CREATE TABLE IF NOT EXISTS sentry.fork_events
(
    network     LowCardinality(String),
    kind        LowCardinality(String),   -- fork_created | rollback_observed | fork_resolved
    anchor_hash String,
    related     Array(String),            -- competing tips / abandoned tip / [winner, losers…]
    slot_no     UInt64,
    value       Int64,                    -- block_no | rollback_depth_slots | settle_depth
    value_name  LowCardinality(String),
    detected_at DateTime
)
ENGINE = ReplacingMergeTree
ORDER BY (network, slot_no, anchor_hash, kind);

-- One row per branch of a resolved fork (drives the fork-tree viz + lost-tx panel).
CREATE TABLE IF NOT EXISTS sentry.fork_branch
(
    network        LowCardinality(String),
    fork_anchor    String,
    branch_tip     String,
    role           LowCardinality(String),  -- winner | loser | undecided
    length_blocks  UInt32,
    branch_pools   Array(String),           -- issuer_vkey_hash per block (→ join pool_dim)
    sensors_seen   UInt32,                   -- how many sensors observed this branch
    first_seen     DateTime64(9),
    txs_total      UInt32,
    txs_reincluded UInt32,
    txs_orphaned   UInt32,
    txs_conflicting UInt32
)
ENGINE = ReplacingMergeTree
ORDER BY (network, fork_anchor, branch_tip);
```

### C.5 Open questions
- **Sparse single-vantage coverage** makes the standalone heuristic wrong sometimes (we may
  miss the block that extended the "loser"). Mitigate with ≥quorum sensors and prefer the node
  oracle (C.2). Record `sensors_seen` so the UI can show confidence.
- Settlement `k` per network (security param) — read from the node / protocol params.

**Effort: M.** `BlockDag` extension (descendant walk + settle) + node-oracle query + the
lost-tx ClickHouse queries + two tables.

---

## D. Validity labeling — quarantined validator (heaviest lift, defer)

> **Implementation status (2026-06-22).** Workstream **D** is **code-complete + unit-tested** in
> **bean-index** (`com.zw3rk.bean.index.validation`); the live capture loop is infra-gated (see
> below):
>
> - **`ValidationResult` (sealed)** — `Accept(txId, tip, network)` / `Reject(txId, tip, network,
>   rejectReason, Optional<ConwayApplyTxErr>)`. The `byte[] txId` is defensively copied in/out;
>   `toJson(validatorNodeId, protocolParamsHash, validatedAtEpochSec)` renders a
>   `sentry.tx_validation_result` JSONEachRow row (`validation_mode='dryrun'`, the node id +
>   pparams-hash threaded in by the caller), mirroring `PoolDimFeed`/the anchor sinks. The interface
>   documents that **a reject is *at this tip*, never invalid-everywhere** — a signal, never a gate,
>   never dropped — and that phase-2 is deferred (an `Accept` is a phase-1 accept).
> - **`DryRunValidator`** — `(utxo, pparams, networkId, slotTime)`, the same shape `LedgerValidator`
>   takes. `validateDryRun(txCbor, tip, network)`: decode the standalone Conway tx CBOR (decode
>   failure → `Reject` `"malformed transaction: …"`, no structured error) → run phase-1
>   `LedgerValidator.applyTransaction` → `Accept`, or a `ValidationException` → `Reject` with the
>   message + its structured `ConwayApplyTxErr`.
> - **QUARANTINE (the critical non-contamination rule, §D.2):** every call wraps the base UTxO in an
>   **ephemeral, per-call `OverlayUtxoMap`** — the validator's spends/produces land only on a
>   throwaway heap overlay and are discarded; the base map handed to the constructor is **never
>   written back**. So the validator is **never wired to mempool diffusion / N2N propagation**, a dry
>   run can never contaminate a real mempool or reach the network, and concurrent dry-runs over the
>   same base are isolated. (Unit-tested: the base map is byte-for-byte unchanged after a successful
>   validation that internally spends + produces.) `OverlayUtxoMap` is reused rather than a
>   `new HashMap<>(base)` copy — it does not materialise the base, so the base may be an off-heap
>   snapshot view; the copy-based quarantine would have been the fallback only if it were not public.
> - **Schema** — `sentry.tx_validation_result` (`config/sentry-clickhouse/schema.sql`), exactly the
>   §D.2 columns, `ENGINE = ReplacingMergeTree(validated_at) ORDER BY (network, tx_id, tip_hash)`.
>
> **Infra-gated, deliberately NOT built here:** the **live tip + protocol-params fetch** over N2C
> `LocalStateQuery`; **loading / syncing a real UTxO snapshot** to back the base map; the continuous
> **capture → validate → spool-into-ClickHouse loop** (the `tx_validation_result` sink + the per-tip
> replay job); and **phase-2 (Plutus) validity** — the design defers phase-2 (§D.3), so until it is
> wired into `LedgerValidator`, phase-2 checks pass and dry-run labels are **phase-1-only** (an
> `Accept` is a phase-1 accept). When phase-2 enforcement lands the label tightens with no API change.

### D.1 What & why (last)

Label each captured tx **accept/reject at a tip** by replaying it through a real bean node —
the adversarial-detection payoff (catch malformed/conflicting/expired txs and trace their
entry point). bean is uniquely suited: it already does N2C `LocalTxSubmission` +
`LocalStateQuery` + quarantine-friendly mempool admission (M4;
[bean-sentry-infrastructure.md](bean-sentry-infrastructure.md):95-97).

### D.2 Interface

Feed captured tx CBOR (from R2 / the object store) into a **dry-run mempool-admission** path
that runs phase-1 (+ phase-2 as it matures) validation **without propagating**, and emit a
result row.

```
R2 raw/<net>/tx/<id>.cbor  →  bean node (quarantine)  →  { result, reject_reason }  →  sentry.tx_validation_result
```

```sql
CREATE TABLE IF NOT EXISTS sentry.tx_validation_result
(
    network             LowCardinality(String),
    tx_id               String,
    validator_node_id   LowCardinality(String),
    tip_hash            String,
    tip_slot            UInt64,
    validation_mode     LowCardinality(String),   -- 'dryrun' | 'quarantined_mempool'
    protocol_params_hash String,
    result              LowCardinality(String),    -- 'accept' | 'reject'
    reject_reason       String,
    validated_at        DateTime
)
ENGINE = ReplacingMergeTree
ORDER BY (network, tx_id, tip_hash);
```

> **Quarantine rule (critical, copied from infra §88-93):** captured txs must **never** reach a
> normal mempool with outbound enabled (non-contamination) — use an **ephemeral per-tx ledger
> view** or a **quarantined mempool with outbound disabled**. Every result records
> `validator_node_id`, `tip_hash/slot`, `validation_mode`, `protocol_params_hash`, `result`,
> `reject_reason`. **"Rejected" always means *at this tip*** — never "invalid everywhere"; a
> reject is a *signal* fed to analytics, never a gate and never dropped.

### D.3 Open questions
- Throughput: validating every captured tx at every tip is expensive; sample, or validate only
  txs that never appeared on-chain (the interesting ones).
- Phase-2 (Plutus) validity is gated on M5 maturity; start phase-1-only and label phase-2 as
  `deferred`.

**Effort: L.** Reuses the bean node from A/C but adds the quarantine harness + the per-tx
replay loop. Sequence last.

---

## E. Off-chain metadata archive — store the verified bytes, because the source rots

### E.1 The pattern (one mechanism, many anchors)

Cardano pins off-chain documents on-chain as an **anchor** = `(url, Blake2b-256 hash)`: the bytes
live at an operator/proposer-controlled URL, only the 32-byte hash is on-chain. The same shape
recurs across the protocol:

| Anchor | Where (on-chain) | Off-chain doc |
|---|---|---|
| Pool metadata | `pool_registration.pool_metadata = [url, hash]` (`Cert.PoolRegister.MetadataRef`) | `{name, ticker, homepage, description}` (CIP-6) |
| DRep metadata | Conway `reg_drep_cert` / `update_drep_cert` optional `anchor` | DRep info (CIP-119) |
| Governance action | `proposal_procedure.anchor` | proposal rationale (CIP-100/108) |
| Constitution | `new_constitution` gov action `(anchor, scripthash?)` | constitution text |
| Vote rationale | `voting_procedure.anchor` (optional) | vote rationale (CIP-100) |

**Why this workstream exists.** These URLs are ephemeral — pools retire, DReps abandon,
proposals age out, domains lapse. SMASH/koios are *themselves* third-party caches with their own
retention + delisting policies. A platform whose value is a **durable** record of network
history (fork-trees, propagation, governance over *years*) must not depend on someone else still
hosting a two-year-old pool/DRep/proposal doc. **We archive the verified bytes ourselves, once,
at first sight.** We become our own SMASH / metadata registry rather than renting one.

### E.2 Design — content-addressed, fail-closed, reuse what we run

The on-chain hash **is** the content address, so this slots straight into the infrastructure we
already operate:

1. **Detect** anchors from the co-located bean node's decoded certs / gov fields (it already
   parses `reg_drep` tag 16, proposal procedures, pool registrations for ledger/gov validation).
   Emit `(kind, subject_id, url, hash)`.
2. **Dedup + fetch once fleet-wide** via the existing body-dedup **coordinator** — the anchor
   hash is just another content-addressed `kind` (`meta`) alongside `tx`/`block`: claim → signed
   R2 PUT, identical to a tx/block body.
3. **Fetch + fail-closed verify** — generalise `PoolMetadataResolver.resolve()`
   (`bean-index/.../pool/PoolMetadataResolver.java:59-78`): GET, check
   `Blake2b-256(body) == anchor_hash`, parse per kind.
   - **match** → store the blob in R2 at `raw/<net>/meta/<hash>` + write a `metadata_anchor` row
     (`hash_verified = OK`).
   - **mismatch** → store nothing as authoritative; record `hash_verified = MISMATCH`. **That is
     intelligence** — published metadata ≠ its registered hash (misconfig or tamper).
   - **unfetchable** → record `hash_verified = UNFETCHABLE` with the known hash, so we know the
     anchor *existed*; content-addressing means the bytes can be backfilled safely later (they
     re-verify against the same key).

> **Harden the fetcher — it pulls attacker-controlled URLs at fleet scale.** Today
> `PoolMetadataResolver` has **no** SSRF or size guard (`PoolMetadataResolver.java:61-72` reads
> the full body of any URL). Workstream E must add: block private / loopback / link-local
> ranges, cap response size (pool metadata ≤512 B by spec; cap gov rationale at a few MB), cap
> redirects, a scheme allow-list (`https`, plus an `ipfs://` → gateway path), and run it from an
> egress-restricted fetcher. A prerequisite, not a nicety.

### E.3 Data model

```sql
-- The durable archive index. One row per on-chain anchor first-seen; the blob itself lives in
-- R2 at raw/<network>/meta/<anchor_hash>. This table is the queryable handle + verify status.
CREATE TABLE IF NOT EXISTS sentry.metadata_anchor
(
    network        LowCardinality(String),
    anchor_kind    LowCardinality(String),   -- pool | drep | gov_action | constitution | vote
    subject_id     String,                   -- pool_id | drep_id | gov_action_id | …
    anchor_url     String,
    anchor_hash    String,                   -- Blake2b-256 hex == R2 content key
    r2_object_key  String,                   -- '' until fetched+verified
    hash_verified  LowCardinality(String),   -- OK | MISMATCH | UNFETCHABLE
    ticker         String,                   -- parsed convenience fields (nullable; per kind)
    name           String,
    homepage       String,
    first_seen_onchain DateTime,
    fetched_at     Nullable(DateTime)
)
ENGINE = ReplacingMergeTree
ORDER BY (network, anchor_kind, subject_id, anchor_hash);
```

`pool_dim.ticker/name` (A.2) then sources from `metadata_anchor WHERE anchor_kind='pool'` rather
than a re-importable SMASH snapshot.

### E.4 Unlocks
- **Durable** pool tickers / DRep names / proposal titles on every *historical* view — fork-tree
  branches stay human-labelled forever, not just while a URL lives.
- **Governance intelligence** (Conway): proposals / DReps / votes with their archived rationale —
  a differentiated, timely angle the raw event stream can't give.
- **Anomalies**: `MISMATCH` (metadata ≠ registered hash) and `UNFETCHABLE` coverage stats.

**Effort: M.** Generalise the existing resolver + fetcher hardening + one R2 `kind` + one table +
the bean-node anchor feed. Reuses the coordinator/R2 path wholesale.

---

## F. Entity labelling — $handles & native-token names (reuse bean-index, later)

bean-index **already** has the resolvers (ADR-0011); they are simply not wired to the platform,
and they **persist nothing** (resolve-on-demand):
- **ADA Handle** — `AdaHandle` (`bean-index/.../cnt/AdaHandle.java`: classic + CIP-68 222/100
  asset-name encoding, mainnet policy) + `HandleResolver` + `HandleClient`.
- **Native-token metadata** — `Cip26Fetcher`/`Cip26Entry` (off-chain Cardano Token Registry,
  CIP-26), plus on-chain CIP-25 (mint-tx label 721) / CIP-68 (datum).

> **Different mechanism from E — mind the distinction.** A `$handle` is an **on-chain NFT**; its
> label for an address is *which address currently holds it* — **UTxO-state, point-in-time**
> (handles transfer), not a `(url,hash)` anchor. So adahandle has **no** "URL rot" problem; it is
> fully derivable from the block bodies we already archive — but it **does** need stateful
> handle→address tracking at block height for historical labelling. Likewise CIP-25 / CIP-68
> token metadata is **on-chain** (derivable from archived bodies, no fetch). Only the **CIP-26
> token registry** is off-chain / third-party (GitHub) and so wants E's archive treatment
> (`Cip26Fetcher` fetches but does not persist).

Scope: address/asset *content* labelling — enriches "who/what a tx touched", not the core
network/fork/propagation intelligence. Lower priority; reuse the bean-index code; sequence after
E. CIP-26 registry entries are archived via E's content-addressed store.

**Effort: M–L** (the stateful $handle index is the cost; the encoders/fetchers already exist).

---

## 6. Consolidated schema additions

All additive to `config/sentry-clickhouse/schema.sql` (no change to `sentry.events`):
`sentry.pool_dim` (A), `sentry.block_header_attributed` view + the one-line
`block_header_seen` view fix (A), `sentry.peer_dim` (B), `sentry.fork_events` +
`sentry.fork_branch` (C), `sentry.tx_validation_result` (D), `sentry.metadata_anchor` (E; F's
CIP-26 entries reuse it). Loaders extend `load.sh`: pool-dump JSONL + fork JSONL + validation
JSONL + anchor JSONL via `FORMAT JSONEachRow`, same idempotent pattern as the enricher outputs.

---

## 7. Recommended sequencing within Milestone III

1. **A1 — pool attribution, on-chain only.** Stand up the bean node read-only; extend the
   `block_header_seen` view with `issuer_vkey_hash`; per-epoch `pool_dim` dump; ship the
   `block_header_attributed` view. *Highest value, near-zero linkage cost, retroactive over
   captured history.*
2. **B — geo/ASN.** Independent, edge-side; can proceed in parallel with A (different
   codebase: sentry image vs central). `GeoResolver` + `peer_dim`.
3. **A2 + E — off-chain metadata, archived durably.** Once `pool_dim` exists, stand up the
   content-addressed **anchor archive** (E): fetch + verify + store pool metadata (then DRep / gov
   anchors — near-free, same mechanism). SMASH/koios degrade to *backfill*, not the store. This
   *is* A2, done so it survives URL rot.
4. **C — fork resolution.** Needs the enricher's `block_contents` (M2) and ideally the node as
   chain oracle (from A1). `BlockDag` extension + `fork_events`/`fork_branch`.
5. **D — validity labeling.** Last among the core; reuses the A/C node, adds the quarantine
   harness.
6. **F — entity labelling.** Later / optional; reuse bean-index `AdaHandle`/`Cip26Fetcher`. The
   stateful `$handle`→address index is the cost; CIP-26 registry entries ride E's archive.

Dependency-wise: **deploy the one bean node early** (A1) — it is the shared keystone for A, C, D,
and E (anchor feed). B rides alongside on the edge.

---

## 8. How it feeds the API & website (M4 / M5)

- **`pool_dim`** → pool-attributed everything: fork-tree branches coloured by pool, "slot
  battles between pools X and Y", per-pool propagation/forge leaderboards, orphan-rate by pool.
- **`peer_dim`** → the **world-map** view, ASN-diversity/centralisation panels,
  region→region propagation curves.
- **`fork_events` + `fork_branch`** → the headline **fork-tree visualisation** (winner green /
  loser red / undecided grey, with `sensors_seen` as confidence) and the **lost-tx fate** panel
  (reincluded / orphaned / conflicting).
- **`tx_validation_result`** → the **adversarial / anomaly** view (rejected-but-propagated txs,
  hash-mismatch bodies), each clearly labelled *at-this-tip*.
- **`metadata_anchor`** (E) → durable human labels (pool ticker / DRep name / proposal title) on
  *every* historical view, the **governance** panels, and a metadata-integrity (MISMATCH /
  UNFETCHABLE) anomaly view.
- **`$handle` / token labels** (F) → human-readable addresses & assets in the tx-content /
  entity views.

These tables are exactly the JOIN targets the M4 read-API exposes (`/forks`, `/blocks/:hash`,
`/tx/:id`, `/sensors`, `/pools`), so the API contract should be drafted against these
DDLs, not the raw `events` table.

---

## 9. Cross-cutting open questions
- **Schema-version policy** for the additive edge fields (A.5 opcert, B peer geo) — prefer
  length-prefixed/append-only CBOR so the ingest tolerates mixed-version fleets without a bump.
- **Coverage honesty** everywhere: every attributed/resolved row should carry a confidence or
  `sensors_seen` so the UI never presents an *inference* as a *fact* (the design's recurring
  rule — observed vs inferred vs unknown).
- **Backfill scope**: attribute/resolve the already-captured history, or only go forward from
  M-III deploy? (A is retroactive for free; C needs the DAG replayed over the stored
  `events.cbor.log`, which the forktracker already does.)
