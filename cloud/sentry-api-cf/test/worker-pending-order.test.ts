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

test("POST /v1/stream/pending-order rejects malformed JSON before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: "{",
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad body" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects invalid payload before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "mainnet",
          status: "pending",
          dex: "MINSWAP_V2",
          tx_id: "not-hex",
          output_index: 0,
          coin: "2500000",
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad pending order" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects zero coin before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "mainnet",
          status: "pending",
          dex: "MINSWAP_V2",
          tx_id: "ab".repeat(32),
          output_index: 0,
          coin: "0",
          intent: {
            kind: "swap_exact_in",
            offer: { asset: "lovelace", amount: "5000000" },
            minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "42" },
          },
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad pending order" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects zero decoded intent amounts before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "mainnet",
          status: "pending",
          dex: "MINSWAP_V2",
          tx_id: "ab".repeat(32),
          output_index: 0,
          coin: "2500000",
          intent: {
            kind: "swap_exact_in",
            offer: { asset: "lovelace", amount: "0" },
            minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "42" },
          },
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad pending order" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects zero minimum receive amounts before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "mainnet",
          status: "pending",
          dex: "MINSWAP_V2",
          tx_id: "ab".repeat(32),
          output_index: 0,
          coin: "2500000",
          intent: {
            kind: "swap_exact_in",
            offer: { asset: "lovelace", amount: "5000000" },
            minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "0" },
          },
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad pending order" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects unknown DEX labels before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "mainnet",
          status: "pending",
          dex: "NOT_A_DEX",
          tx_id: "ab".repeat(32),
          output_index: 0,
          coin: "2500000",
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "bad pending order" });
  assert.equal(calls.length, 0);
});

test("POST /v1/stream/pending-order rejects body/query network mismatch before DO routing", async () => {
  const { env, calls } = fakeEnv();
  const resp = await worker.fetch(
    new Request("https://sentry.example/v1/stream/pending-order?network=mainnet", {
      method: "POST",
      headers: { Authorization: "Bearer stream-token" },
      body: JSON.stringify({
        order: {
          network: "preview",
          status: "pending",
          dex: "MINSWAP_V2",
          tx_id: "ab".repeat(32),
          output_index: 0,
          coin: "2500000",
        },
      }),
    }),
    env as any,
    ctx as any,
  );

  assert.equal(resp.status, 400);
  assert.deepEqual(await resp.json(), { error: "wrong network" });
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
    intent: {
      kind: "swap_exact_in",
      offer: { asset: "lovelace", amount: "5000000" },
      minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "42" },
    },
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

test("POST /v1/stream/pending-order routes filled payloads with intent and last_seen", async () => {
  const { env, calls } = fakeEnv();
  const body = JSON.stringify({
    network: "mainnet",
    status: "filled",
    dex: "MINSWAP_V1",
    tx_id: "cd".repeat(32),
    output_index: 1,
    coin: "9000000",
    last_seen: "2026-06-29T00:00:01Z",
    intent: {
      kind: "swap_exact_in",
      offer: { asset: "lovelace", amount: "5000000" },
      minimum_receive: { asset: "00".repeat(28) + ".544f4b454e", amount: "1234" },
    },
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

test("GET /v1/mempool rejects bad network before querying ClickHouse", async () => {
  const { env } = fakeEnv();
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  let fetched = false;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async () => {
    fetched = true;
    throw new Error("bad-network mempool route must not query ClickHouse");
  };
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/mempool?network=MAINNET"),
      env as any,
      ctx as any,
    );

    assert.equal(resp.status, 400);
    assert.deepEqual(await resp.json(), { error: "bad network" });
    assert.equal(fetched, false);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});

test("GET /v1/dex/coverage documents current decoded DEX support without ClickHouse", async () => {
  const { env } = fakeEnv();
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  let fetched = false;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async () => {
    fetched = true;
    throw new Error("coverage route must not query ClickHouse");
  };
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/dex/coverage?network=mainnet"),
      env as any,
      ctx as any,
    );

    assert.equal(resp.status, 200);
    assert.equal(fetched, false);
    assert.deepEqual(await resp.json(), {
      network: "mainnet",
      implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
      public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
      current_production_rows:
        "Public DEX rows currently come from the public_row_dexes set after operator-run export and ClickHouse backfill evidence passes. MuesliSwap, GeniusYield, Splash/Spectrum, and VyFinance require real-vector/source-inference evidence before public rollout is accepted.",
      next_decoders: ["MUESLISWAP", "GENIUSYIELD", "SPLASH_SPECTRUM", "VYFINANCE", "DANOGO_BOND_DEX"],
    });
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});

test("GET /v1/status exposes public deploy metadata without ClickHouse", async () => {
  const { env } = fakeEnv();
  Object.assign(env, {
    WORKER_VERSION: "cf-version-123",
    WORKER_GIT_SHA: "188ae5b37",
    WORKER_DEPLOYED_AT: "2026-06-28T12:00:00Z",
    WORKER_BUILD_ID: "wrangler-build-7",
  });
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  let fetched = false;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async () => {
    fetched = true;
    throw new Error("status route must not query ClickHouse");
  };
  try {
    const resp = await worker.fetch(new Request("https://sentry.example/v1/status"), env as any, ctx as any);

    assert.equal(resp.status, 200);
    assert.equal(fetched, false);
    assert.deepEqual(await resp.json(), {
      status: "ok",
      service: "bean-sentry-api",
      app_version: "0.1.0",
      worker_version: "cf-version-123",
      version_source: "env",
      git_sha: "188ae5b37",
      deployed_at: "2026-06-28T12:00:00Z",
      build_id: "wrangler-build-7",
      implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
      public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
    });
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});

test("GET /v1/status falls back to app version when deploy metadata is unset", async () => {
  const { env } = fakeEnv();
  const origCaches = (globalThis as any).caches;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  try {
    const resp = await worker.fetch(new Request("https://sentry.example/v1/status"), env as any, ctx as any);

    assert.equal(resp.status, 200);
    assert.deepEqual(await resp.json(), {
      status: "ok",
      service: "bean-sentry-api",
      app_version: "0.1.0",
      worker_version: "0.1.0",
      version_source: "default",
      git_sha: null,
      deployed_at: null,
      build_id: null,
      implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
      public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
    });
  } finally {
    (globalThis as any).caches = origCaches;
  }
});
