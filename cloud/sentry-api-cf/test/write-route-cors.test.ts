// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// E5 (M-2): the wildcard CORS (`*`) is fine for the public GET analytics routes, but the two
// bearer-gated WRITE routes (POST /v1/stream/ingest, /v1/stream/pending-order) must scope CORS to the
// Kalxas origins only — mirroring the MCP endpoint's allowlist — so a hostile page can't drive a
// browser-credentialed write. We assert the preflight (OPTIONS) headers per route.

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

const ctx = { waitUntil() {} };

function fakeEnv() {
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
  };
}

async function preflight(path: string, origin?: string): Promise<Response> {
  const headers = new Headers({ "access-control-request-method": "POST" });
  if (origin) headers.set("origin", origin);
  return worker.fetch(new Request(`https://sentry.example${path}`, { method: "OPTIONS", headers }), fakeEnv() as any, ctx as any);
}

const WRITE_ROUTES = ["/v1/stream/ingest", "/v1/stream/pending-order"];

for (const route of WRITE_ROUTES) {
  test(`OPTIONS ${route} is NOT wildcard CORS (scoped to Kalxas)`, async () => {
    const resp = await preflight(route, "https://evil.example");
    assert.notEqual(resp.headers.get("access-control-allow-origin"), "*", "write route must not allow *");
  });

  test(`OPTIONS ${route} echoes an allowed Kalxas origin`, async () => {
    const resp = await preflight(route, "https://sentry.kalxas.com");
    assert.equal(resp.headers.get("access-control-allow-origin"), "https://sentry.kalxas.com");
  });
}

test("OPTIONS on a public GET analytics route stays wildcard CORS (*)", async () => {
  const resp = await preflight("/v1/sensors", "https://evil.example");
  assert.equal(resp.headers.get("access-control-allow-origin"), "*");
});

test("OPTIONS with no Origin on a public route stays wildcard CORS (*)", async () => {
  const resp = await preflight("/v1/networks");
  assert.equal(resp.headers.get("access-control-allow-origin"), "*");
});
