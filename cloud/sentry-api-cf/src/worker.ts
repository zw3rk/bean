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
//   GET /v1/status                 → liveness + public deploy metadata
//   GET /v1/networks               → per-network event/sensor counts + latest
//   GET /v1/sensors                → per-sensor activity (the capture fleet)
//   GET /v1/forks                  → recent fork events (competing tips / rollbacks / resolutions)
//   GET /v1/diffusion              → block propagation spread across sensors (p50/p90/p99 ms)
//   GET /v1/blocks/<blockHash>     → a block's contents (tx-ids) + how many sensors saw it
//   GET /v1/tx/<txId>              → which captured block(s) a tx landed in
//   GET /v1/tx-validation          → deep dry-run validator: per-network accept/reject + recent rejects
//   GET /v1/chain                  → the windowed prev-hash DAG + fork verdicts + settle depth K
//   GET /v1/dex/coverage           → implemented DEX decoders, public row set, and backfill caveat
//   GET /v1/dex/orderbook/fills    → future order-book fills, separate from AMM swaps
//
// A cron trigger (scheduled) posts each new deep-validator REJECT to Telegram when
// TELEGRAM_BOT_TOKEN + TELEGRAM_CHAT_ID are configured (ADR-0025 #89 reject alerting).

import { validateNetwork } from "./chain-sql.ts";
import { query, insert } from "./clickhouse.ts";
import { COORDINATOR_URL, CORS, handleRest, json, type RestEnv } from "./rest.ts";
import { handleMcp } from "./mcp.ts";

// The Durable Object class must be exported from the Worker entrypoint for its binding (ADR-0026 —
// the per-network live-chain streaming hub).
export { ChainHubDO } from "./chain-hub-do.ts";
import { authMatches, isPendingOrderEvent } from "./chain-hub-do.ts";
import { decodeBlockContents, decodeTxDetail } from "./block-contents.ts";

export interface Env extends RestEnv {
  // Write user (sentry_anchor) for the cron's known-script registry population (#73). CLICKHOUSE_WRITE_USER
  // is a [vars] entry; CLICKHOUSE_WRITE_PASSWORD a secret. UNSET ⇒ the cron skips registry writes.
  CLICKHOUSE_WRITE_USER?: string;
  CLICKHOUSE_WRITE_PASSWORD?: string;
  CHAIN_HUB_DO: DurableObjectNamespace; // per-network live-chain SSE/WS hub (one DO id per network)
  // Optional reject-alerting (ADR-0025 #89): when both are set, the cron posts new deep-validator
  // rejects to Telegram. Set via `wrangler secret put TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID`.
  TELEGRAM_BOT_TOKEN?: string;
  TELEGRAM_CHAT_ID?: string;
  // The cron window (minutes) to scan for new rejects; should be ≥ the cron interval. Default 6.
  ALERT_WINDOW_MINUTES?: string;
  // The ingest→hub PUSH bearer (ADR-0026 §B-v3, #20): the fleet secret `sentry-ingest` presents on
  // `POST /v1/stream/ingest`. UNSET ⇒ the push endpoint is closed (every push → 401). A secret, set
  // via `wrangler secret put STREAM_INGEST_TOKEN` — never a [vars] entry.
  STREAM_INGEST_TOKEN?: string;
  // Public deploy evidence metadata. These are optional so local/dev workers still start; production
  // deploys should set at least WORKER_VERSION and preferably WORKER_GIT_SHA/WORKER_DEPLOYED_AT.
  WORKER_VERSION?: string;
  WORKER_GIT_SHA?: string;
  WORKER_DEPLOYED_AT?: string;
  WORKER_BUILD_ID?: string;
  // Optional comma-separated browser origins that may call the public read-only MCP endpoint.
  MCP_ALLOWED_ORIGINS?: string;
}

