-- Copyright 2026 zw3rk pte. ltd.
-- Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
-- SPDX-License-Identifier: Apache-2.0
--
-- Our own known-script registry (#73). Two tables on Box A (intelligence) ClickHouse, in the `sentry`
-- database. Applied manually with `clickhouse-client --multiquery`; recorded here for reproducibility.
--
--  * script_registry — AUTO. The Worker cron (worker.ts populateScriptRegistry) decodes recent block
--    bodies and upserts every observed witness script's (network, hash, type). ReplacingMergeTree keeps
--    one row per (network, hash) — re-observation across cron ticks is idempotent.
--  * script_label    — CURATED. Human labels we maintain ourselves (NOT from an external API). Empty
--    until curated; /v1/scripts LEFT JOINs it onto the observed scripts, and the SPA surfaces the label
--    next to the script hash in the tx-detail panel.

CREATE TABLE IF NOT EXISTS sentry.script_registry (
  network     String,
  script_hash String,
  script_type String,                 -- native | plutus_v1 | plutus_v2 | plutus_v3
  last_seen   DateTime DEFAULT now()
) ENGINE = ReplacingMergeTree(last_seen) ORDER BY (network, script_hash);

CREATE TABLE IF NOT EXISTS sentry.script_label (
  script_hash String,
  label       String,                 -- our curated human name, e.g. "Minswap V2 pool"
  category    String DEFAULT '',      -- optional grouping, e.g. "dex" / "lending" / "minting policy"
  updated_at  DateTime DEFAULT now()
) ENGINE = ReplacingMergeTree(updated_at) ORDER BY script_hash;

-- The cron writes as sentry_anchor (the existing anchor-archive writer, password = the agenix secret
-- bean-index-anchor-password). sentry_ro already has SELECT on sentry.* (database-level, NixOS-managed).
GRANT INSERT, SELECT ON sentry.script_registry TO sentry_anchor;

-- To curate a label (example):
-- INSERT INTO sentry.script_label (script_hash, label, category) VALUES ('<hash>', 'Minswap V2 pool', 'dex');
