// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure SQL builders for the observatory's AGGREGATE panels — diffusion, validation, pools, sensors,
// forks, propagation, double-spends, the fork-tree, and the deep-validator's tx-validation summary —
// plus the global `networks` overview. Mirrors `chain-sql.ts` (no Cloudflare imports — just string
// assembly) so the SQL is the single source of truth shared by BOTH the REST routes (worker.ts) and
// the streaming hub (chain-hub-do.ts).
//
// PER-NETWORK by design. Every panel except the `networks` overview takes an optional `net` and, when
// given, filters to that network — so the observatory shows ONE network at a time (the conflated
// all-network view was both confusing AND a performance trap). Crucially, the streaming hub is itself
// per-network (one ChainHubDO per network), so it always passes its `net`: that keeps each panel
// query small enough to finish inside the ClickHouse timeout. Two queries that previously scanned
// ALL of history regardless — `diffusion` and `propagation` — are also time-windowed. `net` is routed
// through `validateNetwork` (the chain-sql guard) before it touches SQL, so there is no injection
// surface; without a `net` the builder is the old global aggregate.

import { query, type ClickhouseEnv } from "./clickhouse.ts";
import { validateNetwork } from "./chain-sql.ts";

/** ` AND network = '<net>'` (validated) when scoping to a network, else empty. `kw` is WHERE or AND. */
function netClause(net: string | undefined, kw: "WHERE" | "AND"): string {
  return net ? ` ${kw} network = '${validateNetwork(net)}'` : "";
}

/** Validate a DEX tag before it is interpolated into SQL. DEX names are enum-like protocol ids. */
export function validateDex(dex: string): string {
  if (!/^[A-Z0-9_:-]{1,64}$/.test(dex)) {
    throw new Error(`invalid dex: ${JSON.stringify(dex)}`);
  }
  return dex;
}

function dexClause(dex: string | undefined, kw: "WHERE" | "AND"): string {
  return dex ? ` ${kw} dex = '${validateDex(dex)}'` : "";
}

function dexWhereClause(net?: string, dex?: string): string {
  const clauses: string[] = [];
  if (net) clauses.push(`network = '${validateNetwork(net)}'`);
  if (dex) clauses.push(`dex = '${validateDex(dex)}'`);
  return clauses.length === 0 ? "" : ` WHERE ${clauses.join(" AND ")}`;
}

function validateDexPair(pair: string): string {
  if (!/^[0-9a-f.|]+$/.test(pair)) {
    throw new Error(`invalid dex pair: ${JSON.stringify(pair)}`);
  }
  return pair;
}

function dexSwapWhereClause(pair?: string, net?: string, dex?: string): string {
  const clauses: string[] = [];
  if (pair) clauses.push(`pair = '${validateDexPair(pair)}'`);
  if (net) clauses.push(`network = '${validateNetwork(net)}'`);
  if (dex) clauses.push(`dex = '${validateDex(dex)}'`);
  return clauses.length === 0 ? "" : ` WHERE ${clauses.join(" AND ")}`;
}

// ── per-panel SQL builders ─────────────────────────────────────────────────────────────────────────

/**
 * Per-network event/sensor counts + the latest sighting — the GLOBAL overview (drives the selector).
 * Time-windowed to 7 days so the query prunes to recent partitions only (C3: 153 MB → tiny).
 * "Networks active in the last 7 days" is exactly what the selector needs.
 */
export function networksSql(): string {
  return (
    `SELECT network, count() AS events, uniqExact(sensor_id) AS sensors,
                    toString(max(observed_at)) AS latest
             FROM sentry.events WHERE observed_at > now() - INTERVAL 7 DAY
             GROUP BY network ORDER BY events DESC`
  );
}

/** Block-propagation spread across sensors — p50/p90/p99 ms over the last hour (the `diffusion` headline). */
export function diffusionSql(net?: string): string {
  return (
    `SELECT count() AS blocks,
                    round(quantile(0.5)(spread_ms), 1) AS p50_ms,
                    round(quantile(0.9)(spread_ms), 1) AS p90_ms,
                    round(quantile(0.99)(spread_ms), 1) AS p99_ms
             FROM (
               SELECT JSONExtractString(payload, 'block_hash') AS h,
                      (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS spread_ms
               FROM sentry.events
               WHERE event_kind = 'block_header_seen'
                 AND observed_at > now() - INTERVAL 60 MINUTE${netClause(net, "AND")}
               GROUP BY h HAVING uniqExact(sensor_id) > 1)`
  );
}

