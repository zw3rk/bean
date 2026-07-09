# sentry.kalxas.com Observatory SPA hacking guide

This directory contains the Cloudflare Worker and static SPA behind
`sentry.kalxas.com` and `sentry-api.kalxas.com`.

For fast visual iteration on the SPA, use the dedicated local harness from the
repo root:

```sh
make observatory-dev
```

It serves the SPA at:

```text
http://localhost:8788/
```

Use a different port when needed:

```sh
PORT=9000 make observatory-dev
```

## What The Harness Does

`make observatory-dev` runs `scripts/observatory-dev.mjs` under the
`.#coordinator-cf` nix shell. It has no bundler and no runtime npm dependency.
Node and Wrangler come from nix; the harness itself only uses Node built-ins.

The harness is intentionally SPA-only:

- Serves `cloud/sentry-api-cf/public/` as static files.
- Proxies local `/v1/*` requests to `https://sentry-api.kalxas.com/v1/*`.
- Injects the private-beta Basic auth header for the REST proxy.
- Injects `window.__OBSERVATORY_WS_BASE = "wss://sentry-api.kalxas.com"` into
  `index.html` so live-chain WebSockets connect directly to production.
- Opens `/__livereload` as an SSE stream for browser reload events.
- Injects `public/dev-annotate.js`, the dev-only comment overlay.

The result is a local UI loop with real production data and no Cloudflare
Miniflare setup.

## Live Reload Behavior

The harness watches `cloud/sentry-api-cf/public/` recursively.

- CSS changes hot-swap the matching stylesheet link with a cache-busting query.
  This preserves scroll position and UI state.
- JavaScript and HTML changes trigger a full `location.reload()`.
- Save events are debounced by 50 ms.

Most visual-only work should happen in `public/index.html`, `public/app.js`,
`public/chain-render.js`, `public/chain-stream.js`, `public/panels-render.js`,
`public/panel-format.js`, or static assets under `public/`.

## Comment Loop

The local page has a bottom-right `comment mode` control injected by
`public/dev-annotate.js`.

Use it like this:

1. Open `http://localhost:8788/`.
2. Toggle `comment mode`.
3. Hover and click an element.
4. Enter a note and submit it.
5. The harness appends a JSONL record to `.observatory-dev/comments.jsonl`.

The `.observatory-dev/` directory is git-ignored and local-only.

The dev API is:

```text
GET  /__dev/comments
POST /__dev/comment
POST /__dev/resolve
```

An agent can pick up comments with:

```sh
curl -s http://localhost:8788/__dev/comments
```

After implementing a fix, mark the comment resolved:

```sh
curl -s -X POST http://localhost:8788/__dev/resolve \
  -H 'content-type: application/json' \
  -d '{"id":"c-..."}'
```

`GET /__dev/comments` applies last-status-wins semantics: the first full comment
record remains the base, and the latest status update controls whether the pin is
open or resolved.

## Production Safety

`public/dev-annotate.js` exits immediately unless
`window.__OBSERVATORY_WS_BASE` is present. Production pages do not inject that
variable, so the overlay is inert even if the file is deployed as a static asset.

The WebSocket override is also dev-only. In production,
`public/chain-stream.js` falls back to the same-origin Worker host.

## When To Use Wrangler Instead

Use the fast harness for SPA markup, styling, rendering, and interaction work.

Use the Worker path when changing API, Durable Object, streaming hub, SQL, KV, or
Cloudflare behavior:

```sh
make sentry-api-cf-dev
```

That runs `wrangler dev` for the Worker. For ClickHouse-backed full-stack work,
also arrange the required access to the ClickHouse endpoint on the intelligence
box.

## Useful Checks

Run the comment overlay unit tests:

```sh
make observatory-dev-test
```

Smoke the local harness manually:

```sh
PORT=8791 make observatory-dev
curl -s http://localhost:8791/ | rg '__OBSERVATORY_WS_BASE|__livereload|dev-annotate'
curl -s http://localhost:8791/__dev/comments
curl -s -o /tmp/observatory-networks.json -w '%{http_code} %{size_download}\n' \
  http://localhost:8791/v1/networks
```

Stop the server with `Ctrl-C`.
