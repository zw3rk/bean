// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Private-beta stealth gate: with BETA_STEALTH="on", every human/API surface is hidden behind a 503
// "temporarily unavailable" page (X-Robots-Tag: noindex, NO login prompt) unless the request is authed —
// either HTTP Basic `kalxas:beta` (curl) or the `kx_beta` unlock cookie a browser gets from the
// `?beta=<pass>` link. Exemptions: the machine push routes, CORS preflight, the /v1/stream WS feed, and
// /robots.txt. The toggle is absent in the other tests' fakeEnv(), so the functional suites run ungated.

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";

const ctx = { waitUntil() {} };
const BASIC = "Basic " + btoa("kalxas:beta");
const WRONG = "Basic " + btoa("kalxas:nope");
const COOKIE = "kx_beta=" + btoa("kalxas:beta"); // what the ?beta=beta unlock sets

function env(stealth: boolean) {
  return {
    ...(stealth ? { BETA_STEALTH: "on" } : {}),
    CLICKHOUSE_URL: "http://clickhouse.invalid",
    CLICKHOUSE_USER: "sentry_ro",
    CLICKHOUSE_PASSWORD: "pw",
    STREAM_INGEST_TOKEN: "stream-token",
    CHAIN_HUB_DO: {
      idFromName(n: string) {
        return n;
      },
      get() {
        return { fetch: async () => new Response("do-ok", { status: 200 }) };
      },
    },
    ASSETS: {
      fetch: async () =>
        new Response("<html>spa</html>", { status: 200, headers: { "content-type": "text/html" } }),
    },
  };
}

async function call(
  path: string,
  opts: { authorization?: string; cookie?: string; stealth?: boolean; method?: string } = {},
): Promise<Response> {
  const headers: Record<string, string> = {};
  if (opts.authorization) headers["Authorization"] = opts.authorization;
  if (opts.cookie) headers["Cookie"] = opts.cookie;
  const req = new Request(`https://sentry.kalxas.com${path}`, { method: opts.method ?? "GET", headers });
  const origFetch = globalThis.fetch;
  const origCaches = (globalThis as any).caches;
  globalThis.fetch = async () =>
    new Response("[]", { status: 200, headers: { "content-type": "application/json" } });
  (globalThis as any).caches = { default: { async match() {}, async put() {} } };
  try {
    return await worker.fetch(req, env(opts.stealth ?? true) as any, ctx as any);
  } finally {
    globalThis.fetch = origFetch;
    (globalThis as any).caches = origCaches;
  }
}

test("stealth on + unauthed → 503 temporarily-unavailable page, noindex, and NO login prompt", async () => {
  const r = await call("/v1/networks");
  assert.equal(r.status, 503);
  assert.match(r.headers.get("x-robots-tag") ?? "", /noindex/);
  assert.equal(r.headers.get("www-authenticate"), null, "no WWW-Authenticate → no browser prompt");
  assert.match(await r.text(), /Temporarily unavailable/);
});

test("stealth on + wrong basic creds → still 503 (not a bypass)", async () => {
  assert.equal((await call("/v1/networks", { authorization: WRONG })).status, 503);
});

test("stealth on + correct kalxas:beta (Basic) → passes the gate", async () => {
  const r = await call("/v1/networks", { authorization: BASIC });
  assert.notEqual(r.status, 503);
});

test("stealth on + unlock cookie → passes the gate (the browser path)", async () => {
  const r = await call("/v1/networks", { cookie: COOKIE });
  assert.notEqual(r.status, 503);
});

test("stealth on + GET /login unauthed → 401 + WWW-Authenticate (the ONLY prompt) + noindex", async () => {
  const r = await call("/login");
  assert.equal(r.status, 401);
  assert.match(r.headers.get("www-authenticate") ?? "", /^Basic /);
  assert.match(r.headers.get("x-robots-tag") ?? "", /noindex/);
});

test("stealth on + GET /login with Basic kalxas:beta → 302 sets the session cookie + redirects to /", async () => {
  const r = await call("/login", { authorization: BASIC });
  assert.equal(r.status, 302);
  assert.equal(r.headers.get("location"), "/");
  const sc = r.headers.get("set-cookie") ?? "";
  assert.match(sc, new RegExp("kx_beta=" + btoa("kalxas:beta").replace(/[+/=]/g, "\\$&")));
  assert.match(sc, /HttpOnly/i);
  assert.match(sc, /Secure/i);
});

test("stealth on + GET /login with wrong Basic → still 401 (re-prompt, not a bypass)", async () => {
  assert.equal((await call("/login", { authorization: WRONG })).status, 401);
});

test("stealth on + GET /login with the cookie already set → 302 to / (no re-prompt)", async () => {
  const r = await call("/login", { cookie: COOKIE });
  assert.equal(r.status, 302);
  assert.equal(r.headers.get("location"), "/");
});

test("stealth on + /robots.txt → Disallow all crawling", async () => {
  const r = await call("/robots.txt");
  assert.equal(r.status, 200);
  assert.match(await r.text(), /User-agent: \*\s*\nDisallow: \//);
});

test("stealth on + /v1/stream WS feed is EXEMPT", async () => {
  assert.notEqual((await call("/v1/stream?network=preview")).status, 503);
});

test("stealth on + machine push (POST /v1/stream/ingest) is EXEMPT → reaches its bearer check, not the gate", async () => {
  const r = await call("/v1/stream/ingest?network=preview", { method: "POST" });
  assert.notEqual(r.status, 503); // 401 from the bearer check (no token), NOT the 503 stealth page
});

test("stealth on + unauthed GET / (the crawlable SPA) → 503 (assets are gated via run_worker_first)", async () => {
  const r = await call("/");
  assert.equal(r.status, 503);
  assert.match(r.headers.get("x-robots-tag") ?? "", /noindex/);
});

test("stealth on + authed GET / → SPA served through the Worker via env.ASSETS", async () => {
  const r = await call("/", { cookie: COOKIE });
  assert.equal(r.status, 200);
  assert.match(await r.text(), /spa/);
});

test("stealth OFF (toggle absent) → unauthed request is NOT gated — the launch switch + why the suites stay green", async () => {
  const r = await call("/v1/networks", { stealth: false });
  assert.notEqual(r.status, 503);
  assert.equal(r.headers.get("x-robots-tag"), null);
});

test("www.kalxas.com → 301 to the bare apex (apex-canonical), preserving path + query", async () => {
  const req = new Request("https://www.kalxas.com/foo?x=1", { method: "GET" });
  const r = await worker.fetch(req, env(true) as any, ctx as any);
  assert.equal(r.status, 301);
  assert.equal(r.headers.get("location"), "https://kalxas.com/foo?x=1");
});
