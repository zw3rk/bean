-- bean-sentry example analytics over the ClickHouse schema (lode/plan/bean-sentry-design.md §15).
-- These are the diffusion/fork intelligence queries the captured data exists to answer — the
-- aggregations the design leaves to SQL (not the Java pipeline).

-- ── transaction diffusion: first-seen + how wide it spread before inclusion ────────────────────

-- First-seen per tx (across the whole sensor fleet) + which sensor saw it first.
SELECT
    tx_id,
    min(observed_at_unix_nanos)                                   AS first_seen_unix_nanos,
    argMin(sensor_id, observed_at_unix_nanos)                     AS first_sensor,
    count(DISTINCT sensor_id)                                     AS sensors_that_saw,
    count(DISTINCT peer_id_hmac)                                  AS peer_groups
FROM sentry.tx_id_seen
GROUP BY tx_id
ORDER BY first_seen_unix_nanos DESC
LIMIT 50;

-- Diffusion delay percentiles: per tx, the spread between the first and the Nth sensor's sighting.
SELECT
    quantile(0.50)(span_ms) AS p50_ms,
    quantile(0.90)(span_ms) AS p90_ms,
    quantile(0.99)(span_ms) AS p99_ms
FROM
(
    SELECT (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS span_ms
    FROM sentry.tx_id_seen
    GROUP BY tx_id
    HAVING count(DISTINCT sensor_id) >= 2
);

-- Per-sensor tx throughput by minute (sensor health / coverage).
SELECT toStartOfMinute(observed_at) AS minute, sensor_id, count() AS tx_ids_seen
FROM sentry.tx_id_seen
GROUP BY minute, sensor_id
ORDER BY minute DESC, tx_ids_seen DESC;

-- ── forks & competing tips: two distinct block hashes at the same slot ─────────────────────────
SELECT
    slot_no,
    groupUniqArray(block_hash)        AS competing_block_hashes,
    count(DISTINCT block_hash)        AS branches,
    min(observed_at_unix_nanos)       AS first_seen_unix_nanos
FROM sentry.block_header_seen
GROUP BY slot_no
HAVING branches > 1                   -- a slot battle / fork
ORDER BY slot_no DESC;

-- Block header propagation spread (p50/p90/p99 across sensors, per block).
SELECT
    quantile(0.50)(span_ms) AS p50_ms,
    quantile(0.90)(span_ms) AS p90_ms,
    quantile(0.99)(span_ms) AS p99_ms
FROM
(
    SELECT (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS span_ms
    FROM sentry.block_header_seen
    GROUP BY block_hash
    HAVING count(DISTINCT sensor_id) >= 2
);

-- ── tying it together: which captured txs landed in a block, and how long after first-seen ─────
-- (block_contents.tx_ids are real Cardano txids; tx_id_seen.tx_id is the announced id, which == the
-- real id for an honest peer — cross-check against tx_identity for mismatches.)
SELECT
    bc.block_hash,
    bc.slot_no,
    tx                                                   AS tx_id,
    fs.first_seen_unix_nanos,
    (toUnixTimestamp64Nano(now64(9)) - fs.first_seen_unix_nanos) / 1e9 AS seconds_first_seen_to_now
FROM sentry.block_contents AS bc
ARRAY JOIN bc.tx_ids AS tx
LEFT JOIN
(
    SELECT tx_id, min(observed_at_unix_nanos) AS first_seen_unix_nanos
    FROM sentry.tx_id_seen GROUP BY tx_id
) AS fs ON fs.tx_id = tx
ORDER BY bc.slot_no DESC
LIMIT 100;
