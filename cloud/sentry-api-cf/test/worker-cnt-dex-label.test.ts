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

async function routeSql(path: string): Promise<{ status: number; body: unknown; sql: string; queries: number }> {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  let sql = "";
  let queries = 0;
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async (_url, init) => {
    queries++;
    sql = String(init?.body ?? "");
    return new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "content-type": "application/json" } });
  };
  try {
    const resp = await worker.fetch(new Request(`https://sentry.example${path}`), fakeEnv() as any, ctx as any);
    return { status: resp.status, body: await resp.json(), sql, queries };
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
      fee_numerator: 30,
      fee_denominator: 10000,
      bid_fee_numerator: 30,
      bid_fee_denominator: 10000,
      ask_fee_numerator: 40,
      ask_fee_denominator: 10000,
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      dex: "MINSWAP_V1",
      asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
      asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
      fee_numerator: 30,
      fee_denominator: 10000,
      bid_fee_numerator: 30,
      bid_fee_denominator: 10000,
      ask_fee_numerator: 40,
      ask_fee_denominator: 10000,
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

test("GET /v1/dex/trades preserves additive Sundae order-detail fields", async () => {
  const rows = await routeJson("/v1/dex/trades?network=mainnet&pair=aa.4e49474854|bb.5553444d", [
    {
      network: "mainnet",
      dex: "SUNDAESWAP_V3",
      pool_id: "sundae-pool",
      pair: "aa.4e49474854|bb.5553444d",
      asset_in: "aa.4e49474854",
      amount_in: "9660600159",
      asset_out: "bb.5553444d",
      amount_out: "299818735",
      ada_volume: "0",
      slot_no: 13598080,
      block_no: 125,
      tx_id: "ecbc1058",
      order_ref: "11cc2058#0",
      order_gross_input: "9660600159",
      order_gross_output: "299818735",
      order_min_output: "299000000",
      order_payout: "299818735",
      order_fee_side: "symmetric",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      dex: "SUNDAESWAP_V3",
      pool_id: "sundae-pool",
      pair: "aa.4e49474854|bb.5553444d",
      asset_in: "aa.4e49474854",
      amount_in: "9660600159",
      asset_out: "bb.5553444d",
      amount_out: "299818735",
      ada_volume: "0",
      slot_no: 13598080,
      block_no: 125,
      tx_id: "ecbc1058",
      order_ref: "11cc2058#0",
      order_gross_input: "9660600159",
      order_gross_output: "299818735",
      order_min_output: "299000000",
      order_payout: "299818735",
      order_fee_side: "symmetric",
      asset_in_label: "NIGHT",
      asset_out_label: "USDM",
      pair_label: "NIGHT/USDM",
    },
  ]);
});

test("GET /v1/dex/trades can list recent swaps without a pair filter", async () => {
  const trades = await routeSql("/v1/dex/trades?network=mainnet&limit=5");
  assert.equal(trades.status, 200);
  assert.match(trades.sql, /FROM sentry\.dex_swap/);
  assert.doesNotMatch(trades.sql, /pair =/);
  assert.match(trades.sql, /WHERE network = 'mainnet'/);
  assert.match(trades.sql, /ORDER BY slot_no DESC, tx_id DESC LIMIT 5/);
});

test("GET /v1/dex/volume decodes printable asset names with trailing control bytes", async () => {
  const rows = await routeJson("/v1/dex/volume?network=mainnet&limit=100", [
    {
      network: "mainnet",
      pair: "ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a",
      ada_volume: "9130350718106",
      trades: "12110",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      pair: "ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a",
      ada_volume: "9130350718106",
      trades: "12110",
      pair_label: "ADA/PALM",
    },
  ]);
});

test("DEX routes accept a dex filter and pass it into ClickHouse SQL", async () => {
  const pools = await routeSql("/v1/dex/pools?network=mainnet&dex=WINGRIDERS_V2");
  assert.equal(pools.status, 200);
  assert.match(pools.sql, /FROM sentry\.dex_pool_public_top FINAL/);
  assert.match(pools.sql, /WHERE network = 'mainnet' AND dex_filter = 'WINGRIDERS_V2'/);

  const pairs = await routeSql("/v1/dex/pairs?network=mainnet&dex=WINGRIDERS_V2");
  assert.equal(pairs.status, 200);
  assert.match(pairs.sql, /FROM sentry\.dex_pair_summary FINAL/);
  assert.match(pairs.sql, /dex AS dex/);
  assert.match(pairs.sql, /WHERE network = 'mainnet' AND dex = 'WINGRIDERS_V2'/);

  const volume = await routeSql("/v1/dex/volume?network=mainnet&dex=WINGRIDERS_V2");
  assert.equal(volume.status, 200);
  assert.match(volume.sql, /FROM sentry\.dex_swap/);
  assert.match(volume.sql, /'WINGRIDERS_V2' AS dex/);
  assert.doesNotMatch(volume.sql, /any\(dex\) AS dex/);
  assert.match(volume.sql, /sum\(ada_volume\) AS volume_raw/);
  assert.match(volume.sql, /toString\(volume_raw\) AS ada_volume/);
  assert.match(volume.sql, /ORDER BY volume_raw DESC/);
  assert.doesNotMatch(volume.sql, /toString\(sum\(ada_volume\)\) AS ada_volume/);
  assert.doesNotMatch(volume.sql, /ORDER BY sum\(ada_volume\)/);
  assert.match(volume.sql, /AND network = 'mainnet'/);
  assert.match(volume.sql, /AND dex = 'WINGRIDERS_V2'/);

  const trades = await routeSql("/v1/dex/trades?network=mainnet&pair=aa.4e49474854|bb.5553444d&dex=WINGRIDERS_V2");
  assert.equal(trades.status, 200);
  assert.match(trades.sql, /WHERE pair = 'aa\.4e49474854\|bb\.5553444d'/);
  assert.match(trades.sql, /AND network = 'mainnet'/);
  assert.match(trades.sql, /AND dex = 'WINGRIDERS_V2'/);

  const orderbookFills = await routeSql(
    "/v1/dex/orderbook/fills?network=mainnet&pair=aa.4e49474854|bb.55534441&dex=GENIUSYIELD",
  );
  assert.equal(orderbookFills.status, 200);
  assert.match(orderbookFills.sql, /FROM sentry\.dex_orderbook_fill/);
  assert.match(orderbookFills.sql, /AND pair = 'aa\.4e49474854\|bb\.55534441'/);
  assert.match(orderbookFills.sql, /AND network = 'mainnet'/);
  assert.match(orderbookFills.sql, /AND dex = 'GENIUSYIELD'/);
});

test("DEX routes reject malformed dex filters before querying ClickHouse", async () => {
  const result = await routeSql("/v1/dex/pools?network=mainnet&dex=wingriders;drop");
  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad dex" });
  assert.equal(result.queries, 0);

  const orderbookFills = await routeSql("/v1/dex/orderbook/fills?network=mainnet&dex=geniusyield;drop");
  assert.equal(orderbookFills.status, 400);
  assert.deepEqual(orderbookFills.body, { error: "bad dex" });
  assert.equal(orderbookFills.queries, 0);
});

test("GET /v1/dex/trades rejects malformed pair filters before ClickHouse", async () => {
  const result = await routeSql("/v1/dex/trades?network=mainnet&pair=bad';drop");
  assert.equal(result.status, 400);
  assert.deepEqual(result.body, { error: "bad pair" });
  assert.equal(result.queries, 0);
});

test("GET /v1/dex/orderbook/fills labels assets while preserving order-book evidence", async () => {
  const rows = await routeJson(
    "/v1/dex/orderbook/fills?network=mainnet&pair=aa.4e49474854|bb.55534441",
    [
      {
        network: "mainnet",
        dex: "GENIUSYIELD",
        tx_id: "ff".repeat(32),
        order_ref: "aa".repeat(32) + "#0",
        fill_index: 1,
        order_version: "v1.1",
        redeemer_action: "apply",
        config_ref: "bb".repeat(32) + "#2",
        pair: "aa.4e49474854|bb.55534441",
        asset_in: "aa.4e49474854",
        amount_in: "7219555968259",
        asset_out: "bb.55534441",
        amount_out: "224013540182",
        ada_volume: "0",
        maker_fee: "12",
        taker_fee: "34",
        contained_fee: "56",
        payout_address: "addr1...",
        payout_ref: "cc".repeat(32) + "#3",
        oracle_ref: "dd".repeat(32) + "#4",
        oracle_metadata: "oracle:sample",
        slot_no: 13598080,
        block_no: 13,
      },
    ],
  );

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      dex: "GENIUSYIELD",
      tx_id: "ff".repeat(32),
      order_ref: "aa".repeat(32) + "#0",
      fill_index: 1,
      order_version: "v1.1",
      redeemer_action: "apply",
      config_ref: "bb".repeat(32) + "#2",
      pair: "aa.4e49474854|bb.55534441",
      asset_in: "aa.4e49474854",
      amount_in: "7219555968259",
      asset_out: "bb.55534441",
      amount_out: "224013540182",
      ada_volume: "0",
      maker_fee: "12",
      taker_fee: "34",
      contained_fee: "56",
      payout_address: "addr1...",
      payout_ref: "cc".repeat(32) + "#3",
      oracle_ref: "dd".repeat(32) + "#4",
      oracle_metadata: "oracle:sample",
      slot_no: 13598080,
      block_no: 13,
      asset_in_label: "NIGHT",
      asset_out_label: "USDA",
      pair_label: "NIGHT/USDA",
    },
  ]);
});

