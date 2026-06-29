// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// bean-sentry-coordinator on Cloudflare (lode/plan/bean-sentry-coordinator.md §4, variant B1).
// Serverless, global-edge, co-located with R2 — and the only component with bucket access.
//
//   GET  /v1/known.bloom?network=&have=   → the rolling known-bodies bloom (304 if not newer)
//   POST /v1/bodies/claim                 → per-id SKIP (already in R2) / UPLOAD (+ signed PUT URL)
//   PUT  /v1/bodies/put?key=&exp=&sig=     → store the body in R2, then update the per-network BloomDO
//
// R2 .head() is the authority (object exists ⇒ known); the bloom is just a pre-filter so most
// announcements never reach `claim`. Content-addressed keys make a double-PUT idempotent. The PUT
// URL is a short-lived HMAC capability — sentries hold no bucket creds. The bloom is kept current
// incrementally by a per-network Durable Object updated on each PUT (no full-bucket rebuild — flat
// cost; lode/research/bean-sentry/coordinator-bloom-cost.md, Approach C); it mirrors to KV, which the
// GET reads, edge-cached.

import { BloomFilter } from "./bloom.ts";
import { decodeClaimRequest, encodeClaimResponse, BLOCK, SKIP, TX, UPLOAD } from "./claim.ts";
import type { ClaimResult } from "./claim.ts";

// The Durable Object class must be exported from the Worker entrypoint for its binding.
export { BloomDO } from "./bloom-do.ts";

export interface Env {
  BUCKET: R2Bucket;
  BLOOM_KV: KVNamespace;
  BLOOM_DO: DurableObjectNamespace; // per-network incremental bloom (one DO id per network)
  AUTH_TOKEN?: string; // bearer for bloom/claim + HMAC key for PUT capabilities
  BLOOM_M?: string; // bits (default 1Mi ≈ 128 KB, ~100k ids @ ~1% FPR)
  BLOOM_K?: string; // hash functions (default 7)
  PUT_TTL_SECONDS?: string; // PUT capability lifetime (default 90)
}

const hex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");

export default {
  async fetch(req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(req.url);
    const method = req.method === "HEAD" ? "GET" : req.method; // HEAD mirrors GET (headers only)
    try {
      if (method === "GET" && url.pathname === "/v1/health") {
        return head(req, json({ status: "ok" }));
      }
      if (url.pathname === "/v1/bodies/put") {
        if (method !== "PUT") return new Response(null, { status: 405 });
        return await putBody(url, req, env, ctx); // capability-checked, not bearer
      }
      if (url.pathname === "/v1/bodies/claim") {
        if (
          env.AUTH_TOKEN &&
          !(await safeEqual(req.headers.get("Authorization") ?? "", `Bearer ${env.AUTH_TOKEN}`))
        ) {
          return new Response("unauthorized", { status: 401 });
        }
        if (method !== "POST") return new Response(null, { status: 405 });
        return await claim(req, url, env);
      }
      // GET /v1/bodies/<network>/<kind>/<idhex> → the raw block/tx CBOR from R2. PUBLIC + edge-cached:
      // the bytes are public on-chain data, content-addressed + immutable; the central enricher fetches
      // them without a bearer (the protected intelligence is the ClickHouse analytics, not raw bodies).
      if (method === "GET" && url.pathname.startsWith("/v1/bodies/"))
        return head(req, await getBody(url, env));
      if (
        env.AUTH_TOKEN &&
        !(await safeEqual(req.headers.get("Authorization") ?? "", `Bearer ${env.AUTH_TOKEN}`))
      ) {
        return new Response("unauthorized", { status: 401 });
      }
      if (method === "GET" && url.pathname === "/v1/known.bloom")
        return head(req, await serveBloom(url, env));
      return new Response("not found", { status: 404 });
    } catch (e) {
      return new Response("error: " + (e as Error).message, { status: 500 });
    }
  },
};

/** For a HEAD request, return the GET response's status + headers with no body; else pass through. */
function head(req: Request, resp: Response): Response {
  return req.method === "HEAD"
    ? new Response(null, { status: resp.status, headers: resp.headers })
    : resp;
}

function json(o: unknown): Response {
  return new Response(JSON.stringify(o), { headers: { "content-type": "application/json" } });
}

async function serveBloom(url: URL, env: Env): Promise<Response> {
  const network = url.searchParams.get("network") ?? "";
  const have = BigInt(url.searchParams.get("have") ?? "0");
  const stored = await env.BLOOM_KV.get(`bloom:${network}`, "arrayBuffer");
  if (!stored) return new Response(null, { status: 304 });
  const bloom = BloomFilter.fromBytes(new Uint8Array(stored));
  if (bloom.generation <= have) return new Response(null, { status: 304 });
  return new Response(bloom.toBytes(), {
    headers: { "content-type": "application/octet-stream", etag: `"${bloom.generation}"` },
  });
}

