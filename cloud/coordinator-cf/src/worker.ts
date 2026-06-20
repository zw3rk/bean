// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// bean-sentry-coordinator on Cloudflare (lode/plan/bean-sentry-coordinator.md §4, variant B1).
// Serverless, global-edge, co-located with R2 — and the only component with bucket access.
//
//   GET  /v1/known.bloom?network=&have=   → the rolling known-bodies bloom (304 if not newer)
//   POST /v1/bodies/claim                 → per-id SKIP (already in R2) / UPLOAD (+ signed PUT URL)
//   PUT  /v1/bodies/put?key=&exp=&sig=     → store the body (the Worker proxies it into R2)
//   scheduled (cron)                      → rebuild each network's bloom from the R2 key listing
//
// R2 .head() is the authority (object exists ⇒ known); the bloom is just a pre-filter so most
// announcements never reach `claim`. Content-addressed keys make a double-PUT idempotent. The PUT
// URL is a short-lived HMAC capability — sentries hold no bucket creds.

import { BloomFilter } from "./bloom.ts";
import { decodeClaimRequest, encodeClaimResponse, kindName, ClaimResult, SKIP, UPLOAD } from "./claim.ts";

export interface Env {
  BUCKET: R2Bucket;
  BLOOM_KV: KVNamespace;
  AUTH_TOKEN?: string; // bearer for bloom/claim + HMAC key for PUT capabilities
  BLOOM_M?: string; // bits (default 1Mi ≈ 128 KB, ~100k ids @ ~1% FPR)
  BLOOM_K?: string; // hash functions (default 7)
  PUT_TTL_SECONDS?: string; // PUT capability lifetime (default 90)
}

const hex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
const unhex = (s: string) => Uint8Array.from(s.match(/../g)!.map((h) => parseInt(h, 16)));

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    const url = new URL(req.url);
    try {
      if (req.method === "GET" && url.pathname === "/v1/health") {
        return json({ status: "ok" });
      }
      if (req.method === "PUT" && url.pathname === "/v1/bodies/put") {
        return await putBody(url, req, env); // capability-checked, not bearer
      }
      if (env.AUTH_TOKEN && req.headers.get("Authorization") !== `Bearer ${env.AUTH_TOKEN}`) {
        return new Response("unauthorized", { status: 401 });
      }
      if (req.method === "GET" && url.pathname === "/v1/known.bloom") return await serveBloom(url, env);
      if (req.method === "POST" && url.pathname === "/v1/bodies/claim") return await claim(req, url, env);
      return new Response("not found", { status: 404 });
    } catch (e) {
      return new Response("error: " + (e as Error).message, { status: 500 });
    }
  },

  async scheduled(_event: ScheduledEvent, env: Env): Promise<void> {
    await rebuildBlooms(env);
  },
};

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
    const key = `raw/${request.network}/${kindName(item.kind)}/${hex(item.id)}`;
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

async function putBody(url: URL, req: Request, env: Env): Promise<Response> {
  const key = url.searchParams.get("key") ?? "";
  const exp = parseInt(url.searchParams.get("exp") ?? "0", 10);
  const sig = url.searchParams.get("sig") ?? "";
  if (!key.startsWith("raw/")) return new Response("bad key", { status: 400 });
  if (env.AUTH_TOKEN) {
    if (exp < Math.floor(Date.now() / 1000)) return new Response("expired", { status: 403 });
    if (sig !== (await sign(env, key, exp))) return new Response("bad signature", { status: 403 });
  }
  // Content-addressed key ⇒ a racing double-PUT just overwrites identical bytes.
  await env.BUCKET.put(key, req.body);
  return new Response(null, { status: 200 });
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

async function rebuildBlooms(env: Env): Promise<void> {
  const m = parseInt(env.BLOOM_M ?? `${1 << 20}`, 10);
  const k = parseInt(env.BLOOM_K ?? "7", 10);
  const generation = BigInt(Date.now());
  const byNetwork = new Map<string, BloomFilter>();
  let cursor: string | undefined;
  do {
    const list = await env.BUCKET.list({ prefix: "raw/", cursor, limit: 1000 });
    for (const obj of list.objects) {
      const parts = obj.key.split("/"); // raw / <network> / <kind> / <idhex>
      if (parts.length !== 4) continue;
      let bloom = byNetwork.get(parts[1]);
      if (!bloom) {
        bloom = BloomFilter.empty(m, k, generation);
        byNetwork.set(parts[1], bloom);
      }
      bloom.add(unhex(parts[3]));
    }
    cursor = list.truncated ? (list as { cursor: string }).cursor : undefined;
  } while (cursor);
  for (const [network, bloom] of byNetwork) {
    await env.BLOOM_KV.put(`bloom:${network}`, bloom.toBytes());
  }
}
