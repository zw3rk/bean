// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

const HASH = "ab".repeat(32);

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

const ctx = { waitUntil() {} };

async function routeBody(
  path: string,
  backend: Response = new Response(new Uint8Array([0]), { status: 200 }),
): Promise<{ status: number; body: unknown; fetches: string[] }> {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  const fetches: string[] = [];
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async (input) => {
    fetches.push(typeof input === "string" ? input : input.url);
    return backend.clone();
  };
  try {
    const resp = await worker.fetch(new Request(`https://sentry.example${path}`), fakeEnv() as any, ctx as any);
    return { status: resp.status, body: await resp.json(), fetches };
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
}

test("GET /v1/block-contents fetches the mainnet block body route at the coordinator", async () => {
  const result = await routeBody(`/v1/block-contents?network=mainnet&hash=${HASH}`);

  assert.equal(result.status, 200);
  assert.equal(result.fetches.length, 1);
  assert.equal(new URL(result.fetches[0]).pathname, `/v1/bodies/mainnet/block/${HASH}`);
  assert.deepEqual(result.body, { available: true, decoded: false, sizeBytes: 1 });
});

test("GET /v1/tx-detail fetches the mainnet block body route at the coordinator", async () => {
  const result = await routeBody(`/v1/tx-detail?network=mainnet&hash=${HASH}&tx=0`);

  assert.equal(result.status, 200);
  assert.equal(result.fetches.length, 1);
  assert.equal(new URL(result.fetches[0]).pathname, `/v1/bodies/mainnet/block/${HASH}`);
  assert.deepEqual(result.body, { available: true, decoded: false });
});

test("GET /v1/block-contents maps coordinator 404 to unavailable", async () => {
  const result = await routeBody(`/v1/block-contents?network=mainnet&hash=${HASH}`, new Response(null, { status: 404 }));

  assert.equal(result.status, 200);
  assert.equal(result.fetches.length, 1);
  assert.deepEqual(result.body, { available: false });
});

test("GET /v1/tx-detail maps coordinator 404 to unavailable", async () => {
  const result = await routeBody(
    `/v1/tx-detail?network=mainnet&hash=${HASH}&tx=0`,
    new Response(null, { status: 404 }),
  );

  assert.equal(result.status, 200);
  assert.equal(result.fetches.length, 1);
  assert.deepEqual(result.body, { available: false });
});

test("GET /v1/block-contents rejects bad hash before coordinator fetch", async () => {
  const result = await routeBody("/v1/block-contents?network=mainnet&hash=not-hex");

  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad hash" });
  assert.equal(result.fetches.length, 0);
});

test("GET /v1/tx-detail rejects bad hash before coordinator fetch", async () => {
  const result = await routeBody("/v1/tx-detail?network=mainnet&hash=not-hex&tx=0");

  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad hash" });
  assert.equal(result.fetches.length, 0);
});

test("GET /v1/block-contents rejects body-route-incompatible networks before coordinator fetch", async () => {
  const result = await routeBody(`/v1/block-contents?network=my-net&hash=${HASH}`);

  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad network" });
  assert.equal(result.fetches.length, 0);
});

test("GET /v1/tx-detail rejects body-route-incompatible networks before coordinator fetch", async () => {
  const result = await routeBody(`/v1/tx-detail?network=my-net&hash=${HASH}&tx=0`);

  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad network" });
  assert.equal(result.fetches.length, 0);
});
