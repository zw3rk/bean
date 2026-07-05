// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Observatory SPA fast-iteration dev server — zero external dependencies (node >=18 built-ins only).
//
// Serves cloud/sentry-api-cf/public/ as a static SPA on PORT (default 8788) with:
//   - REST proxy: /v1/* → https://sentry-api.kalxas.com/v1/* with Basic auth injected (kalxas:beta).
//     The browser sees same-origin JSON so the SPA's fetch() calls work without CORS.
//   - WS override: the dev server injects window.__OBSERVATORY_WS_BASE='wss://sentry-api.kalxas.com'
//     into index.html so chain-stream.js opens the WebSocket directly at prod (stealth-exempt — no
//     auth on /v1/stream). No WS proxying needed.
//   - Live-reload: SSE endpoint /__livereload + fs.watch(public/) push events.
//       .css change  → hot-swap the matching <link> (no full reload — keeps page state)
//       .js / .html  → location.reload()
//     Rapid saves are debounced (50 ms).
//   - Comment overlay (Phase 2): Figma-style pin-and-comment loop.
//       POST /__dev/comment   → append a comment to .observatory-dev/comments.jsonl
//       GET  /__dev/comments  → return latest-status-per-id as a JSON array
//       POST /__dev/resolve   → mark a comment resolved (last-status-wins in the jsonl)
//     The dev-annotate.js overlay (injected into index.html) drives this from the browser.
//     The .observatory-dev/ directory is git-ignored.
//
// Usage:
//   node scripts/observatory-dev.mjs            # PORT=8788 (default)
//   PORT=9000 node scripts/observatory-dev.mjs  # custom port
//
// Full-stack (Worker + ClickHouse): use `make sentry-api-cf-dev` (wrangler dev) + an SSH tunnel to
// ClickHouse on the intelligence box instead. This server is SPA-only (REST + WS proxied to prod).

import http from "node:http";
import https from "node:https";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { latestComments } from "./observatory-dev-core.mjs";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, "..");
const PUBLIC_DIR = path.join(REPO_ROOT, "cloud", "sentry-api-cf", "public");
const PROD_API = "https://sentry-api.kalxas.com";
// HTTP Basic credentials for the private-beta stealth gate (kalxas:beta).
const BASIC_AUTH = "Basic " + Buffer.from("kalxas:beta").toString("base64");
const PORT = parseInt(process.env.PORT || "8788", 10);
const LIVERELOAD_PATH = "/__livereload";
const DEBOUNCE_MS = 50;

// ── Comment store paths ────────────────────────────────────────────────────────────────────────────

/** Local dev-only directory (git-ignored) that holds the comment queue. */
const DEV_DIR = path.join(REPO_ROOT, ".observatory-dev");
const COMMENTS_FILE = path.join(DEV_DIR, "comments.jsonl");

/** Ensure .observatory-dev/ exists (idempotent). */
function ensureDevDir() {
  if (!fs.existsSync(DEV_DIR)) fs.mkdirSync(DEV_DIR, { recursive: true });
}

/**
 * Append a single JSON record as a newline-terminated line to the comments file.
 * Creates the file (and parent dir) on first call.
 *
 * @param {object} record
 */
function appendCommentLine(record) {
  ensureDevDir();
  fs.appendFileSync(COMMENTS_FILE, JSON.stringify(record) + "\n", "utf8");
}

/**
 * Read comments.jsonl and return the current merged state (latest status per id).
 * Delegates to the pure latestComments() from observatory-dev-core.mjs.
 *
 * @returns {object[]}
 */
function readComments() {
  if (!fs.existsSync(COMMENTS_FILE)) return [];
  const lines = fs.readFileSync(COMMENTS_FILE, "utf8").split("\n");
  return latestComments(lines);
}