/** The quarantined validator's per-network UTXO-rule verdict counters (the `validation` panel). */
export function validationSql(net?: string): string {
  return (
    `SELECT network, count() AS blocks, sum(tx_count) AS txs, sum(accepted) AS accepted,
                    sum(double_spent) AS double_spent, sum(unresolved) AS unresolved
             FROM sentry.block_validation_result${netClause(net, "WHERE")}
             GROUP BY network ORDER BY blocks DESC`
  );
}

/**
 * Pool block-production — issuer-vkey-hash counts joined to the pool dimension (the `pools` panel).
 * Time-windowed to 30 days (C3: 4.93 GB → ~500 MB); block counts remain meaningful for the panel.
 * The durable fix is a pool_block_count SummingMergeTree MV; the window is the interim guard.
 */
export function poolsSql(net?: string): string {
  return (
    `SELECT e.pool_id AS pool_id, e.network AS network, e.blocks AS blocks,
                    coalesce(d.ticker, '') AS ticker, coalesce(d.pool_name, '') AS pool_name
             FROM (
               SELECT JSONExtractString(payload, 'issuer_vkey_hash') AS pool_id, network, count() AS blocks
               FROM sentry.events WHERE event_kind = 'block_header_seen'
                 AND JSONExtractString(payload, 'issuer_vkey_hash') != ''
                 AND observed_at > now() - INTERVAL 30 DAY${netClause(net, "AND")}
               GROUP BY pool_id, network) e
             LEFT JOIN (SELECT network, pool_id, argMax(ticker, valid_from_epoch) AS ticker,
                               argMax(pool_name, valid_from_epoch) AS pool_name
                        FROM sentry.pool_dim GROUP BY network, pool_id) d
               ON d.pool_id = e.pool_id AND d.network = e.network
             ORDER BY blocks DESC LIMIT 100`
  );
}

/** Our own known-script registry (#73): the witness scripts the sentry has actually observed on-chain
 *  (script_registry, auto-populated by the cron from recent block bodies) LEFT JOINed to any human label
 *  we have curated (script_label). `label` is '' until curated — the registry is built from observation,
 *  not an external API. Sub-aggregate first, then join, so ClickHouse 24.3 accepts it (no argMax-in-join). */
export function scriptsSql(net?: string): string {
  return (
    `SELECT r.hash AS hash, r.type AS type, toString(r.last_seen) AS last_seen,
                    coalesce(l.label, '') AS label, coalesce(l.category, '') AS category
             FROM (
               SELECT script_hash AS hash, any(script_type) AS type, max(last_seen) AS last_seen
               FROM sentry.script_registry FINAL
               WHERE 1${netClause(net, "AND")}
               GROUP BY script_hash
             ) r
             LEFT JOIN (SELECT script_hash, label, category FROM sentry.script_label FINAL) l
               ON l.script_hash = r.hash
             ORDER BY r.last_seen DESC LIMIT 500`
  );
}

/**
 * Per-sensor activity — the capture fleet on this network (the `sensors` panel + the world-map).
 * Time-windowed to 24 hours (C3: 153 MB → tiny); shows current fleet health, not all-time totals.
 */
export function sensorsSql(net?: string): string {
  return (
    `SELECT sensor_id, count() AS events, uniqExact(network) AS networks,
                    toString(max(observed_at)) AS latest
             FROM sentry.events WHERE observed_at > now() - INTERVAL 24 HOUR${netClause(net, "AND")}
             GROUP BY sensor_id ORDER BY events DESC`
  );
}

/**
 * Recent fork events — competing tips / rollbacks / resolutions (the `forks` feed).
 * Requires a non-empty network: without it the PK `(network, event_kind, observed_at_*)` is unused
 * → full scan. All SPA callers and the REST route pass `?network=`; a missing param is a 400 at the
 * route layer. The runtime null/empty guard is intentional: TypeScript types are stripped at runtime
 * by `--experimental-transform-types`, so a null/undefined passed through a type-cast must still
 * throw here rather than silently producing `WHERE network = 'undefined'`.
 */
export function forksSql(net: string): string {
  if (!net) throw new Error(`invalid network: ${JSON.stringify(net)}`);
  return (
    `SELECT network, kind, anchor_hash, related, slot_no, toString(detected_at) AS detected_at
             FROM sentry.fork_events WHERE network = '${validateNetwork(net)}'
             ORDER BY slot_no DESC LIMIT 100`
  );
}

/**
 * The most recent multi-sensor block (the `propagation` waterfall's "which block"), last 20 min. The
 * per-sensor offsets depend on this result, so `fetchPanels` runs it then conditionally runs
 * `propagationSensorsSql`. Returns at most one row.
 */
