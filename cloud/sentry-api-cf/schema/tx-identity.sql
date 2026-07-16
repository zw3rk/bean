-- Copyright 2026 zw3rk pte. ltd.
-- Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
-- SPDX-License-Identifier: Apache-2.0
--
-- sentry.tx_identity — the VERIFIED transaction set (D-cloud verify-and-flag serving gate).
--
-- Rows are the central enricher's tx_identity output (CoordinatorEnricher → tx_identity.jsonl): one
-- per transaction whose recomputed Cardano txid (Blake2b-256 of the transaction_body) MATCHED the id
-- its R2 key claimed. A content-address MISMATCH is NOT written here — it goes to the enricher's
-- quarantine stream instead — so mere presence in this table means "the body was verified", exactly
-- the signal /v1/mempool's `have_verified_body` gates on (vs `have_body`, which is only the raw
-- `tx_body_seen` observation). Load path: `sentry-ch-load` inserts tx_identity.jsonl here (see the
-- deferred-workstreams handoff for the deploy sequence — this table + loader + the enricher redeploy
-- must precede deploying the panels.ts query that reads it).
--
-- Apply with the write user (sentry_anchor): the file is idempotent (IF NOT EXISTS).

CREATE TABLE IF NOT EXISTS sentry.tx_identity (
  tx_id String,             -- Blake2b-256 hex of the transaction_body (the verified Cardano txid)
  tx_cbor_sha256 String,    -- content hash of the raw tx object (the R2/object-store key)
  first_seen DateTime DEFAULT now()
) ENGINE = ReplacingMergeTree
ORDER BY tx_id;             -- dedup by txid; presence ⇒ verified
