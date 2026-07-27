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

-- Re-apply with CREATE OR REPLACE VIEW to pick up new extracted columns.
-- Task #69 adds protocol_major / protocol_minor (node-implementation fingerprint from header_body[9]).
CREATE OR REPLACE VIEW sentry.block_header_seen AS
SELECT
    observed_at, observed_at_unix_nanos, clock_error_bound_micros,
    sensor_id, peer_id_hmac, network,
    JSONExtractString(payload, 'block_hash')       AS block_hash,
    JSONExtractString(payload, 'prev_hash')        AS prev_hash,
    JSONExtractUInt(payload, 'slot_no')            AS slot_no,
    JSONExtractUInt(payload, 'block_no')           AS block_no,
    JSONExtractString(payload, 'issuer_vkey_hash') AS issuer_vkey_hash, -- the pool id (Blake2b-224 cold-key hash); join sentry.pool_dim
    JSONExtractUInt(payload, 'block_body_size')    AS block_body_size,  -- header-declared body bytes → fullness; 0 for events predating capture
    -- Node-implementation fingerprint (task #69): minor 0=cardano-node, 67=bean, 69=dingo. Both 0
    -- for events captured before #69; the historical backfill (#70) will populate them retroactively.
    JSONExtractUInt(payload, 'protocol_major')     AS protocol_major,
    JSONExtractUInt(payload, 'protocol_minor')     AS protocol_minor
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
    reason             LowCardinality(String) DEFAULT '', -- FailReason sub-cause beneath hash_verified (ADR-0036); '' = legacy
    http_status        UInt16 DEFAULT 0,         -- terminal HTTP status (2xx on OK, 4xx/5xx on HTTP_ERROR); 0 otherwise
    final_url          String DEFAULT '',        -- last URL reached after redirects (shortener target); '' if unknown
    ticker             String,                   -- parsed convenience fields (per kind; '' if none)
    name               String,
    homepage           String,
    first_seen_onchain DateTime,
    fetched_at         Nullable(DateTime),
    updated_at         DateTime
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, anchor_kind, subject_id, anchor_hash);

-- ADR-0036: record WHY an anchor is unfetchable (additive, back-compatible; idempotent for an
-- already-created table). reason is the finer axis beneath hash_verified — the OK|MISMATCH|
-- UNFETCHABLE domain is unchanged (pool-dim/panels/views depend on it). Mirrors the dex_pool_state
-- ADD COLUMN precedent below.
ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS reason      LowCardinality(String) DEFAULT '' AFTER hash_verified;
ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS http_status UInt16 DEFAULT 0 AFTER reason;
ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS final_url   String DEFAULT '' AFTER http_status;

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