export function propagationRecentSql(net?: string): string {
  // When scoped, the network is known (the caller's `net`), so we DROP `any(network) AS network` — a
  // `network` alias would collide with the `AND network = '<net>'` WHERE filter (ClickHouse resolves
  // `network` in WHERE to the aggregate alias → ILLEGAL_AGGREGATION). Global keeps the alias.
  const netSel = net ? "" : "any(network) AS network, ";
  return (
    `SELECT JSONExtractString(payload, 'block_hash') AS block_hash, ${netSel}toString(min(observed_at_unix_nanos)) AS t0
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND observed_at > now() - INTERVAL 20 MINUTE${netClause(net, "AND")}
           GROUP BY block_hash HAVING uniqExact(sensor_id) >= 4 ORDER BY min(observed_at_unix_nanos) DESC LIMIT 1`
  );
}

/**
 * Each sensor's first-seen offset (ms) for a specific block, from the earliest sighting `t0` (the
 * `propagation` waterfall's bars). `blockHash`/`t0` are validated (64-hex / decimal) by `fetchPanels`
 * before they reach here (mirroring worker.ts); `net` is validated by `netClause` — injection-safe.
 */
export function propagationSensorsSql(blockHash: string, t0: string, net?: string): string {
  return (
    `SELECT sensor_id, round((min(observed_at_unix_nanos) - ${t0}) / 1e6, 1) AS offset_ms
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND JSONExtractString(payload, 'block_hash') = '${blockHash}'${netClause(net, "AND")}
           GROUP BY sensor_id ORDER BY offset_ms ASC`
  );
}

/** Per-network double-spend tallies, split into fork-contention vs adversarial (the `double-spends`). */
export function doubleSpendsSql(net?: string): string {
  return (
    `WITH losers AS (
               SELECT DISTINCT arrayJoin(block_hashes) AS h FROM sentry.fork_branch WHERE role = 'loser'${netClause(net, "AND")})
             SELECT network, count() AS total,
                    countIf(block_hash IN (SELECT h FROM losers)
                            OR contending_block_hash IN (SELECT h FROM losers)) AS fork_contention,
                    countIf(block_hash NOT IN (SELECT h FROM losers)
                            AND contending_block_hash NOT IN (SELECT h FROM losers)) AS adversarial
             FROM sentry.tx_double_spend${netClause(net, "WHERE")} GROUP BY network ORDER BY total DESC`
  );
}

// ── DEX / CNT analytics panels (ADR-0028; bean-cnt-dex-analytics.md P3.T3.3) ─────────────────────────
// Read the enricher-fed derived cache (UInt256 reserves/amounts → toString for safe JSON). The pair /
// policy / name params are validated in worker.ts (hex + the pair separators) before they reach SQL.

/** Latest state of every DEX pool (FINAL dedups the ReplacingMergeTree); the `/v1/dex/pools` panel. */
export function dexPoolsSql(net?: string, dex?: string): string {
  return (
    `SELECT network, dex, pool_id, asset_a, toString(reserve_a) AS reserve_a,
            asset_b, toString(reserve_b) AS reserve_b, fee_numerator, fee_denominator,
            bid_fee_numerator, bid_fee_denominator, ask_fee_numerator, ask_fee_denominator,
            slot_no, block_no, tx_id
     FROM sentry.dex_pool_state FINAL${dexWhereClause(net, dex)}
     ORDER BY reserve_a DESC LIMIT 200`
  );
}

/** 7-day ADA volume + trade count per pair (the `/v1/dex/volume` panel). */
export function dexVolumeSql(net?: string, dex?: string): string {
  if (dex) {
    const validatedDex = validateDex(dex);
    return (
      `SELECT network, pair, '${validatedDex}' AS dex, toString(volume_raw) AS ada_volume, trades
       FROM (
         SELECT network, pair, sum(ada_volume) AS volume_raw, count() AS trades
         FROM sentry.dex_swap
         WHERE toDate(observed_at) >= today() - 7${netClause(net, "AND")} AND dex = '${validatedDex}'
         GROUP BY network, pair
       ) ORDER BY volume_raw DESC LIMIT 100`
    );
  }
  return (
    `SELECT network, pair, toString(volume_raw) AS ada_volume, trades
     FROM (
       SELECT network, pair, sum(ada_volume) AS volume_raw, sum(trades) AS trades
       FROM sentry.dex_volume_daily WHERE day >= today() - 7${netClause(net, "AND")}
       GROUP BY network, pair
     ) ORDER BY volume_raw DESC LIMIT 100`
  );
}

