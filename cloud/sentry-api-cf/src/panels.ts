// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure SQL builders for the observatory's AGGREGATE panels — the global (per-network rolled-up)
// counters/feeds the SPA paints: networks, diffusion, validation, pools, sensors, forks,
// propagation, double-spends, the fork-tree, and the deep-validator's tx-validation summary. Mirrors
// the `chain-sql.ts` pattern (no Cloudflare imports — just string assembly) so the SQL is the single
// source of truth shared by BOTH the REST routes (worker.ts) and the streaming hub (chain-hub-do.ts).
//
// These panels are GLOBAL aggregates — they carry no per-request `network` argument (today's REST
// endpoints don't take one), so there is nothing to validate/interpolate from the request and no
// injection surface; the SQL is fully constant. `fetchPanels` runs them all in parallel and returns
// one bundle keyed by panel name, so the DO can emit a coarse `panels` snapshot and the SPA can paint
// from the stream instead of polling ten endpoints.

import { query, type ClickhouseEnv } from "./clickhouse.ts";

// ── per-panel SQL builders (verbatim from worker.ts; the single source of truth) ─────────────────

/** Per-network event/sensor counts + the latest sighting (the `networks` panel). */
export function networksSql(): string {
  return (
    `SELECT network, count() AS events, uniqExact(sensor_id) AS sensors,
                    toString(max(observed_at)) AS latest
             FROM sentry.events GROUP BY network ORDER BY events DESC`
  );
}

/** Block-propagation spread across sensors — p50/p90/p99 ms (the `diffusion` headline metrics). */
export function diffusionSql(): string {
  return (
    `SELECT count() AS blocks,
                    round(quantile(0.5)(spread_ms), 1) AS p50_ms,
                    round(quantile(0.9)(spread_ms), 1) AS p90_ms,
                    round(quantile(0.99)(spread_ms), 1) AS p99_ms
             FROM (
               SELECT JSONExtractString(payload, 'block_hash') AS h,
                      (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS spread_ms
               FROM sentry.events WHERE event_kind = 'block_header_seen'
               GROUP BY h HAVING uniqExact(sensor_id) > 1)`
  );
}

/** The quarantined validator's per-network UTXO-rule verdict counters (the `validation` panel). */
export function validationSql(): string {
  return (
    `SELECT network, count() AS blocks, sum(tx_count) AS txs, sum(accepted) AS accepted,
                    sum(double_spent) AS double_spent, sum(unresolved) AS unresolved
             FROM sentry.block_validation_result GROUP BY network ORDER BY blocks DESC`
  );
}

/** Pool block-production — issuer-vkey-hash counts joined to the pool dimension (the `pools` panel). */
export function poolsSql(): string {
  return (
    `SELECT e.pool_id AS pool_id, e.network AS network, e.blocks AS blocks,
                    coalesce(d.ticker, '') AS ticker, coalesce(d.pool_name, '') AS pool_name
             FROM (
               SELECT JSONExtractString(payload, 'issuer_vkey_hash') AS pool_id, network, count() AS blocks
               FROM sentry.events WHERE event_kind = 'block_header_seen'
                 AND JSONExtractString(payload, 'issuer_vkey_hash') != ''
               GROUP BY pool_id, network) e
             LEFT JOIN sentry.pool_dim d ON d.pool_id = e.pool_id
             ORDER BY blocks DESC LIMIT 100`
  );
}

/** Per-sensor activity across networks — the capture fleet (the `sensors` panel + the world-map). */
export function sensorsSql(): string {
  return (
    `SELECT sensor_id, count() AS events, uniqExact(network) AS networks,
                    toString(max(observed_at)) AS latest
             FROM sentry.events GROUP BY sensor_id ORDER BY events DESC`
  );
}

/** Recent fork events — competing tips / rollbacks / resolutions (the `forks` feed). */
export function forksSql(): string {
  return (
    `SELECT network, kind, anchor_hash, related, slot_no, toString(detected_at) AS detected_at
             FROM sentry.fork_events ORDER BY slot_no DESC LIMIT 100`
  );
}

/**
 * The most recent multi-sensor block (the `propagation` waterfall's "which block"). This is the
 * FIRST of the two propagation queries; the per-sensor offsets depend on its result, so `fetchPanels`
 * runs it then conditionally runs `propagationSensorsSql`. Returns at most one row.
 */
export function propagationRecentSql(): string {
  return (
    `SELECT JSONExtractString(payload, 'block_hash') AS block_hash, any(network) AS network,
                  toString(min(observed_at_unix_nanos)) AS t0
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND observed_at > now() - INTERVAL 20 MINUTE
           GROUP BY block_hash HAVING uniqExact(sensor_id) >= 4 ORDER BY min(observed_at_unix_nanos) DESC LIMIT 1`
  );
}

/**
 * Each sensor's first-seen offset (ms) for a specific block, from the earliest sighting `t0` (the
 * `propagation` waterfall's bars). `blockHash` is a validated 64-hex literal and `t0` a validated
 * decimal — both gated by the regex check in `fetchPanels` before they reach here (mirroring
 * worker.ts), so this stays injection-safe.
 */
