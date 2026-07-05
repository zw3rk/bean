// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { WebStandardStreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/webStandardStreamableHttp.js";
import type { CallToolResult } from "@modelcontextprotocol/sdk/types.js";
import { z } from "zod";
import { DEX_COVERAGE, handleRest, statusPayload, type RestEnv } from "./rest.ts";
import { KALXAS_ORIGINS } from "./cors.ts";

export interface McpEnv extends RestEnv {
  MCP_ALLOWED_ORIGINS?: string;
}

const TOOL_NAMES = [
  "kalxas_status",
  "kalxas_api_get",
  "kalxas_network_overview",
  "kalxas_chain_window",
  "kalxas_fork_intelligence",
  "kalxas_tx_validation",
  "kalxas_mempool",
  "kalxas_block_contents",
  "kalxas_tx_lookup",
  "kalxas_tx_detail",
  "kalxas_dex_coverage",
  "kalxas_dex_pools",
  "kalxas_dex_pairs",
  "kalxas_dex_volume",
  "kalxas_dex_trades",
  "kalxas_dex_ohlc",
  "kalxas_dex_orderbook_fills",
  "kalxas_cnt_tokens",
  "kalxas_cnt_token",
  "kalxas_scripts",
] as const;

const RESOURCE_URIS = [
  "kalxas://api/catalog",
  "kalxas://api/read-only-boundary",
  "kalxas://api/koios-parity-summary",
  "kalxas://api/current-status",
] as const;

const PROMPT_NAMES = [
  "investigate_tx",
  "analyze_dex_pair",
  "summarize_network_health",
  "explain_validator_rejects",
] as const;

const NETWORK = z.string().regex(/^[a-z0-9_-]{1,32}$/);
const HASH_64 = z.string().regex(/^[0-9a-f]{64}$/);
const POLICY_56 = z.string().regex(/^[0-9a-f]{56}$/);
const ASSET_NAME = z.string().regex(/^[0-9a-f]*$/);
const PAIR = z.string().regex(/^[0-9a-f.|]+$/);
const DEX = z.string().regex(/^[A-Z0-9_:-]{1,64}$/);
const LIMIT = z.coerce.number().int().min(1).max(500).optional();
const CHAIN_WINDOW_MINUTES = z.coerce.number().int().min(1).max(360).optional();
const OHLC_INTERVAL = z.coerce.number().int().min(1).max(432000).optional();
const TX_INDEX = z.coerce.number().int().min(0).max(100000);

const READ_ONLY_ANNOTATIONS = {
  readOnlyHint: true,
  destructiveHint: false,
  idempotentHint: true,
  openWorldHint: true,
};

const EXACT_REST_GET_PATHS = new Set([
  "/v1/health",
  "/v1/status",
  "/v1/networks",
  "/v1/sensors",
  "/v1/pools",
  "/v1/scripts",
  "/v1/validation",
  "/v1/tx-validation",
  "/v1/fork-tree",
  "/v1/chain",
  "/v1/propagation",
  "/v1/double-spends",
  "/v1/mempool",
  "/v1/dex/coverage",
  "/v1/dex/pools",
  "/v1/dex/pairs",
  "/v1/dex/volume",
  "/v1/dex/trades",
  "/v1/dex/orderbook/fills",
  "/v1/dex/ohlc",
  "/v1/cnt/tokens",
  "/v1/cnt/token",
  "/v1/forks",
  "/v1/diffusion",
  "/v1/block-contents",
  "/v1/tx-detail",
]);

// KALXAS_ORIGINS is the shared first-party allowlist (src/cors.ts) — the same set the write routes scope
// to, so the MCP endpoint and the write routes can never drift on which origins are trusted.
let useSdkFallback = false;

