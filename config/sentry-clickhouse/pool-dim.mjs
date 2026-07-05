// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// pool_dim ticker enrichment (Phase 3.1). The block header's issuer_vkey_hash IS the pool id, so pool
// ATTRIBUTION needs no node — but the human ticker/name lives in off-chain (CIP-6/SMASH) metadata.
//
// AUTHORITATIVE source: our own `sentry.metadata_anchor`, filled by bean-index's anchor archive on the
// idx box (`--anchor-archive-clickhouse`; runbook bean-sentry-indexer-box.md §"Retiring … Koios"). That job
// SEEDS every pool from the snapshot's PState and fetches + fail-closed-verifies each pool's CIP-6 doc
// (Blake2b-256 == on-chain hash) for ALL networks, and a periodic reconcile keeps ClickHouse converged
// to it — so it is complete + current without an external dependency. This script is therefore
// **anchor-ONLY by default**: we do not rely on Koios and do not let it MASK anchor gaps (a missing
// ticker is an honest, visible signal to fix the anchor path, not something to paper over). `USE_KOIOS=1`
// re-enables Koios purely as a manual emergency override (its use shows in the `koios=` count below).
//
// Run (Node ≥ 20):  ROPASS=<sentry_ro password> [USE_KOIOS=1] node config/sentry-clickhouse/pool-dim.mjs > pool_dim.jsonl
// then on the box:  clickhouse-client --input_format_skip_unknown_fields=1 \
//                     --query "INSERT INTO sentry.pool_dim FORMAT JSONEachRow" < pool_dim.jsonl
import { writeFileSync } from "node:fs";

const RO = (process.env.CH_URL ?? "https://intel.kalxas.com/clickhouse") + "/?default_format=JSONCompact";
const HEADERS = { "X-ClickHouse-User": "sentry_ro", "X-ClickHouse-Key": process.env.ROPASS ?? "" };
const ch = async (sql) =>
  (await (await fetch(RO, { method: "POST", headers: HEADERS, body: sql })).json()).data;

// Koios pool_list (paginated) → Map<pool_id_hex, ticker>. Per-network base (mainnet / preprod).
async function koiosTickers(base) {
  const map = new Map();
  for (let offset = 0; ; ) {
    const page = await (await fetch(`${base}/api/v1/pool_list?limit=1000&offset=${offset}`)).json();
    if (!Array.isArray(page) || page.length === 0) break;
    for (const p of page) if (p.pool_id_hex) map.set(p.pool_id_hex, p.ticker || "");
    offset += page.length;
    if (page.length < 1000) break;
  }
  return map;
}

// On-chain anchor tickers — the pool's metadata document (CIP-6) the sentry already fetched+verified
// into sentry.metadata_anchor. This is the ONLY ticker source for PREVIEW (Koios serves only
// mainnet/preprod) and a fallback for any pool Koios lacks. Keyed by `network|poolId`.
async function anchorTickers() {
  const rows = await ch(
    `SELECT network, subject_id, argMax(ticker, updated_at) AS ticker
     FROM sentry.metadata_anchor
     WHERE anchor_kind = 'pool' AND ticker != '' AND hash_verified = 'OK'
     GROUP BY network, subject_id`,
  );
  const map = new Map();
  for (const [network, poolId, ticker] of rows ?? []) map.set(`${network}|${poolId}`, ticker);
  return map;
}

const seen = await ch(
  `SELECT DISTINCT network, JSONExtractString(payload, 'issuer_vkey_hash')
   FROM sentry.events WHERE event_kind = 'block_header_seen'
     AND JSONExtractString(payload, 'issuer_vkey_hash') != ''`,
);
const anchors = await anchorTickers(); // AUTHORITATIVE + SOLE source — our own verified CIP-6 docs
// Anchor-only by default; USE_KOIOS=1 re-enables Koios as a manual emergency override (not relied on).
const useKoios = process.env.USE_KOIOS === "1";
const registry = useKoios
  ? {
      mainnet: await koiosTickers("https://api.koios.rest"),
      preprod: await koiosTickers("https://preprod.koios.rest"),
    }
  : {};

const now = Math.floor(Date.now() / 1000);
const rows = [];
let viaKoios = 0;
let viaAnchor = 0;
let unresolved = 0;
for (const [network, poolId] of seen) {
  // Prefer our own verified on-chain anchor; fall back to Koios ONLY where the anchor is missing.
  const anchor = anchors.get(`${network}|${poolId}`);
  const ticker = anchor || registry[network]?.get(poolId) || "";
  // Coverage (task #71): write a row for EVERY seen pool, even with no ticker yet — the bech32 pool
  // id is then always available for attribution (the observatory can render a shortened pool id in
  // place of a blank), and a later anchor/Koios pass converges the ticker (ReplacingMergeTree dedups
  // on the newer updated_at). Previously an unresolved pool got NO pool_dim row at all, so ~109
  // no-anchor + all the shortener-dropped pools were invisible in the join.
  let source;
  if (anchor) {
    source = "onchain_anchor";
    viaAnchor++;
  } else if (ticker) {
    source = "koios";
    viaKoios++;
  } else {
    source = "none"; // seen on-chain, ticker not yet resolved — still emit the id
    unresolved++;
  }
  rows.push(JSON.stringify({ network, pool_id: poolId, ticker, metadata_source: source, updated_at: now }));
}
process.stderr.write(
  `seen=${seen.length} rows=${rows.length} (onchain=${viaAnchor} koios=${viaKoios}${useKoios ? "" : " [disabled]"} unresolved=${unresolved})\n`,
);
const out = process.argv[2] ?? "/dev/stdout";
writeFileSync(out, rows.join("\n") + "\n");
