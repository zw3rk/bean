// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// G1 — operator kill switches (kalxas-infra-hardening-blueprint.md §G, PRD §5.5). A small KV doc
// (key `flags`) lets an operator DEGRADE the public API in an incident WITHOUT a code deploy:
//   wrangler kv key put --binding=DEGRADE_KV flags '{"cache_only_mode":true}'   (`key delete` to clear)
// Read with a 60 s edge cacheTtl (so a flip propagates within ~a minute, and a healthy path costs at
// most one cached KV read per cache-MISS — cache HITS never read it). FAIL-SAFE: any KV error/miss ⇒
// all flags false ⇒ normal serving, so a KV outage can never itself degrade the platform.

export interface DegradeFlags {
  cache_only_mode: boolean; // reject ALL uncached dynamic requests (serve only cache hits + health/status)
  analytics_degraded: boolean; // reject uncached ClickHouse-backed analytics (analytics_readonly_degraded)
  live_feed_degraded: boolean; // reject new /v1/stream connects
  clickhouse_protection: boolean; // reject uncached ClickHouse-backed analytics (same effect as analytics_degraded)
}

const NONE: DegradeFlags = {
  cache_only_mode: false,
  analytics_degraded: false,
  live_feed_degraded: false,
  clickhouse_protection: false,
};

export interface DegradeEnv {
  DEGRADE_KV?: KVNamespace;
}

// Never degraded — liveness/deploy metadata must always answer.
const ALWAYS_ON = new Set(["/v1/health", "/v1/status"]);
// Coordinator/R2-backed content-addressed routes (NOT ClickHouse). Only the broad cache_only_mode
// rejects these; the ClickHouse-protection modes leave them alone.
const BODY_ROUTES = new Set(["/v1/block-contents", "/v1/tx-detail"]);

/** Read the current kill-switch flags. Fail-safe: KV absent/miss/error ⇒ all false (normal serving). */
export async function readDegradeFlags(env: DegradeEnv): Promise<DegradeFlags> {
  if (!env.DEGRADE_KV) return NONE;
  try {
    const doc = (await env.DEGRADE_KV.get("flags", { type: "json", cacheTtl: 60 })) as Partial<DegradeFlags> | null;
    if (!doc) return NONE;
    return {
      cache_only_mode: doc.cache_only_mode === true,
      analytics_degraded: doc.analytics_degraded === true,
      live_feed_degraded: doc.live_feed_degraded === true,
      clickhouse_protection: doc.clickhouse_protection === true,
    };
  } catch {
    return NONE;
  }
}

/**
 * Should an UNCACHED request to `pathname` be rejected (503) under `flags`? Cache HITS are always
 * served; ALWAYS_ON routes are never rejected. This is checked on a cache MISS (and, for /v1/stream,
 * at connect via `flags.live_feed_degraded` directly).
 */
export function degradeRejects(pathname: string, flags: DegradeFlags): boolean {
  if (ALWAYS_ON.has(pathname)) return false;
  if (flags.cache_only_mode) return true; // broadest: reject every uncached dynamic route
  if (BODY_ROUTES.has(pathname)) return false; // R2-backed, not ClickHouse
  return flags.analytics_degraded || flags.clickhouse_protection; // ClickHouse-backed analytics
}
