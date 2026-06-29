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

import { chainBlocksSql, chainForksSql, clampMinutes, settleDepthSql, validateNetwork } from "./chain-sql.ts";
import type { ChainBlockRow, ChainResponse, ForkBranchRow } from "./chain-types.ts";
import { query, insert } from "./clickhouse.ts";
import { enrichCntRows, enrichDexRows } from "./asset-label.ts";
import {
  cntTokenSql,
  cntTokensSql,
  dexOhlcSql,
  dexOrderbookFillsSql,
  dexPairsSql,
  dexPoolsSql,
  dexTradesSql,
  dexVolumeSql,
  diffusionSql,
  doubleSpendsSql,
  forksSql,
  forkTreeSql,
  mempoolRows,
  networksSql,
  poolsSql,
  propagationRecentSql,
  propagationSensorsSql,
  scriptsSql,
  sensorsSql,
  txValidationRejectsSql,
  txValidationSummarySql,
  validateDex,
  validationSql,
} from "./panels.ts";

// The Durable Object class must be exported from the Worker entrypoint for its binding (ADR-0026 —
// the per-network live-chain streaming hub).
export { ChainHubDO } from "./chain-hub-do.ts";
import { authMatches, isPendingOrderEvent } from "./chain-hub-do.ts";
import { decodeBlockContents, decodeTxDetail } from "./block-contents.ts";

/** Where raw block/tx bodies live (R2-backed, public + immutable): GET /v1/bodies/<net>/block/<hash>. */
const COORDINATOR_URL = "https://coordinator.kalxas.com";
const DEX_COVERAGE = Object.freeze({
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
  current_production_rows:
    "Public DEX rows currently come from the public_row_dexes set after operator-run export and ClickHouse backfill evidence passes. WingRiders V2 is implemented locally but requires explicit per-DEX evidence before public rollout is accepted.",
  next_decoders: ["MUESLISWAP", "GENIUSYIELD", "SPLASH_SPECTRUM", "VYFINANCE"],
});

const CNT_TOKEN_QUERY_TIMEOUT_MS = 28000;
const SERVICE_NAME = "bean-sentry-api";
const APP_VERSION = "0.1.0";

function dexFilter(url: URL): string | undefined {
  const raw = url.searchParams.get("dex");
  return raw == null || raw === "" ? undefined : validateDex(raw);
}

export interface Env {
  CLICKHOUSE_URL: string;
  CLICKHOUSE_USER: string;
  CLICKHOUSE_PASSWORD: string;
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
}

const CORS: Record<string, string> = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, POST, OPTIONS",
  "access-control-allow-headers": "authorization, content-type",
};

function validateBodyNetwork(network: string): string {
  if (!/^[a-z0-9_]{1,32}$/.test(network)) {
    throw new Error(`invalid body network: ${JSON.stringify(network)}`);
  }
  return network;
}

