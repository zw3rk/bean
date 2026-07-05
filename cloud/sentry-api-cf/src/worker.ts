// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// bean-sentry public API — a read-only Cloudflare Worker over the sentry ClickHouse (Phase 4). It
// queries ClickHouse's HTTP interface (fronted by caddy at intel.kalxas.com/clickhouse) as the
// sentry_ro user, so the box stays write-protected and the analytics are served from the global edge
// with CORS for the observatory SPA. Raw block/tx bodies are not served here — the coordinator's
// public GET /v1/bodies serves those, content-addressed + edge-cached.
//
//   GET /v1/health                 → liveness
//   GET /v1/status                 → liveness + public deploy metadata
//   GET /v1/networks               → per-network event/sensor counts + latest
//   GET /v1/sensors                → per-sensor activity (the capture fleet)
//   GET /v1/forks                  → recent fork events (competing tips / rollbacks / resolutions)
//   GET /v1/diffusion              → block propagation spread across sensors (p50/p90/p99 ms)
//   GET /v1/blocks/<blockHash>     → a block's contents (tx-ids) + how many sensors saw it
//   GET /v1/tx/<txId>              → which captured block(s) a tx landed in
//   GET /v1/tx-validation          → deep dry-run validator: per-network accept/reject + recent rejects
//   GET /v1/chain                  → the windowed prev-hash DAG + fork verdicts + settle depth K
//   GET /v1/dex/coverage           → implemented DEX decoders, public row set, and backfill caveat
//   GET /v1/dex/orderbook/fills    → future order-book fills, separate from AMM swaps
//
// A cron trigger (scheduled) posts each new deep-validator REJECT to Telegram when
// TELEGRAM_BOT_TOKEN + TELEGRAM_CHAT_ID are configured (ADR-0025 #89 reject alerting).

import { validateNetwork } from "./chain-sql.ts";
import { query, insert } from "./clickhouse.ts";
import { COORDINATOR_URL, CORS, handleRest, json, type RestEnv } from "./rest.ts";
import { handleMcp } from "./mcp.ts";
import { writeRouteCors } from "./cors.ts";

/** The two bearer-gated WRITE routes (ADR-0026 §B-v3). Their CORS is scoped to the Kalxas origins
 *  (M-2), unlike the public GET analytics routes which stay wildcard `*`. */
const WRITE_ROUTES = new Set(["/v1/stream/ingest", "/v1/stream/pending-order"]);

// B3 (R5, denial-of-wallet). The COMPLETE set of query params the worker reads (every
// `searchParams.get` across src/). Any other param is ignored when building the edge-cache KEY, so a
// `?x=random` cache-buster maps to the SAME cache entry (a HIT) instead of forcing a fresh ClickHouse
// miss on every request — the cheapest denial-of-wallet vector.
const CACHE_KEY_PARAMS = ["dex", "hash", "interval", "limit", "minutes", "name", "network", "pair", "policy", "tx"];

// The content-addressed immutable routes have a small fixed param set and are the most aggressively
// cached (immutable, 1-day) — so an UNKNOWN param there is rejected outright (400), not just ignored.
const IMMUTABLE_ROUTE_PARAMS: Record<string, Set<string>> = {
  "/v1/block-contents": new Set(["network", "hash"]),
  "/v1/tx-detail": new Set(["network", "hash", "tx"]),
};

/** A normalized cache key: same origin+path, only the allowlisted params (sorted), unknown params
 *  dropped. `handleRest` still sees the ORIGINAL request, so the response is unchanged — only the
 *  cache key is normalized, so a cache-busting query string can't multiply origin misses (B3/R5). */
export function cacheKeyFor(url: URL): Request {
  const norm = new URL(url.origin + url.pathname);
  for (const k of CACHE_KEY_PARAMS) {
    const v = url.searchParams.get(k);
    if (v !== null) norm.searchParams.set(k, v);
  }
  norm.searchParams.sort();
  return new Request(norm.toString(), { method: "GET" });
}

/** For the immutable content-addressed routes, reject any unknown query param (400) — prevents both
 *  cache-busting and probing on the most-cached routes. null when every param is allowed. */
export function rejectUnknownImmutableParams(url: URL): Response | null {
  const allowed = IMMUTABLE_ROUTE_PARAMS[url.pathname];
  if (!allowed) return null;
  for (const key of url.searchParams.keys()) {
    if (!allowed.has(key)) return json({ error: "unknown query parameter" }, 400);
  }
  return null;
}

