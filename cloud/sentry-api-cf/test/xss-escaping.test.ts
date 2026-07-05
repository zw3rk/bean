// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// F1 (H-3, stored XSS): the observatory concatenates attacker-influenceable on-chain/DB strings into
// innerHTML. A Cardano asset can be minted with a name like `<img src=x onerror=alert(1)>`, and a
// sensor id / pool name / reject reason are equally untrusted. This pins (a) that the shared escaper
// now covers `<>&"'` (the quote gap mattered for attribute contexts) and that the exported render
// helpers route fields through it, and (b) — since index.html's escaping is inline — that the flagged
// fields in index.html are wrapped in esc().

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import {
  escapeHtml,
  renderMempoolPanelHtml,
  formatOutputValueHtml,
} from "../public/panel-format.js";

const XSS = `<img src=x onerror=alert(1)>`;

test("escapeHtml escapes all five HTML-significant chars including quotes", () => {
  assert.equal(escapeHtml(`<img src=x onerror=alert(1)>`), "&lt;img src=x onerror=alert(1)&gt;");
  assert.equal(escapeHtml(`&`), "&amp;");
  assert.equal(escapeHtml(`"`), "&quot;"); // the quote gap the old [&<>]-only escaper missed
  assert.equal(escapeHtml(`'`), "&#39;");
  assert.equal(escapeHtml(`a"b'c<d>e&f`), "a&quot;b&#39;c&lt;d&gt;e&amp;f");
  assert.equal(escapeHtml(null), "");
  assert.equal(escapeHtml(undefined), "");
});

test("escaped output cannot break out of an attribute context (quote-escaped)", () => {
  // A value routed into `title="${escapeHtml(x)}"` must not contain a raw quote that closes the attr.
  const attr = `x" onmouseover="alert(1)`;
  const escaped = escapeHtml(attr);
  assert.ok(!escaped.includes(`"`), "no raw double-quote survives");
  assert.ok(escaped.includes("&quot;"));
});

test("renderMempoolPanelHtml escapes untrusted mempool + overlay fields (no raw <img/onerror)", () => {
  const html = renderMempoolPanelHtml(
    [{ tx_id: "aa", output_index: 0, dex: XSS, status: "pending", last_seen: "2026-01-01T00:00:00Z" }],
    [{ tx_id: "bb", sensors: XSS, have_body: 0, last_seen: "2026-01-01T00:00:00Z" }],
  );
  // The security property is that no raw `<img` TAG reaches the DOM — the escaped payload still carries
  // the inert `onerror=alert(1)` TEXT (escaping targets `<>&"'`, not `=`), which cannot execute without a tag.
  assert.ok(!html.includes("<img"), "no raw <img tag reaches the DOM");
  assert.ok(html.includes("&lt;img"), "the payload is present but escaped");
});

test("formatOutputValueHtml escapes token lines (no raw markup)", () => {
  const html = formatOutputValueHtml({ coin: 1000000, tokens: [{ amount: 1, name: XSS, policy: "aa" }] }, (c) => `${c} A`);
  assert.ok(!html.includes("<img"), "token name markup is escaped");
  assert.ok(html.includes("&lt;img"));
});

// ── source-grep: flagged fields are wrapped in esc() in the external JS modules ──────────────────
// F2 extracted the inline scripts into public/panels-render.js (renderPanels, sensor map) and
// public/app.js (block-detail, tx-detail, network selector), so the grep assertions follow them.
// index.html now contains no inline executable script; index.html is still checked to confirm that.

const INDEX_HTML = readFileSync(fileURLToPath(new URL("../public/index.html", import.meta.url)), "utf8");
const PANELS_RENDER_JS = readFileSync(fileURLToPath(new URL("../public/panels-render.js", import.meta.url)), "utf8");
const APP_JS = readFileSync(fileURLToPath(new URL("../public/app.js", import.meta.url)), "utf8");

test("panels-render.js wraps reject_reason and sensor_id in esc()", () => {
  assert.ok(PANELS_RENDER_JS.includes("esc((r.reject_reason"), "reject_reason escaped");
  assert.ok(PANELS_RENDER_JS.includes("esc(s.sensor_id)"), "sensor_id escaped");
});

test("app.js wraps the four flagged fields (asset name, pool name, block hash, pool ticker) in esc()", () => {
  // #2a moved block attribution from the top-100 `pinfo` (window.__poolBy) to the block's own resolved
  // ticker/pool_name (local `ticker`/`poolName`, from data-ticker/data-pool-name). Both are still
  // attacker-influenceable (a pool sets its own metadata) and MUST stay escaped — only the var changed.
  assert.ok(APP_JS.includes("esc(t.name || t.policy.slice(0, 10)"), "mint asset name escaped");
  assert.ok(APP_JS.includes("esc(poolName)"), "pool_name escaped");
  assert.ok(APP_JS.includes("esc(d.hash)"), "block hash escaped");
  assert.ok(APP_JS.includes("esc(ticker)"), "pool ticker escaped");
});