/** Consume the request body as a parsed JSON object (rejects on bad JSON). */
function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      try { resolve(JSON.parse(Buffer.concat(chunks).toString("utf8"))); }
      catch (e) { reject(e); }
    });
    req.on("error", reject);
  });
}

/** Generate a collision-resistant comment id. */
function randomId() {
  return "c-" + Date.now() + "-" + Math.random().toString(36).slice(2, 8);
}

// ── MIME types ─────────────────────────────────────────────────────────────────────────────────────

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js":   "application/javascript; charset=utf-8",
  ".mjs":  "application/javascript; charset=utf-8",
  ".css":  "text/css; charset=utf-8",
  ".svg":  "image/svg+xml",
  ".json": "application/json; charset=utf-8",
  ".png":  "image/png",
  ".ico":  "image/x-icon",
  ".txt":  "text/plain; charset=utf-8",
};

function mimeFor(filePath) {
  return MIME[path.extname(filePath).toLowerCase()] || "application/octet-stream";
}

// ── live-reload SSE hub ────────────────────────────────────────────────────────────────────────────

/** All currently-connected SSE clients. */
const lrClients = new Set();

/**
 * Send a live-reload event to every connected browser.
 * @param {"css"|"js"|"html"} kind
 * @param {string} file  the basename of the changed file
 */
function broadcastReload(kind, file) {
  const data = JSON.stringify({ kind, file });
  const msg = `data: ${data}\n\n`;
  for (const res of lrClients) {
    try { res.write(msg); } catch { lrClients.delete(res); }
  }
}

/** Watch public/ and broadcast on change (debounced). */
let debounceTimer = null;
let pendingEvent = null;

fs.watch(PUBLIC_DIR, { recursive: true }, (_eventType, filename) => {
  if (!filename) return;
  const ext = path.extname(filename).toLowerCase();
  const kind = ext === ".css" ? "css" : ext === ".html" ? "html" : "js";
  pendingEvent = { kind, file: filename };
  clearTimeout(debounceTimer);
  debounceTimer = setTimeout(() => {
    if (pendingEvent) {
      console.log(`[lr] ${pendingEvent.kind} change: ${pendingEvent.file}`);
      broadcastReload(pendingEvent.kind, pendingEvent.file);
    }
    pendingEvent = null;
  }, DEBOUNCE_MS);
});

// ── live-reload injection snippet ─────────────────────────────────────────────────────────────────

/**
 * Snippet injected before </head> in index.html:
 *   1. Sets window.__OBSERVATORY_WS_BASE so chain-stream.js opens the WS at prod.
 *   2. Live-reload EventSource (css hot-swap / js+html full reload).
 *   3. Loads the comment-overlay (dev-annotate.js) which is a no-op in production
 *      because it guards on window.__OBSERVATORY_WS_BASE being present.
 */
const INJECT_SCRIPT = `<script>
/* observatory-dev — injected by scripts/observatory-dev.mjs; absent in production */
window.__OBSERVATORY_WS_BASE = 'wss://sentry-api.kalxas.com';
(function() {
  var es = new EventSource('${LIVERELOAD_PATH}');
  es.onmessage = function(e) {
    var d;
    try { d = JSON.parse(e.data); } catch { return; }
    if (d.kind === 'css') {
      /* hot-swap: re-set the href with a cache-buster query so the browser re-fetches the
         stylesheet in place — no reload, page state (scroll, open panels) is preserved. */
      var basename = d.file.split('/').pop();
      document.querySelectorAll('link[rel="stylesheet"]').forEach(function(link) {
        if (link.href && link.href.split('?')[0].endsWith(basename)) {
          link.href = link.href.split('?')[0] + '?t=' + Date.now();
          console.log('[lr] hot-swapped', basename);
        }
      });
    } else {
      console.log('[lr] reloading for', d.file);
      location.reload();
    }
  };
  es.onerror = function() { /* silently retry — EventSource reconnects automatically */ };
})();
</script>
<script defer src="/dev-annotate.js"></script>
</head>`;