test("GET /v1/dex/orderbook/fills is empty while the optional ClickHouse table is missing", async () => {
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
    return new Response("Code: 60. DB::Exception: Table sentry.dex_orderbook_fill does not exist", {
      status: 500,
    });
  };
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/dex/orderbook/fills?network=mainnet&limit=5"),
      fakeEnv() as any,
      ctx as any,
    );

    assert.equal(resp.status, 200);
    assert.match(sql, /FROM sentry\.dex_orderbook_fill/);
    assert.deepEqual(await resp.json(), []);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});

test("GET /v1/dex/orderbook/fills surfaces non-missing ClickHouse failures as a sanitized 502 (M-4)", async () => {
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  const origError = console.error;
  console.error = () => {}; // silence the (expected) private error log
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async () => new Response("Code: 241. DB::Exception: Memory limit exceeded", { status: 500 });
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/dex/orderbook/fills?network=mainnet&limit=5"),
      fakeEnv() as any,
      ctx as any,
    );

    // Original intent preserved: a NON-missing-table ClickHouse error is NOT swallowed to [] — it
    // surfaces as a 502. But per E3/M-4 the public body must NOT echo the ClickHouse error text
    // ("Memory limit exceeded", the DB::Exception class) — it is a generic body + an opaque request id.
    assert.equal(resp.status, 502);
    const bodyText = JSON.stringify(await resp.json());
    assert.match(bodyText, /"error":"internal error"/);
    assert.match(bodyText, /"request_id":"[0-9a-f]{8}"/);
    assert.doesNotMatch(bodyText, /Memory limit exceeded|DB::Exception/);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
    console.error = origError;
  }
});

