// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// G1 — operator kill switches (kalxas-infra-hardening-blueprint.md §G, PRD §5.5). Red-first (rule 9).

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";
import { readDegradeFlags, degradeRejects } from "../src/degrade.ts";

const ALL_FALSE = {
  cache_only_mode: false,
  analytics_degraded: false,
  live_feed_degraded: false,
  clickhouse_protection: false,
};

// ── readDegradeFlags: fail-safe ──────────────────────────────────────────────

test("G1: readDegradeFlags is fail-safe — no KV / null / error ⇒ all flags false", async () => {
  assert.deepEqual(await readDegradeFlags({}), ALL_FALSE);
  const nullKv = { DEGRADE_KV: { async get() { return null; } } } as any;
  assert.deepEqual(await readDegradeFlags(nullKv), ALL_FALSE);
  const errKv = { DEGRADE_KV: { async get() { throw new Error("kv down"); } } } as any;
  assert.deepEqual(await readDegradeFlags(errKv), ALL_FALSE, "a KV outage must NOT degrade serving");
});

test("G1: readDegradeFlags parses the flag doc — only boolean-true counts", async () => {
  const kv = { DEGRADE_KV: { async get() { return { cache_only_mode: true, live_feed_degraded: "yes" }; } } } as any;
  const f = await readDegradeFlags(kv);
  assert.equal(f.cache_only_mode, true);
  assert.equal(f.live_feed_degraded, false, "a non-true value must not enable a switch");
});

// ── degradeRejects: predicate ────────────────────────────────────────────────

test("G1: cache_only_mode rejects every uncached dynamic route incl. body routes; health/status pass", () => {
  const f = { ...ALL_FALSE, cache_only_mode: true };
  assert.equal(degradeRejects("/v1/networks", f), true);
  assert.equal(degradeRejects("/v1/block-contents", f), true);
  assert.equal(degradeRejects("/v1/health", f), false);
  assert.equal(degradeRejects("/v1/status", f), false);
});

test("G1: clickhouse_protection/analytics reject ClickHouse routes but not R2 body routes or health", () => {
  const f = { ...ALL_FALSE, clickhouse_protection: true };
  assert.equal(degradeRejects("/v1/networks", f), true);
  assert.equal(degradeRejects("/v1/block-contents", f), false, "R2-backed, not ClickHouse");
  assert.equal(degradeRejects("/v1/health", f), false);
});

// ── handler wiring ───────────────────────────────────────────────────────────

function harnessEnv(flags: Record<string, unknown> | null) {
  return {
    CLICKHOUSE_URL: "http://ch.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "pw",
    DEGRADE_KV: { async get() { return flags; } },
    CHAIN_HUB_DO: { idFromName: (n: string) => n, get() { throw new Error("DO must not be reached"); } },
  } as any;
}
const ctx = { waitUntil() {} } as any;

test("G1: cache_only_mode ⇒ /v1/networks is 503, /v1/health still 200", async () => {
  const origCaches = (globalThis as any).caches;
  (globalThis as any).caches = { default: { async match() { return undefined; }, async put() {} } };
  try {
    const env = harnessEnv({ cache_only_mode: true });
    const deg = await worker.fetch(new Request("https://sentry.example/v1/networks?network=preview"), env, ctx);
    assert.equal(deg.status, 503);
    assert.equal(deg.headers.get("retry-after"), "30");
    const health = await worker.fetch(new Request("https://sentry.example/v1/health"), env, ctx);
    assert.equal(health.status, 200);
  } finally {
    (globalThis as any).caches = origCaches;
  }
});

test("G1: live_feed_degraded ⇒ a /v1/stream connect is 503 without reaching the DO", async () => {
  const env = harnessEnv({ live_feed_degraded: true });
  const resp = await worker.fetch(new Request("https://sentry.example/v1/stream?network=preview"), env, ctx);
  assert.equal(resp.status, 503);
});