export default {
  async fetch(req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
    // The ingest→hub PUSH (ADR-0026 §B-v3, #20): `sentry-ingest` POSTs a freshly-seen block header
    // here in parallel with its ClickHouse write, giving the hub sub-second, poll-free liveness. This
    // is the ONLY write path on the public API — bearer-gated (constant-time; closed when the secret
    // is unset) and routed to the per-network ChainHubDO. Handled BEFORE the GET-only gate below.
    const url = new URL(req.url);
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

async function handle(req: Request, env: Env): Promise<Response> {
  const url = new URL(req.url);
  const p = url.pathname;
  // Optional `?network=` scoping for the aggregate panels: read + validate ONCE, up-front, so a bad
  // tag is a clean 400 (not the generic 502 the outer catch would turn an injection-guard throw into).
  // Absent ⇒ `net` stays undefined and every builder is its old global aggregate (behaviour-identical).
  let net: string | undefined;
  const rawNet = url.searchParams.get("network");
  if (rawNet) {
    try {
      net = validateNetwork(rawNet);
    } catch {
      return json({ error: "bad network" }, 400);
    }
  }
  try {
      if (p === "/v1/health") return json({ status: "ok" });
      if (p === "/v1/status") return json(statusPayload(env));

      // The aggregate observatory panels are now backed by the pure builders in panels.ts (the single
      // source of truth shared with the streaming hub's `panels` event); these routes stay
      // behaviour-identical — same SQL, same JSON shape.
      if (p === "/v1/networks") return json(await query(env, networksSql()));

      if (p === "/v1/sensors") return json(await query(env, sensorsSql(net)));

      if (p === "/v1/pools") return json(await query(env, poolsSql(net)));

      // Our own known-script registry (#73): observed witness scripts + any curated label.
      if (p === "/v1/scripts") return json(await query(env, scriptsSql(net)));

      if (p === "/v1/validation") return json(await query(env, validationSql(net)));

      // The DEEP dry-run validator (ADR-0025): per-network accept/reject summary + the recent
      // rejects (a would-be-invalid tx a peer pushed — the marquee adversarial finding). FINAL
      // dedupes the ReplacingMergeTree by (network, tx_id, tip_hash); a reject is "at this tip".
      if (p === "/v1/tx-validation") {
        const [summary, rejects] = await Promise.all([
          query(env, txValidationSummarySql(net)),
          query(env, txValidationRejectsSql(net)),
        ]);
        return json({ summary, rejects });
      }

      if (p === "/v1/fork-tree") return json(await query(env, forkTreeSql(net)));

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
        // The two SQL halves live in panels.ts; the block_hash/t0 guard between them stays here.
        const recent = (await query(env, propagationRecentSql(net))) as Array<{
          block_hash: string;
          network: string;
          t0: string;
        }>;
        const r = recent[0];
        if (!r || !/^[0-9a-f]{64}$/.test(r.block_hash) || !/^\d+$/.test(r.t0)) {
          return json({ block_hash: null, network: null, sensors: [] });
        }
        const sensors = await query(env, propagationSensorsSql(r.block_hash, r.t0, net));
        // Scoped queries drop `any(network)` (see propagationRecentSql), so the head row may carry no
        // `network` — fall back to the request's `net` (mirrors fetchPanels' `r.network ?? network`).
        return json({ block_hash: r.block_hash, network: r.network ?? net ?? null, sensors });
      }

      if (p === "/v1/double-spends") return json(await query(env, doubleSpendsSql(net)));
      if (p === "/v1/mempool") return json(await mempoolRows(env, net));

      // DEX / CNT analytics (ADR-0028). Params validated here before they reach SQL.
      if (p === "/v1/dex/coverage") return json({ network: net ?? "all", ...DEX_COVERAGE });
      if (p === "/v1/dex/pools" || p === "/v1/dex/pairs" || p === "/v1/dex/volume") {
        let dex: string | undefined;
        try {
          dex = dexFilter(url);
        } catch {
          return json({ error: "bad dex" }, 400);
        }
        if (p === "/v1/dex/pools") return json(enrichDexRows(await query(env, dexPoolsSql(net, dex))));
        if (p === "/v1/dex/pairs") return json(enrichDexRows(await query(env, dexPairsSql(net, dex))));
        return json(enrichDexRows(await query(env, dexVolumeSql(net, dex))));
      }
      if (p === "/v1/dex/trades") {
        let dex: string | undefined;
        try {
          dex = dexFilter(url);
        } catch {
          return json({ error: "bad dex" }, 400);
        }
        const rawPair = url.searchParams.get("pair");
        const pair = rawPair == null ? undefined : rawPair.toLowerCase();
        if (pair !== undefined && !/^[0-9a-f.|]+$/.test(pair)) return json({ error: "bad pair" }, 400);
        const raw = parseInt(url.searchParams.get("limit") ?? "100", 10);
        const limit = Math.max(1, Math.min(500, Number.isFinite(raw) ? raw : 100));
        return json(enrichDexRows(await query(env, dexTradesSql(pair, limit, net, dex))));
      }
      if (p === "/v1/dex/orderbook/fills") {
        const rawPair = url.searchParams.get("pair");
        const pair = rawPair == null ? undefined : rawPair.toLowerCase();
        if (pair !== undefined && !/^[0-9a-f.|]+$/.test(pair)) {
          return json({ error: "bad pair" }, 400);
        }
        let dex: string | undefined;
        try {
          dex = dexFilter(url);
        } catch {
          return json({ error: "bad dex" }, 400);
        }
        const raw = parseInt(url.searchParams.get("limit") ?? "100", 10);
        const limit = Math.max(1, Math.min(500, Number.isFinite(raw) ? raw : 100));
        return json(enrichDexRows(await queryOrderbookFills(env, dexOrderbookFillsSql(limit, net, pair, dex))));
      }
      if (p === "/v1/dex/ohlc") {
        const pair = (url.searchParams.get("pair") ?? "").toLowerCase();
        if (!/^[0-9a-f.|]+$/.test(pair)) return json({ error: "bad pair" }, 400);
        const raw = parseInt(url.searchParams.get("interval") ?? "3600", 10);
        const interval = Math.max(1, Math.min(432000, Number.isFinite(raw) ? raw : 3600));
        return json(await query(env, dexOhlcSql(pair, interval, net)));
      }
      if (p === "/v1/cnt/tokens") {
        return json(enrichCntRows(await query(env, cntTokensSql(net), CNT_TOKEN_QUERY_TIMEOUT_MS)));
      }
      if (p === "/v1/cnt/token") {
        const policy = (url.searchParams.get("policy") ?? "").toLowerCase();
        const name = (url.searchParams.get("name") ?? "").toLowerCase();
        if (!/^[0-9a-f]{56}$/.test(policy) || !/^[0-9a-f]*$/.test(name)) {
          return json({ error: "bad asset" }, 400);
        }
        return json(enrichCntRows(await query(env, cntTokenSql(policy, name, net), CNT_TOKEN_QUERY_TIMEOUT_MS)));
      }

      if (p === "/v1/forks") return json(await query(env, forksSql(net)));

      if (p === "/v1/diffusion") return json(await query(env, diffusionSql(net)));

      // Look INSIDE a block: fetch its raw CBOR body from the coordinator (R2) and decode the era,
      // block_body_size (→ fullness), tx count, and per-tx in/out/fee. Block contents are immutable, so
      // the decoded JSON is cached hard at the edge. A body the fleet never captured → {available:false}.
      if (p === "/v1/block-contents") {
        let network: string;
        try {
          network = validateBodyNetwork(url.searchParams.get("network") ?? "");
        } catch {
          return json({ error: "bad network" }, 400);
        }
        const hash = (url.searchParams.get("hash") ?? "").toLowerCase();
        if (!/^[0-9a-f]{64}$/.test(hash)) return json({ error: "bad hash" }, 400);
        const body = await fetch(`${COORDINATOR_URL}/v1/bodies/${network}/block/${hash}`);
        if (body.status === 404) return json({ available: false });
        if (!body.ok) return json({ error: `coordinator ${body.status}` }, 502);
        const bytes = new Uint8Array(await body.arrayBuffer());
        try {
          const contents = decodeBlockContents(bytes);
          return new Response(
            JSON.stringify({ available: true, decoded: true, sizeBytes: bytes.length, ...contents }),
            {
              headers: {
                "content-type": "application/json",
                "access-control-allow-origin": "*",
                "cache-control": "public, max-age=86400, immutable",
              },
            },
          );
        } catch {
          // Stored but a shape we can't walk (a non-Conway era, say) — still report it exists + its size.
          return json({ available: true, decoded: false, sizeBytes: bytes.length });
        }
      }

      // Look INSIDE one transaction: the same cached body, decoded for ONE tx's deep detail (input refs,
      // output addr+value, redeemers) — fetched when the user expands a tx row in the block detail (#68).
      if (p === "/v1/tx-detail") {
        let network: string;
        try {
          network = validateBodyNetwork(url.searchParams.get("network") ?? "");
        } catch {
          return json({ error: "bad network" }, 400);
        }
        const hash = (url.searchParams.get("hash") ?? "").toLowerCase();
        if (!/^[0-9a-f]{64}$/.test(hash)) return json({ error: "bad hash" }, 400);
        const tx = Number(url.searchParams.get("tx") ?? "");
        if (!Number.isInteger(tx) || tx < 0 || tx > 100000) return json({ error: "bad tx" }, 400);
        const body = await fetch(`${COORDINATOR_URL}/v1/bodies/${network}/block/${hash}`);
        if (body.status === 404) return json({ available: false });
        if (!body.ok) return json({ error: `coordinator ${body.status}` }, 502);
        const bytes = new Uint8Array(await body.arrayBuffer());
        try {
          const detail = decodeTxDetail(bytes, tx);
          return new Response(JSON.stringify({ available: true, decoded: true, ...detail }), {
            headers: {
              "content-type": "application/json",
              "access-control-allow-origin": "*",
              "cache-control": "public, max-age=86400, immutable",
            },
          });
        } catch {
          return json({ available: true, decoded: false });
        }
      }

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

function envText(value: string | undefined): string | null {
  const text = (value ?? "").trim();
  return text.length === 0 ? null : text;
}

function statusPayload(env: Env): Record<string, unknown> {
  const workerVersion = envText(env.WORKER_VERSION) ?? APP_VERSION;
  return {
    status: "ok",
    service: SERVICE_NAME,
    app_version: APP_VERSION,
    worker_version: workerVersion,
    version_source: envText(env.WORKER_VERSION) ? "env" : "default",
    git_sha: envText(env.WORKER_GIT_SHA),
    deployed_at: envText(env.WORKER_DEPLOYED_AT),
    build_id: envText(env.WORKER_BUILD_ID),
    implemented_dexes: DEX_COVERAGE.implemented_dexes,
    public_row_dexes: DEX_COVERAGE.public_row_dexes,
  };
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

async function queryOrderbookFills(env: Env, sql: string): Promise<unknown> {
  try {
    return await query(env, sql);
  } catch (error) {
    if (isMissingOrderbookFillTable(error)) return [];
    throw error;
  }
}

function isMissingOrderbookFillTable(error: unknown): boolean {
  const message = String(error instanceof Error ? error.message : error);
  return (
    message.includes("sentry.dex_orderbook_fill") &&
    /UNKNOWN_TABLE|does not exist|doesn't exist|unknown table/i.test(message)
  );
}