-- ── fork resolution (Workstream C; bean-sentry-enrichment-design.md §C) ─────────────────────────
-- The fork-intelligence event stream, loaded from the forktracker's fork_events.jsonl. Three kinds
-- (the JSON 'kind'):
--   fork_created      — a common ancestor (anchor_hash) first gained ≥2 competing children
--                       (related); value = block height (value_name 'block_no').
--   rollback_observed — a peer abandoned its tip; anchor_hash = the rollback-to point, related =
--                       [abandoned tip]; value = rollback depth in slots (value_name
--                       'rollback_depth_slots').
--   fork_resolved     — one branch won past the settle-depth K; anchor_hash = the fork anchor,
--                       related = [winner_tip, loser_tip…]; value = K (value_name 'settle_depth').
-- The winner is a PASSIVE HEURISTIC over observed headers ("winner so far, at the observed depth"),
-- never an authoritative consensus verdict — a real cardano-bean node's chain-selection is the
-- eventual oracle (infra-gated; see §C status note). value/value_name are a generic kind-tagged
-- numeric so all three kinds share one table; ReplacingMergeTree dedups idempotent re-runs.
CREATE TABLE IF NOT EXISTS sentry.fork_events
(
    network     LowCardinality(String),
    kind        LowCardinality(String),   -- fork_created | rollback_observed | fork_resolved
    anchor_hash String,                   -- common ancestor (fork/resolved) | rollback-to point
    related     Array(String),            -- competing tips | [abandoned tip] | [winner, losers…]
    slot_no     UInt64,
    value       Int64,                    -- block_no | rollback_depth_slots | settle_depth
    value_name  LowCardinality(String),
    detected_at DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree
ORDER BY (network, slot_no, anchor_hash, kind);

-- One row per branch of a fork, loaded from fork_branch.jsonl — drives the fork-tree viz + the
-- lost-tx panel. role is the heuristic verdict; the loser branch's block_hashes ARE the orphaned
-- set. txs_* are the lost-tx fate tallies (filled once the body-fed LostTxFateClassifier is wired —
-- INFRA-GATED, see §C status note); they default to 0 until then.
CREATE TABLE IF NOT EXISTS sentry.fork_branch
(
    network         LowCardinality(String),
    fork_anchor     String,                  -- the common ancestor this branch descends from
    branch_tip      String,                  -- the furthest block of this branch (hex)
    role            LowCardinality(String),  -- winner | loser | undecided
    length_blocks   UInt32,                  -- blocks on this branch (anchor-child … tip)
    tip_block_no    UInt64,
    tip_slot        UInt64,
    block_hashes    Array(String),           -- every block on the branch (orphaned set for a loser)
    branch_pools    Array(String),           -- issuer_vkey_hash per block (→ join pool_dim); '' here
    sensors_seen    UInt32 DEFAULT 0,        -- how many sensors observed this branch (confidence)
    txs_total       UInt32 DEFAULT 0,
    txs_reincluded  UInt32 DEFAULT 0,
    txs_orphaned    UInt32 DEFAULT 0,
    txs_conflicting UInt32 DEFAULT 0,
    updated_at      DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, fork_anchor, branch_tip)
-- Retention hard-cap (2026-07-04 incident): each row carries the branch's ENTIRE block_hashes array,
-- so a full-history dump bloated this table to 260 GiB and filled Box A's disk. The forktracker fix
-- (bounded/windowed output) is the real cure; this 14-day TTL is a belt-and-suspenders cap so it can
-- never grow unbounded again. Applied live via ALTER TABLE … MODIFY TTL on 2026-07-04.
TTL updated_at + INTERVAL 14 DAY;

-- The fate of each transaction stranded on a losing (orphaned) branch (design §C.3). One row per
-- (fork, losing block, tx). fate is computed by the pure LostTxFateClassifier against the winning
-- chain's subsequent blocks:
--   reincluded  — the same tx_id reappears in a winning-chain block (winning_block_hash).
--   orphaned    — the id never reappears and none of its inputs were contended.
--   conflicting — a DIFFERENT winning-chain tx spent one of its inputs, so it can never be
--                 re-included (winning_block_hash = the contending block); a "reject" here is a
--                 SIGNAL ("lost at this fork"), never an authority verdict.
-- LIVE WIRING IS INFRA-GATED: classification needs per-block tx-id/input sets from the block
-- bodies (R2 / the enricher's block_contents), which the header feed does not carry (§C status
-- note). The table + the classifier exist; the body-fed feed into them is the follow-on.
CREATE TABLE IF NOT EXISTS sentry.tx_lost_fate
(
    network           LowCardinality(String),
    fork_id           String,                   -- the fork anchor (common ancestor) hash
    losing_block_hash String,                   -- the orphaned block that carried this tx
    tx_id             String,                   -- the lost transaction id (real Cardano txid)
    fate              LowCardinality(String),   -- reincluded | orphaned | conflicting
    winning_block_hash String,                  -- '' for orphaned; the witness block otherwise
    classified_at     DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(classified_at)
ORDER BY (network, fork_id, losing_block_hash, tx_id);

-- Quarantined dry-run validity labelling (design §D). One row per (tx, tip): "would the modelled
-- rules accept this captured tx at this tip". Produced by sentry-validator's DryRunValidator through
-- the provider-owned LedgerDryRun facade over an EPHEMERAL, NON-PROPAGATING ledger view
-- (quarantine) — the captured tx never reaches a real mempool or the network.
--   result='reject' ALWAYS MEANS "at this tip", NEVER "invalid everywhere": the same tx may accept
--   once the UTxO catches up or at a later tip. A reject is a SIGNAL fed to analytics, never a gate
--   and never dropped — which is why every row carries (tip_hash, tip_slot).
--   validation_mode='dryrun' is the ephemeral path built here; 'quarantined_mempool' is a future
--   variant.
--   validation_mode='dryrun' selects LedgerDryRun PHASE_ONE_AND_SCRIPTS: modelled Conway phase-1
--   plus modelled Plutus script evaluation; 'accept' means both selected stages accepted.
--   reject_class exact domain: '' | 'unresolved_input' | 'genuine' | 'malformed_transaction' |
--   'internal_error'. Only 'genuine' is page-worthy; malformed/internal failures are never genuine.
-- LIVE WIRING IS INFRA-GATED (§D status note): the live tip + protocol-params fetch over N2C
-- LocalStateQuery, a synced real UTxO snapshot to validate against, and the continuous
-- capture→validate→spool loop are the follow-on; the validator + this table are the buildable seam.
CREATE TABLE IF NOT EXISTS sentry.tx_validation_result
(
    network              LowCardinality(String),
    tx_id                String,                   -- the captured tx's real Cardano txid (hex)
    validator_node_id    LowCardinality(String),   -- which co-located bean node produced the label
    tip_hash             String,                   -- the tip this verdict is RELATIVE TO (hex)
    tip_slot             UInt64,
    validation_mode      LowCardinality(String),   -- 'dryrun' | 'quarantined_mempool'
    protocol_params_hash String,                   -- hash of the pparams the tip was validated under
    result               LowCardinality(String),   -- 'accept' | 'reject'
    reject_reason        String,                   -- '' on accept; provider-owned failure text on reject
    settled              UInt8 DEFAULT 0,          -- 1 = tip is reorg-proof (final); 0 = volatile (may flip)
    reject_class         LowCardinality(String) DEFAULT '', -- '' | 'unresolved_input' | 'genuine' | 'malformed_transaction' | 'internal_error'
    validated_at         DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(validated_at)
ORDER BY (network, tx_id, tip_hash);

-- Quarantined accept/reject-at-tip validation, BLOCK-level summary (Phase 3.4 / #64). Produced by the
-- sentry-validator (SentryValidator): it replays the captured stream, fetches each block body from the
-- coordinator, decodes it with bean's own ledger codec, and runs every tx through a per-network,
-- self-accumulated, bounded UTxO — the param-free UTXO rule (input-existence + double-spend). One row
-- per captured block: how many of its txs were accepted / double_spent / unresolved (input created
-- before the capture window). On a clean network double_spent is 0 (the validator agreeing with
-- consensus is the cross-check); a non-zero double_spent is a real adversarial finding. Witness/value/
-- phase-2 deepening lives in tx_validation_result above (needs a snapshot-bootstrapped state).
CREATE TABLE IF NOT EXISTS sentry.block_validation_result
(
    network       LowCardinality(String),
    block_hash    String,
    slot_no       UInt64,
    block_no      UInt64,
    tx_count      UInt32,
    accepted      UInt32,                   -- txs whose inputs all resolve to a known unspent output
    double_spent  UInt32,                   -- txs spending an already-consumed input (invalid at any tip)
    unresolved    UInt32,                   -- txs with an input created before the capture window
    validated_at  DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(validated_at)
ORDER BY (network, block_hash);

-- Per-tx double-spend records (fork-aware #73). Emitted by the validator: a tx whose input was already
-- spent by an earlier captured block, naming that contender. The fork-awareness is a JOIN at read time:
-- a double-spend is FORK CONTENTION if block_hash OR contending_block_hash is on a fork_branch loser
-- branch (consensus orphans one); otherwise it is ADVERSARIAL (both on the winning/main chain — a real
-- double-spend, or a not-yet-resolved fork that will reclassify once it settles).
CREATE TABLE IF NOT EXISTS sentry.tx_double_spend
(
    network               LowCardinality(String),
    block_hash            String,                   -- the block whose tx double-spent an input
    tx_id                 String,                   -- the double-spending tx
    contending_block_hash String,                   -- the block that first spent the contested input
    slot_no               UInt64,
    detected_at           DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(detected_at)
ORDER BY (network, block_hash, tx_id);

-- ── enriched: DEX/CNT analytics (ADR-0028; bean-cnt-dex-analytics.md P3.T3.1) ────────────────────
-- Pool state, swaps, and the token registry the enricher folds from captured blocks via the
-- bean-index DEX decoders. bean-index is authoritative; these are the public dashboard's derived
-- cache (the cf-worker serves /v1/dex/* + /v1/cnt/* from them), reconciled against bean-index.
-- Reserves/amounts/supply are UInt256 (token supplies exceed UInt64). Idempotent re-push via the
-- ReplacingMergeTree version columns.

-- Latest decoded state of every DEX pool (ReplacingMergeTree keeps the max-slot row per pool).
CREATE TABLE IF NOT EXISTS sentry.dex_pool_state
(
    network         LowCardinality(String),
    dex             LowCardinality(String),   -- e.g. MINSWAP_V1 / MINSWAP_V2
    pool_id         String,                   -- the pool's identity (NFT/LP asset name), hex
    asset_a         String,                   -- 'lovelace' for ADA, else policyhex.namehex
    reserve_a       UInt256,
    asset_b         String,
    reserve_b       UInt256,
    fee_numerator   UInt32,
    fee_denominator UInt32,
    bid_fee_numerator   UInt32 DEFAULT fee_numerator,
    bid_fee_denominator UInt32 DEFAULT fee_denominator,
    ask_fee_numerator   UInt32 DEFAULT fee_numerator,
    ask_fee_denominator UInt32 DEFAULT fee_denominator,
    slot_no         UInt64,                   -- the version: the latest-slot row per pool wins
    block_no        UInt64,
    tx_id           String,
    updated_at      DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(slot_no)
ORDER BY (network, dex, pool_id);

ALTER TABLE sentry.dex_pool_state ADD COLUMN IF NOT EXISTS bid_fee_numerator UInt32 DEFAULT fee_numerator AFTER fee_denominator;
ALTER TABLE sentry.dex_pool_state ADD COLUMN IF NOT EXISTS bid_fee_denominator UInt32 DEFAULT fee_denominator AFTER bid_fee_numerator;
ALTER TABLE sentry.dex_pool_state ADD COLUMN IF NOT EXISTS ask_fee_numerator UInt32 DEFAULT fee_numerator AFTER bid_fee_denominator;
ALTER TABLE sentry.dex_pool_state ADD COLUMN IF NOT EXISTS ask_fee_denominator UInt32 DEFAULT fee_denominator AFTER ask_fee_numerator;

-- Every reconstructed swap (append-only); volume + OHLC roll up from here.
CREATE TABLE IF NOT EXISTS sentry.dex_swap
(
    network     LowCardinality(String),
    dex         LowCardinality(String),
    pool_id     String,
    pair        String,                       -- canonical sorted pair key ('ada' | policyhex.namehex)
    asset_in    String,
    amount_in   UInt256,
    asset_out   String,
    amount_out  UInt256,
    ada_volume  UInt256,                       -- the ADA-side amount (0 for a token/token swap)
    slot_no     UInt64,
    block_no    UInt64,
    tx_id       String,
    order_ref          String DEFAULT '',       -- tx_id#index of the consumed order UTxO when known
    order_gross_input  UInt256 DEFAULT 0,       -- order datum offer amount; 0 for aggregate-only rows
    order_gross_output UInt256 DEFAULT 0,       -- observed gross output for this order when known
    order_min_output   UInt256 DEFAULT 0,       -- order datum minimum receive amount when known
    order_payout       UInt256 DEFAULT 0,       -- actual payout amount when known
    order_fee_side     LowCardinality(String) DEFAULT '',
    observed_at DateTime DEFAULT now()
)
ENGINE = MergeTree
PARTITION BY (network, toYYYYMM(observed_at))
ORDER BY (network, pair, slot_no, tx_id);

ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_ref String DEFAULT '' AFTER tx_id;
ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_gross_input UInt256 DEFAULT 0 AFTER order_ref;
ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_gross_output UInt256 DEFAULT 0 AFTER order_gross_input;
ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_min_output UInt256 DEFAULT 0 AFTER order_gross_output;
ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_payout UInt256 DEFAULT 0 AFTER order_min_output;
ALTER TABLE sentry.dex_swap ADD COLUMN IF NOT EXISTS order_fee_side LowCardinality(String) DEFAULT '' AFTER order_payout;

-- Order-book fills are intentionally separate from reserve-delta AMM swaps. They represent consumed
-- order UTxOs from protocols such as GeniusYield/MuesliSwap after a transaction-context decoder has
-- proven the fill, payout, fee, config/reference, and optional oracle evidence.
CREATE TABLE IF NOT EXISTS sentry.dex_orderbook_fill
(
    network         LowCardinality(String),
    dex             LowCardinality(String),
    tx_id           String,
    order_ref       String,                   -- consumed order UTxO: tx_id#index
    fill_index      UInt32,                   -- stable index within the tx/order decoder output
    order_version   LowCardinality(String),
    redeemer_action LowCardinality(String),
    config_ref      String DEFAULT '',
    pair            String,                   -- canonical sorted pair key ('ada' | policyhex.namehex)
    asset_in        String,                   -- 'lovelace' for ADA, else policyhex.namehex
    amount_in       UInt256,
    asset_out       String,
    amount_out      UInt256,
    ada_volume      UInt256,                  -- ADA-side amount, 0 for token/token fills
    maker_fee       UInt256 DEFAULT 0,
    taker_fee       UInt256 DEFAULT 0,
    contained_fee   UInt256 DEFAULT 0,
    payout_address  String DEFAULT '',
    payout_ref      String DEFAULT '',
    oracle_ref      String DEFAULT '',
    oracle_metadata String DEFAULT '',
    slot_no         UInt64,
    block_no        UInt64,
    observed_at     DateTime DEFAULT now()
)
ENGINE = MergeTree
PARTITION BY (network, toYYYYMM(observed_at))
ORDER BY (network, dex, pair, slot_no, tx_id, order_ref, fill_index);

-- Small public DEX pair summary table used by sentry-api list routes. Rows are refreshed from
-- dex_pool_state FINAL + bounded CNT decimal lookups outside the request path.
CREATE TABLE IF NOT EXISTS sentry.dex_pair_summary
(
    network      LowCardinality(String),
    dex          LowCardinality(String),       -- '' for all-DEX aggregate, protocol id for filtered views
    rank         UInt32,
    asset_a      String,
    asset_b      String,
    pool_count   UInt64,
    reserve_a    UInt256,
    reserve_b    UInt256,
    dec_a        Nullable(UInt32),
    dec_b        Nullable(UInt32),
    dec_a_approx UInt8,
    dec_b_approx UInt8,
    price_ab     Float64,
    price_ba     Float64,
    price_approx UInt8,
    updated_at   DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, dex, rank);

-- Small public DEX pool leaderboard. dex_filter is '' for the all-DEX list and a protocol id for the
-- per-DEX list; dex remains the actual protocol of the returned pool.
CREATE TABLE IF NOT EXISTS sentry.dex_pool_public_top
(
    network             LowCardinality(String),
    dex_filter          LowCardinality(String),
    rank                UInt32,
    dex                 LowCardinality(String),
    pool_id             String,
    asset_a             String,
    reserve_a           UInt256,
    asset_b             String,
    reserve_b           UInt256,
    fee_numerator       UInt32,
    fee_denominator     UInt32,
    bid_fee_numerator   UInt32 DEFAULT fee_numerator,
    bid_fee_denominator UInt32 DEFAULT fee_denominator,
    ask_fee_numerator   UInt32 DEFAULT fee_numerator,
    ask_fee_denominator UInt32 DEFAULT fee_denominator,
    slot_no             UInt64,
    block_no            UInt64,
    tx_id               String,
    updated_at          DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, dex_filter, rank);

-- Per-token (CNT) registry + analytics (ReplacingMergeTree keeps the latest by updated_at).
CREATE TABLE IF NOT EXISTS sentry.cnt_asset
(
    network         LowCardinality(String),
    policy_id       String,                   -- hex
    asset_name      String,                   -- hex
    fingerprint     String,                   -- CIP-14 asset1…
    supply          UInt256,                  -- net minted (minted − burned)
    holder_count    UInt64,
    first_mint_slot UInt64,
    ticker          String,                   -- CIP-26 ('' if none)
    decimals        UInt32,                   -- CIP-26 (0 default)
    name            String,                   -- CIP-26 registry name ('' if none)
    updated_at      DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, policy_id, asset_name);

-- Per-token (CNT) metadata with explicit source/provenance; cnt_asset stays CIP-26-compatible.
CREATE TABLE IF NOT EXISTS sentry.cnt_asset_metadata
(
    network              LowCardinality(String),
    policy_id            String,                   -- hex
    asset_name           String,                   -- hex
    source               LowCardinality(String),   -- compact contributing sources: cip25 | cip68 | cip26 | ...
    metadata_sources     String,                   -- same compact source tag, stable JSONEachRow field
    name                 Nullable(String),
    name_source          LowCardinality(String),   -- '' | cip25 | cip68 | cip26
    description          Nullable(String),
    description_source   LowCardinality(String),
    ticker               Nullable(String),
    ticker_source        LowCardinality(String),
    decimals             Nullable(UInt32),         -- null when unknown; no CIP-68 decimals until parsed/tested
    decimals_source      LowCardinality(String),
    url                  Nullable(String),
    url_source           LowCardinality(String),
    logo                 Nullable(String),
    logo_source          LowCardinality(String),
    image                Nullable(String),
    image_source         LowCardinality(String),
    media_type           Nullable(String),
    media_type_source    LowCardinality(String),
    properties_sources   String,                   -- compact sources with raw/unmodelled properties
    slot_no              Nullable(UInt64),         -- CIP-25 mint slot or CIP-68 reference UTxO slot when known
    block_no             Nullable(UInt64),         -- CIP-25 mint block when known
    tx_id                String DEFAULT '',        -- CIP-25 mint tx when known
    reference_tx_id      String DEFAULT '',        -- CIP-68 reference UTxO tx when known
    reference_index      Nullable(UInt64),
    updated_at           DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, policy_id, asset_name);

-- Small public CNT leaderboard table used by /v1/cnt/tokens. It is refreshed after cnt_asset and
-- cnt_asset_metadata loads so request-time traffic never ranks the full cnt_asset table or joins metadata.
CREATE TABLE IF NOT EXISTS sentry.cnt_asset_public_top
(
    network          LowCardinality(String),
    rank             UInt32,
    policy_id        String,
    asset_name       String,
    fingerprint      String,
    supply           UInt256,
    holder_count     UInt64,
    first_mint_slot  UInt64,
    ticker           Nullable(String),
    decimals         Nullable(UInt32),
    name             Nullable(String),
    metadata_sources String,
    name_source      LowCardinality(String),
    ticker_source    LowCardinality(String),
    decimals_source  LowCardinality(String),
    updated_at       DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, rank);

-- Daily volume rollup per pair (the windowed /dex/volume view; OHLC is computed from dex_swap).
CREATE MATERIALIZED VIEW IF NOT EXISTS sentry.dex_volume_daily
ENGINE = SummingMergeTree
ORDER BY (network, pair, day)
AS SELECT
    network,
    pair,
    toDate(observed_at) AS day,
    sum(ada_volume)     AS ada_volume,
    count()             AS trades
FROM sentry.dex_swap
GROUP BY network, pair, day;

-- ── historical protocol-version backfill (task #70) ──────────────────────────────────────────────
-- One row per settled block: the protocol version carried in the block header, plus the block's
-- identity fields. Populated once (and idempotently on re-runs) by bean-index's
-- BlockVersionBackfill scanning the local ImmutableDb — the sentry event stream is forward-only,
-- so historical data can only be recovered via this dedicated header-only scan.
--
-- Column naming deliberately mirrors sentry.block_header_seen (protocol_major / protocol_minor /
-- issuer_vkey_hash) so the observatory can UNION this table with the live block_header_seen view
-- to build a continuous, gap-free per-block protocol-version timeline:
--
--   SELECT network, block_no, slot_no, protocol_major, protocol_minor, issuer_vkey_hash, block_hash
--   FROM sentry.block_version
--   UNION ALL
--   SELECT network, block_no, slot_no,
--          JSONExtractUInt(payload, 'protocol_major') AS protocol_major,
--          JSONExtractUInt(payload, 'protocol_minor') AS protocol_minor,
--          issuer_vkey_hash, block_hash
--   FROM sentry.block_header_seen
--   WHERE protocol_major > 0   -- sentry events predating protocol-version capture have 0
--
-- ReplacingMergeTree on (network, block_no) makes repeated backfill runs safe: duplicate rows for
-- the same block are collapsed on background merge. A partial or interrupted backfill can be
-- restarted from the beginning with no additional deduplication logic.
CREATE TABLE IF NOT EXISTS sentry.block_version
(
    network          LowCardinality(String),   -- preview | preprod | mainnet | leios | …
    block_no         UInt64,                   -- the canonical block number (chain height)
    slot_no          UInt64,
    protocol_major   UInt32,                   -- declared protocol version in the block header
    protocol_minor   UInt32,
    issuer_vkey_hash String,                   -- Blake2b-224 hex of the cold vkey == pool id (56 chars)
    block_hash       String                    -- chain-sync Point hash, Blake2b-256 hex (64 chars)
)
ENGINE = ReplacingMergeTree
ORDER BY (network, block_no);

-- ── backfill progress (task #72; bean-index backfill infrastructure) ────────────────────────────
-- The queryable status of a safe-while-live backfill: a full re-fold that runs into shadow tables
-- alongside the live ones and is swapped in atomically (EXCHANGE TABLES) on completion. bean-index's
-- BackfillJob upserts one row per (job, network) as the fold advances — the promoted, structured form
-- of the [backfill] log line. Query the current status with FINAL:
--   SELECT job, state, pct, rate_blocks_s, eta_seconds FROM sentry.backfill_progress FINAL;
-- state ∈ PENDING | RUNNING | SWAPPING | DONE | ABORTED | FAILED. A reader of the target table never
-- sees a half-built index: it stays on the old data until the swap, then flips atomically.
CREATE TABLE IF NOT EXISTS sentry.backfill_progress
(
    job             String,                   -- the backfill name (e.g. 'protocol-version')
    network         LowCardinality(String),   -- preview/preprod/mainnet/leios/…
    state           LowCardinality(String),   -- PENDING|RUNNING|SWAPPING|DONE|ABORTED|FAILED
    blocks_done     UInt64,                   -- scan position within the folded range
    tip_block       UInt64,                   -- the settled tip block the fold targets
    total_blocks    UInt64,                   -- size of the folded range
    pct             Float64,                  -- blocks_done / total_blocks (%)
    rate_blocks_s   Float64,                  -- average fold throughput
    eta_seconds     Int64,                    -- estimated seconds to completion (0 = unknown)
    detail          String,                   -- free-text note (e.g. an abort reason)
    started_at      DateTime,                 -- wall-clock start (unix seconds)
    updated_at      DateTime                  -- this update (the ReplacingMergeTree version)
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (job, network);
