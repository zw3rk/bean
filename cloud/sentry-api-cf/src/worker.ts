// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// bean-sentry public API — a read-only Cloudflare Worker over the sentry ClickHouse (Phase 4). It
// queries ClickHouse's HTTP interface (fronted by caddy at intel.kalxas.com/clickhouse) as the
// sentry_ro user, so the box stays write-protected and the analytics are served from the global edge
// with CORS for the observatory SPA. Raw block/tx bodies are not served here — the coordinator's
// public GET /v1/bodies serves those, content-addressed + edge-cached.
//
//   GET /v1/health                 → liveness
//   GET /v1/networks               → per-network event/sensor counts + latest
//   GET /v1/sensors                → per-sensor activity (the capture fleet)
//   GET /v1/forks                  → recent fork events (competing tips / rollbacks / resolutions)
//   GET /v1/diffusion              → block propagation spread across sensors (p50/p90/p99 ms)
//   GET /v1/blocks/<blockHash>     → a block's contents (tx-ids) + how many sensors saw it
//   GET /v1/tx/<txId>              → which captured block(s) a tx landed in
//   GET /v1/tx-validation          → deep dry-run validator: per-network accept/reject + recent rejects
//   GET /v1/chain                  → the windowed prev-hash DAG + fork verdicts + settle depth K
//
// A cron trigger (scheduled) posts each new deep-validator REJECT to Telegram when
// TELEGRAM_BOT_TOKEN + TELEGRAM_CHAT_ID are configured (ADR-0025 #89 reject alerting).

import { chainBlocksSql, chainForksSql, clampMinutes, settleDepthSql, validateNetwork } from "./chain-sql.ts";
import type { ChainBlockRow, ChainResponse, ForkBranchRow } from "./chain-types.ts";
import { query } from "./clickhouse.ts";

// The Durable Object class must be exported from the Worker entrypoint for its binding (ADR-0026 —
// the per-network live-chain streaming hub).
export { ChainHubDO } from "./chain-hub-do.ts";

export interface Env {
  CLICKHOUSE_URL: string;
  CLICKHOUSE_USER: string;
  CLICKHOUSE_PASSWORD: string;
  CHAIN_HUB_DO: DurableObjectNamespace; // per-network live-chain SSE hub (one DO id per network)
  // Optional reject-alerting (ADR-0025 #89): when both are set, the cron posts new deep-validator
  // rejects to Telegram. Set via `wrangler secret put TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID`.
  TELEGRAM_BOT_TOKEN?: string;
  TELEGRAM_CHAT_ID?: string;
  // The cron window (minutes) to scan for new rejects; should be ≥ the cron interval. Default 6.
  ALERT_WINDOW_MINUTES?: string;
}

const CORS: Record<string, string> = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, OPTIONS",
};

export default {
  async fetch(req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
    if (req.method !== "GET") return json({ error: "method not allowed" }, 405);
    // The SSE stream is long-lived and per-network-stateful — never edge-cached; route it straight to
    // the per-network ChainHubDO (ADR-0026). Validate the network before it becomes a DO id.
    if (new URL(req.url).pathname === "/v1/stream") {
      let network: string;
      try {
        network = validateNetwork(new URL(req.url).searchParams.get("network") ?? "preview");
      } catch {
        return json({ error: "bad network" }, 400);
      }
      const stub = env.CHAIN_HUB_DO.get(env.CHAIN_HUB_DO.idFromName(network));
      return stub.fetch(req);
    }
    // Edge-cache each endpoint briefly so the observatory's live polling doesn't hit ClickHouse on
    // every viewer × every tick (5 s TTL — fresh enough for a per-block feed, cheap under load).
    const cache = caches.default;
    const hit = await cache.match(req);
    if (hit) return hit;
    const resp = await handle(req, env);
    if (resp.status === 200) ctx.waitUntil(cache.put(req, resp.clone()));
    return resp;
  },

  // Reject alerting (ADR-0025 #89): on each cron tick, post the deep-validator rejects from the last
  // window to Telegram. A reject is a would-be-invalid tx a peer pushed — the marquee finding. The
  // window slightly exceeds the cron interval so nothing is missed; a rare duplicate is acceptable
  // for an alert (a content-addressed dedupe would need KV state — deferred).
  async scheduled(_event: ScheduledEvent, env: Env, _ctx: ExecutionContext): Promise<void> {
    if (!env.TELEGRAM_BOT_TOKEN || !env.TELEGRAM_CHAT_ID) return; // alerting not configured
    const mins = Number(env.ALERT_WINDOW_MINUTES ?? "6") || 6;
    const rows = (await query(
      env,
      // Only CONFIRMED, GENUINE rejects: settled=1 (reorg-proof, ADR-0025 §1d) AND reject_class=
      // 'genuine' (all inputs resolved + a rule failed, §6) — never page on a volatile verdict a
      // reorg may flip, nor on an 'unresolved_input' reject that is just UTxO-lag during catch-up.
      `SELECT network, tx_id, tip_slot, reject_reason
       FROM sentry.tx_validation_result FINAL
       WHERE result = 'reject' AND settled = 1 AND reject_class = 'genuine'
         AND validated_at > now() - INTERVAL ${mins} MINUTE
       ORDER BY validated_at DESC LIMIT 20`,
    )) as Array<{ network: string; tx_id: string; tip_slot: number; reject_reason: string }>;
    for (const r of rows) {
      const tx = r.tx_id.length > 16 ? r.tx_id.slice(0, 16) + "…" : r.tx_id;
      await telegram(
        env,
        `🛑 bean-sentry deep-validator REJECT\n${r.network} · tx ${tx}\n@tip slot ${r.tip_slot}\n${r.reject_reason}`,
      );
    }
  },
};