async function claim(req: Request, url: URL, env: Env): Promise<Response> {
  const request = decodeClaimRequest(new Uint8Array(await req.arrayBuffer()));
  const ttl = parseInt(env.PUT_TTL_SECONDS ?? "90", 10);
  const exp = Math.floor(Date.now() / 1000) + ttl;
  const results: ClaimResult[] = [];
  for (const item of request.items) {
    const key = bodyStoreKeyForClaim(request.network, item.kind, item.id);
    if (!key) return new Response("bad body key", { status: 400 });
    const head = await env.BUCKET.head(key); // R2 is the authority
    if (head) {
      results.push({ id: item.id, decision: SKIP, putUrl: "", expires: 0 });
    } else {
      const sig = await sign(env, key, exp);
      const putUrl = `${url.origin}/v1/bodies/put?key=${encodeURIComponent(key)}&exp=${exp}&sig=${sig}`;
      results.push({ id: item.id, decision: UPLOAD, putUrl, expires: exp });
    }
  }
  return new Response(encodeClaimResponse(results), { headers: { "content-type": "application/cbor" } });
}

async function putBody(url: URL, req: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  const key = url.searchParams.get("key") ?? "";
  const exp = parseInt(url.searchParams.get("exp") ?? "0", 10);
  const sig = url.searchParams.get("sig") ?? "";
  const parsed = parseBodyStoreKey(key);
  if (!parsed) return new Response("bad key", { status: 400 });
  if (env.AUTH_TOKEN) {
    if (exp < Math.floor(Date.now() / 1000)) return new Response("expired", { status: 403 });
    if (!(await safeEqual(sig, await sign(env, key, exp))))
      return new Response("bad signature", { status: 403 });
  }
  // Content-addressed key ⇒ a racing double-PUT just overwrites identical bytes.
  await env.BUCKET.put(parsed.key, req.body);
  // Fold the id into the per-network bloom (incremental, O(1)) without delaying the PUT response.
  ctx.waitUntil(notifyBloom(env, parsed.key));
  return new Response(null, { status: 200 });
}

/**
 * GET /v1/bodies/<network>/<kind>/<idhex> → the raw CBOR from R2 (`raw/<network>/<kind>/<idhex>`).
 * Content-addressed + immutable, so it is aggressively edge-cached. The central enricher fetches
 * captured block/tx bodies by their key here instead of re-receiving them through the event stream.
 */
async function getBody(url: URL, env: Env): Promise<Response> {
  const key = bodyStoreKeyFromPublicPath(url.pathname);
  if (!key) return new Response("bad body key", { status: 400 });
  const obj = await env.BUCKET.get(key);
  if (!obj) return new Response("not found", { status: 404 });
  return new Response(obj.body, {
    headers: {
      "content-type": "application/octet-stream",
      "cache-control": "public, max-age=31536000, immutable",
    },
  });
}

/** Tell the network's BloomDO about a freshly-stored body. Key = `raw/<network>/<kind>/<idhex>`. */
async function notifyBloom(env: Env, key: string): Promise<void> {
  const parsed = parseBodyStoreKey(key);
  if (!parsed) return;
  const stub = env.BLOOM_DO.get(env.BLOOM_DO.idFromName(parsed.network));
  await stub.fetch("https://bloom-do/add", {
    method: "POST",
    body: JSON.stringify({ network: parsed.network, ids: [parsed.idHex] }),
  });
}

function bodyStoreKeyFromPublicPath(pathname: string): string | null {
  const prefix = "/v1/bodies/";
  if (!pathname.startsWith(prefix)) return null;
  const [network, kind, idHex, ...extra] = pathname.slice(prefix.length).split("/");
  if (extra.length > 0 || !validNetwork(network) || !validKind(kind) || !validIdHex(idHex))
    return null;
  return `raw/${network}/${kind}/${idHex}`;
}

function bodyStoreKeyForClaim(network: string, kind: number, id: Uint8Array): string | null {
  const kindSegment = kind === TX ? "tx" : kind === BLOCK ? "block" : "";
  if (!validNetwork(network) || !kindSegment || id.length !== 32) return null;
  return `raw/${network}/${kindSegment}/${hex(id)}`;
}

function parseBodyStoreKey(key: string): { key: string; network: string; kind: string; idHex: string } | null {
  const [raw, network, kind, idHex, ...extra] = key.split("/");
  if (extra.length > 0 || raw !== "raw" || !validNetwork(network) || !validKind(kind) || !validIdHex(idHex))
    return null;
  return { key: `raw/${network}/${kind}/${idHex}`, network, kind, idHex };
}

function validNetwork(value: string | undefined): boolean {
  return /^[a-z0-9_]+$/.test(value ?? "");
}

function validKind(value: string | undefined): boolean {
  return value === "tx" || value === "block";
}

function validIdHex(value: string | undefined): boolean {
  return /^[0-9a-f]{64}$/.test(value ?? "");
}

/** HMAC-SHA256(AUTH_TOKEN, key|exp) → hex; the PUT capability. */
async function sign(env: Env, key: string, exp: number): Promise<string> {
  if (!env.AUTH_TOKEN) return "dev";
  const k = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(env.AUTH_TOKEN),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const mac = await crypto.subtle.sign("HMAC", k, new TextEncoder().encode(`${key}\n${exp}`));
  return hex(new Uint8Array(mac));
}

/**
 * Constant-time string compare (S1) via SHA-256 digests — equal-length digests XOR-accumulated, so
 * neither the bearer token nor the PUT capability leaks through comparison timing.
 */
async function safeEqual(a: string, b: string): Promise<boolean> {
  const enc = new TextEncoder();
  const [da, db] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(a)),
    crypto.subtle.digest("SHA-256", enc.encode(b)),
  ]);
  const x = new Uint8Array(da);
  const y = new Uint8Array(db);
  let diff = 0;
  for (let i = 0; i < x.length; i++) diff |= x[i] ^ y[i];
  return diff === 0;
}
