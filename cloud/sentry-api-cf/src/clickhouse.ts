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

/** Run a read-only SQL query against ClickHouse over HTTP (sentry_ro); returns the JSON row array. */
export async function query(env: ClickhouseEnv, sql: string): Promise<unknown> {
  const base = env.CLICKHOUSE_URL.endsWith("/") ? env.CLICKHOUSE_URL : env.CLICKHOUSE_URL + "/";
  const resp = await fetch(base + "?default_format=JSON", {
    method: "POST",
    headers: {
      "X-ClickHouse-User": env.CLICKHOUSE_USER,
      "X-ClickHouse-Key": env.CLICKHOUSE_PASSWORD,
    },
    body: sql,
  });
  if (!resp.ok) {
    throw new Error(`clickhouse ${resp.status}: ${(await resp.text()).slice(0, 200)}`);
  }
  const payload = (await resp.json()) as { data?: unknown };
  return payload.data ?? payload;
}