/**
 * Latest DEX pairs aggregated from pool state, enriched with decimal-adjusted prices (the
 * `/v1/dex/pairs` endpoint). ADA/lovelace is hardcoded to 6 decimals; all other assets are
 * looked up in `sentry.cnt_asset` (CIP-26 registry). When a token's decimals are absent from
 * the registry the price is still computed (falling back to 0 decimals = raw units) and flagged
 * `price_approx = 1` so callers can warn rather than silently display a wrong price.
 *
 * Price formula (both directions):
 *   price_ab = (reserve_b / 10^dec_b) / (reserve_a / 10^dec_a)   — asset_b per unit of asset_a
 *   price_ba = (reserve_a / 10^dec_a) / (reserve_b / 10^dec_b)   — asset_a per unit of asset_b
 */
export function dexPairsSql(net?: string, dex?: string): string {
  const dexConst = dex ? `, '${validateDex(dex)}' AS dex` : "";
  const where = dexWhereClause(net, dex);
  return (
    `WITH pairs AS (
       SELECT network, asset_a, asset_b, count() AS pool_count,
              sum(reserve_a) AS reserve_a_raw, sum(reserve_b) AS reserve_b_raw
       FROM sentry.dex_pool_state FINAL${where}
       GROUP BY network, asset_a, asset_b
     ),
     dec AS (
       -- Decimals for ONLY the assets present in the pairs, via the (network,policy_id,asset_name)
       -- primary key — a point lookup per asset (~9ms), NOT a GROUP BY over the whole ~10M-row
       -- registry (that scan blew the Worker's ClickHouse timeout → 502; also no FINAL needed, the
       -- GROUP BY + any(decimals) already collapses the ReplacingMergeTree).
       SELECT network, concat(policy_id, '.', asset_name) AS asset_id, any(decimals) AS decimals
       FROM sentry.cnt_asset
       WHERE (network, policy_id, asset_name) IN (
         SELECT network, substring(a, 1, 56), substring(a, 58)
         FROM (SELECT network, asset_a AS a FROM pairs UNION ALL SELECT network, asset_b FROM pairs)
         WHERE a NOT IN ('lovelace', 'ada') AND position(a, '.') > 0
       )
       GROUP BY network, asset_id
     )
     SELECT p.network AS network, p.asset_a AS asset_a, p.asset_b AS asset_b, p.pool_count AS pool_count,
            toString(p.reserve_a_raw) AS reserve_a, toString(p.reserve_b_raw) AS reserve_b${dexConst},
            if(p.asset_a IN ('lovelace', 'ada'), 6, ta.decimals) AS dec_a,
            if(p.asset_b IN ('lovelace', 'ada'), 6, tb.decimals) AS dec_b,
            if(p.asset_a NOT IN ('lovelace', 'ada') AND ta.asset_id = '', 1, 0) AS dec_a_approx,
            if(p.asset_b NOT IN ('lovelace', 'ada') AND tb.asset_id = '', 1, 0) AS dec_b_approx,
            if(p.reserve_a_raw > 0,
               (toFloat64(p.reserve_b_raw) / pow(10.0, if(p.asset_b IN ('lovelace', 'ada'), 6.0, toFloat64(tb.decimals)))) /
               (toFloat64(p.reserve_a_raw) / pow(10.0, if(p.asset_a IN ('lovelace', 'ada'), 6.0, toFloat64(ta.decimals)))),
               0.0) AS price_ab,
            if(p.reserve_b_raw > 0,
               (toFloat64(p.reserve_a_raw) / pow(10.0, if(p.asset_a IN ('lovelace', 'ada'), 6.0, toFloat64(ta.decimals)))) /
               (toFloat64(p.reserve_b_raw) / pow(10.0, if(p.asset_b IN ('lovelace', 'ada'), 6.0, toFloat64(tb.decimals)))),
               0.0) AS price_ba,
            if((p.asset_a NOT IN ('lovelace', 'ada') AND ta.asset_id = '') OR
               (p.asset_b NOT IN ('lovelace', 'ada') AND tb.asset_id = ''), 1, 0) AS price_approx
     FROM pairs p
     LEFT JOIN dec ta ON ta.network = p.network AND ta.asset_id = p.asset_a
     LEFT JOIN dec tb ON tb.network = p.network AND tb.asset_id = p.asset_b
     ORDER BY pool_count DESC, reserve_a_raw DESC LIMIT 200`
  );
}

/**
 * Recent swaps, optionally scoped to a pair (the `/v1/dex/trades` endpoint).
 * Time-windowed to 7 days (C3: 2.47 GB → current-month partitions). The ORDER BY
 * `(network, pair, slot_no, tx_id)` is usable only with network+pair; without them the full
 * dex_swap table is scanned — the window prunes that to recent partitions instead.
 */