// ── REST proxy helper ──────────────────────────────────────────────────────────────────────────────

/**
 * Forward a /v1/* request to the production API and stream the response back.
 * Injects Basic auth so the stealth gate passes; strips hop-by-hop headers.
 *
 * @param {http.IncomingMessage} req
 * @param {http.ServerResponse}  res
 */
function proxyV1(req, res) {
  const targetUrl = new URL(PROD_API + req.url);
  const options = {
    hostname: targetUrl.hostname,
    port: 443,
    path: targetUrl.pathname + targetUrl.search,
    method: req.method,
    headers: {
      ...req.headers,
      host: targetUrl.hostname,           // replace the localhost host header
      authorization: BASIC_AUTH,          // inject beta-auth
      // strip compression — we want plain bytes to stream through unchanged
      "accept-encoding": "identity",
    },
  };
  // remove hop-by-hop headers that must not be forwarded
  delete options.headers.connection;
  delete options.headers["keep-alive"];
  delete options.headers["transfer-encoding"];

  const proxyReq = https.request(options, (proxyRes) => {
    const forwardHeaders = { ...proxyRes.headers };
    // remove hop-by-hop from response too
    delete forwardHeaders.connection;
    delete forwardHeaders["keep-alive"];
    delete forwardHeaders["transfer-encoding"];
    // CORS: same-origin from browser perspective; add a permissive header just in case
    forwardHeaders["access-control-allow-origin"] = "*";

    res.writeHead(proxyRes.statusCode, forwardHeaders);
    proxyRes.pipe(res, { end: true });
  });

  proxyReq.on("error", (err) => {
    console.error("[proxy] error:", err.message);
    if (!res.headersSent) res.writeHead(502);
    res.end(`proxy error: ${err.message}`);
  });

  // forward any request body (POST etc.)
  req.pipe(proxyReq, { end: true });
}

// ── static file server ─────────────────────────────────────────────────────────────────────────────

/**
 * Serve a file from PUBLIC_DIR.
 * For index.html: inject the live-reload + WS-base script before </head>.
 *
 * @param {string}               filePath  absolute path under PUBLIC_DIR
 * @param {http.ServerResponse}  res
 */
function serveStatic(filePath, res) {
  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404, { "content-type": "text/plain" });
      res.end("not found");
      return;
    }
    const mime = mimeFor(filePath);
    if (filePath.endsWith("index.html")) {
      // inject the live-reload + WS-override snippet right before </head>
      const modified = data.toString("utf8").replace("</head>", INJECT_SCRIPT);
      const buf = Buffer.from(modified, "utf8");
      res.writeHead(200, { "content-type": mime, "content-length": buf.length });
      res.end(buf);
    } else {
      res.writeHead(200, { "content-type": mime, "content-length": data.length });
      res.end(data);
    }
  });
}

// ── JSON response helper ───────────────────────────────────────────────────────────────────────────

function jsonOk(res, data) {
  const buf = Buffer.from(JSON.stringify(data), "utf8");
  res.writeHead(200, {
    "content-type":   "application/json; charset=utf-8",
    "content-length": buf.length,
    "cache-control":  "no-store",
  });
  res.end(buf);
}

function jsonErr(res, status, message) {
  const buf = Buffer.from(JSON.stringify({ error: message }), "utf8");
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "content-length": buf.length });
  res.end(buf);
}

