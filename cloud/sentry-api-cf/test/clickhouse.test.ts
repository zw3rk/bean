// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import { query } from "../src/clickhouse.ts";

const ENV = {
  CLICKHOUSE_URL: "https://clickhouse.example/clickhouse",
  CLICKHOUSE_USER: "sentry_ro",
  CLICKHOUSE_PASSWORD: "pw",
};

test("query uses the default bounded ClickHouse timeout", async () => {
  const seen = await captureTimeout(() => query(ENV, "SELECT 1"));
  assert.equal(seen, 12000);
});

test("query accepts a longer timeout for cold large analytical routes", async () => {
  const seen = await captureTimeout(() => query(ENV, "SELECT 1", 28000));
  assert.equal(seen, 28000);
});

async function captureTimeout(action: () => Promise<unknown>): Promise<number | undefined> {
  const originalFetch = globalThis.fetch;
  const originalTimeout = AbortSignal.timeout;
  let seen: number | undefined;
  (AbortSignal as any).timeout = (ms: number) => {
    seen = ms;
    return originalTimeout(60_000);
  };
  globalThis.fetch = async () =>
    new Response(JSON.stringify({ data: [{ ok: 1 }] }), { status: 200, headers: { "content-type": "application/json" } });
  try {
    await action();
    return seen;
  } finally {
    globalThis.fetch = originalFetch;
    (AbortSignal as any).timeout = originalTimeout;
  }
}
