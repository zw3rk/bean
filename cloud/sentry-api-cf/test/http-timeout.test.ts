// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// E4 (M-5): the shared `fetchWithTimeout` wraps `fetch` with an AbortSignal.timeout so a slow/hung
// upstream (the coordinator) is aborted rather than hanging the Worker. Mirrors the ClickHouse client's
// bounded-query contract (src/clickhouse.ts) — here for the coordinator body fetches + the cron.

import { test } from "node:test";
import assert from "node:assert/strict";
import { fetchWithTimeout } from "../src/http.ts";

test("fetchWithTimeout aborts a stalled fetch within the timeout", async () => {
  const originalFetch = globalThis.fetch;
  // A fetch that never resolves on its own — it only settles when the abort signal fires. If the
  // timeout is not wired through, this test hangs (and the runner times out) instead of rejecting.
  globalThis.fetch = ((_input: RequestInfo | URL, init?: RequestInit) =>
    new Promise((_resolve, reject) => {
      const signal = init?.signal;
      if (!signal) return; // no signal wired → would hang, surfacing the bug
      signal.addEventListener("abort", () => reject((signal as AbortSignal).reason ?? new Error("aborted")));
    })) as typeof fetch;
  try {
    await assert.rejects(fetchWithTimeout("https://coordinator.invalid/x", {}, 30));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("fetchWithTimeout passes a bounded AbortSignal.timeout (default 8000ms) through to fetch", async () => {
  const originalFetch = globalThis.fetch;
  const originalTimeout = AbortSignal.timeout;
  let seenMs: number | undefined;
  let sawSignal = false;
  (AbortSignal as any).timeout = (ms: number) => {
    seenMs = ms;
    return originalTimeout(60_000);
  };
  globalThis.fetch = (async (_input: RequestInfo | URL, init?: RequestInit) => {
    sawSignal = init?.signal instanceof AbortSignal;
    return new Response("ok", { status: 200 });
  }) as typeof fetch;
  try {
    await fetchWithTimeout("https://coordinator.invalid/x");
    assert.equal(seenMs, 8000, "defaults to an 8s ceiling");
    assert.equal(sawSignal, true, "wires the abort signal into the fetch init");
    const resp = await fetchWithTimeout("https://coordinator.invalid/x", { method: "GET" }, 1234);
    assert.equal(seenMs, 1234, "honours an explicit timeout override");
    assert.equal(resp.status, 200);
  } finally {
    globalThis.fetch = originalFetch;
    (AbortSignal as any).timeout = originalTimeout;
  }
});
