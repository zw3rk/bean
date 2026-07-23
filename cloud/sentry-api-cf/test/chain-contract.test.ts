// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// First-release repository-boundary contract for the Kalxas GET /v1/chain provider and its passive
// Bitgongjakso consumers. All ClickHouse responses are deterministic local fixtures; no live Worker,
// database, credential, or beta API is used.

import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import worker from "../src/worker.ts";
import {
  chainBlocksSql,
  chainForksSql,
  clampMinutes,
  settleDepthSql,
} from "../src/chain-sql.ts";

const FIXTURE_ROOT = new URL("./fixtures/chain-boundary/", import.meta.url);
const BASIC = "Basic " + btoa("kalxas:beta");
const FIXTURE_SHA256: Record<string, string> = {
  "contract.properties": "e99903028c81fdd991b6d28e029e170ce8ac6ab91f9ed7e539b4c06b207a611d",
  "empty.json": "b2b61d89e3bbfe97d4dd64ba9044fd57b8f8911a022119f2fcc96dac22b37fe8",
  "forked.json": "00598ca773c0b229b2f1bea561a0d4bcf08be8e0511a3f23bb9196b083266b62",
  "linear.json": "fb94ad288a708dc348cba4d15811cebbe8a080f46a9a3f382562c8b50d0edf32",
};

type ChainFixture = {
  network: string;
  settle_depth: number;
  blocks: Array<Record<string, unknown>>;
  forks: Array<Record<string, unknown>>;
  [key: string]: unknown;
};

function fixtureBytes(name: string): Buffer {
  return readFileSync(new URL(name, FIXTURE_ROOT));
}

function fixture(name: string): ChainFixture {
  return JSON.parse(fixtureBytes(name).toString("utf8")) as ChainFixture;
}

function fakeEnv(stealth = true) {
  return {
    ...(stealth ? { BETA_STEALTH: "on" } : {}),
    CLICKHOUSE_URL: "https://clickhouse.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "fixture",
    CHAIN_HUB_DO: {
      idFromName(name: string) {
        return name;
      },
      get() {
        throw new Error("unexpected durable-object access");
      },
    },
    ASSETS: {
      fetch() {
        throw new Error("unexpected asset access");
      },
    },
  };
}

const ctx = { waitUntil() {} };

