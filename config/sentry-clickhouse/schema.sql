-- bean-sentry ClickHouse schema (lode/plan/bean-sentry-infrastructure.md §3/§14).
--
-- The ingest's events.jsonl and the enricher's block_contents.jsonl / tx_identity.jsonl are
-- loaded directly via FORMAT JSONEachRow (see load.sh) — the column names below match the JSON
-- keys exactly. The per-event payload is a nested object; it is stored verbatim as a JSON String
-- (needs `input_format_json_read_objects_as_strings=1`, the default on ClickHouse 23+) and queried
-- with JSONExtract*, then surfaced as typed columns by the views.

CREATE DATABASE IF NOT EXISTS sentry;

-- ── raw events (one row per captured observation; ingest events.jsonl) ──────────────────────────
CREATE TABLE IF NOT EXISTS sentry.events
(
    schema_version              UInt32,
    event_id                    String,
    sensor_id                   LowCardinality(String),
    sensor_boot_id              String,
    event_seq                   UInt64,
    event_kind                  LowCardinality(String),
    observed_at_unix_nanos      UInt64,
    observed_at_monotonic_nanos UInt64,
    clock_error_bound_micros    UInt32,
    connection_id               String,
    peer_id_hmac                String,
    peer_hmac_key_id            LowCardinality(String),
    network                     LowCardinality(String),  -- the network tag: preview/preprod/mainnet/leios/…
    network_magic               UInt64,                  -- the network's handshake magic (protocol id)
    capture_profile             LowCardinality(String),
    agent_version               LowCardinality(String),
    payload                     String,           -- the kind-specific JSON object, verbatim
    observed_at                 DateTime64(9, 'UTC') MATERIALIZED toDateTime64(observed_at_unix_nanos / 1e9, 9, 'UTC')
)
ENGINE = ReplacingMergeTree           -- event_id dedup if a batch is double-ingested
-- One shared store holds every network; partition by (network, day) and lead the sort key with
-- `network` so per-network scans (the common case) stay cheap and networks never intermix.
PARTITION BY (network, toDate(observed_at))
ORDER BY (network, event_kind, observed_at_unix_nanos, sensor_id, event_id);

-- Typed views over the two highest-value event kinds.
CREATE VIEW IF NOT EXISTS sentry.tx_id_seen AS
SELECT
    observed_at, observed_at_unix_nanos, clock_error_bound_micros,
    sensor_id, peer_id_hmac, network,
    JSONExtractString(payload, 'tx_id')            AS tx_id,
    JSONExtractUInt(payload, 'tx_size_bytes')      AS tx_size_bytes,
    JSONExtractBool(payload, 'body_requested')     AS body_requested
FROM sentry.events
WHERE event_kind = 'tx_id_seen';

CREATE VIEW IF NOT EXISTS sentry.block_header_seen AS
SELECT
    observed_at, observed_at_unix_nanos, clock_error_bound_micros,
    sensor_id, peer_id_hmac, network,
    JSONExtractString(payload, 'block_hash')       AS block_hash,
    JSONExtractString(payload, 'prev_hash')        AS prev_hash,
    JSONExtractUInt(payload, 'slot_no')            AS slot_no,
    JSONExtractUInt(payload, 'block_no')           AS block_no,
    JSONExtractString(payload, 'issuer_vkey_hash') AS issuer_vkey_hash  -- the pool id (Blake2b-224 cold-key hash); join sentry.pool_dim
FROM sentry.events
WHERE event_kind = 'block_header_seen';

-- ── enriched: block → tx-ids (enricher block_contents.jsonl) ───────────────────────────────────
CREATE TABLE IF NOT EXISTS sentry.block_contents
(
    block_hash         String,
    block_cbor_sha256  String,
    slot_no            UInt64,
    block_no           UInt64,
    tx_count           UInt32,
    tx_ids             Array(String)
)
ENGINE = ReplacingMergeTree
ORDER BY block_hash;

