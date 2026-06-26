// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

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

async function routeJson(path: string, rows: unknown[]): Promise<unknown> {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async () =>
    new Response(JSON.stringify({ data: rows }), { status: 200, headers: { "content-type": "application/json" } });
  try {
    const resp = await worker.fetch(new Request(`https://sentry.example${path}`), fakeEnv() as any, ctx as any);
    assert.equal(resp.status, 200);
    return await resp.json();
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
}

test("GET /v1/dex/pools enriches exact PAW/CHICOIN row while preserving raw asset ids", async () => {
  const rows = await routeJson("/v1/dex/pools?network=mainnet", [
    {
      network: "mainnet",
      dex: "MINSWAP_V1",
      asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
      asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      dex: "MINSWAP_V1",
      asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
      asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
      asset_a_label: "PAW",
      asset_b_label: "CHICOIN",
      pair_label: "PAW/CHICOIN",
    },
  ]);
});

test("GET /v1/dex/pools strips valid CIP-67 prefixes from pair labels", async () => {
  const rows = await routeJson("/v1/dex/pools?network=mainnet", [
    {
      network: "mainnet",
      dex: "MINSWAP_V1",
      asset_a: "c48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad.0014df105553444d",
      asset_b: "fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456.55534441",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      dex: "MINSWAP_V1",
      asset_a: "c48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad.0014df105553444d",
      asset_b: "fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456.55534441",
      asset_a_label: "USDM",
      asset_b_label: "USDA",
      pair_label: "USDM/USDA",
    },
  ]);
});

test("GET /v1/cnt/tokens keeps the top HOSKY row readable before registry metadata reload", async () => {
  const rows = await routeJson("/v1/cnt/tokens?network=mainnet", [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "484f534b59",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
      supply: "1000000000000001",
      holder_count: "153340",
      ticker: "",
      decimals: 0,
      name: "",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "484f534b59",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
      supply: "1000000000000001",
      holder_count: "153340",
      ticker: "",
      decimals: 0,
      name: "",
      asset_name_label: "HOSKY",
      label: "HOSKY",
    },
  ]);
});

test("GET /v1/cnt/token prefers registry ticker and decimals once CIP-26 is loaded", async () => {
  const rows = await routeJson(
    "/v1/cnt/token?network=mainnet&policy=a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235&name=484f534b59",
    [
      {
        network: "mainnet",
        policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
        asset_name: "484f534b59",
        fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
        supply: "1000000000000001",
        holder_count: "153340",
        ticker: "HOSKY",
        decimals: 6,
        name: "Hosky Token",
      },
    ],
  );

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "484f534b59",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
      supply: "1000000000000001",
      holder_count: "153340",
      ticker: "HOSKY",
      decimals: 6,
      name: "Hosky Token",
      asset_name_label: "HOSKY",
      label: "HOSKY",
    },
  ]);
});

test("GET /v1/cnt/tokens keeps raw supply while registry metadata drives the primary label", async () => {
  const rows = await routeJson("/v1/cnt/tokens?network=mainnet", [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "484f534b59",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
      supply: "1000000000000001",
      holder_count: "153340",
      ticker: "HOSKY",
      decimals: 6,
      name: "Hosky Token",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "484f534b59",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
      supply: "1000000000000001",
      holder_count: "153340",
      ticker: "HOSKY",
      decimals: 6,
      name: "Hosky Token",
      asset_name_label: "HOSKY",
      label: "HOSKY",
    },
  ]);
});
