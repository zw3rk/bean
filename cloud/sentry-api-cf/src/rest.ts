// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { chainBlocksSql, chainForksSql, clampMinutes, settleDepthSql, validateNetwork } from "./chain-sql.ts";
import type { ChainBlockRow, ChainResponse, ForkBranchRow } from "./chain-types.ts";
import { query } from "./clickhouse.ts";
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
  validateWindowDays,
  validationSql,
} from "./panels.ts";
import { decodeBlockContents, decodeTxDetail } from "./block-contents.ts";
import { fetchWithTimeout } from "./http.ts";

/** Where raw block/tx bodies live (R2-backed, public + immutable): GET /v1/bodies/<net>/block/<hash>. */
export const COORDINATOR_URL = "https://coordinator.kalxas.com";

export const DEX_COVERAGE = Object.freeze({
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  current_production_rows:
    "Public DEX rows currently come from the public_row_dexes set after operator-run export and ClickHouse backfill evidence passes. MuesliSwap, GeniusYield, Splash/Spectrum, and VyFinance require real-vector/source-inference evidence before public rollout is accepted.",
  next_decoders: ["MUESLISWAP", "GENIUSYIELD", "SPLASH_SPECTRUM", "VYFINANCE", "DANOGO_BOND_DEX"],
});

const CNT_TOKEN_QUERY_TIMEOUT_MS = 28000;
const PUBLIC_LIST_DEFAULT_LIMIT = 25;
const PUBLIC_LIST_MAX_LIMIT = 100;
const SERVICE_NAME = "bean-sentry-api";
const APP_VERSION = "0.1.0";

export interface RestEnv {
  CLICKHOUSE_URL: string;
  CLICKHOUSE_USER: string;
  CLICKHOUSE_PASSWORD: string;
  WORKER_VERSION?: string;
  WORKER_GIT_SHA?: string;
  WORKER_DEPLOYED_AT?: string;
  WORKER_BUILD_ID?: string;
}

export const CORS: Record<string, string> = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, POST, OPTIONS",
  "access-control-allow-headers": "authorization, content-type",
};

function dexFilter(url: URL): string | undefined {
  const raw = url.searchParams.get("dex");
  return raw == null || raw === "" ? undefined : validateDex(raw);
}

function validateBodyNetwork(network: string): string {
  if (!/^[a-z0-9_]{1,32}$/.test(network)) {
    throw new Error(`invalid body network: ${JSON.stringify(network)}`);
  }
  return network;
}

function parseLimit(url: URL, fallback: number, max: number): number {
  const raw = parseInt(url.searchParams.get("limit") ?? String(fallback), 10);
  return Math.max(1, Math.min(max, Number.isFinite(raw) ? raw : fallback));
}

export async function handleRest(req: Request, env: RestEnv): Promise<Response> {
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
      const limit = parseLimit(url, PUBLIC_LIST_DEFAULT_LIMIT, PUBLIC_LIST_MAX_LIMIT);
      if (p === "/v1/dex/pools") return json(enrichDexRows(await query(env, dexPoolsSql(net, dex, limit))));
      if (p === "/v1/dex/pairs") return json(enrichDexRows(await query(env, dexPairsSql(net, dex, limit))));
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
      // `window` scopes the OHLC to recent history (default 90 days, max 365). Validated via
      // validateWindowDays (positive integer ≤ 365) before it reaches SQL — no string interpolation
      // of unvalidated user input (C3 requirement).
      let windowDays: number;
      try {
        const rawWindow = url.searchParams.get("window");
        const parsedWindow = rawWindow == null ? 90 : parseInt(rawWindow, 10);
        windowDays = validateWindowDays(Number.isFinite(parsedWindow) ? parsedWindow : 90);
      } catch {
        return json({ error: "bad window (must be integer 1–365)" }, 400);
      }
      return json(await query(env, dexOhlcSql(pair, interval, net, windowDays)));
    }
    if (p === "/v1/cnt/tokens") {
      const limit = parseLimit(url, PUBLIC_LIST_DEFAULT_LIMIT, PUBLIC_LIST_MAX_LIMIT);
      return json(enrichCntRows(await query(env, cntTokensSql(net, limit), CNT_TOKEN_QUERY_TIMEOUT_MS)));
    }
    if (p === "/v1/cnt/token") {
      const policy = (url.searchParams.get("policy") ?? "").toLowerCase();
      const name = (url.searchParams.get("name") ?? "").toLowerCase();
      if (!/^[0-9a-f]{56}$/.test(policy) || !/^[0-9a-f]*$/.test(name)) {
        return json({ error: "bad asset" }, 400);
      }
      return json(enrichCntRows(await query(env, cntTokenSql(policy, name, net), CNT_TOKEN_QUERY_TIMEOUT_MS)));
    }

    // forksSql now requires a network — without it the PK is unused → full scan (C3).
    if (p === "/v1/forks") {
      if (!net) return json({ error: "network required" }, 400);
      return json(await query(env, forksSql(net)));
    }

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
      // Bounded coordinator fetch (M-5): a hung R2/edge must not hang the request — abort → explicit 504.
      let body: Response;
      try {
        body = await fetchWithTimeout(`${COORDINATOR_URL}/v1/bodies/${network}/block/${hash}`);
      } catch {
        return json({ error: "coordinator timeout" }, 504);
      }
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
      // Bounded coordinator fetch (M-5): abort a hung upstream → explicit 504 rather than hanging.
      let body: Response;
      try {
        body = await fetchWithTimeout(`${COORDINATOR_URL}/v1/bodies/${network}/block/${hash}`);
      } catch {
        return json({ error: "coordinator timeout" }, 504);
      }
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
    // M-4: NEVER echo the raw error to unauthenticated clients — a ClickHouse failure embeds
    // schema/table/query fragments (`sentry.…`, the SQL text) that map our internals. Return a generic
    // body + an opaque request id; log the real detail privately under the same id for correlation.
    const rid = requestId();
    console.error(`sentry-api internal error [${rid}]:`, e instanceof Error ? (e.stack ?? e.message) : e);
    return json({ error: "internal error", request_id: rid }, 502);
  }
}

/** A short random correlation id (8 hex) shared between the sanitized public error body and the private
 *  console.error log — so an operator can tie a client-reported 502 back to the real detail in CF logs. */
function requestId(): string {
  const b = new Uint8Array(4);
  crypto.getRandomValues(b);
  return Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
}

function envText(value: string | undefined): string | null {
  const text = (value ?? "").trim();
  return text.length === 0 ? null : text;
}

export function statusPayload(env: RestEnv): Record<string, unknown> {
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

export function json(o: unknown, status = 200): Response {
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

async function queryOrderbookFills(env: RestEnv, sql: string): Promise<unknown> {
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