async function callChain(
  source: ChainFixture,
  path = "/v1/chain?network=preview&minutes=30",
  options: {
    authorization?: string;
    method?: string;
    backendStatus?: number;
  } = {},
): Promise<{ response: Response; sql: string[] }> {
  const originalFetch = globalThis.fetch;
  const originalCaches = (globalThis as any).caches;
  const sql: string[] = [];
  (globalThis as any).caches = {
    default: {
      async match() {
        return undefined;
      },
      async put() {},
    },
  };
  globalThis.fetch = async (_input, init) => {
    const query = String(init?.body ?? "");
    sql.push(query);
    if (options.backendStatus && options.backendStatus !== 200) {
      return new Response("backend detail must not escape", { status: options.backendStatus });
    }
    let data: unknown;
    if (query.includes("FROM sentry.block_header_seen")) data = source.blocks;
    else if (query.includes("FROM sentry.fork_branch")) data = source.forks;
    else if (query.includes("FROM sentry.fork_events")) {
      data = [{ settle_depth: source.settle_depth }];
    } else {
      throw new Error(`unexpected SQL: ${query}`);
    }
    return new Response(JSON.stringify({ data }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  try {
    const request = new Request(`https://sentry-api.kalxas.com${path}`, {
      method: options.method ?? "GET",
      headers: { Authorization: options.authorization ?? BASIC },
    });
    const response = await worker.fetch(request, fakeEnv() as any, ctx as any);
    return { response, sql };
  } finally {
    globalThis.fetch = originalFetch;
    (globalThis as any).caches = originalCaches;
  }
}

test("owner-local fixture hashes pin the first-release baseline", () => {
  for (const [name, expected] of Object.entries(FIXTURE_SHA256)) {
    assert.equal(createHash("sha256").update(fixtureBytes(name)).digest("hex"), expected, name);
  }
  const manifest = fixtureBytes("contract.properties").toString("utf8");
  assert.match(manifest, /baseline_sha=285d236f9baac7efa1a4053c5ac3e7c54438790f/);
  assert.match(manifest, /provider_owner=kalxas\.com/);
  assert.match(manifest, /consumer_owner=bitgongjakso\.co\.kr/);
  assert.match(manifest, /previous_release_cell=NOT_APPLICABLE — first release/);
  assert.match(manifest, /passive_closure=.*SentryChainClient.*SentryAdoptionOracle/);
  assert.match(manifest, /retained_zw3rk_boundary=active running-node N2N/);
  assert.match(manifest, /known_static_gap=.*slot_no and block_no as number/);
});

test("runtime string integers stay pinned alongside the stale internal numeric annotation", () => {
  const types = readFileSync(new URL("../src/chain-types.ts", import.meta.url), "utf8");
  assert.match(types, /slot_no: number;/);
  assert.match(types, /block_no: number;/);

  const source = fixture("linear.json");
  assert.equal(typeof source.blocks[0].slot_no, "string");
  assert.equal(typeof source.blocks[0].block_no, "string");
  assert.equal(typeof source.blocks[0].first_seen_ns, "string");
});

test("GET /v1/chain returns the exact linear fixture with JSON status and media type", async () => {
  const source = fixture("linear.json");
  const { response, sql } = await callChain(source);

  assert.equal(response.status, 200);
  assert.equal(response.headers.get("content-type"), "application/json");
  assert.deepEqual(await response.json(), source);
  assert.equal(sql.length, 3);
  assert.ok(sql.some((q) => q.includes("INTERVAL 30 MINUTE")));
  assert.ok(sql.every((q) => q.includes("network = 'preview'") || q.includes("h.network = 'preview'")));

  const first = source.blocks[0];
  for (const key of [
    "block_hash",
    "prev_hash",
    "slot_no",
    "block_no",
    "pool_id",
    "first_seen_ns",
    "sensors",
    "body_size",
  ]) {
    assert.ok(Object.hasOwn(first, key), `required block field ${key}`);
  }
  assert.equal(typeof first.slot_no, "string");
  assert.equal(typeof first.block_no, "string");
  assert.equal(typeof first.first_seen_ns, "string");
  assert.equal(typeof first.sensors, "number");
  assert.equal(typeof first.body_size, "number");
  assert.equal(Object.hasOwn(first, "ticker"), false, "ticker is optional");
  assert.equal(Object.hasOwn(first, "pool_name"), false, "pool_name is optional");
});

test("GET /v1/chain preserves deterministic forked and empty window fixtures", async () => {
  for (const name of ["forked.json", "empty.json"]) {
    const source = fixture(name);
    const { response } = await callChain(source);
    assert.equal(response.status, 200, name);
    assert.deepEqual(await response.json(), source, name);
  }
});

test("minutes default, truncate, and clamp to the provider range [1, 360]", async () => {
  assert.equal(clampMinutes(null), 30);
  assert.equal(clampMinutes(""), 30);
  assert.equal(clampMinutes("not-a-number"), 30);
  assert.equal(clampMinutes("4.9"), 4);
  assert.equal(clampMinutes("0"), 1);
  assert.equal(clampMinutes("999"), 360);

  for (const [raw, expected] of [
    ["0", 1],
    ["360", 360],
    ["361", 360],
    ["bad", 30],
  ] as const) {
    const { response, sql } = await callChain(
      fixture("empty.json"),
      `/v1/chain?network=preview&minutes=${raw}`,
    );
    assert.equal(response.status, 200);
    assert.ok(sql.some((q) => q.includes(`INTERVAL ${expected} MINUTE`)), raw);
  }
});

test("provider SQL pins ordering, uniqueness, bounds, and exact selected fields", () => {
  const blocks = chainBlocksSql("preview", 30);
  assert.match(blocks, /GROUP BY h\.block_hash ORDER BY block_no ASC, slot_no ASC/);
  for (const field of [
    "block_hash",
    "prev_hash",
    "slot_no",
    "block_no",
    "pool_id",
    "first_seen_ns",
    "sensors",
    "body_size",
    "ticker",
    "pool_name",
  ]) {
    assert.ok(blocks.includes(field), field);
  }
  assert.match(chainForksSql("preview"), /ORDER BY tip_slot DESC LIMIT 200/);
  assert.match(settleDepthSql("preview"), /max\(value\) AS settle_depth/);
});

test("provider preserves additive backend fields and duplicate row order without normalization", async () => {
  const source = structuredClone(fixture("forked.json"));
  source.blocks[0].future_block = true;
  source.blocks.push({ ...source.blocks[0] });
  source.forks.push({ ...source.forks[0], future_fork: "additive" });

  const { response } = await callChain(source);
  const body = (await response.json()) as ChainFixture;
  assert.deepEqual(body, source);
  assert.equal(body.blocks.length, 7);
  assert.equal(body.blocks[0].block_hash, body.blocks[6].block_hash);
});

test("invalid network and wrong method fail before ClickHouse", async () => {
  const badNetwork = await callChain(
    fixture("empty.json"),
    "/v1/chain?network=PREVIEW&minutes=30",
  );
  assert.equal(badNetwork.response.status, 400);
  assert.deepEqual(await badNetwork.response.json(), { error: "bad network" });
  assert.equal(badNetwork.sql.length, 0);

  const wrongMethod = await callChain(
    fixture("empty.json"),
    "/v1/chain?network=preview&minutes=30",
    { method: "POST" },
  );
  assert.equal(wrongMethod.response.status, 405);
  assert.deepEqual(await wrongMethod.response.json(), { error: "method not allowed" });
  assert.equal(wrongMethod.sql.length, 0);
});

test("private-beta route accepts the consumer Basic header and rejects wrong auth before querying", async () => {
  const accepted = await callChain(fixture("empty.json"), undefined, { authorization: BASIC });
  assert.equal(accepted.response.status, 200);
  assert.equal(accepted.sql.length, 3);

  const rejected = await callChain(fixture("empty.json"), undefined, {
    authorization: "Basic " + btoa("kalxas:wrong"),
  });
  assert.equal(rejected.response.status, 503);
  assert.match(rejected.response.headers.get("content-type") ?? "", /^text\/html/);
  assert.equal(rejected.sql.length, 0);
});

test("ClickHouse non-200 maps to sanitized JSON 502", async () => {
  const originalError = console.error;
  console.error = () => {};
  try {
    const { response } = await callChain(fixture("empty.json"), undefined, {
      backendStatus: 503,
    });
    assert.equal(response.status, 502);
    assert.equal(response.headers.get("content-type"), "application/json");
    const body = (await response.json()) as { error: string; request_id: string };
    assert.equal(body.error, "internal error");
    assert.match(body.request_id, /^[0-9a-f]{8}$/);
    assert.equal(JSON.stringify(body).includes("backend detail"), false);
  } finally {
    console.error = originalError;
  }
});
