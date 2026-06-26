// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

function fakeEnv() {
  const calls: Array<{ id: string; url: string; method: string; body: string }> = [];
  const env = {
    CLICKHOUSE_URL: "http://clickhouse.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "pw",
    STREAM_INGEST_TOKEN: "stream-token",
    CHAIN_HUB_DO: {
      idFromName(name: string) {
        return name;
      },
      get(id: string) {
        return {
          async fetch(req: Request) {
            calls.push({
              id,
              url: req.url,
              method: req.method,
              body: await req.text(),
            });
            return new Response(JSON.stringify({ ok: true }), {
              status: 202,
              headers: { "content-type": "application/json" },
            });
          },
        };
      },
    },
  };
  return { env, calls };
}

const ctx = { waitUntil() {} };

test("POST /v1/stream/pending-order is bearer-gated before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      body: "{}",
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 401);
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects bad network before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=MAINNET", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: "{}",
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order routes authorized pushes to the per-network DO", async () => {
  const { env, calls } = fakeEnv();
  const body = JSON.stringify({
    network: "mainnet",
    status: "pending",
    dex: "MINSWAP_V2",
    tx_id: "ab".repeat(32),
    output_index: 0,
    coin: "2500000",
  });
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body,
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 202);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].id, "mainnet");
  assert.equal(calls[0].method, "POST");
  assert.equal(new URL(calls[0].url).pathname, "/v1/stream/pending-order");
  assert.equal(calls[0].body, body);
});

test("GET /v1/mempool exposes observed-unconfirmed rows for public verification", async () => {
  const { env } = fakeEnv();
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  let sql = "";
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async (_url, init) => {
    sql = String(init?.body ?? "");
    return new Response(
      JSON.stringify({
        data: [
          {
            tx_id: "ab".repeat(32),
            first_seen: "2026-06-26 12:00:00",
            last_seen: "2026-06-26 12:00:09",
            size_bytes: 512,
            sensors: 2,
            have_body: 1,
            unconfirmed_filter_applied: 1,
          },
        ],
      }),
      { status: 200, headers: { "content-type": "application/json" } },
    );
  };
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/mempool?network=mainnet"),
      env as any,
      ctx as any,
    );

    assert.equal(resp.status, 200);
    assert.match(sql, /event_kind IN \('tx_id_seen', 'tx_body_seen'\)/);
    assert.match(sql, /network = 'mainnet'/);
    assert.match(sql, /max\(observed_at\) AS last_seen/);
    assert.match(sql, /max\(event_kind = 'tx_body_seen'\) AS have_body/);
    assert.match(sql, /toUInt8\(1\) AS unconfirmed_filter_applied/);
    assert.deepEqual(await resp.json(), [
      {
        tx_id: "ab".repeat(32),
        first_seen: "2026-06-26 12:00:00",
        last_seen: "2026-06-26 12:00:09",
        size_bytes: 512,
        sensors: 2,
        have_body: 1,
        unconfirmed_filter_applied: 1,
      },
    ]);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});