export default {
  async fetch(req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(req.url);
    if (url.pathname === "/mcp") return handleMcp(req, env, ctx);
    if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
    // The ingest→hub PUSH (ADR-0026 §B-v3, #20): `sentry-ingest` POSTs a freshly-seen block header
    // here in parallel with its ClickHouse write, giving the hub sub-second, poll-free liveness. This
    // is the ONLY write path on the public API — bearer-gated (constant-time; closed when the secret
    // is unset) and routed to the per-network ChainHubDO. Handled BEFORE the GET-only gate below.
    if (
      req.method === "POST" &&
      (url.pathname === "/v1/stream/ingest" || url.pathname === "/v1/stream/pending-order")
    ) {
      if (!authMatches(req.headers.get("Authorization"), env.STREAM_INGEST_TOKEN)) {
        return json({ error: "unauthorized" }, 401);
      }
      let network: string;
      try {
        network = validateNetwork(url.searchParams.get("network") ?? "preview");
      } catch {
        return json({ error: "bad network" }, 400);
      }
      if (url.pathname === "/v1/stream/pending-order") {
        let candidate: unknown;
        try {
          const body = (await req.clone().json()) as { order?: unknown } | unknown;
          candidate = (body as { order?: unknown }).order ?? body;
        } catch {
          return json({ error: "bad body" }, 400);
        }
        if (!isPendingOrderEvent(candidate)) return json({ error: "bad pending order" }, 400);
        if (candidate.network !== network) return json({ error: "wrong network" }, 400);
      }
      const stub = env.CHAIN_HUB_DO.get(env.CHAIN_HUB_DO.idFromName(network));
      return stub.fetch(req);
    }
    if (req.method !== "GET") return json({ error: "method not allowed" }, 405);
    // The SSE stream is long-lived and per-network-stateful — never edge-cached; route it straight to
    // the per-network ChainHubDO (ADR-0026). Validate the network before it becomes a DO id.
    if (url.pathname === "/v1/stream") {
      let network: string;
      try {
        network = validateNetwork(url.searchParams.get("network") ?? "preview");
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
    const resp = await handleRest(req, env);
    if (resp.status === 200) ctx.waitUntil(cache.put(req, resp.clone()));
    return resp;
  },

  // Reject alerting (ADR-0025 #89): on each cron tick, post the deep-validator rejects from the last
  // window to Telegram. A reject is a would-be-invalid tx a peer pushed — the marquee finding. The
  // window slightly exceeds the cron interval so nothing is missed; a rare duplicate is acceptable
  // for an alert (a content-addressed dedupe would need KV state — deferred).
  async scheduled(_event: ScheduledEvent, env: Env, _ctx: ExecutionContext): Promise<void> {
    // Build our own known-script registry from recent block bodies (#73) — best-effort, independent of
    // alerting. Runs every cron tick; ReplacingMergeTree dedupes hashes re-observed across ticks.
    try {
      await populateScriptRegistry(env);
    } catch {
      /* registry population is best-effort — never fail the cron on it */
    }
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

/** Populate the known-script registry (#73): per network, take the most-recent distinct block hashes,
 * fetch each body from the coordinator (R2, edge-cached), decode every tx's witness scripts, and upsert
 * the distinct (network, hash, type) into sentry.script_registry. Bounded per tick; ReplacingMergeTree
 * dedupes across ticks. Best-effort — a missing body / undecodable block / write failure is skipped. */
async function populateScriptRegistry(env: Env): Promise<void> {
  if (!env.CLICKHOUSE_WRITE_USER || !env.CLICKHOUSE_WRITE_PASSWORD) return; // writer not configured
  const writeEnv = {
    CLICKHOUSE_URL: env.CLICKHOUSE_URL,
    CLICKHOUSE_WRITE_USER: env.CLICKHOUSE_WRITE_USER,
    CLICKHOUSE_WRITE_PASSWORD: env.CLICKHOUSE_WRITE_PASSWORD,
  };
  const seen = new Map<string, { network: string; hash: string; type: string }>(); // dedupe within the tick
  for (const network of ["preview", "preprod", "mainnet"]) {
    let rows: Array<{ h: string }>;
    try {
      rows = (await query(
        env,
        `SELECT JSONExtractString(payload, 'block_hash') AS h, max(observed_at) AS t
         FROM sentry.events
         WHERE event_kind = 'block_header_seen' AND network = '${network}'
           AND observed_at > now() - INTERVAL 30 MINUTE
         GROUP BY h ORDER BY t DESC LIMIT 6`,
      )) as Array<{ h: string }>;
    } catch {
      continue; // skip a network whose query fails
    }
    for (const { h } of rows) {
      if (!/^[0-9a-f]{64}$/.test(h)) continue;
      let bytes: Uint8Array;
      try {
        const body = await fetch(`${COORDINATOR_URL}/v1/bodies/${network}/block/${h}`);
        if (!body.ok) continue;
        bytes = new Uint8Array(await body.arrayBuffer());
      } catch {
        continue;
      }
      let txCount: number;
      try {
        txCount = decodeBlockContents(bytes).txCount;
      } catch {
        continue; // non-Conway era / undecodable
      }
      for (let i = 0; i < txCount; i++) {
        try {
          for (const s of decodeTxDetail(bytes, i).scripts) {
            seen.set(`${network}:${s.hash}`, { network, hash: s.hash, type: s.type });
          }
        } catch {
          /* skip an undecodable tx */
        }
      }
    }
  }
  if (seen.size === 0) return;
  const values = [...seen.values()]
    .map((s) => `('${s.network}','${s.hash}','${s.type}',now())`)
    .join(",");
  await insert(
    writeEnv,
    `INSERT INTO sentry.script_registry (network, script_hash, script_type, last_seen) VALUES ${values}`,
  );
}