export function createKalxasMcpServer(env: McpEnv): McpServer {
  const server = new McpServer({
    name: "kalxas-public-readonly",
    version: "0.1.0",
  });

  server.registerTool(
    "kalxas_status",
    {
      title: "Kalxas Status",
      description: "Return Kalxas public API deploy metadata and read-only DEX support status.",
      annotations: READ_ONLY_ANNOTATIONS,
    },
    async () => toolResult(statusPayload(env)),
  );

  server.registerTool(
    "kalxas_api_get",
    {
      title: "Kalxas API GET",
      description: "Call an allowlisted read-only Kalxas GET /v1 route. Streaming and write paths are excluded.",
      inputSchema: {
        path: z.string().min(1),
        query: z.record(z.string(), z.union([z.string(), z.number(), z.boolean()])).optional(),
      },
      annotations: READ_ONLY_ANNOTATIONS,
    },
    async ({ path, query }) => toolResult(await restJson(env, buildApiGetPath(path, query))),
  );

  endpointTool(server, env, "kalxas_network_overview", "Return per-network event and sensor counts.", {}, () => {
    return "/v1/networks";
  });

  endpointTool(
    server,
    env,
    "kalxas_chain_window",
    "Return the validated live chain window for one network.",
    { network: NETWORK.default("preview"), minutes: CHAIN_WINDOW_MINUTES },
    ({ network, minutes }) => pathWithQuery("/v1/chain", { network, minutes }),
  );

  server.registerTool(
    "kalxas_fork_intelligence",
    {
      title: "Kalxas Fork Intelligence",
      description: "Return recent fork feed, fork tree, and double-spend classification for a network scope.",
      inputSchema: { network: NETWORK.optional() },
      annotations: READ_ONLY_ANNOTATIONS,
    },
    async ({ network }) => {
      const query = { network };
      const [forks, forkTree, doubleSpends] = await Promise.all([
        restJson(env, pathWithQuery("/v1/forks", query)),
        restJson(env, pathWithQuery("/v1/fork-tree", query)),
        restJson(env, pathWithQuery("/v1/double-spends", query)),
      ]);
      return toolResult({ forks, forkTree, doubleSpends });
    },
  );

  endpointTool(
    server,
    env,
    "kalxas_tx_validation",
    "Return deep dry-run validator summaries and recent rejects.",
    { network: NETWORK.optional() },
    ({ network }) => pathWithQuery("/v1/tx-validation", { network }),
  );

  endpointTool(
    server,
    env,
    "kalxas_mempool",
    "Return recently observed unconfirmed transactions from the capture fleet.",
    { network: NETWORK.optional() },
    ({ network }) => pathWithQuery("/v1/mempool", { network }),
  );

  endpointTool(
    server,
    env,
    "kalxas_block_contents",
    "Decode a captured block body by network and block hash.",
    { network: NETWORK, hash: HASH_64 },
    ({ network, hash }) => pathWithQuery("/v1/block-contents", { network, hash }),
  );

  endpointTool(
    server,
    env,
    "kalxas_tx_lookup",
    "Look up captured block placements for a transaction id.",
    { tx_id: HASH_64 },
    ({ tx_id }) => `/v1/tx/${tx_id}`,
  );

  endpointTool(
    server,
    env,
    "kalxas_tx_detail",
    "Decode one transaction from a captured block body.",
    { network: NETWORK, hash: HASH_64, tx: TX_INDEX },
    ({ network, hash, tx }) => pathWithQuery("/v1/tx-detail", { network, hash, tx }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_coverage",
    "Return implemented DEX decoders and public row coverage.",
    { network: NETWORK.optional() },
    ({ network }) => pathWithQuery("/v1/dex/coverage", { network }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_pools",
    "Return latest public DEX pool states.",
    { network: NETWORK.optional(), dex: DEX.optional() },
    ({ network, dex }) => pathWithQuery("/v1/dex/pools", { network, dex }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_pairs",
    "Return latest public DEX pairs aggregated from pool state.",
    { network: NETWORK.optional(), dex: DEX.optional() },
    ({ network, dex }) => pathWithQuery("/v1/dex/pairs", { network, dex }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_volume",
    "Return seven-day DEX ADA volume by pair.",
    { network: NETWORK.optional(), dex: DEX.optional() },
    ({ network, dex }) => pathWithQuery("/v1/dex/volume", { network, dex }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_trades",
    "Return recent DEX swaps for one pair.",
    { pair: PAIR, network: NETWORK.optional(), dex: DEX.optional(), limit: LIMIT },
    ({ pair, network, dex, limit }) => pathWithQuery("/v1/dex/trades", { pair, network, dex, limit }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_ohlc",
    "Return DEX OHLC candles for one pair.",
    { pair: PAIR, network: NETWORK.optional(), interval: OHLC_INTERVAL },
    ({ pair, network, interval }) => pathWithQuery("/v1/dex/ohlc", { pair, network, interval }),
  );

  endpointTool(
    server,
    env,
    "kalxas_dex_orderbook_fills",
    "Return recent order-book fills, separate from AMM swaps.",
    { pair: PAIR.optional(), network: NETWORK.optional(), dex: DEX.optional(), limit: LIMIT },
    ({ pair, network, dex, limit }) => pathWithQuery("/v1/dex/orderbook/fills", { pair, network, dex, limit }),
  );

  endpointTool(
    server,
    env,
    "kalxas_cnt_tokens",
    "Return the public CNT token leaderboard.",
    { network: NETWORK.optional() },
    ({ network }) => pathWithQuery("/v1/cnt/tokens", { network }),
  );

  endpointTool(
    server,
    env,
    "kalxas_cnt_token",
    "Return one CNT token registry row by policy id and hex asset name.",
    { policy: POLICY_56, name: ASSET_NAME, network: NETWORK.optional() },
    ({ policy, name, network }) => pathWithQuery("/v1/cnt/token", { policy, name, network }),
  );

  endpointTool(
    server,
    env,
    "kalxas_scripts",
    "Return observed on-chain script hashes and curated labels.",
    { network: NETWORK.optional() },
    ({ network }) => pathWithQuery("/v1/scripts", { network }),
  );

  registerResources(server, env);
  registerPrompts(server);
  return server;
}

export async function handleMcp(request: Request, env: McpEnv, ctx: ExecutionContext): Promise<Response> {
  const origin = allowedCorsOrigin(request, env);
  if (origin === null) {
    return new Response(JSON.stringify({ error: "origin not allowed" }), {
      status: 403,
      headers: { "content-type": "application/json" },
    });
  }
  const server = createKalxasMcpServer(env);
  const options = mcpHandlerOptions(origin);
  if (useSdkFallback) return handleMcpWithSdkTransport(server, request, options);
  try {
    const { createMcpHandler } = await import("agents/mcp");
    return createMcpHandler(server, options)(request, env, ctx);
  } catch (error) {
    if (!isNodeCloudflareImportError(error)) throw error;
    useSdkFallback = true;
    return handleMcpWithSdkTransport(server, request, options);
  }
}

function mcpHandlerOptions(origin: string) {
  return {
    route: "/mcp",
    enableJsonResponse: true,
    corsOptions: {
      origin,
      methods: "GET, POST, DELETE, OPTIONS",
      headers: "Content-Type, Accept, Authorization, mcp-session-id, MCP-Protocol-Version, Last-Event-ID",
      exposeHeaders: "mcp-session-id",
      maxAge: 86400,
    },
  };
}

async function handleMcpWithSdkTransport(
  server: McpServer,
  request: Request,
  options: ReturnType<typeof mcpHandlerOptions>,
): Promise<Response> {
  const url = new URL(request.url);
  if (url.pathname !== options.route) return new Response("Not Found", { status: 404 });
  const transport = new WebStandardStreamableHTTPServerTransport({ enableJsonResponse: options.enableJsonResponse });
  if (request.method === "OPTIONS") {
    return new Response(null, { headers: corsHeaders(options.corsOptions, true) });
  }
  await server.connect(transport);
  const response = await transport.handleRequest(request);
  return withCors(response, options.corsOptions);
}

function corsHeaders(cors: ReturnType<typeof mcpHandlerOptions>["corsOptions"], preflight: boolean): Headers {
  const headers = new Headers();
  headers.set("Access-Control-Allow-Origin", cors.origin);
  if (preflight) {
    headers.set("Access-Control-Allow-Methods", cors.methods);
    headers.set("Access-Control-Allow-Headers", cors.headers);
    headers.set("Access-Control-Max-Age", String(cors.maxAge));
  } else {
    headers.set("Access-Control-Expose-Headers", cors.exposeHeaders);
  }
  return headers;
}

function withCors(response: Response, cors: ReturnType<typeof mcpHandlerOptions>["corsOptions"]): Response {
  const headers = new Headers(response.headers);
  for (const [key, value] of corsHeaders(cors, false)) headers.set(key, value);
  return new Response(response.body, { status: response.status, statusText: response.statusText, headers });
}

function isNodeCloudflareImportError(error: unknown): boolean {
  return String(error instanceof Error ? error.message : error).includes("Received protocol 'cloudflare:'");
}

function endpointTool(
  server: McpServer,
  env: McpEnv,
  name: (typeof TOOL_NAMES)[number],
  description: string,
  inputSchema: Record<string, z.ZodType>,
  path: (args: Record<string, unknown>) => string,
): void {
  server.registerTool(
    name,
    {
      title: titleFromName(name),
      description,
      inputSchema,
      annotations: READ_ONLY_ANNOTATIONS,
    },
    async (args) => toolResult(await restJson(env, path(args as Record<string, unknown>))),
  );
}

async function restJson(env: McpEnv, path: string): Promise<unknown> {
  const response = await handleRest(new Request(`https://sentry.kalxas.com${path}`, { method: "GET" }), env);
  const text = await response.text();
  const body = text.length > 0 ? JSON.parse(text) : null;
  if (!response.ok) {
    throw new Error(`GET ${path} rejected with ${response.status}: ${compactJson(body)}`);
  }
  return body;
}

function toolResult(data: unknown): CallToolResult {
  return {
    structuredContent: { data },
    content: [{ type: "text", text: compactJson(data) }],
  };
}

function compactJson(value: unknown): string {
  return JSON.stringify(value);
}

function pathWithQuery(path: string, params: Record<string, unknown>): string {
  const q = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") continue;
    q.set(key, String(value));
  }
  const suffix = q.toString();
  return suffix ? `${path}?${suffix}` : path;
}

function buildApiGetPath(path: string, query?: Record<string, string | number | boolean>): string {
  const url = new URL(path, "https://sentry.kalxas.com");
  if (url.origin !== "https://sentry.kalxas.com") throw new Error("path must be a relative /v1 route");
  if (query) {
    for (const [key, value] of Object.entries(query)) url.searchParams.set(key, String(value));
  }
  if (!isAllowedRestGetPath(url.pathname)) throw new Error(`disallowed read-only route: ${url.pathname}`);
  return `${url.pathname}${url.search}`;
}

function isAllowedRestGetPath(path: string): boolean {
  if (path === "/v1/stream" || path.startsWith("/v1/stream/")) return false;
  if (EXACT_REST_GET_PATHS.has(path)) return true;
  if (/^\/v1\/blocks\/[0-9a-f]{64}$/.test(path)) return true;
  if (/^\/v1\/tx\/[0-9a-f]{64}$/.test(path)) return true;
  return false;
}

function registerResources(server: McpServer, env: McpEnv): void {
  server.registerResource(
    "kalxas_api_catalog",
    "kalxas://api/catalog",
    {
      title: "Kalxas API Catalog",
      description: "Read-only MCP tool, resource, prompt, and REST route catalog.",
      mimeType: "application/json",
    },
    async (uri) =>
      resourceJson(uri, {
        service: "Kalxas public read-only MCP",
        tools: TOOL_NAMES,
        resources: RESOURCE_URIS,
        prompts: PROMPT_NAMES,
        rest_get_paths: [...EXACT_REST_GET_PATHS],
        templated_rest_get_paths: ["/v1/blocks/{blockHash}", "/v1/tx/{txId}"],
      }),
  );

  server.registerResource(
    "kalxas_read_only_boundary",
    "kalxas://api/read-only-boundary",
    {
      title: "Kalxas Read-only Boundary",
      description: "Public MCP v1 boundary and explicitly excluded write paths.",
      mimeType: "application/json",
    },
    async (uri) =>
      resourceJson(uri, {
        public: true,
        read_only: true,
        excluded: [
          "transaction submission",
          "transaction evaluation",
          "raw SQL",
          "GET /v1/stream",
          "POST /v1/stream/ingest",
          "POST /v1/stream/pending-order",
          "coordinator write paths",
        ],
      }),
  );

  server.registerResource(
    "kalxas_koios_parity_summary",
    "kalxas://api/koios-parity-summary",
    {
      title: "Kalxas Koios Parity Summary",
      description: "Summary of the current public API parity stance.",
      mimeType: "application/json",
    },
    async (uri) =>
      resourceJson(uri, {
        summary:
          "The Worker exposes the current Kalxas intelligence surface and documented Koios parity routes that are backed by sentry ClickHouse or captured block bodies. Ledger-state and write-oriented Koios surfaces remain out of this public read-only MCP boundary.",
        public_dex_rows: DEX_COVERAGE.public_row_dexes,
        out_of_scope_examples: ["submittx", "ogmios proxying", "account rewards", "epoch ledger state"],
      }),
  );

  server.registerResource(
    "kalxas_current_status",
    "kalxas://api/current-status",
    {
      title: "Kalxas Current Status",
      description: "Current public deploy and DEX coverage metadata.",
      mimeType: "application/json",
    },
    async (uri) => resourceJson(uri, statusPayload(env)),
  );
}

function resourceJson(uri: URL, data: unknown) {
  return {
    contents: [
      {
        uri: uri.href,
        mimeType: "application/json",
        text: compactJson(data),
      },
    ],
  };
}

function registerPrompts(server: McpServer): void {
  server.registerPrompt(
    "investigate_tx",
    {
      description: "Investigate where a transaction appeared and whether validator rejects reference it.",
      argsSchema: { tx_id: HASH_64, network: NETWORK.optional() },
    },
    ({ tx_id, network }) => promptText(`Investigate Kalxas transaction ${tx_id}${network ? ` on ${network}` : ""}. Use kalxas_tx_lookup first, then kalxas_tx_validation if reject context is needed.`),
  );

  server.registerPrompt(
    "analyze_dex_pair",
    {
      description: "Analyze recent DEX activity and liquidity for a pair.",
      argsSchema: { pair: PAIR, network: NETWORK.optional(), dex: DEX.optional() },
    },
    ({ pair, network, dex }) =>
      promptText(
        `Analyze Kalxas DEX pair ${pair}${network ? ` on ${network}` : ""}${dex ? ` for ${dex}` : ""}. Use coverage, pools or pairs, volume, trades, OHLC, and order-book fills as applicable.`,
      ),
  );

  server.registerPrompt(
    "summarize_network_health",
    {
      description: "Summarize chain, fork, diffusion, mempool, and validation health for a network.",
      argsSchema: { network: NETWORK.default("preview") },
    },
    ({ network }) =>
      promptText(
        `Summarize Kalxas network health for ${network}. Use network overview, chain window, fork intelligence, mempool, and tx validation before drawing conclusions.`,
      ),
  );

  server.registerPrompt(
    "explain_validator_rejects",
    {
      description: "Explain recent deep-validator rejects in terms a protocol engineer can act on.",
      argsSchema: { network: NETWORK.optional() },
    },
    ({ network }) =>
      promptText(
        `Explain recent Kalxas deep-validator rejects${network ? ` on ${network}` : ""}. Separate genuine settled rejects from unresolved-input or volatile noise, and cite tx ids returned by the tool output.`,
      ),
  );
}

function promptText(text: string) {
  return {
    messages: [
      {
        role: "user" as const,
        content: { type: "text" as const, text },
      },
    ],
  };
}

function titleFromName(name: string): string {
  return name
    .replace(/^kalxas_/, "")
    .split("_")
    .map((part) => part.slice(0, 1).toUpperCase() + part.slice(1))
    .join(" ");
}

function allowedCorsOrigin(request: Request, env: McpEnv): string | null {
  const origin = request.headers.get("Origin");
  if (!origin) return "*";
  if (isAllowedOrigin(origin, request.url, env)) return origin;
  return null;
}

function isAllowedOrigin(origin: string, requestUrl: string, env: McpEnv): boolean {
  if (KALXAS_ORIGINS.has(origin)) return true;
  const requestOrigin = new URL(requestUrl).origin;
  if (origin === requestOrigin && KALXAS_ORIGINS.has(requestOrigin)) return true;
  if (isLocalInspectorOrigin(origin)) return true;
  return configuredAllowedOrigins(env).has(origin);
}

function isLocalInspectorOrigin(origin: string): boolean {
  try {
    const url = new URL(origin);
    return (
      (url.protocol === "http:" || url.protocol === "https:") &&
      ["localhost", "127.0.0.1", "::1", "[::1]"].includes(url.hostname)
    );
  } catch {
    return false;
  }
}

function configuredAllowedOrigins(env: McpEnv): Set<string> {
  return new Set(
    (env.MCP_ALLOWED_ORIGINS ?? "")
      .split(",")
      .map((origin) => origin.trim())
      .filter((origin) => origin.length > 0),
  );
}
