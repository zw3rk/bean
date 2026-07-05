// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// CORS policy for the public API. The read-only GET analytics routes are intentionally open (wildcard
// `*`, see rest.ts CORS) — they are unauthenticated, cacheable, and safe to embed anywhere. The
// bearer-gated WRITE routes and the MCP endpoint are NOT: they must be scoped to the Kalxas first-party
// origins so a hostile page cannot drive a browser-credentialed write (M-2). This module is the single
// source of truth for that allowlist, shared by mcp.ts (its origin check) and worker.ts (write-route
// preflight) so the two can never drift.

/** The Kalxas first-party web origins allowed to make credentialed cross-origin calls to the
 *  non-public surfaces (the write routes + MCP). Everything else is scoped out. */
export const KALXAS_ORIGINS = new Set(["https://sentry-api.kalxas.com", "https://sentry.kalxas.com"]);

/** The canonical observatory origin — the fallback `access-control-allow-origin` for a write-route
 *  preflight whose Origin is NOT allowed. It is a concrete origin (never `*`), so a hostile page's
 *  preflight gets a value that will not match its own Origin and the browser blocks the write. */
const CANONICAL_ORIGIN = "https://sentry.kalxas.com";

/**
 * CORS headers for the bearer-gated WRITE routes (POST /v1/stream/ingest, /v1/stream/pending-order):
 * scoped to a Kalxas origin, NEVER `*`. An allowed Origin is echoed (so the real observatory works);
 * anything else falls back to the canonical origin (which will not match, so the browser blocks it).
 * `Vary: Origin` keeps a cache from serving one origin's ACAO to another.
 */
export function writeRouteCors(origin: string | null): Record<string, string> {
  const allow = origin && KALXAS_ORIGINS.has(origin) ? origin : CANONICAL_ORIGIN;
  return {
    "access-control-allow-origin": allow,
    "access-control-allow-methods": "POST, OPTIONS",
    "access-control-allow-headers": "authorization, content-type",
    vary: "Origin",
  };
}