-- ── enriched: content hash → real Cardano txid (enricher tx_identity.jsonl) ────────────────────
CREATE TABLE IF NOT EXISTS sentry.tx_identity
(
    tx_cbor_sha256 String,
    tx_id          String,
    decoded        Bool
)
ENGINE = ReplacingMergeTree
ORDER BY tx_cbor_sha256;

-- ── enriched: off-chain metadata archive (Workstream E; bean-sentry-enrichment-design.md §E) ────
-- One row per on-chain anchor (a url + a Blake2b-256 hash) first seen — pool / DRep / gov-action /
-- constitution / vote rationale. The verified blob itself is stored content-addressed by its
-- anchor_hash in R2 (raw/<net>/meta/<hash>); this table is the queryable index + integrity verdict.
-- Rows are pushed by the bean-index resolver (Box B) and dedup on the sort key; updated_at lets a
-- later OK supersede an earlier UNFETCHABLE/MISMATCH. A MISMATCH (published bytes ≠ registered hash)
-- and an UNFETCHABLE (URL gone, hash known) are themselves intelligence — never silently dropped.
CREATE TABLE IF NOT EXISTS sentry.metadata_anchor
(
    network            LowCardinality(String),
    anchor_kind        LowCardinality(String),   -- pool | drep | gov_action | constitution | vote
    subject_id         String,                   -- pool_id | drep_id | gov_action_id | …
    anchor_url         String,
    anchor_hash        String,                   -- Blake2b-256 hex == the R2 content key
    r2_object_key      String,                   -- '' until fetched+verified
    hash_verified      LowCardinality(String),   -- OK | MISMATCH | UNFETCHABLE
    ticker             String,                   -- parsed convenience fields (per kind; '' if none)
    name               String,
    homepage           String,
    first_seen_onchain DateTime,
    fetched_at         Nullable(DateTime),
    updated_at         DateTime
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, anchor_kind, subject_id, anchor_hash);

-- ── enriched: pool dimension (Workstream A; bean-sentry-enrichment-design.md §A) ────────────────
-- One row per registered pool per epoch it was dumped at — the issuer→pool attribution dimension.
-- A forged block's issuer_vkey_hash IS the pool's 28-byte operator key-hash (pool_id), so joining
-- block_header_seen against this table resolves a raw issuer hash into a pool1… bech32 id, its
-- economic params, declared relays, and (once Workstream E has fetched+verified the off-chain
-- document) a ticker/name/homepage. valid_from_epoch makes it a point-in-time history; the dump is
-- produced by bean-index's PoolDimFeed (Box B). ticker/pool_name/homepage are populated by joining
-- metadata_anchor on (network, pool_id == subject_id) — see the block_header_attributed view.
CREATE TABLE IF NOT EXISTS sentry.pool_dim
(
    network          LowCardinality(String),
    pool_id          String,                   -- Blake2b-224 operator key-hash, hex
    pool_id_bech32   String,                   -- CIP-5 'pool1…'
    valid_from_epoch UInt32,                    -- the epoch this parameter set was dumped at
    vrf_key_hash     String,                   -- hex
    pledge           UInt64,
    fixed_cost       UInt64,
    margin           Float64,
    reward_account   String,                   -- hex (stake address bytes)
    relays           Array(String),            -- pre-decoded host:port / dns strings
    metadata_url     String,                   -- on-chain pool_metadata pointer ('' if none)
    metadata_hash    String,                   -- Blake2b-256 hex of the off-chain doc ('' if none)
    ticker           String,                   -- '' here; filled by the metadata_anchor join
    pool_name        String,                   -- ''  "
    homepage         String,                   -- ''  "
    metadata_source  LowCardinality(String),   -- ''  "  (e.g. archive | smash)
    retired_epoch    Nullable(UInt32),         -- set when a retirement cert schedules it
    updated_at       DateTime
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, pool_id, valid_from_epoch);