/** G1: a 503 "degraded" response with Retry-After. Public read routes, so a wildcard CORS is fine. */
function degraded503(mode: string): Response {
  return new Response(JSON.stringify({ error: "service temporarily degraded", mode }), {
    status: 503,
    headers: { "content-type": "application/json", "retry-after": "30", "access-control-allow-origin": "*" },
  });
}

// The Durable Object class must be exported from the Worker entrypoint for its binding (ADR-0026 —
// the per-network live-chain streaming hub).
export { ChainHubDO } from "./chain-hub-do.ts";
import { authMatches, isPendingOrderEvent } from "./chain-hub-do.ts";
import { decodeBlockContents, decodeTxDetail } from "./block-contents.ts";
import { fetchWithTimeout } from "./http.ts";
import { readDegradeFlags, degradeRejects } from "./degrade.ts";

export interface Env extends RestEnv {
  // Write user (sentry_anchor) for the cron's known-script registry population (#73). CLICKHOUSE_WRITE_USER
  // is a [vars] entry; CLICKHOUSE_WRITE_PASSWORD a secret. UNSET ⇒ the cron skips registry writes.
  CLICKHOUSE_WRITE_USER?: string;
  CLICKHOUSE_WRITE_PASSWORD?: string;
  CHAIN_HUB_DO: DurableObjectNamespace; // per-network live-chain SSE/WS hub (one DO id per network)
  ASSETS: Fetcher; // static SPA assets (./public); served via env.ASSETS.fetch so run_worker_first can gate them
  DEGRADE_KV?: KVNamespace; // G1: operator kill-switch flags (key `flags`); fail-safe when absent
  // Optional reject-alerting (ADR-0025 #89): when both are set, the cron posts new deep-validator
  // rejects to Telegram. Set via `wrangler secret put TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID`.
  TELEGRAM_BOT_TOKEN?: string;
  TELEGRAM_CHAT_ID?: string;
  // The cron window (minutes) to scan for new rejects; should be ≥ the cron interval. Default 6.
  ALERT_WINDOW_MINUTES?: string;
  // The ingest→hub PUSH bearer (ADR-0026 §B-v3, #20): the fleet secret `sentry-ingest` presents on
  // `POST /v1/stream/ingest`. UNSET ⇒ the push endpoint is closed (every push → 401). A secret, set
  // via `wrangler secret put STREAM_INGEST_TOKEN` — never a [vars] entry.
  STREAM_INGEST_TOKEN?: string;
  // Public deploy evidence metadata. These are optional so local/dev workers still start; production
  // deploys should set at least WORKER_VERSION and preferably WORKER_GIT_SHA/WORKER_DEPLOYED_AT.
  WORKER_VERSION?: string;
  WORKER_GIT_SHA?: string;
  WORKER_DEPLOYED_AT?: string;
  WORKER_BUILD_ID?: string;
  // Optional comma-separated browser origins that may call the public read-only MCP endpoint.
  MCP_ALLOWED_ORIGINS?: string;
  // Private-beta stealth toggle. "on" ⇒ every human/API surface is hidden behind a 503 "temporarily
  // unavailable" page (X-Robots-Tag: noindex) unless the request carries HTTP Basic `kalxas:beta`.
  // Set in wrangler.toml [vars]; flip to "off"/remove at public launch. Exemptions: machine push,
  // CORS preflight, the /v1/stream WS feed, and /robots.txt (served as Disallow: / while enabled).
  BETA_STEALTH?: string;
}

