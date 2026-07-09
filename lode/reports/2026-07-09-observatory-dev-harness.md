---
type: Report
title: "Observatory SPA fast-iteration harness session report"
date: 2026-07-09
---

# Observatory SPA fast-iteration harness session report

## Scope

Capture the recent local iteration workflow for the `sentry.kalxas.com`
Observatory SPA, explain how it works, and leave a component-local pickup guide.

Read-first operational guide:

- [`cloud/sentry-api-cf/HACKING.md`](../../cloud/sentry-api-cf/HACKING.md)

## Accepted State

The dedicated harness is `make observatory-dev`.

It runs `scripts/observatory-dev.mjs` under the `.#coordinator-cf` nix shell and
serves `cloud/sentry-api-cf/public/` locally. The default URL is:

```text
http://localhost:8788/
```

The harness is a fast SPA loop, not a full Worker replacement:

- Static assets come directly from `cloud/sentry-api-cf/public/`.
- Local `/v1/*` requests proxy to `https://sentry-api.kalxas.com/v1/*`.
- The proxy injects `Authorization: Basic kalxas:beta` for the private-beta
  stealth gate.
- `index.html` gets a dev-only injected script that sets
  `window.__OBSERVATORY_WS_BASE = "wss://sentry-api.kalxas.com"`.
- `public/chain-stream.js` uses that override only when present; production keeps
  same-origin Worker WebSockets.
- Live reload is an SSE connection at `/__livereload` backed by a recursive
  `fs.watch` on `public/`.
- CSS changes hot-swap stylesheets in place; JavaScript and HTML changes reload
  the page.
- `public/dev-annotate.js` provides a dev-only comment overlay.

The component-local pickup guide now records setup, boundaries, comment-loop
usage, production safety, and smoke checks in
`cloud/sentry-api-cf/HACKING.md`.

## Comment Loop

The harness injects `public/dev-annotate.js` into local pages. The overlay lets a
reviewer click an element and leave a note. The server stores comments in:

```text
.observatory-dev/comments.jsonl
```

That directory is git-ignored and local-only.

The local-only API is:

```text
GET  /__dev/comments
POST /__dev/comment
POST /__dev/resolve
```

Agents can poll `GET /__dev/comments`, implement fixes in
`cloud/sentry-api-cf/public/`, and resolve comments with `POST /__dev/resolve`.
`GET /__dev/comments` applies last-status-wins semantics while preserving the
first full comment record as the base context.

## When Not To Use It

Use `make sentry-api-cf-dev` instead for Worker, Durable Object, KV, SQL,
streaming hub, API, or Cloudflare runtime work. The fast harness intentionally
proxies production REST data and connects production WebSockets; it does not run
the Worker implementation locally.

## Verification

Earlier harness check:

```sh
make observatory-dev-test
```

Result: 19 `node:test` tests passed for `latestComments` and `stableSelector`.

Earlier manual smoke:

```sh
PORT=8791 make observatory-dev
curl -s http://localhost:8791/ | rg '__OBSERVATORY_WS_BASE|__livereload|dev-annotate'
curl -s http://localhost:8791/__dev/comments
curl -s -o /tmp/observatory-networks.json -w '%{http_code} %{size_download}\n' \
  http://localhost:8791/v1/networks
```

Observed:

- The local `index.html` included `__OBSERVATORY_WS_BASE`, `/__livereload`, and
  `/dev-annotate.js`.
- `GET /__dev/comments` returned `[]` with no local comment queue.
- Proxied `GET /v1/networks` returned HTTP `200`.

This session re-ran the lightweight docs and harness checks before commit:

```sh
make docs-check
make observatory-dev-test
git diff --cached --check
```

Results:

- `make docs-check`: passed; lode links/anchors, ADR numbering, OKF
  frontmatter, and generated indices are fresh.
- `make observatory-dev-test`: passed; 19 `node:test` tests.
- `git diff --cached --check`: passed.

## Next Safe Move

For SPA/UI polish, start:

```sh
make observatory-dev
```

Open `http://localhost:8788/`, add review comments with the overlay, edit files
under `cloud/sentry-api-cf/public/`, and resolve comments through
`POST /__dev/resolve`. For Worker/API changes, switch to
`make sentry-api-cf-dev`.