-- Attributed block headers: each observed header joined to its pool's latest dimension row, so a
-- query sees the pool1… id plus (when archived) the ticker/name. The pool's ticker/name come from
-- the verified metadata archive (metadata_anchor, anchor_kind='pool', subject_id = the hex pool_id).
CREATE VIEW IF NOT EXISTS sentry.block_header_attributed AS
SELECT
    h.observed_at, h.sensor_id, h.peer_id_hmac, h.network,
    h.block_hash, h.prev_hash, h.slot_no, h.block_no,
    h.issuer_vkey_hash,
    d.pool_id_bech32                                AS pool_id_bech32,
    coalesce(nullIf(d.ticker, ''), a.ticker)        AS ticker,
    coalesce(nullIf(d.pool_name, ''), a.name)       AS pool_name,
    coalesce(nullIf(d.homepage, ''), a.homepage)    AS homepage
FROM sentry.block_header_seen AS h
LEFT JOIN sentry.pool_dim AS d
    ON h.network = d.network AND h.issuer_vkey_hash = d.pool_id
LEFT JOIN sentry.metadata_anchor AS a
    ON a.network = h.network AND a.anchor_kind = 'pool' AND a.subject_id = h.issuer_vkey_hash;

-- ── enriched: peer dimension (Workstream B; bean-sentry-enrichment-design.md §B) ────────────────
-- Coarse, privacy-preserving peer location, derived per (sensor, peer-window) from the
-- peer_handshake_complete events (one row per connection). The sentry resolves these labels
-- in-process AT HANDSHAKE — before the raw host is discarded — from an offline GeoIP dataset, and
-- emits ONLY the ASN, ASN org, and a 2-letter country code, plus the sensor's own region. It NEVER
-- emits a raw IP, hostname, city, or lat/long (privacy design §8). peer_country = 'ZZ' marks a
-- private/reserved address (no public attribution). Because peer_id_hmac rotates daily, this
-- dimension is inherently per-key-window — topology is analysed within a window. ReplacingMergeTree
-- collapses repeat handshakes of the same (sensor, peer-window); last_seen is the version.
CREATE TABLE IF NOT EXISTS sentry.peer_dim
(
    network          LowCardinality(String),
    sensor_id        LowCardinality(String),
    peer_id_hmac     String,                   -- HMAC of the peer address (never the raw IP)
    peer_hmac_key_id LowCardinality(String),
    peer_asn         UInt32,                   -- 0 when unknown
    peer_asn_org     String,                   -- '' when unknown
    peer_country     LowCardinality(String),   -- ISO-3166 2-letter; '' unknown; 'ZZ' private/reserved
    sensor_region    LowCardinality(String),   -- the OBSERVING sensor's own coarse region
    first_seen       DateTime,
    last_seen        DateTime
)
ENGINE = ReplacingMergeTree(last_seen)
ORDER BY (network, sensor_id, peer_hmac_key_id, peer_id_hmac);

-- Aggregate the geo-bearing peer_handshake_complete events into the dimension. ClickHouse runs this
-- on each INSERT into sentry.events; the GROUP BY collapses a peer's repeated handshakes within a
-- key-window into one row (min/max bracket the window), and ReplacingMergeTree dedups on merge.
CREATE MATERIALIZED VIEW IF NOT EXISTS sentry.peer_dim_mv TO sentry.peer_dim AS
SELECT
    network,
    sensor_id,
    peer_id_hmac,
    peer_hmac_key_id,
    toUInt32(max(JSONExtractUInt(payload, 'peer_asn')))         AS peer_asn,
    argMax(JSONExtractString(payload, 'peer_asn_org'), observed_at_unix_nanos) AS peer_asn_org,
    argMax(JSONExtractString(payload, 'peer_country'), observed_at_unix_nanos) AS peer_country,
    argMax(JSONExtractString(payload, 'sensor_region'), observed_at_unix_nanos) AS sensor_region,
    toDateTime(min(observed_at))                                AS first_seen,
    toDateTime(max(observed_at))                                AS last_seen
FROM sentry.events
WHERE event_kind = 'peer_handshake_complete'
GROUP BY network, sensor_id, peer_id_hmac, peer_hmac_key_id;