// ── Private-beta stealth gate ────────────────────────────────────────────────────────────────────
// Kalxas is pre-launch. Unless a request carries HTTP Basic auth `kalxas:beta`, every human/API surface
// below is hidden behind a minimal "temporarily unavailable" page (**503 + X-Robots-Tag: noindex** — a
// crawler sees a transient outage, never the product, so we don't get indexed pre-launch). Casual
// visitors + crawlers never see a prompt. A beta user authenticates with HTTP Basic `kalxas:beta` at
// **`/login`** — the ONE path that issues a 401 + WWW-Authenticate challenge (the browser's native
// username/password prompt), then sets a session cookie and redirects to `/`. `curl -u kalxas:beta`
// works on any request too. EXEMPT from the gate: the bearer-gated machine push routes,
// CORS preflights, `/robots.txt`, and the live-feed WebSocket (`/v1/stream`) — browsers don't send
// stored basic-auth on a WS handshake, so gating it would break the feed for authed beta users too, and
// it carries only public chain data + isn't crawlable.
const BETA_USER = "kalxas";
const BETA_PASS = "beta";
// The unlock cookie's value = base64 of the creds, so it is only forgeable by someone who already knows
// kalxas:beta (the whole point). A browser receives it from the `?beta=<pass>` link (see the gate below).
const BETA_TOKEN = btoa(`${BETA_USER}:${BETA_PASS}`);
function isBetaAuthed(req: Request): boolean {
  // (a) HTTP Basic kalxas:beta — for curl / API clients.
  const h = req.headers.get("Authorization");
  if (h && h.startsWith("Basic ")) {
    try {
      const decoded = atob(h.slice(6).trim());
      const i = decoded.indexOf(":");
      if (i >= 0 && decoded.slice(0, i) === BETA_USER && decoded.slice(i + 1) === BETA_PASS) return true;
    } catch {
      /* malformed base64 → not authed via Basic */
    }
  }
  // (b) the unlock cookie a browser received from the `?beta=<pass>` link — no login prompt needed.
  return (req.headers.get("Cookie") ?? "").split(/;\s*/).includes("kx_beta=" + BETA_TOKEN);
}
const STEALTH_HTML = `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex, nofollow">
<title>Kalxas — temporarily unavailable</title>
<style>
  html,body{height:100%}
  body{margin:0;color:#111;background:#fff;
    font-family:system-ui,-apple-system,"Segoe UI",Roboto,Helvetica,Arial,sans-serif,"Apple Color Emoji","Segoe UI Emoji"}
  .wrap{box-sizing:border-box;min-height:100vh;min-height:100dvh;display:flex;align-items:center;justify-content:center;text-align:center;padding:24px}
  .row{display:flex;align-items:center}
  .tag{margin:0 20px 0 0;padding:0 22px 0 0;font-size:20px;font-weight:600;line-height:44px;
    letter-spacing:.14em;border-right:1px solid rgba(0,0,0,.28)}
  .msg{text-align:left}
  .msg h1{font-size:14px;font-weight:400;line-height:1.5;margin:0}
  .msg p{font-size:12px;line-height:1.5;margin:5px 0 0;opacity:.5}
  @media (prefers-color-scheme:dark){body{color:#eee;background:#000}.tag{border-right-color:rgba(255,255,255,.28)}}
  /* Wordmark glitch — a letter occasionally flickers to its Greek twin (together they spell Κάλχας, the
     seer Calchas). Zero layout shift: the Greek twin is an absolutely-positioned overlay (never affects
     width); the jitter is transform/filter only. Greek inherits the wordmark's own system font. */
  .kl{display:inline-block;position:relative}
  .kl-g{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;opacity:0;pointer-events:none}
  .kl.glitch .kl-l{opacity:0}
  .kl.glitch .kl-g{opacity:1;animation:kxj 140ms linear}
  @keyframes kxj{0%{transform:translateX(0);filter:none}20%{transform:translateX(1.5px);filter:blur(.4px)}55%{transform:translateX(-1px);filter:blur(.25px)}80%{transform:translateX(.5px);filter:none}100%{transform:translateX(0);filter:none}}
  @media(prefers-reduced-motion:reduce){.kl.glitch .kl-l{opacity:1}.kl.glitch .kl-g{opacity:0;animation:none}}
</style></head><body>
  <div class="wrap"><div class="row">
    <div class="tag"><span class="kl"><span class="kl-l">K</span><span class="kl-g">Κ</span></span><span class="kl"><span class="kl-l">A</span><span class="kl-g">ά</span></span><span class="kl"><span class="kl-l">L</span><span class="kl-g">λ</span></span><span class="kl"><span class="kl-l">X</span><span class="kl-g">χ</span></span><span class="kl"><span class="kl-l">A</span><span class="kl-g">α</span></span><span class="kl"><span class="kl-l">S</span><span class="kl-g">ς</span></span></div>
    <div class="msg"><h1>Temporarily unavailable.</h1><p>Back soon.</p></div>
  </div></div>
<script>
(function(){if(window.matchMedia('(prefers-reduced-motion:reduce)').matches)return;
var s=document.querySelectorAll('.tag .kl'),W=[1,2,3,1,2,3];
function pick(){var t=0,r,i;for(i=0;i<W.length;i++)t+=W[i];r=Math.random()*t;for(i=0;i<W.length;i++){r-=W[i];if(r<=0)return i}return W.length-1}
function tick(){setTimeout(function(){var n=s[pick()];n.classList.add('glitch');setTimeout(function(){n.classList.remove('glitch')},180+Math.random()*160);tick()},2000+Math.random()*4000)}
tick()}());
</script>
</body></html>`;
function stealthResponse(): Response {
  return new Response(STEALTH_HTML, {
    status: 503,
    headers: {
      "content-type": "text/html; charset=utf-8",
      // 503 + noindex (NOT a 401 login prompt, which would announce a gated product) — a crawler sees a
      // transient outage and does NOT index/de-list us; a beta user gets in via the ?beta=<pass> unlock
      // link (sets a cookie), never a prompt. no-store so no edge/browser cache pins the page.
      "x-robots-tag": "noindex, nofollow",
      "retry-after": "3600",
      "cache-control": "no-store",
    },
  });
}

