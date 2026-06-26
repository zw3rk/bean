// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Shared read-only ClickHouse client. Both the request Worker (worker.ts) and the streaming hub
// (chain-hub-do.ts) query ClickHouse's HTTP interface — fronted by caddy at intel.kalxas.com/clickhouse
// as the sentry_ro user — so the box stays write-protected and off the public net (ADR-0026). Extracted
// here so there is exactly one query path.

/** The slice of the Worker/DO env this client needs (a structural subset of the full Env). */
export interface ClickhouseEnv {
  CLICKHOUSE_URL: string;
  CLICKHOUSE_USER: string;
  CLICKHOUSE_PASSWORD: string;
}

/** Hard ceiling on any single ClickHouse query. CRITICAL: without it a slow/hung query (e.g. ClickHouse
 * under load) freezes the ChainHubDO alarm loop — and with it the whole stream (no panels / heartbeat /
 * updates ever emit). The CLIENT-side AbortSignal makes such a query REJECT so the alarm catches it and
 * keeps running. (We do NOT pass `max_execution_time` as a URL setting — `sentry_ro` is a READONLY user
 * and ClickHouse rejects any setting change in readonly mode, which would 500 every query.) */
const QUERY_TIMEOUT_MS = 12000;

/** Run a read-only SQL query against ClickHouse over HTTP (sentry_ro); returns the JSON row array.
 * Always bounded by QUERY_TIMEOUT_MS — a query that exceeds it aborts and throws (never hangs). */
export async function query(env: ClickhouseEnv, sql: string, timeoutMs = QUERY_TIMEOUT_MS): Promise<unknown> {
  const base = env.CLICKHOUSE_URL.endsWith("/") ? env.CLICKHOUSE_URL : env.CLICKHOUSE_URL + "/";
  const resp = await fetch(base + "?default_format=JSON", {
    method: "POST",
    headers: {
      "X-ClickHouse-User": env.CLICKHOUSE_USER,
      "X-ClickHouse-Key": env.CLICKHOUSE_PASSWORD,
    },
    body: sql,
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!resp.ok) {
    throw new Error(`clickhouse ${resp.status}: ${(await resp.text()).slice(0, 200)}`);
  }
  const payload = (await resp.json()) as { data?: unknown };
  return payload.data ?? payload;
}

/** The slice of env the WRITE path needs (the sentry_anchor user — INSERT only, on the few tables it
 * is granted). Kept separate from the read user so the read path stays provably read-only. */
export interface WriteEnv {
  CLICKHOUSE_URL: string;
  CLICKHOUSE_WRITE_USER: string;
  CLICKHOUSE_WRITE_PASSWORD: string;
}

/** Run an INSERT against ClickHouse over HTTP as the WRITE user (sentry_anchor). Separate from query()
 * so the read path can never write. Bounded by a timeout; throws on non-2xx so callers can swallow it
 * (the cron treats registry writes as best-effort). */
export async function insert(env: WriteEnv, sql: string): Promise<void> {
  const base = env.CLICKHOUSE_URL.endsWith("/") ? env.CLICKHOUSE_URL : env.CLICKHOUSE_URL + "/";
  const resp = await fetch(base, {
    method: "POST",
    headers: {
      "X-ClickHouse-User": env.CLICKHOUSE_WRITE_USER,
      "X-ClickHouse-Key": env.CLICKHOUSE_WRITE_PASSWORD,
    },
    body: sql,
    signal: AbortSignal.timeout(15000),
  });
  if (!resp.ok) {
    throw new Error(`clickhouse insert ${resp.status}: ${(await resp.text()).slice(0, 200)}`);
  }
}