test("GET /v1/dex/orderbook/fills rejects malformed pair filters before ClickHouse", async () => {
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
    throw new Error("bad pair must not query ClickHouse");
  };
  try {
    const resp = await worker.fetch(
      new Request("https://sentry.example/v1/dex/orderbook/fills?network=mainnet&pair=bad';drop"),
      fakeEnv() as any,
      ctx as any,
    );

    assert.equal(resp.status, 400);
    assert.equal(fetched, false);
    assert.deepEqual(await resp.json(), { error: "bad pair" });
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
});

test("GET /v1/dex/pairs enriches exact PAW/CHICOIN row while preserving raw asset ids", async () => {
  const rows = await routeJson("/v1/dex/pairs?network=mainnet", [
    {
      network: "mainnet",
      asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
      asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
      pool_count: 2,
      reserve_a: "100",
      reserve_b: "200",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
      asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
      pool_count: 2,
      reserve_a: "100",
      reserve_b: "200",
      asset_a_label: "PAW",
      asset_b_label: "CHICOIN",
      pair_label: "PAW/CHICOIN",
    },
  ]);
});

test("GET /v1/dex/pairs strips valid CIP-67 prefixes from pair labels", async () => {
  const rows = await routeJson("/v1/dex/pairs?network=mainnet", [
    {
      network: "mainnet",
      asset_a: "c48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad.0014df105553444d",
      asset_b: "fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456.55534441",
      pool_count: 1,
      reserve_a: "300",
      reserve_b: "400",
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      asset_a: "c48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad.0014df105553444d",
      asset_b: "fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456.55534441",
      pool_count: 1,
      reserve_a: "300",
      reserve_b: "400",
      asset_a_label: "USDM",
      asset_b_label: "USDA",
      pair_label: "USDM/USDA",
    },
  ]);
});