export default {
  async fetch(req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(req.url);
    // www is not canonical — 301 to the bare apex (apex-canonical, matching the platform's bare hosts),
    // preserving path + query. Done here rather than a CF Dynamic Redirect rule (token scope we lack).
    if (url.hostname === "www.kalxas.com") {
      return Response.redirect("https://kalxas.com" + url.pathname + url.search, 301);
    }
    // Private-beta stealth (see the block above the handler). A single wrangler `[vars]` toggle,
    // BETA_STEALTH="on", enables it in production; flip it to "off" (or remove it) at launch — no code
    // change. Absent in test `fakeEnv()`, so the functional tests run against the ungated worker.
    if (env.BETA_STEALTH === "on") {
      const authed = isBetaAuthed(req);
      // Beta login entry — the ONLY path that ever prompts. Modern browsers STRIP inline `user:pass@host`
      // URL creds and never send `Authorization` proactively (MDN: HTTP Authentication /
      // https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/Authentication), so a 401 +
      // WWW-Authenticate challenge is the ONLY way to make HTTP Basic (kalxas:beta) work in a browser.
      // Isolating it to /login keeps every OTHER path — what casual visitors + crawlers hit — a
      // prompt-free "back soon" page. On success set a cookie so the rest of the session never re-prompts.
      if (url.pathname === "/login") {
        if (authed) {
          return new Response(null, {
            status: 302,
            headers: {
              location: "/",
              "set-cookie": `kx_beta=${BETA_TOKEN}; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=2592000`,
              "cache-control": "no-store",
            },
          });
        }
        return new Response(STEALTH_HTML, {
          status: 401,
          headers: {
            "content-type": "text/html; charset=utf-8",
            "www-authenticate": 'Basic realm="Kalxas", charset="UTF-8"',
            "x-robots-tag": "noindex, nofollow",
            "cache-control": "no-store",
          },
        });
      }
      // Disallow all crawling outright while in stealth (reinforces the per-response 503 + noindex).
      if (url.pathname === "/robots.txt") {
        return new Response("User-agent: *\nDisallow: /\n", {
          headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
        });
      }
      // Exempt: machine push (bearer-gated), CORS preflight, the live WS feed (browsers can't carry
      // basic-auth on a WS handshake). Everything else → the 503 stealth page unless `kalxas:beta` /cookie.
      const isMachinePush =
        req.method === "POST" &&
        (url.pathname === "/v1/stream/ingest" || url.pathname === "/v1/stream/pending-order");
      if (!isMachinePush && url.pathname !== "/v1/stream" && req.method !== "OPTIONS" && !authed) {
        return stealthResponse();
      }
    }
    if (url.pathname === "/mcp") return handleMcp(req, env, ctx);
    if (req.method === "OPTIONS") {
      // The public GET analytics routes stay wildcard `*`; the bearer-gated write routes scope their
      // preflight to the Kalxas origins (M-2) so a hostile page can't preflight-then-write cross-origin.
      const headers = WRITE_ROUTES.has(url.pathname) ? writeRouteCors(req.headers.get("Origin")) : CORS;
      return new Response(null, { headers });
    }
    // The ingest→hub PUSH (ADR-0026 §B-v3, #20): `sentry-ingest` POSTs a freshly-seen block header
    // here in parallel with its ClickHouse write, giving the hub sub-second, poll-free liveness. This
    // is the ONLY write path on the public API — bearer-gated (constant-time; closed when the secret
    // is unset) and routed to the per-network ChainHubDO. Handled BEFORE the GET-only gate below.
    if (
      req.method === "POST" &&
      (url.pathname === "/v1/stream/ingest" || url.pathname === "/v1/stream/pending-order")
    ) {
      if (!authMatches(req.headers.get("Authorization"), env.STREAM_INGEST_TOKEN)) {
        return json({ error: "unauthorized" }, 401);
      }
      let network: string;
      try {
        network = validateNetwork(url.searchParams.get("network") ?? "preview");
      } catch {
        return json({ error: "bad network" }, 400);
      }
      if (url.pathname === "/v1/stream/pending-order") {
        let candidate: unknown;
        try {
          const body = (await req.clone().json()) as { order?: unknown } | unknown;
          candidate = (body as { order?: unknown }).order ?? body;
        } catch {
          return json({ error: "bad body" }, 400);
        }
        if (!isPendingOrderEvent(candidate)) return json({ error: "bad pending order" }, 400);
        if (candidate.network !== network) return json({ error: "wrong network" }, 400);
      }
      const stub = env.CHAIN_HUB_DO.get(env.CHAIN_HUB_DO.idFromName(network));
      return stub.fetch(req);
    }
    if (req.method !== "GET") return json({ error: "method not allowed" }, 405);
    // Static SPA assets (index.html, app.js, css, …) are served THROUGH the Worker (run_worker_first) so
    // the stealth gate above covers the crawlable pages too; env.ASSETS applies public/_headers (CSP).
    // Everything the API doesn't own (non-/v1) is an asset. /mcp was already handled at the top.
    if (!url.pathname.startsWith("/v1")) return env.ASSETS.fetch(req);
    // The SSE stream is long-lived and per-network-stateful — never edge-cached; route it straight to
    // the per-network ChainHubDO (ADR-0026). Validate the network before it becomes a DO id.
    if (url.pathname === "/v1/stream") {
      let network: string;
      try {
        network = validateNetwork(url.searchParams.get("network") ?? "preview");
      } catch {
        return json({ error: "bad network" }, 400);
      }
      // G1: shed NEW live-feed connects in a degraded incident (existing WS clients are unaffected).
      if ((await readDegradeFlags(env)).live_feed_degraded) return degraded503("live_feed_degraded");
      const stub = env.CHAIN_HUB_DO.get(env.CHAIN_HUB_DO.idFromName(network));
      return stub.fetch(req);
    }
    // Reject unknown query params on the immutable content-addressed routes (B3/R5).
    const badParam = rejectUnknownImmutableParams(url);
    if (badParam) return badParam;
    // Edge-cache each endpoint briefly so the observatory's live polling doesn't hit ClickHouse on
    // every viewer × every tick (5 s TTL — fresh enough for a per-block feed, cheap under load). The
    // cache key is NORMALIZED (path + allowlisted params only) so a `?x=` cache-buster can't force a
    // ClickHouse miss (B3/R5); handleRest still computes the response from the original request.
    const cache = caches.default;
    const cacheKey = cacheKeyFor(url);
    const hit = await cache.match(cacheKey);
    if (hit) return hit; // cached responses are always served, even in a degraded mode
    // G1: on a cache MISS honor the operator kill switches — reject uncached expensive work with 503
    // (read the flags only on a miss, so cache hits stay free; fail-safe when KV is absent/erroring).
    if (degradeRejects(url.pathname, await readDegradeFlags(env))) return degraded503("cache_only_or_clickhouse_protection");
    const resp = await handleRest(req, env);
    if (resp.status === 200) ctx.waitUntil(cache.put(cacheKey, resp.clone()));
    return resp;
  },

  // Reject alerting (ADR-0025 #89): on each cron tick, post the deep-validator rejects from the last
  // window to Telegram. A reject is a would-be-invalid tx a peer pushed — the marquee finding. The
  // window slightly exceeds the cron interval so nothing is missed; a rare duplicate is acceptable
  // for an alert (a content-addressed dedupe would need KV state — deferred).
  async scheduled(_event: ScheduledEvent, env: Env, _ctx: ExecutionContext): Promise<void> {
    // Build our own known-script registry from recent block bodies (#73) — best-effort, independent of
    // alerting. Runs every cron tick; ReplacingMergeTree dedupes hashes re-observed across ticks.
    try {
      await populateScriptRegistry(env);
    } catch {
      /* registry population is best-effort — never fail the cron on it */
    }
    if (!env.TELEGRAM_BOT_TOKEN || !env.TELEGRAM_CHAT_ID) return; // alerting not configured
    const mins = Number(env.ALERT_WINDOW_MINUTES ?? "6") || 6;
    const rows = (await query(
      env,
      // Only CONFIRMED, GENUINE rejects: settled=1 (reorg-proof, ADR-0025 §1d) AND reject_class=
      // 'genuine' (all inputs resolved + a rule failed, §6) — never page on a volatile verdict a
      // reorg may flip, nor on an 'unresolved_input' reject that is just UTxO-lag during catch-up.
      `SELECT network, tx_id, tip_slot, reject_reason
       FROM sentry.tx_validation_result FINAL
       WHERE result = 'reject' AND settled = 1 AND reject_class = 'genuine'
         AND validated_at > now() - INTERVAL ${mins} MINUTE
       ORDER BY validated_at DESC LIMIT 20`,
    )) as Array<{ network: string; tx_id: string; tip_slot: number; reject_reason: string }>;
    for (const r of rows) {
      const tx = r.tx_id.length > 16 ? r.tx_id.slice(0, 16) + "…" : r.tx_id;
      await telegram(
        env,
        `🛑 bean-sentry deep-validator REJECT\n${r.network} · tx ${tx}\n@tip slot ${r.tip_slot}\n${r.reject_reason}`,
      );
    }
  },
};