export function dexTradesSql(pair: string | undefined, limit: number, net?: string, dex?: string): string {
  // Thread the time predicate into whatever WHERE clause the pair/net/dex filters produce.
  const baseWhere = dexSwapWhereClause(pair, net, dex);
  const whereClause = baseWhere
    ? `${baseWhere} AND observed_at > now() - INTERVAL 7 DAY`
    : ` WHERE observed_at > now() - INTERVAL 7 DAY`;
  return (
    `SELECT network, dex, pool_id, pair, asset_in, toString(amount_in) AS amount_in,
            asset_out, toString(amount_out) AS amount_out, toString(ada_volume) AS ada_volume,
            slot_no, block_no, tx_id, order_ref,
            toString(order_gross_input) AS order_gross_input,
            toString(order_gross_output) AS order_gross_output,
            toString(order_min_output) AS order_min_output,
            toString(order_payout) AS order_payout,
            order_fee_side
     FROM sentry.dex_swap${whereClause}
     ORDER BY slot_no DESC, tx_id DESC LIMIT ${limit}`
  );
}

/** Recent order-book fills, separate from AMM reserve-delta swaps. */
export function dexOrderbookFillsSql(limit: number, net?: string, pair?: string, dex?: string): string {
  // Self-guard the pair (M-6): validate IN the builder — don't rely on the caller having done so — so
  // this string assembler is injection-safe on its own, matching every other builder's `validate*` guard.
  const pairClause = pair ? ` AND pair = '${validateDexPair(pair)}'` : "";
  return (
    `SELECT network, dex, tx_id, order_ref, fill_index, order_version, redeemer_action,
            config_ref, pair, asset_in, toString(amount_in) AS amount_in,
            asset_out, toString(amount_out) AS amount_out, toString(ada_volume) AS ada_volume,
            toString(maker_fee) AS maker_fee, toString(taker_fee) AS taker_fee,
            toString(contained_fee) AS contained_fee, payout_address, payout_ref, oracle_ref,
            oracle_metadata, slot_no, block_no
     FROM sentry.dex_orderbook_fill
     WHERE 1${netClause(net, "AND")}${pairClause}${dexClause(dex, "AND")}
     ORDER BY slot_no DESC, tx_id DESC, fill_index ASC LIMIT ${limit}`
  );
}

/**
 * Validate a time-window (in days) before it is interpolated into `INTERVAL <n> DAY`.
 * Must be a positive integer ≤ 365 — anything else (negative, zero, fractional, over-long,
 * non-numeric) is rejected. Safe to interpolate: always a decimal integer literal.
 */
export function validateWindowDays(days: number): number {
  if (!Number.isInteger(days) || days < 1 || days > 365) {
    throw new Error(`invalid window: ${JSON.stringify(days)} (must be integer 1–365)`);
  }
  return days;
}

/**
 * OHLC candles for a pair over `intervalSlots`, computed from dex_swap (the `/v1/dex/ohlc` panel).
 * `windowDays` (default 90, max 365) bounds the all-time scan to recent partitions (C3). The
 * validated integer is safe to interpolate — it is never a string from user input.
 */
export function dexOhlcSql(pair: string, intervalSlots: number, net?: string, windowDays: number = 90): string {
  const w = validateWindowDays(windowDays);
  return (
    `SELECT intDiv(slot_no, ${intervalSlots}) * ${intervalSlots} AS bucket,
            argMin(price, slot_no) AS open, max(price) AS high, min(price) AS low,
            argMax(price, slot_no) AS close, toString(sum(ada_volume)) AS volume_ada, count() AS trades
     FROM (
       SELECT slot_no, ada_volume,
              if(asset_in = 'lovelace', toFloat64(amount_in) / toFloat64(amount_out),
                 toFloat64(amount_out) / toFloat64(amount_in)) AS price
       FROM sentry.dex_swap WHERE pair = '${validateDexPair(pair)}'${netClause(net, "AND")}
         AND observed_at > now() - INTERVAL ${w} DAY)
     GROUP BY bucket ORDER BY bucket`
  );
}

