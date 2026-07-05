---
title: "Kalxas public MCP endpoint session report"
date: 2026-07-01
type: Report
---

# Kalxas public MCP endpoint session report

Scope: add a public read-only MCP endpoint to the existing Cloudflare Worker at
`https://sentry-api.kalxas.com/mcp` and `https://sentry.kalxas.com/mcp`.

## Implemented

- Added a Streamable HTTP MCP endpoint at `/mcp` using Cloudflare's `createMcpHandler` with a fresh
  `McpServer` per request.
- Registered the public Kalxas read-only tool surface for status, route passthrough, network health,
  chain window, fork intelligence, transaction lookups, DEX analytics, CNT analytics, and scripts.
- Exposed resources for the API catalog, read-only boundary, Koios parity summary, and current status.
- Exposed prompts for transaction investigation, DEX pair analysis, network-health summaries, and
  validator reject explanations.
- Extracted the Worker REST dispatcher into `src/rest.ts` so MCP tools use the same validation and route
  logic as the public REST API.

## Boundary

The first MCP release is intentionally public and read-only. It does not expose transaction submit,
transaction evaluation, raw SQL, `/v1/stream`, ingest or pending-order POSTs, or coordinator write paths.
`/mcp` is routed before the existing GET/cache path so transport responses are not edge-cached.

The browser-origin gate accepts absent `Origin`, Kalxas public origins, local inspector origins
including IPv6 loopback, and optional comma-separated `MCP_ALLOWED_ORIGINS`.

## Review Notes

- Ported the implementation onto current `master`; the earlier work branch was behind `master`, so this
  avoids overwriting newer Worker body-route validation.
- Kept current `master` DEX coverage metadata unchanged. The unrelated WingRiders public-row rollout
  visible in the older worktree is not part of this MCP commit.
- Added `nodejs_compat` because the Cloudflare agents/MCP dependency chain imports Node built-ins under
  Wrangler.
- Tests cover initialization, tool/resource/prompt listing, selected tool calls, bad-input rejection
  before backend fetch, cache bypass, Streamable HTTP headers, and origin policy.

## Verification

Local verification results for this session:

- `node --test --experimental-transform-types test/mcp.test.ts`: 5 passed.
- `node --test --experimental-transform-types test/*.test.ts`: 269 total, 245 passed, 24 skipped.
- `node --test --experimental-transform-types test/koios-parity*.test.ts`: 52 total, 28 passed, 24 skipped.
- `npx wrangler dev --local --port 8787`: local Worker served `/mcp`; raw `initialize` returned
  protocol `2025-11-25` and server `kalxas-public-readonly`.
- `npx @modelcontextprotocol/inspector@latest --cli --transport http --method tools/list
  http://localhost:8787/mcp`: returned the registered tool catalog.

`make sentry-api-cf-test` was attempted, but the wrapper remained inside
`nix develop --accept-flake-config .#coordinator-cf` without reaching the Node test process; it was
interrupted after the direct target command had already passed.

An ad hoc `npx -p typescript tsc --noEmit` check is not currently a clean project gate: it reports
pre-existing strict typing issues and missing Node test types across the package. No `src/mcp.ts` or
`src/rest.ts` source diagnostics were observed in that run.

Operational follow-up remains outside the code commit: add a Cloudflare rate-limit rule for `/mcp` and
re-run a production smoke after deployment.
