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

const seen = await ch(
  `SELECT DISTINCT network, JSONExtractString(payload, 'issuer_vkey_hash')
   FROM sentry.events WHERE event_kind = 'block_header_seen'
     AND JSONExtractString(payload, 'issuer_vkey_hash') != ''`,
);
const registry = {
  mainnet: await koiosTickers("https://api.koios.rest"),
  preprod: await koiosTickers("https://preprod.koios.rest"),
};

const now = Math.floor(Date.now() / 1000);
const rows = [];
for (const [network, poolId] of seen) {
  const ticker = registry[network]?.get(poolId);
  if (ticker) {
    rows.push(JSON.stringify({ network, pool_id: poolId, ticker, metadata_source: "koios", updated_at: now }));
  }
}
process.stderr.write(`seen=${seen.length} matched=${rows.length}\n`);
const out = process.argv[2] ?? "/dev/stdout";
writeFileSync(out, rows.join("\n") + "\n");