/** Top tokens by holders then supply (the `/v1/cnt/tokens` leaderboard). */
export function cntTokensSql(net?: string): string {
  return (
    `WITH top AS (
       SELECT network, policy_id, asset_name, fingerprint, supply,
              holder_count, first_mint_slot, ticker, decimals, name
       FROM sentry.cnt_asset FINAL${netClause(net, "WHERE")}
       ORDER BY holder_count DESC, supply DESC LIMIT 100
     ),
     md AS (
       SELECT network, policy_id, asset_name, metadata_sources, name, name_source,
              ticker, ticker_source, decimals, decimals_source, slot_no, block_no,
              tx_id, reference_tx_id, reference_index
       FROM sentry.cnt_asset_metadata FINAL
       WHERE (network, policy_id, asset_name) IN (SELECT network, policy_id, asset_name FROM top)
     )
     SELECT a.network AS network, a.policy_id AS policy_id, a.asset_name AS asset_name,
            a.fingerprint AS fingerprint, toString(a.supply) AS supply,
            a.holder_count AS holder_count, a.first_mint_slot AS first_mint_slot,
            if(m.policy_id = '', a.ticker, ifNull(nullIf(m.ticker, ''), a.ticker)) AS ticker,
            if(m.policy_id = '', a.decimals, ifNull(m.decimals, a.decimals)) AS decimals,
            if(m.policy_id = '', a.name, ifNull(nullIf(m.name, ''), a.name)) AS name,
            nullIf(m.metadata_sources, '') AS metadata_sources,
            nullIf(m.name_source, '') AS name_source, nullIf(m.ticker_source, '') AS ticker_source,
            nullIf(m.decimals_source, '') AS decimals_source, m.slot_no AS slot_no, m.block_no AS block_no,
            nullIf(m.tx_id, '') AS tx_id, nullIf(m.reference_tx_id, '') AS reference_tx_id,
            m.reference_index AS reference_index
     FROM top a
     LEFT JOIN md m ON m.network = a.network AND m.policy_id = a.policy_id AND m.asset_name = a.asset_name
     ORDER BY a.holder_count DESC, a.supply DESC LIMIT 100`
  );
}

/** One token's registry row (the `/v1/cnt/token` entity); policyId + assetName validated upstream. */
export function cntTokenSql(policyId: string, assetName: string, net?: string): string {
  return (
    `WITH asset AS (
       SELECT network, policy_id, asset_name, fingerprint, supply,
              holder_count, first_mint_slot, ticker, decimals, name
       FROM sentry.cnt_asset FINAL
       WHERE policy_id = '${policyId}' AND asset_name = '${assetName}'${netClause(net, "AND")}
       LIMIT 1
     ),
     md AS (
       SELECT network, policy_id, asset_name, metadata_sources, name, name_source,
              ticker, ticker_source, decimals, decimals_source, slot_no, block_no,
              tx_id, reference_tx_id, reference_index
       FROM sentry.cnt_asset_metadata FINAL
       WHERE policy_id = '${policyId}' AND asset_name = '${assetName}'${netClause(net, "AND")}
     )
     SELECT a.network AS network, a.policy_id AS policy_id, a.asset_name AS asset_name,
            a.fingerprint AS fingerprint, toString(a.supply) AS supply,
            a.holder_count AS holder_count, a.first_mint_slot AS first_mint_slot,
            if(m.policy_id = '', a.ticker, ifNull(nullIf(m.ticker, ''), a.ticker)) AS ticker,
            if(m.policy_id = '', a.decimals, ifNull(m.decimals, a.decimals)) AS decimals,
            if(m.policy_id = '', a.name, ifNull(nullIf(m.name, ''), a.name)) AS name,
            nullIf(m.metadata_sources, '') AS metadata_sources,
            nullIf(m.name_source, '') AS name_source, nullIf(m.ticker_source, '') AS ticker_source,
            nullIf(m.decimals_source, '') AS decimals_source, m.slot_no AS slot_no, m.block_no AS block_no,
            nullIf(m.tx_id, '') AS tx_id, nullIf(m.reference_tx_id, '') AS reference_tx_id,
            m.reference_index AS reference_index
     FROM asset a
     LEFT JOIN md m ON m.network = a.network AND m.policy_id = a.policy_id AND m.asset_name = a.asset_name
     LIMIT 1`
  );
}

/**
 * Blocks grouped by (network, protocol_major, protocol_minor) — the node-implementation fingerprint
 * panel (task #69). Protocol minor is the implementation tag baked into every forged block's
 * header_body[9]: 0=cardano-node, 67=bean, 69=dingo (see consensus/BlockForge.java
 * BEAN_PROTOCOL_MINOR). Live-forward-only: events captured before task #69 report 0/0 until the
 * historical backfill (task #70) lands. Reads the view rather than the raw events table so the
 * JSONExtract cost is paid once per view refresh, not per query.
 */
export function nodeImplSql(net?: string): string {
  return (
    `SELECT network, protocol_major, protocol_minor, count() AS blocks
     FROM sentry.block_header_seen${netClause(net, "WHERE")}
     GROUP BY 1, 2, 3 ORDER BY blocks DESC`
  );
}