// ── request router ─────────────────────────────────────────────────────────────────────────────────

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://localhost:${PORT}`);
  const pathname = url.pathname;

  // 1. Live-reload SSE endpoint
  if (pathname === LIVERELOAD_PATH) {
    res.writeHead(200, {
      "content-type":  "text/event-stream",
      "cache-control": "no-cache",
      "connection":    "keep-alive",
    });
    res.write("retry: 1000\n\n"); // tell the browser to reconnect after 1 s
    lrClients.add(res);
    req.on("close", () => lrClients.delete(res));
    return;
  }

  // 2. Comment overlay API endpoints (dev-only; never forwarded to prod)
  //
  // POST /__dev/comment — store a new comment from the browser overlay.
  //   Body: {id?, ts?, url, selector, rect:{x,y,w,h}, elementHtml, comment, status?}
  //   The server fills in id and ts if absent.  Returns the stored record.
  if (pathname === "/__dev/comment" && req.method === "POST") {
    readJsonBody(req).then((body) => {
      if (!body.selector || !body.comment || !body.url) {
        return jsonErr(res, 400, "selector, comment, and url are required");
      }
      const record = {
        id:          body.id          || randomId(),
        ts:          body.ts          || new Date().toISOString(),
        url:         body.url,
        selector:    body.selector,
        rect:        body.rect        || {},
        elementHtml: (body.elementHtml || "").slice(0, 500), // cap at 500 chars
        comment:     body.comment,
        status:      body.status      || "open",
      };
      appendCommentLine(record);
      console.log(`[comment] #${record.id} — ${record.selector}: ${record.comment.slice(0, 60)}`);
      jsonOk(res, record);
    }).catch((e) => jsonErr(res, 400, "invalid JSON: " + e.message));
    return;
  }

  // GET /__dev/comments — return latest state for every comment (last-status-wins).
  if (pathname === "/__dev/comments" && req.method === "GET") {
    jsonOk(res, readComments());
    return;
  }

  // POST /__dev/resolve — mark a comment resolved.
  //   Body: {id}
  if (pathname === "/__dev/resolve" && req.method === "POST") {
    readJsonBody(req).then((body) => {
      if (!body.id) return jsonErr(res, 400, "id is required");
      const update = { id: body.id, status: "resolved", ts: new Date().toISOString() };
      appendCommentLine(update);
      console.log(`[comment] resolved #${body.id}`);
      jsonOk(res, update);
    }).catch((e) => jsonErr(res, 400, "invalid JSON: " + e.message));
    return;
  }

  // 3. REST proxy: forward /v1/* to prod (with auth)
  if (pathname.startsWith("/v1/")) {
    proxyV1(req, res);
    return;
  }

  // 4. Static files from public/
  // Map "/" → "index.html", and any path without extension → try index.html
  let filePath = path.join(PUBLIC_DIR, pathname === "/" ? "index.html" : pathname);
  // Security: reject path traversal outside PUBLIC_DIR
  if (!filePath.startsWith(PUBLIC_DIR + path.sep) && filePath !== PUBLIC_DIR) {
    res.writeHead(403); res.end("forbidden"); return;
  }
  // If the resolved path is a directory, serve index.html under it
  if (fs.existsSync(filePath) && fs.statSync(filePath).isDirectory()) {
    filePath = path.join(filePath, "index.html");
  }
  serveStatic(filePath, res);
});

server.listen(PORT, "127.0.0.1", () => {
  const url = `http://localhost:${PORT}`;
  console.log(`\n  🛰  observatory dev server\n`);
  console.log(`  SPA:           ${url}/`);
  console.log(`  REST proxy:    ${url}/v1/* → ${PROD_API}/v1/*  (Basic kalxas:beta)`);
  console.log(`  WS:            wss://sentry-api.kalxas.com/v1/stream  (prod, stealth-exempt)`);
  console.log(`  Live-reload:   ${url}${LIVERELOAD_PATH}  (SSE, recursive watch on public/)`);
  console.log(`  Comment API:   POST /__dev/comment  GET /__dev/comments  POST /__dev/resolve`);
  console.log(`  Comments:      .observatory-dev/comments.jsonl  (git-ignored)\n`);
  console.log(`  CSS changes hot-swap in place; JS/HTML changes trigger a full reload.\n`);
  console.log(`  Stop with Ctrl-C.\n`);
});