test("GET /v1/dex/pairs exposes approximate raw-unit price status when decimals are unknown", async () => {
  const rows = await routeJson("/v1/dex/pairs?network=mainnet", [
    {
      network: "mainnet",
      asset_a: "lovelace",
      asset_b: "aa.4e49474854",
      pool_count: 1,
      reserve_a: "5000000",
      reserve_b: "42000000",
      dec_a_approx: 0,
      dec_b_approx: 1,
      price_approx: 1,
    },
  ]);

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      asset_a: "lovelace",
      asset_b: "aa.4e49474854",
      pool_count: 1,
      reserve_a: "5000000",
      reserve_b: "42000000",
      dec_a_approx: 0,
      dec_b_approx: 1,
      price_approx: 1,
      asset_a_label: "ADA",
      asset_b_label: "NIGHT",
      pair_label: "ADA/NIGHT",
      dec_a_known: true,
      dec_b_known: false,
      price_status: "approx_raw_units",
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
      display_name_source: "asset_name",
      metadata_sources: [],
      metadata_status: "unknown",
      decimals_source: "unknown",
      decimals_known: false,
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
      display_name_source: "cip26_ticker",
      metadata_sources: ["cip26"],
      metadata_status: "available",
      decimals_source: "cip26",
      decimals_known: true,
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
      display_name_source: "cip26_ticker",
      metadata_sources: ["cip26"],
      metadata_status: "available",
      decimals_source: "cip26",
      decimals_known: true,
    },
  ]);
});

test("GET /v1/cnt/tokens uses a bounded metadata join after ranking the token page", async () => {
  const result = await routeSql("/v1/cnt/tokens?network=mainnet&limit=5");
  assert.equal(result.status, 200);
  assert.match(result.sql, /FROM sentry\.cnt_asset_public_top FINAL\s+WHERE network = 'mainnet'/);
  assert.match(result.sql, /ORDER BY rank ASC LIMIT 5/);
  assert.doesNotMatch(result.sql, /FROM sentry\.cnt_asset FINAL/);
  assert.doesNotMatch(result.sql, /FROM sentry\.cnt_asset_metadata/);
  assert.equal(result.queries, 1);
});

test("expensive public list routes honor the limit parameter", async () => {
  const cntTokens = await routeSql("/v1/cnt/tokens?network=mainnet&limit=5");
  assert.equal(cntTokens.status, 200);
  assert.match(cntTokens.sql, /ORDER BY rank ASC LIMIT 5/);

  const pairs = await routeSql("/v1/dex/pairs?network=mainnet&limit=5");
  assert.equal(pairs.status, 200);
  assert.match(pairs.sql, /ORDER BY rank ASC LIMIT 5/);

  const pools = await routeSql("/v1/dex/pools?network=mainnet&limit=5");
  assert.equal(pools.status, 200);
  assert.match(pools.sql, /ORDER BY rank ASC LIMIT 5/);
});