/** Real competing forks — branches that produced a loser, latest per (anchor, role) (the `fork-tree`). */
export function forkTreeSql(net?: string): string {
  // Real competing forks only — those that produced a loser (the forktracker re-records a winner each
  // pass as its tip advances, so collapse to the latest branch per role).
  const inner = net
    ? `SELECT fork_anchor FROM sentry.fork_branch WHERE network = '${validateNetwork(net)}'
               GROUP BY fork_anchor HAVING uniqExactIf(branch_tip, role = 'loser') >= 1
               ORDER BY max(tip_slot) DESC LIMIT 8`
    : `SELECT fork_anchor FROM sentry.fork_branch
               GROUP BY fork_anchor HAVING uniqExactIf(branch_tip, role = 'loser') >= 1
               ORDER BY max(tip_slot) DESC LIMIT 8`;
  return (
    `SELECT network, fork_anchor, role,
                    argMax(branch_tip, tip_slot) AS branch_tip,
                    argMax(length_blocks, tip_slot) AS length_blocks,
                    max(tip_slot) AS last_slot
             FROM sentry.fork_branch
             WHERE fork_anchor IN (${inner})${net ? ` AND network = '${validateNetwork(net)}'` : ""}
             GROUP BY network, fork_anchor, role
             ORDER BY last_slot DESC, role`
  );
}

/** Deep dry-run validator — per-network accept/reject summary (the `tx-validation` summary half). */
export function txValidationSummarySql(net?: string): string {
  return (
    `SELECT network, count() AS total,
                    countIf(result = 'accept') AS accepts, countIf(result = 'reject') AS rejects
             FROM sentry.tx_validation_result FINAL${netClause(net, "WHERE")}
             GROUP BY network ORDER BY total DESC`
  );
}

/** Deep dry-run validator — the recent rejects (the `tx-validation` rejects half). */
export function txValidationRejectsSql(net?: string): string {
  // reject_class is the validator's OWN authoritative classification (#74): 'genuine' = all inputs
  // resolved + a rule failed (a real would-reject); anything else ('unresolved_input', …) is UTxO-lag /
  // volatile noise. settled = reorg-proof. The SPA categorizes on these, not by parsing the reason text.
  return (
    `SELECT network, tx_id, tip_slot, reject_reason, reject_class, settled
             FROM sentry.tx_validation_result FINAL
             WHERE result = 'reject'${netClause(net, "AND")} ORDER BY validated_at DESC LIMIT 25`
  );
}

/**
 * Count of distinct ORPHANED (loser) branch tips within roughly the last day (~86 400 slots) — the
 * "forks are rare" stat for the hero. No block_hashes read (just the keys), so it stays fast.
 */
export function forkCountSql(net?: string): string {
  const inner = net ? ` WHERE network = '${validateNetwork(net)}'` : "";
  return (
    `SELECT uniqExact(branch_tip) AS forks FROM sentry.fork_branch ` +
    `WHERE role = 'loser'${netClause(net, "AND")} ` +
    `AND tip_slot > (SELECT max(tip_slot) FROM sentry.fork_branch${inner}) - 86400`
  );
}

// ── the parallel bundle fetch ─────────────────────────────────────────────────────────────────────

/**
 * Run every aggregate-panel query in parallel and return one bundle keyed by panel name — the exact
 * shape the SPA's `renderPanels` consumes (and the DO emits over the `panels` SSE event). `network`
 * scopes every panel except the global `networks` overview (which drives the selector); the streaming
 * hub always passes its own network so each query stays small (and finishes inside the timeout).
 *
 * Only the panels the SPA still renders are fetched. The propagation waterfall, the recent-fork feed,
 * and the fork-tree panels were retired (fork activity now lives in the hero chain's strands), so their
 * queries are no longer run here — the `forksSql`/`forkTreeSql`/`propagation*Sql` builders remain for
 * the standalone REST routes (worker.ts). `doubleSpends` stays: the diffusion headline shows the
 * adversarial double-spend count.
 */
/**
 * The observed-unconfirmed mempool (#61): txs the capture fleet saw announced (`tx_id_seen`) or fetched
 * (`tx_body_seen`) recently, minus txs already present in captured, non-loser block contents for this
 * network. This is still not a full node mempool dump: it is the fleet's sparse wire-observation view,
 * with confirmed/reorg-loser noise removed as far as the captured block feed can prove it.
 */
