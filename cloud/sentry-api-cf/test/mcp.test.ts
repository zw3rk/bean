// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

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
];

const RESOURCE_URIS = [
  "kalxas://api/catalog",
  "kalxas://api/read-only-boundary",
  "kalxas://api/koios-parity-summary",
  "kalxas://api/current-status",
];

const PROMPT_NAMES = [
  "investigate_tx",
  "analyze_dex_pair",
  "summarize_network_health",
  "explain_validator_rejects",
];

function fakeEnv(extra: Record<string, unknown> = {}) {
  return {
    CLICKHOUSE_URL: "http://clickhouse.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "pw",
    STREAM_INGEST_TOKEN: "stream-token",
    CHAIN_HUB_DO: {
      idFromName(name: string) {
        return name;
      },
      get() {
        throw new Error("unexpected durable object access");
      },
    },
    ...extra,
  };
}

const ctx = { waitUntil() {} };
let nextId = 1;

async function mcpRequest(
  method: string,
  params?: Record<string, unknown>,
  options: { env?: Record<string, unknown>; origin?: string } = {},
) {
  const id = nextId++;
  const headers = new Headers({
    "content-type": "application/json",
    accept: "application/json, text/event-stream",
    "mcp-protocol-version": "2025-11-25",
  });
  if (options.origin) headers.set("origin", options.origin);
  const resp = await worker.fetch(
    new Request("https://sentry.example/mcp", {
      method: "POST",
      headers,
      body: JSON.stringify({ jsonrpc: "2.0", id, method, ...(params === undefined ? {} : { params }) }),
    }),
    fakeEnv(options.env) as any,
    ctx as any,
  );
  const body = await resp.json() as { id: number; result?: any; error?: any };
  assert.equal(resp.status, 200);
  assert.equal(body.id, id);
  assert.equal(body.error, undefined);
  return body.result;
}

async function callTool(
  name: string,
  args: Record<string, unknown> = {},
  options: { env?: Record<string, unknown>; origin?: string } = {},
) {
  return await mcpRequest("tools/call", { name, arguments: args }, options);
}

async function withBackend<T>(handler: (state: { queries: string[]; cacheUsed: boolean }) => Promise<T>): Promise<T> {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  const state = { queries: [] as string[], cacheUsed: false };
  (globalThis as any).caches = {
    default: {
      async match() {
        state.cacheUsed = true;
        return undefined;
      },
      async put() {
        state.cacheUsed = true;
      },
    },
  };
  globalThis.fetch = async (_url, init) => {
    state.queries.push(String(init?.body ?? ""));
    return new Response(JSON.stringify({ data: [] }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  try {
    return await handler(state);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
}

test("MCP initialize, tools/list, resources/list, and prompts/list expose the public read-only surface", async () => {
  const init = await mcpRequest("initialize", {
    protocolVersion: "2025-11-25",
    capabilities: {},
    clientInfo: { name: "node-test", version: "0" },
  });
  assert.equal(init.protocolVersion, "2025-11-25");
  assert.equal(init.serverInfo.name, "kalxas-public-readonly");

  const tools = await mcpRequest("tools/list");
  assert.deepEqual(tools.tools.map((tool: { name: string }) => tool.name), TOOL_NAMES);

  const resources = await mcpRequest("resources/list");
  assert.deepEqual(resources.resources.map((resource: { uri: string }) => resource.uri), RESOURCE_URIS);

  const prompts = await mcpRequest("prompts/list");
  assert.deepEqual(prompts.prompts.map((prompt: { name: string }) => prompt.name), PROMPT_NAMES);
});

test("MCP tools/call returns structuredContent and compact JSON text for status, DEX, CNT, and api_get", async () => {
  await withBackend(async ({ queries }) => {
    const status = await callTool("kalxas_status");
    assert.equal(status.structuredContent.data.status, "ok");
    assert.equal(JSON.parse(status.content[0].text).status, "ok");
    assert.equal(queries.length, 0);

    const dex = await callTool("kalxas_dex_pools", { network: "mainnet", dex: "WINGRIDERS_V2" });
    assert.deepEqual(dex.structuredContent.data, []);
    assert.match(queries.at(-1) ?? "", /WHERE network = 'mainnet' AND dex_filter = 'WINGRIDERS_V2'/);

    const cnt = await callTool("kalxas_cnt_token", { policy: "ab".repeat(28), name: "" });
    assert.deepEqual(cnt.structuredContent.data, []);
    assert.match(queries.at(-1) ?? "", /WHERE policy_id = 'abab/);

    const api = await callTool("kalxas_api_get", { path: "/v1/status" });
    assert.equal(api.structuredContent.data.status, "ok");
  });
});

test("MCP bad inputs reject before ClickHouse or coordinator fetch", async () => {
  await withBackend(async ({ queries }) => {
    const cases: Array<[string, Record<string, unknown>]> = [
      ["kalxas_chain_window", { network: "Mainnet" }],
      ["kalxas_dex_trades", { pair: "aa;bb" }],
      ["kalxas_dex_pools", { dex: "wingriders;drop" }],
      ["kalxas_block_contents", { network: "mainnet", hash: "zz" }],
      ["kalxas_cnt_token", { policy: "aa", name: "" }],
      ["kalxas_api_get", { path: "/v1/stream" }],
    ];

    for (const [name, args] of cases) {
      const before = queries.length;
      const result = await callTool(name, args);
      assert.equal(result.isError, true, `${name} should be an MCP tool error`);
      assert.equal(queries.length, before, `${name} must reject before backend fetch`);
    }
  });
});

test("/mcp bypasses the REST cache path and accepts Streamable HTTP headers", async () => {
  await withBackend(async (state) => {
    const result = await mcpRequest("tools/list");
    assert.equal(result.tools.length, TOOL_NAMES.length);
    assert.equal(state.cacheUsed, false);
  });
});

test("/mcp origin policy accepts absent, local, same-origin Kalxas, and configured origins", async () => {
  const absent = await mcpRequest("tools/list");
  assert.equal(absent.tools.length, TOOL_NAMES.length);

  const local = await worker.fetch(
    new Request("https://sentry.example/mcp", {
      method: "OPTIONS",
      headers: { origin: "http://localhost:5173" },
    }),
    fakeEnv() as any,
    ctx as any,
  );
  assert.equal(local.status, 200);
  assert.equal(local.headers.get("access-control-allow-origin"), "http://localhost:5173");

  const ipv6Local = await worker.fetch(
    new Request("https://sentry.example/mcp", {
      method: "OPTIONS",
      headers: { origin: "http://[::1]:6274" },
    }),
    fakeEnv() as any,
    ctx as any,
  );
  assert.equal(ipv6Local.status, 200);
  assert.equal(ipv6Local.headers.get("access-control-allow-origin"), "http://[::1]:6274");

  const sameKalxas = await mcpRequest("tools/list", undefined, { origin: "https://sentry-api.kalxas.com" });
  assert.equal(sameKalxas.tools.length, TOOL_NAMES.length);

  const configured = await mcpRequest("tools/list", undefined, {
    origin: "https://inspector.example",
    env: { MCP_ALLOWED_ORIGINS: "https://inspector.example" },
  });
  assert.equal(configured.tools.length, TOOL_NAMES.length);

  const blocked = await worker.fetch(
    new Request("https://sentry.example/mcp", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        accept: "application/json, text/event-stream",
        origin: "https://evil.example",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 999, method: "tools/list" }),
    }),
    fakeEnv() as any,
    ctx as any,
  );
  assert.equal(blocked.status, 403);
});
