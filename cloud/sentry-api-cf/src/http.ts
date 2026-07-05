// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Small shared HTTP helper. The Worker's outbound calls to the coordinator (block/tx body fetches +
// the cron's registry population) previously used a bare `fetch` with NO timeout — a slow/hung
// coordinator would hang the request (or the scheduled handler) indefinitely. `fetchWithTimeout` gives
// them the same bounded contract the ClickHouse client already has (src/clickhouse.ts): an
// `AbortSignal.timeout` so the fetch REJECTS on the deadline and the caller yields an explicit
// 502/504 (or, for the best-effort cron, skips) instead of blocking. (M-5.)

/** Default ceiling for a coordinator fetch (ms). Bodies are edge-cached + immutable, so a healthy
 *  fetch is fast; 8s tolerates a cold R2/edge miss while still bounding a hung upstream. */
export const COORDINATOR_FETCH_TIMEOUT_MS = 8000;

/**
 * `fetch` bounded by `AbortSignal.timeout(ms)`. On the deadline the underlying fetch aborts and this
 * REJECTS (a `TimeoutError` DOMException) rather than hanging — the caller decides the HTTP status
 * (an explicit 502/504) or swallows it (the best-effort cron). Any caller-supplied `signal` is
 * overridden by the timeout signal, which is the whole point of the wrapper.
 */
export function fetchWithTimeout(
  input: RequestInfo | URL,
  init: RequestInit = {},
  ms: number = COORDINATOR_FETCH_TIMEOUT_MS,
): Promise<Response> {
  return fetch(input, { ...init, signal: AbortSignal.timeout(ms) });
}