export function propagationSensorsSql(blockHash: string, t0: string): string {
  return (
    `SELECT sensor_id, round((min(observed_at_unix_nanos) - ${t0}) / 1e6, 1) AS offset_ms
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND JSONExtractString(payload, 'block_hash') = '${blockHash}'
           GROUP BY sensor_id ORDER BY offset_ms ASC`
  );
}

/** Per-network double-spend tallies, split into fork-contention vs adversarial (the `double-spends` panel). */
export function doubleSpendsSql(): string {
  return (
    `WITH losers AS (
               SELECT DISTINCT arrayJoin(block_hashes) AS h FROM sentry.fork_branch WHERE role = 'loser')
             SELECT network, count() AS total,
                    countIf(block_hash IN (SELECT h FROM losers)
                            OR contending_block_hash IN (SELECT h FROM losers)) AS fork_contention,
                    countIf(block_hash NOT IN (SELECT h FROM losers)
                            AND contending_block_hash NOT IN (SELECT h FROM losers)) AS adversarial
             FROM sentry.tx_double_spend GROUP BY network ORDER BY total DESC`
  );
}

/** Real competing forks — branches that produced a loser, latest per (anchor, role) (the `fork-tree`). */
export function forkTreeSql(): string {
  return (
    // Real competing forks only — those that produced a loser (the forktracker re-records a
    // winner each pass as its tip advances, so collapse to the latest branch per role).
    `SELECT network, fork_anchor, role,
                    argMax(branch_tip, tip_slot) AS branch_tip,
                    argMax(length_blocks, tip_slot) AS length_blocks,
                    max(tip_slot) AS last_slot
             FROM sentry.fork_branch
             WHERE fork_anchor IN (
               SELECT fork_anchor FROM sentry.fork_branch
               GROUP BY fork_anchor HAVING uniqExactIf(branch_tip, role = 'loser') >= 1
               ORDER BY max(tip_slot) DESC LIMIT 8)
             GROUP BY network, fork_anchor, role
             ORDER BY last_slot DESC, role`
  );
}

/** Deep dry-run validator — per-network accept/reject summary (the `tx-validation` summary half). */
export function txValidationSummarySql(): string {
  return (
    `SELECT network, count() AS total,
                    countIf(result = 'accept') AS accepts, countIf(result = 'reject') AS rejects
             FROM sentry.tx_validation_result FINAL GROUP BY network ORDER BY total DESC`
  );
}

/** Deep dry-run validator — the recent rejects (the `tx-validation` rejects half). */
export function txValidationRejectsSql(): string {
  return (
    `SELECT network, tx_id, tip_slot, reject_reason
             FROM sentry.tx_validation_result FINAL
             WHERE result = 'reject' ORDER BY validated_at DESC LIMIT 25`
  );
}

// ── the parallel bundle fetch ─────────────────────────────────────────────────────────────────────

/**
 * Run every aggregate-panel query in parallel and return one bundle keyed by panel name — the exact
 * shape the SPA's `renderPanels` consumes (and the DO emits over the `panels` SSE event). Each value
 * is a row array except `txValidation`, which is `{summary, rejects}` (two queries), and `propagation`,
 * which is `{block_hash, network, sensors}` (a head query + a dependent per-sensor query) — both
 * mirroring today's `/v1/tx-validation` and `/v1/propagation` REST responses exactly.
 *
 * Propagation is special: its sensor offsets depend on the recent-block query's result, so we await
 * that first, validate `block_hash`/`t0` with the SAME regexes worker.ts uses (an empty/garbled head
 * row yields the `{block_hash:null,…}` no-data shape), then issue the dependent query.
 */
export async function fetchPanels(env: ClickhouseEnv): Promise<Record<string, unknown>> {
  // The independent panels — everything except propagation's dependent second query — go out at once.
  const [
    networks,
    diffusion,
    validation,
    pools,
    sensors,
    forks,
    doubleSpends,
    forkTree,
    txSummary,
    txRejects,
    propRecent,
  ] = await Promise.all([
    query(env, networksSql()),
    query(env, diffusionSql()),
    query(env, validationSql()),
    query(env, poolsSql()),
    query(env, sensorsSql()),
    query(env, forksSql()),
    query(env, doubleSpendsSql()),
    query(env, forkTreeSql()),
    query(env, txValidationSummarySql()),
    query(env, txValidationRejectsSql()),
    query(env, propagationRecentSql()) as Promise<
      Array<{ block_hash: string; network: string; t0: string }>
    >,
  ]);

  // Propagation: the per-sensor waterfall depends on the head row (mirrors worker.ts's two-step).
  const r = propRecent[0];
  let propagation: unknown;
  if (!r || !/^[0-9a-f]{64}$/.test(r.block_hash) || !/^\d+$/.test(r.t0)) {
    propagation = { block_hash: null, network: null, sensors: [] };
  } else {
    const propSensors = await query(env, propagationSensorsSql(r.block_hash, r.t0));
    propagation = { block_hash: r.block_hash, network: r.network, sensors: propSensors };
  }

  return {
    networks,
    diffusion,
    validation,
    pools,
    sensors,
    forks,
    propagation,
    doubleSpends,
    forkTree,
    txValidation: { summary: txSummary, rejects: txRejects },
  };
}