/** Post a message to the configured Telegram chat (best-effort; errors are swallowed). */
async function telegram(env: Env, text: string): Promise<void> {
  try {
    await fetch(`https://api.telegram.org/bot${env.TELEGRAM_BOT_TOKEN}/sendMessage`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ chat_id: env.TELEGRAM_CHAT_ID, text, disable_web_page_preview: true }),
    });
  } catch {
    /* alerting is best-effort — never let a Telegram hiccup fail the cron */
  }
}

/** Populate the known-script registry (#73): per network, take the most-recent distinct block hashes,
 * fetch each body from the coordinator (R2, edge-cached), decode every tx's witness scripts, and upsert
 * the distinct (network, hash, type) into sentry.script_registry. Bounded per tick; ReplacingMergeTree
 * dedupes across ticks. Best-effort — a missing body / undecodable block / write failure is skipped. */
async function populateScriptRegistry(env: Env): Promise<void> {
  if (!env.CLICKHOUSE_WRITE_USER || !env.CLICKHOUSE_WRITE_PASSWORD) return; // writer not configured
  const writeEnv = {
    CLICKHOUSE_URL: env.CLICKHOUSE_URL,
    CLICKHOUSE_WRITE_USER: env.CLICKHOUSE_WRITE_USER,
    CLICKHOUSE_WRITE_PASSWORD: env.CLICKHOUSE_WRITE_PASSWORD,
  };
  const seen = new Map<string, { network: string; hash: string; type: string }>(); // dedupe within the tick
  for (const network of ["preview", "preprod", "mainnet"]) {
    let rows: Array<{ h: string }>;
    try {
      rows = (await query(
        env,
        `SELECT JSONExtractString(payload, 'block_hash') AS h, max(observed_at) AS t
         FROM sentry.events
         WHERE event_kind = 'block_header_seen' AND network = '${network}'
           AND observed_at > now() - INTERVAL 30 MINUTE
         GROUP BY h ORDER BY t DESC LIMIT 6`,
      )) as Array<{ h: string }>;
    } catch {
      continue; // skip a network whose query fails
    }
    for (const { h } of rows) {
      if (!/^[0-9a-f]{64}$/.test(h)) continue;
      let bytes: Uint8Array;
      try {
        // Bounded (M-5): the cron must not hang on a slow coordinator — an abort is caught here and the
        // block skipped (registry population is best-effort), so one stuck body can't wedge the tick.
        const body = await fetchWithTimeout(`${COORDINATOR_URL}/v1/bodies/${network}/block/${h}`);
        if (!body.ok) continue;
        bytes = new Uint8Array(await body.arrayBuffer());
      } catch {
        continue;
      }
      let txCount: number;
      try {
        txCount = decodeBlockContents(bytes).txCount;
      } catch {
        continue; // non-Conway era / undecodable
      }
      for (let i = 0; i < txCount; i++) {
        try {
          for (const s of decodeTxDetail(bytes, i).scripts) {
            seen.set(`${network}:${s.hash}`, { network, hash: s.hash, type: s.type });
          }
        } catch {
          /* skip an undecodable tx */
        }
      }
    }
  }
  if (seen.size === 0) return;
  const values = [...seen.values()]
    .map((s) => `('${s.network}','${s.hash}','${s.type}',now())`)
    .join(",");
  await insert(
    writeEnv,
    `INSERT INTO sentry.script_registry (network, script_hash, script_type, last_seen) VALUES ${values}`,
  );
}