/** Post a message to the configured Telegram chat (best-effort; errors are swallowed). */
async function telegram(env: Env, text: string): Promise<void> {
  try {
    await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendMessage`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ chat_id: env.TELEGRAM_CHAT_ID, text, disable_web_page_preview: true }),
    });
  } catch {
    /* alerting is best-effort — never let a Telegram hiccup fail the cron */
  }
}

async function handle(req: Request, env: Env): Promise<Response> {
  const url = new URL(req.url);
  const p = url.pathname;
  try {
      if (p === "/v1/health") return json({ status: "ok" });

      if (p === "/v1/networks")
        return json(
          await query(
            env,
            `SELECT network, count() AS events, uniqExact(sensor_id) AS sensors,
                    toString(max(observed_at)) AS latest
             FROM sentry.events GROUP BY network ORDER BY events DESC`,
          ),
        );

      if (p === "/v1/sensors")
        return json(
          await query(
            env,
            `SELECT sensor_id, count() AS events, uniqExact(network) AS networks,
                    toString(max(observed_at)) AS latest
             FROM sentry.events GROUP BY sensor_id ORDER BY events DESC`,
          ),
        );

      if (p === "/v1/pools")
        return json(
          await query(
            env,
            `SELECT e.pool_id AS pool_id, e.network AS network, e.blocks AS blocks,
                    coalesce(d.ticker, '') AS ticker, coalesce(d.pool_name, '') AS pool_name
             FROM (
               SELECT JSONExtractString(payload, 'issuer_vkey_hash') AS pool_id, network, count() AS blocks
               FROM sentry.events WHERE event_kind = 'block_header_seen'
                 AND JSONExtractString(payload, 'issuer_vkey_hash') != ''
               GROUP BY pool_id, network) e
             LEFT JOIN sentry.pool_dim d ON d.pool_id = e.pool_id
             ORDER BY blocks DESC LIMIT 100`,
          ),
        );

      if (p === "/v1/validation")
        return json(
          await query(
            env,
            `SELECT network, count() AS blocks, sum(tx_count) AS txs, sum(accepted) AS accepted,
                    sum(double_spent) AS double_spent, sum(unresolved) AS unresolved
             FROM sentry.block_validation_result GROUP BY network ORDER BY blocks DESC`,
          ),
        );

      // The DEEP dry-run validator (ADR-0025): per-network accept/reject summary + the recent
      // rejects (a would-be-invalid tx a peer pushed — the marquee adversarial finding). FINAL
      // dedupes the ReplacingMergeTree by (network, tx_id, tip_hash); a reject is "at this tip".
      if (p === "/v1/tx-validation") {
        const [summary, rejects] = await Promise.all([
          query(
            env,
            `SELECT network, count() AS total,
                    countIf(result = 'accept') AS accepts, countIf(result = 'reject') AS rejects
             FROM sentry.tx_validation_result FINAL GROUP BY network ORDER BY total DESC`,
          ),
          query(
            env,
            `SELECT network, tx_id, tip_slot, reject_reason
             FROM sentry.tx_validation_result FINAL
             WHERE result = 'reject' ORDER BY validated_at DESC LIMIT 25`,
          ),
        ]);
        return json({ summary, rejects });
      }

      if (p === "/v1/fork-tree")
        return json(
          await query(
            env,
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
             ORDER BY last_slot DESC, role`,
          ),
        );

      // The live chain view's data source (lode/plan/bean-sentry-live-chain-view.md §3): the
      // windowed prev-hash DAG (one row per block, across all sensors) + the current fork verdicts +
      // the settle depth K. Per-network — `network` is validated before it touches SQL (an invalid
      // tag → 400, never a query), and the minute window is clamped to a bounded integer.
      if (p === "/v1/chain") {
        let network: string;
        try {
          network = validateNetwork(url.searchParams.get("network") ?? "preview");
        } catch {
          return json({ error: "bad network" }, 400);
        }
        const minutes = clampMinutes(url.searchParams.get("minutes"));
        const [blocks, forks, depth] = await Promise.all([
          query(env, chainBlocksSql(network, minutes)) as Promise<ChainBlockRow[]>,
          query(env, chainForksSql(network)) as Promise<ForkBranchRow[]>,
          query(env, settleDepthSql(network)) as Promise<Array<{ settle_depth: number }>>,
        ]);
        // K from fork_events, defaulting to 12 when the network has no settle-depth event yet (or it
        // came back 0/null) — a sane fallback so the renderer always has a lock depth.
        const settle_depth = Number(depth[0]?.settle_depth) || 12;
        const resp: ChainResponse = { network, settle_depth, blocks, forks };
        return json(resp);
      }

      if (p === "/v1/propagation") {
        // The most recent multi-sensor block → each sensor's first-seen offset (ms) from the
        // earliest sighting. The observatory renders this as a waterfall (the block racing the globe).
        const recent = (await query(
          env,
          `SELECT JSONExtractString(payload, 'block_hash') AS block_hash, any(network) AS network,
                  toString(min(observed_at_unix_nanos)) AS t0
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND observed_at > now() - INTERVAL 20 MINUTE
           GROUP BY block_hash HAVING uniqExact(sensor_id) >= 4 ORDER BY min(observed_at_unix_nanos) DESC LIMIT 1`,
        )) as Array<{ block_hash: string; network: string; t0: string }>;
        const r = recent[0];
        if (!r || !/^[0-9a-f]{64}$/.test(r.block_hash) || !/^\d+$/.test(r.t0)) {
          return json({ block_hash: null, network: null, sensors: [] });
        }
        const sensors = await query(
          env,
          `SELECT sensor_id, round((min(observed_at_unix_nanos) - ${r.t0}) / 1e6, 1) AS offset_ms
           FROM sentry.events WHERE event_kind = 'block_header_seen'
             AND JSONExtractString(payload, 'block_hash') = '${r.block_hash}'
           GROUP BY sensor_id ORDER BY offset_ms ASC`,
        );
        return json({ block_hash: r.block_hash, network: r.network, sensors });
      }

      if (p === "/v1/double-spends")
        return json(
          await query(
            env,
            `WITH losers AS (
               SELECT DISTINCT arrayJoin(block_hashes) AS h FROM sentry.fork_branch WHERE role = 'loser')
             SELECT network, count() AS total,
                    countIf(block_hash IN (SELECT h FROM losers)
                            OR contending_block_hash IN (SELECT h FROM losers)) AS fork_contention,
                    countIf(block_hash NOT IN (SELECT h FROM losers)
                            AND contending_block_hash NOT IN (SELECT h FROM losers)) AS adversarial
             FROM sentry.tx_double_spend GROUP BY network ORDER BY total DESC`,
          ),
        );

      if (p === "/v1/forks")
        return json(
          await query(
            env,
            `SELECT network, kind, anchor_hash, related, slot_no, toString(detected_at) AS detected_at
             FROM sentry.fork_events ORDER BY slot_no DESC LIMIT 100`,
          ),
        );

      if (p === "/v1/diffusion")
        return json(
          await query(
            env,
            `SELECT count() AS blocks,
                    round(quantile(0.5)(spread_ms), 1) AS p50_ms,
                    round(quantile(0.9)(spread_ms), 1) AS p90_ms,
                    round(quantile(0.99)(spread_ms), 1) AS p99_ms
             FROM (
               SELECT JSONExtractString(payload, 'block_hash') AS h,
                      (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS spread_ms
               FROM sentry.events WHERE event_kind = 'block_header_seen'
               GROUP BY h HAVING uniqExact(sensor_id) > 1)`,
          ),
        );

      const block = p.match(/^\/v1\/blocks\/([0-9a-f]{64})$/);
      if (block) {
        const hash = block[1];
        const contents = await query(
          env,
          `SELECT block_hash, block_cbor_sha256, slot_no, block_no, tx_count, tx_ids
           FROM sentry.block_contents WHERE block_hash = '${hash}' LIMIT 1`,
        );
        const seen = await query(
          env,
          `SELECT uniqExact(sensor_id) AS sensors,
                  (max(observed_at_unix_nanos) - min(observed_at_unix_nanos)) / 1e6 AS spread_ms
           FROM sentry.events
           WHERE event_kind = 'block_header_seen'
             AND JSONExtractString(payload, 'block_hash') = '${hash}'`,
        );
        return json({ contents, diffusion: (seen as unknown[])[0] ?? null });
      }

      const tx = p.match(/^\/v1\/tx\/([0-9a-f]{64})$/);
      if (tx)
        return json(
          await query(
            env,
            `SELECT block_hash, slot_no, block_no
             FROM sentry.block_contents WHERE has(tx_ids, '${tx[1]}') ORDER BY slot_no DESC LIMIT 25`,
          ),
        );

    return json({ error: "not found" }, 404);
  } catch (e) {
    return json({ error: String((e as Error).message ?? e) }, 502);
  }
}

function json(o: unknown, status = 200): Response {
  return new Response(JSON.stringify(o), {
    status,
    headers: {
      "content-type": "application/json",
      // Edge-cacheable for 5 s (see fetch): the observatory polls every few seconds across viewers.
      "cache-control": status === 200 ? "public, max-age=5" : "no-store",
      ...CORS,
    },
  });
}
