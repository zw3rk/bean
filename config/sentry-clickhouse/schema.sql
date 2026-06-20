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