export function mempoolSql(net?: string): string {
  const scoped = netClause(net, "AND");
  return `WITH
            observed AS (
              SELECT JSONExtractString(payload, 'tx_id') AS tx_id,
                     min(observed_at) AS first_seen,
                     max(observed_at) AS last_seen,
                     toUInt32(max(JSONExtractUInt(payload, 'tx_size_bytes'))) AS size_bytes,
                     toUInt16(uniqExact(sensor_id)) AS sensors,
                     max(event_kind = 'tx_body_seen') AS have_body
              FROM sentry.events
              WHERE event_kind IN ('tx_id_seen', 'tx_body_seen')
                AND observed_at > now() - INTERVAL 30 MINUTE${scoped}
                AND JSONExtractString(payload, 'tx_id') != ''
              GROUP BY tx_id
            ),
            recent_blocks AS (
              SELECT DISTINCT JSONExtractString(payload, 'block_hash') AS block_hash
              FROM sentry.events
              WHERE event_kind = 'block_header_seen'
                AND observed_at > now() - INTERVAL 120 MINUTE${scoped}
                AND JSONExtractString(payload, 'block_hash') != ''
            ),
            loser_blocks AS (
              SELECT DISTINCT arrayJoin(block_hashes) AS block_hash
              FROM sentry.fork_branch
              WHERE role = 'loser'${scoped}
            ),
            included AS (
              SELECT DISTINCT tx_id
              FROM (
                SELECT block_hash, arrayJoin(tx_ids) AS tx_id
                FROM sentry.block_contents
                WHERE block_hash IN (SELECT block_hash FROM recent_blocks)
                  AND block_hash NOT IN (SELECT block_hash FROM loser_blocks)
              )
            )
          SELECT tx_id, first_seen, last_seen, size_bytes, sensors, have_body,
                 toUInt8(1) AS unconfirmed_filter_applied
          FROM observed
          WHERE tx_id NOT IN (SELECT tx_id FROM included)
          ORDER BY last_seen DESC
          LIMIT 25`;
}

export function mempoolObservedSql(net?: string): string {
  const scoped = netClause(net, "AND");
  return `WITH observed AS (
            SELECT tx_id, observed_at, tx_size_bytes AS size_bytes, sensor_id, toUInt8(0) AS have_body
            FROM sentry.tx_id_seen
            WHERE observed_at > now() - INTERVAL 30 MINUTE${scoped}
              AND tx_id != ''
            UNION ALL
            SELECT JSONExtractString(payload, 'tx_id') AS tx_id,
                   observed_at,
                   JSONExtractUInt(payload, 'tx_size_bytes') AS size_bytes,
                   sensor_id,
                   toUInt8(1) AS have_body
            FROM sentry.events
            WHERE event_kind = 'tx_body_seen'
              AND observed_at > now() - INTERVAL 30 MINUTE${scoped}
              AND JSONExtractString(payload, 'tx_id') != ''
          )
          SELECT tx_id,
                 min(observed_at) AS first_seen,
                 max(observed_at) AS last_seen,
                 toUInt32(max(size_bytes)) AS size_bytes,
                 toUInt16(uniqExact(sensor_id)) AS sensors,
                 max(have_body) AS have_body,
                 toUInt8(0) AS unconfirmed_filter_applied
          FROM observed
          GROUP BY tx_id
          ORDER BY last_seen DESC
          LIMIT 25`;
}

async function safeQuery(env: ClickhouseEnv, sql: string): Promise<unknown[]> {
  try {
    return await query(env, sql);
  } catch {
    return [];
  }
}

export async function mempoolRows(env: ClickhouseEnv, network?: string): Promise<unknown[]> {
  try {
    return await query(env, mempoolSql(network)) as unknown[];
  } catch {
    return await safeQuery(env, mempoolObservedSql(network));
  }
}

export async function fetchPanels(env: ClickhouseEnv, network?: string): Promise<Record<string, unknown>> {
  const [networks, diffusion, validation, pools, sensors, doubleSpends, txSummary, txRejects, forkCount, mempool, nodeImpl] =
    await Promise.all([
      safeQuery(env, networksSql()),
      safeQuery(env, diffusionSql(network)),
      safeQuery(env, validationSql(network)),
      safeQuery(env, poolsSql(network)),
      safeQuery(env, sensorsSql(network)),
      safeQuery(env, doubleSpendsSql(network)),
      safeQuery(env, txValidationSummarySql(network)),
      safeQuery(env, txValidationRejectsSql(network)),
      safeQuery(env, forkCountSql(network)),
      mempoolRows(env, network),
      safeQuery(env, nodeImplSql(network)),
    ]);

  return {
    networks,
    diffusion,
    validation,
    pools,
    sensors,
    doubleSpends,
    txValidation: { summary: txSummary, rejects: txRejects },
    forkCount, // [{ forks }] — distinct orphaned tips in ~the last day (the hero "forks are rare" stat)
    mempool,   // [{ tx_id, first_seen, last_seen, size_bytes, sensors, have_body }] — observed-unconfirmed (#61)
    nodeImpl,  // [{ network, protocol_major, protocol_minor, blocks }] — node-impl fingerprint (#69)
  };
}