test("app.js escapes sibling on-chain/DB strings in block-detail + tx-detail renderers", () => {
  assert.ok(APP_JS.includes("esc(d.prev)"), "prev hash escaped");
  assert.ok(APP_JS.includes("esc(shortAddr(o.addr))"), "output address escaped");
  assert.ok(APP_JS.includes("esc(s.type)"), "script type escaped");
});

test("index.html contains no inline executable <script> block (F2: all JS moved to external modules)", () => {
  // After F2 the only <script> tags in index.html are external src= references; no inline JS.
  // A strict CSP (script-src 'self') depends on this invariant.
  const scriptTags = INDEX_HTML.match(/<script\b[^>]*>/g) || [];
  for (const tag of scriptTags) {
    assert.ok(tag.includes("src="), `every <script> tag must be external (src=): found inline tag: ${tag}`);
  }
});

test("index.html no longer interpolates the flagged fields raw", () => {
  assert.ok(!INDEX_HTML.includes("${t.name || t.policy.slice(0, 10)"), "no raw asset name");
  assert.ok(!INDEX_HTML.includes(">${s.sensor_id}<"), "no raw sensor id");
  assert.ok(!INDEX_HTML.includes("${(r.reject_reason || \"\").slice(0, 80)}"), "no raw reject reason");
  assert.ok(!INDEX_HTML.includes('data-net="${n.network}"'), "network attr escaped (quote-context)");
});

// ── F3 (H-3): Content-Security-Policy via Workers Static Assets _headers ────────────────────────
// public/_headers is the documented mechanism for attaching HTTP response headers to static asset
// responses in Cloudflare Workers Static Assets (analogous to Pages _headers). It applies only to
// asset responses; the /v1/* Worker-handled routes are unaffected. The CSP here is the XSS
// defense-in-depth layer that enforces at the browser level what F1/F2 did at the source level.

const HEADERS_FILE = readFileSync(fileURLToPath(new URL("../public/_headers", import.meta.url)), "utf8");
// The expected CSP value — must match public/_headers exactly (the delivery line, not comments).
const EXPECTED_CSP =
  "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
  "connect-src 'self' https://sentry-api.kalxas.com wss://sentry-api.kalxas.com; " +
  "img-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'";

test("public/_headers exists and delivers a Content-Security-Policy on /*", () => {
  assert.ok(HEADERS_FILE.includes("/*"), "_headers has a /* route");
  assert.ok(
    HEADERS_FILE.includes("Content-Security-Policy:"),
    "_headers sets Content-Security-Policy",
  );
});

test("_headers CSP blocks inline scripts (script-src 'self', no unsafe-inline)", () => {
  // The entire CSP value must be present verbatim so a partial edit can't silently weaken it.
  assert.ok(HEADERS_FILE.includes(EXPECTED_CSP), `expected CSP string not found in _headers.\nExpected: ${EXPECTED_CSP}`);
  // script-src 'self' with no 'unsafe-inline' — the critical invariant F2 created.
  assert.ok(!HEADERS_FILE.includes("script-src 'unsafe-inline'"), "script-src must not allow unsafe-inline");
  assert.ok(!HEADERS_FILE.includes("script-src 'unsafe-eval'"), "script-src must not allow unsafe-eval");
});

test("_headers CSP covers every origin the SPA actually connects to", () => {
  // API fetch() and WebSocket origins (app.js: const API = "https://sentry-api.kalxas.com").
  assert.ok(HEADERS_FILE.includes("https://sentry-api.kalxas.com"), "connect-src covers the HTTPS API origin");
  assert.ok(HEADERS_FILE.includes("wss://sentry-api.kalxas.com"), "connect-src covers the WSS stream origin");
});

test("_headers CSP includes anti-clickjacking and base-injection guards", () => {
  // frame-ancestors and base-uri are not covered by default-src; they need explicit listing.
  assert.ok(HEADERS_FILE.includes("frame-ancestors 'none'"), "frame-ancestors 'none' prevents clickjacking");
  assert.ok(HEADERS_FILE.includes("base-uri 'none'"), "base-uri 'none' prevents <base href> injection");
  assert.ok(HEADERS_FILE.includes("object-src 'none'"), "object-src 'none' blocks plugin abuse");
});
