---
type: Report
title: "Sentry UI responsiveness review handoff"
date: 2026-07-05
---

# Sentry UI responsiveness review handoff

This is a navigation and pickup note for the `sentry.kalxas.com` UI/code review. It records the local
source-backed changes and the remaining review findings; it is not a production deployment claim.

## Landing state

- Branch: `review/sentry-ui-responsiveness` in worktree
  `/Users/angerman/Projects/iohk/bean-sentry-ui-review`.
- Base commit at the time of the review edits: `329a54f5a`.
- Local `master` was one commit ahead of this branch when this handoff was written; no rebase, merge,
  push, or deploy had happened yet.
- 2026-07-05 addendum: local git now contains the rebased/fast-forwarded UI work. Commits
  `d2585f4fd` (`sentry-ui: tighten stream rendering and add mockups`) and `bcf0b0b3d`
  (`mockups: add sentry reimagined design set`) are both reachable from local `master`,
  `docs/lode-cleanup`, and `review/sentry-ui-responsiveness`. Treat the previous bullet as the
  original handoff state, not the current local branch state.
- Edited paths:
  - `cloud/sentry-api-cf/src/chain-hub-do.ts`
  - `cloud/sentry-api-cf/public/chain-stream.js`
  - `cloud/sentry-api-cf/public/index.html`
  - `cloud/sentry-api-cf/public/panel-format.js`
  - `cloud/sentry-api-cf/test/chain-stream.test.ts`
  - `cloud/sentry-api-cf/test/panel-format.test.ts`
  - `cloud/sentry-api-cf/mockups/sentry-ui-alternatives.html`
- Local npm dependencies for `cloud/sentry-api-cf` were installed with `npm ci` to run tests;
  `node_modules/` is ignored and should not be committed.

## Read first

1. [Observatory SPA](../../cloud/sentry-api-cf/public/index.html) - live page markup, panel rendering,
   DEX/CNT loader, and block/tx detail UI.
2. [Chain stream client](../../cloud/sentry-api-cf/public/chain-stream.js) - WebSocket client, FLIP
   renderer, and render-signature gate.
3. [ChainHub Durable Object](../../cloud/sentry-api-cf/src/chain-hub-do.ts) - SSE/WS init, poll, panel
   cadence, and ingest push path.
4. [Panel format helpers](../../cloud/sentry-api-cf/public/panel-format.js) - DEX/CNT empty states and
   amount/label formatting.
5. [UI alternative mockups](../../cloud/sentry-api-cf/mockups/sentry-ui-alternatives.html) - five
   static design directions for the observatory.
6. [Coordinator Worker](../../cloud/coordinator-cf/src/worker.ts) and
   [BodyCaptureCoordinator](../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/BodyCaptureCoordinator.java)
   - body claim/upload path reviewed for completeness and UI semantics.

## Current accepted state

- WebSocket cold init now shares the SSE layout refresh path. Previously `handleWebSocket()` called
  `fetchLayout()` without adopting the returned layout, so a cold socket could send `layout:null`.
- The browser chain renderer now keys rerendering on all SVG-visible layout fields, not only `tip` and
  block count. Same-tip updates such as sensor count, lane/role, pool, first-seen, or body-size changes
  can now repaint.
- The 15-second panel bundle no longer forces a full chain SVG replacement unless the pool-label map
  changed.
- The footer requested for removal is gone from the SPA markup.
- DEX/CNT direct loads are abortable, stale guarded, and parallelized across pools, trades, and tokens.
- DEX table cells now wrap locally, and the long DEX coverage text stays in the note above the table
  instead of being repeated inside the empty table row.
- The static mockup artifact contains five alternatives: Ops Rail, Block Lens, Tx Flow, DEX Desk, and
  Fleet Map.

## Review findings still open

- Pool ticker attribution is structurally underpowered. The current chain layout carries raw `pool_id`,
  while the browser labels from the `pools` panel. That panel is a top-100 historical producer slice,
  not a complete or current-window ticker map. The durable fix is to include ticker/name in the chain
  window query or add a small current-window `pool_id -> ticker` endpoint.
- The pool attribution query should use network-scoped attribution and the metadata-anchor fallback
  already present in the ClickHouse schema/view logic; the active panel query joins only
  `sentry.pool_dim` by pool id.
- The transaction detail UI can move to a wallet-style `(inputs) -- tx -- (outputs)` graph immediately
  for block tx detail, but input amounts remain unresolved unless a spent-output/UTxO graph table or
  body-backed lookup is added. Until then, input edges should be visibly unresolved/dashed.
- `have_body` in public mempool rows means a body event was observed, not that the raw body is confirmed
  stored in R2. A stronger UI/API truth needs a post-PUT stored event or R2-confirmed state.
- The coordinator bloom path uses a probabilistic positive to skip fetches. That is good for dedup cost
  but can lose completeness under false positives; use claim/exact state before skip for
  completeness-sensitive capture modes.
- Live unauthenticated REST checks returned the Kalxas "Temporarily unavailable" page, while
  authenticated checks reached the site/API. Authenticated WebSocket probing reproduced the cold-init
  bug: the first `init` frame was only 83 bytes and carried no layout, followed by a real layout in an
  `update` frame about 2.4 seconds later.
- Authenticated `/v1/chain?network=mainnet` without a cache-busting query was served as a Cloudflare
  cache HIT with a stale `cache-control: public, max-age=14400`; adding a cache-busting query returned
  the current `cache-control: public, max-age=5`. Purge/version the old chain cache objects before
  relying on REST freshness.

## Verification already run

- `npm ci` in `cloud/sentry-api-cf` to populate ignored local dependencies.
- `make sentry-api-cf-test` - pass after dependency install (`270` tests, `246` pass, `24` skipped).
- `make coordinator-cf-test` - pass (`17` tests).
- Live spot checks:
  - Unauthenticated `https://sentry.kalxas.com/` and `https://sentry-api.kalxas.com/v1/*` returned
    HTTP `503`.
  - Authenticated `https://sentry.kalxas.com/` returned HTTP `200`, TTFB about `0.464s`, `14,274`
    bytes. The live HTML still had the footer and global table `white-space: nowrap`, proving this
    local patch was not deployed yet.
  - Authenticated `https://sentry-api.kalxas.com/v1/networks` returned HTTP `200`, TTFB about `1.535s`.
  - Authenticated `https://sentry-api.kalxas.com/v1/chain?network=mainnet` returned HTTP `200`, TTFB
    about `1.594s`, `88` blocks, `78` distinct current-window pools, but via an old 4-hour cached
    object on the plain URL.
  - Authenticated `https://sentry-api.kalxas.com/v1/chain?network=mainnet&cachebust=live-review`
    returned HTTP `200` with current `cache-control: public, max-age=5`.
  - Authenticated WS `wss://.../v1/stream?network=mainnet` opened in about `1.9s`, sent an empty
    `init`, then sent a real `update` with `91` blocks about `2.4s` later.

## Next safe move

2026-07-05 addendum: the local rebase/fast-forward portion of this pickup note is superseded by
`d2585f4fd` and `bcf0b0b3d` being reachable from local `master`. The remaining safe move, if
revisiting this handoff, is to verify the current deploy/static state, rerun the relevant
`sentry-api-cf` tests for any new UI edits, and smoke `sentry.kalxas.com` once the 503 maintenance
page is gone. The first follow-up code slice should be pool attribution in the chain window, not
another client-side workaround around the top-100 pools panel.
