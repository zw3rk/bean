// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure SQL builders for the live chain view's `GET /v1/chain` endpoint (lode/plan/
// bean-sentry-live-chain-view.md §3). No Cloudflare imports — just string assembly — so the
// injection guard and the windowing logic are unit-testable in isolation (the +/- + regression
// suite lives in test/chain-sql.test.ts). The ONLY value interpolated into SQL from the request is
// the `network` tag; `validateNetwork` is the anti-injection gate every builder routes through, and
// `clampMinutes` keeps the window an integer in a bounded range — so neither can carry a payload.

/**
 * Validate the ClickHouse `network` tag before it is interpolated into SQL. Networks are a
 * LowCardinality(String) drawn from a tiny fixed alphabet (`preview`, `preprod`, `mainnet`,
 * `magic_164`…), so we constrain it to lowercase alnum + `_`/`-`, 1..32 chars — anything else (a
 * quote, a semicolon, a comment marker, an empty or over-long string) is rejected. This is the
 * anti-injection guard; mirror it everywhere a network reaches a query string.
 */
export function validateNetwork(network: string): string {
  if (!/^[a-z0-9_-]{1,32}$/.test(network)) {
    throw new Error(`invalid network: ${JSON.stringify(network)}`);
  }
  return network;
}

/**
 * Parse the `minutes` query param into a bounded integer window. Defaults to 30; clamps to
 * [1, 360]; a missing or non-numeric value falls back to the default. The result is always a safe
 * integer, so it can be interpolated into `INTERVAL <minutes> MINUTE` without further escaping.
 */
export function clampMinutes(raw: string | null): number {
  // A missing/empty param defaults — guard explicitly, since Number(null)/Number("") are 0 (finite),
  // not NaN, and would otherwise clamp to 1 rather than the intended default.
  if (raw === null || raw.trim() === "") return 30;
  const n = Number(raw);
  if (!Number.isFinite(n)) return 30;
  return Math.min(360, Math.max(1, Math.trunc(n)));
}

/**
 * The windowed prev-hash DAG: one row per block (not per sensor), aggregated across every sensor
 * that saw it. Columns are aliased EXACTLY to the ChainBlockRow field names so the JSON rows map
 * straight onto the type contract. `first_seen_ns` is the earliest sighting (the diffusion front) as
 * a string — ClickHouse returns uint64 as a string in JSON, and we toString() it to keep that
 * explicit. `minutes` is already an integer; `network` is guarded by validateNetwork.
 *
 * #2a — producer attribution IN the window. Each block carries its resolved `ticker`/`pool_name` via a
 * NETWORK-SCOPED LEFT JOIN of the block's `issuer_vkey_hash` (== `pool_dim.pool_id`, same key-space)
 * against a per-(network,pool) collapse of `sentry.pool_dim`, with the SAME `metadata_anchor` fallback
 * the schema's `block_header_attributed` view uses (`coalesce(nullIf(d.ticker,''), a.ticker, '')`). This
 * RETIRES the top-100 labeling hack: block labeling no longer depends on the `poolsSql` panel (which is
 * `ORDER BY blocks DESC LIMIT 100`), so a producer outside the top 100 is still named. The pool_dim /
 * metadata_anchor collapses are one small row per pool (argMax on the ReplacingMergeTree version keys),
 * so the join is 1:1 per header row and `any(...)` over the block's group is deterministic. Both joined
 * tables are tiny dimension tables — no window/time predicate needed on them.
 */
export function chainBlocksSql(network: string, minutes: number): string {
  const net = validateNetwork(network);
  return (
    `SELECT h.block_hash, any(h.prev_hash) AS prev_hash, any(h.slot_no) AS slot_no, ` +
    `any(h.block_no) AS block_no, any(h.issuer_vkey_hash) AS pool_id, ` +
    `toString(min(h.observed_at_unix_nanos)) AS first_seen_ns, ` +
    `toUInt32(uniqExact(h.sensor_id)) AS sensors, ` +
    `toUInt32(max(h.block_body_size)) AS body_size, ` + // header-declared body bytes → fullness (0 if absent)
    // Prefer a non-empty pool_dim ticker; else the verified metadata_anchor ticker; else '' (unresolved →
    // the SPA renders the short pool id). Same coalesce order + fallback as block_header_attributed.
    `any(coalesce(nullIf(d.ticker, ''), nullIf(a.ticker, ''), '')) AS ticker, ` +
    `any(coalesce(nullIf(d.pool_name, ''), nullIf(a.name, ''), '')) AS pool_name ` +
    `FROM sentry.block_header_seen h ` +
    // Collapse pool_dim to one row per (network, pool): the latest parameter set by valid_from_epoch.
    `LEFT JOIN (SELECT network, pool_id, argMax(ticker, valid_from_epoch) AS ticker, ` +
    `argMax(pool_name, valid_from_epoch) AS pool_name FROM sentry.pool_dim GROUP BY network, pool_id) d ` +
    `ON d.network = h.network AND d.pool_id = h.issuer_vkey_hash ` +
    // Collapse the verified pool metadata_anchor to one row per (network, subject) — the ticker/name source.
    `LEFT JOIN (SELECT network, subject_id, argMax(ticker, updated_at) AS ticker, ` +
    `argMax(name, updated_at) AS name FROM sentry.metadata_anchor WHERE anchor_kind = 'pool' ` +
    `GROUP BY network, subject_id) a ON a.network = h.network AND a.subject_id = h.issuer_vkey_hash ` +
    `WHERE h.network = '${net}' AND h.observed_at > now() - INTERVAL ${minutes} MINUTE ` +
    `GROUP BY h.block_hash ORDER BY block_no ASC, slot_no ASC`
  );
}

/**
 * The current fork-branch roles for the network (winner/loser/undecided), the 200 most recent by tip
 * slot. PERF: selecting the large `block_hashes` arrays read them for ALL of a network's rows during
 * the sort — ~18 s on mainnet → it timed out (the array column dominates; the row count is fine). The
 * chain only needs `branch_tip` + `role` here: the winner-tip tie-break and that a strand exists.
 * (Precise per-block role colouring would need `block_hashes`, but that is the heavy column; the
 * separate fork-tree PANEL carries the winner/loser detail, so off-spine blocks just default to
 * 'undecided' on the spine.) Dropping `block_hashes` → ~9 ms. `network` is guarded by validateNetwork.
 */
export function chainForksSql(network: string): string {
  const net = validateNetwork(network);
  return (
    `SELECT fork_anchor, branch_tip, role ` +
    `FROM sentry.fork_branch WHERE network = '${net}' ` +
    `ORDER BY tip_slot DESC LIMIT 200`
  );
}

/**
 * The settle depth K for the network — the depth past which a branch is locked (the security
 * param). Read from fork_events where value_name = 'settle_depth'; the endpoint defaults to 12 when
 * this yields null/0. `network` is guarded by validateNetwork.
 */
export function settleDepthSql(network: string): string {
  const net = validateNetwork(network);
  return (
    `SELECT max(value) AS settle_depth FROM sentry.fork_events ` +
    `WHERE network = '${net}' AND value_name = 'settle_depth'`
  );
}
