// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// pool_dim ticker enrichment (Phase 3.1). The block header's issuer_vkey_hash IS the pool id, so pool
// ATTRIBUTION needs no node — but the human ticker/name lives in off-chain metadata. This resolves the
// tickers of the pools the sentry has actually seen produce blocks, via Koios pool_list (which exposes
// pool_id_hex directly, so no bech32), and loads them into sentry.pool_dim (ReplacingMergeTree).
//
// Run (Node ≥ 20):  ROPASS=<sentry_ro password> node config/sentry-clickhouse/pool-dim.mjs > pool_dim.jsonl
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
const registry = {
  mainnet: await koiosTickers("https://api.koios.rest"),
  preprod: await koiosTickers("https://preprod.koios.rest"),
};
const anchors = await anchorTickers(); // covers preview + Koios gaps

const now = Math.floor(Date.now() / 1000);
const rows = [];
let viaKoios = 0;
let viaAnchor = 0;
for (const [network, poolId] of seen) {
  // Prefer Koios (curated registry) where it exists; else the on-chain anchor (the preview path).
  const koios = registry[network]?.get(poolId);
  const ticker = koios || anchors.get(`${network}|${poolId}`);
  if (ticker) {
    const source = koios ? "koios" : "onchain_anchor";
    if (koios) viaKoios++;
    else viaAnchor++;
    rows.push(JSON.stringify({ network, pool_id: poolId, ticker, metadata_source: source, updated_at: now }));
  }
}
process.stderr.write(`seen=${seen.length} matched=${rows.length} (koios=${viaKoios} onchain=${viaAnchor})\n`);
const out = process.argv[2] ?? "/dev/stdout";
writeFileSync(out, rows.join("\n") + "\n");