test("public list route limits are clamped before reaching SQL", async () => {
  const cntTokens = await routeSql("/v1/cnt/tokens?network=mainnet&limit=100000");
  assert.equal(cntTokens.status, 200);
  assert.match(cntTokens.sql, /ORDER BY rank ASC LIMIT 100/);
});

test("GET /v1/cnt/token joins metadata by exact network/policy/name", async () => {
  const result = await routeSql(
    "/v1/cnt/token?network=mainnet&policy=a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235&name=484f534b59",
  );
  assert.equal(result.status, 200);
  assert.match(result.sql, /FROM sentry\.cnt_asset FINAL/);
  assert.match(result.sql, /FROM sentry\.cnt_asset_metadata FINAL/);
  assert.match(
    result.sql,
    /WHERE policy_id = 'a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235' AND asset_name = '484f534b59' AND network = 'mainnet'/,
  );
  assert.match(
    result.sql,
    /ON m\.network = a\.network AND m\.policy_id = a\.policy_id AND m\.asset_name = a\.asset_name/,
  );
  assert.equal(result.queries, 1);
});

test("GET /v1/cnt/token exposes CIP-68 provenance without inventing decimals", async () => {
  const rows = await routeJson(
    "/v1/cnt/token?network=mainnet&policy=a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235&name=4245414e",
    [
      {
        network: "mainnet",
        policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
        asset_name: "4245414e",
        fingerprint: "asset1bean",
        supply: "42",
        holder_count: "7",
        ticker: "",
        decimals: 0,
        name: "Reference Bean",
        metadata_sources: "cip68",
        name_source: "cip68",
        decimals_source: "",
        slot_no: 100,
        reference_tx_id: "21".repeat(32),
        reference_index: 0,
      },
    ],
  );

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "4245414e",
      fingerprint: "asset1bean",
      supply: "42",
      holder_count: "7",
      ticker: "",
      decimals: 0,
      name: "Reference Bean",
      name_source: "cip68",
      decimals_source: "unknown",
      slot_no: 100,
      reference_tx_id: "21".repeat(32),
      reference_index: 0,
      asset_name_label: "BEAN",
      label: "Reference Bean",
      display_name_source: "cip68",
      metadata_sources: ["cip68"],
      metadata_status: "available",
      decimals_known: false,
    },
  ]);
});

test("GET /v1/cnt/token exposes CIP-25 mint provenance only when the row provides it", async () => {
  const rows = await routeJson(
    "/v1/cnt/token?network=mainnet&policy=a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235&name=4d494e54",
    [
      {
        network: "mainnet",
        policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
        asset_name: "4d494e54",
        fingerprint: "asset1mint",
        supply: "1",
        holder_count: "1",
        ticker: "",
        decimals: 0,
        name: "Minted Token",
        metadata_sources: "cip25",
        name_source: "cip25",
        slot_no: 99,
        block_no: 11,
        tx_id: "ab".repeat(32),
      },
    ],
  );

  assert.deepEqual(rows, [
    {
      network: "mainnet",
      policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
      asset_name: "4d494e54",
      fingerprint: "asset1mint",
      supply: "1",
      holder_count: "1",
      ticker: "",
      decimals: 0,
      name: "Minted Token",
      metadata_sources: ["cip25"],
      name_source: "cip25",
      slot_no: 99,
      block_no: 11,
      tx_id: "ab".repeat(32),
      asset_name_label: "MINT",
      label: "Minted Token",
      display_name_source: "cip25",
      metadata_status: "available",
      decimals_source: "unknown",
      decimals_known: false,
    },
  ]);
});
