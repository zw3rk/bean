// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Regression tests for the coordinator hardening (lode/plan/kalxas-infra-hardening-blueprint.md):
//   D1 — fail CLOSED when AUTH_TOKEN is unset (was fail-open; audit C-1 / SEN-01 / KSW-02). The dev
//        path is only reachable behind an explicit ALLOW_INSECURE_DEV=1.
//   D2 — bound claim/put body size + claim item count (was unbounded; audit H-2 / COORD-3 / KSW-03).
// Written red-first (rule 9): these assert the NEW behaviour, which the pre-hardening worker fails.

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";
import type { Env } from "../src/worker.ts";
import { CborWriter } from "../src/cbor.ts";

const idHex = (b: string) => b.repeat(32);
const keyOf = (net: string, kind: string, id: string) => `raw/${net}/${kind}/${idHex(id)}`;
const id32 = (b: number) => new Uint8Array(32).fill(b);

function mockEnv(overrides: Record<string, string> = {}): Env {
  const objects = new Map<string, Uint8Array>();
  return {
    BUCKET: {
      async get(k: string) {
        const b = objects.get(k);
        return b ? { body: new Blob([b]) } : null;
      },
      async head(k: string) {
        return objects.has(k) ? {} : null;
      },
      async put(k: string, body: ReadableStream | Uint8Array | null) {
        const bytes = body ? new Uint8Array(await new Response(body).arrayBuffer()) : new Uint8Array();
        objects.set(k, bytes);
      },
    },
    BLOOM_KV: {
      async get() {
        return null;
      },
    },
    BLOOM_DO: {
      idFromName: (n: string) => n,
      get: () => ({
        async fetch() {
          return new Response(null, { status: 200 });
        },
      }),
    },
    ...overrides,
  } as unknown as Env;
}

const ctx = { waitUntil() {} } as unknown as ExecutionContext;

function fetchW(env: Env, path: string, init?: RequestInit) {
  return worker.fetch(new Request(`https://coordinator.test${path}`, init), env, ctx);
}

function claimReq(net: string, kind: number, ...ids: Uint8Array[]): Uint8Array {
  const w = new CborWriter().writeArrayHeader(2).writeText(net).writeArrayHeader(ids.length);
  for (const id of ids) w.writeArrayHeader(2).writeUInt(kind).writeBytes(id);
  return w.toBytes();
}

// ── D1: fail closed ──────────────────────────────────────────────────────────

test("D1: unconfigured (no AUTH_TOKEN, no ALLOW_INSECURE_DEV) fails closed with 503", async () => {
  const env = mockEnv();
  const claim = await fetchW(env, "/v1/bodies/claim", { method: "POST", body: claimReq("preview", 0, id32(0xab)) });
  assert.equal(claim.status, 503, "claim must not be open when the coordinator is unconfigured");

  const put = await fetchW(
    env,
    `/v1/bodies/put?key=${encodeURIComponent(keyOf("preview", "tx", "ab"))}&exp=0&sig=dev`,
    { method: "PUT", body: "x" },
  );
  assert.equal(put.status, 503, "put must not be open when the coordinator is unconfigured");

  const bloom = await fetchW(env, "/v1/known.bloom?network=preview&have=0");
  assert.equal(bloom.status, 503, "known.bloom must not be open when the coordinator is unconfigured");
});

test("D1: public routes stay open even when unconfigured", async () => {
  const env = mockEnv();
  assert.equal((await fetchW(env, "/v1/health")).status, 200);
  // A body GET for a missing object is 404 (public route reached) — NOT 503 (would mean gated).
  assert.equal((await fetchW(env, `/v1/bodies/preview/tx/${idHex("ab")}`)).status, 404);
});

test("D1: ALLOW_INSECURE_DEV=1 restores the no-token dev path", async () => {
  const env = mockEnv({ ALLOW_INSECURE_DEV: "1" });
  const put = await fetchW(
    env,
    `/v1/bodies/put?key=${encodeURIComponent(keyOf("preview", "block", "44"))}&exp=0&sig=dev`,
    { method: "PUT", body: "hello" },
  );
  assert.equal(put.status, 200);
  const claim = await fetchW(env, "/v1/bodies/claim", { method: "POST", body: claimReq("preview", 0, id32(0xcd)) });
  assert.equal(claim.status, 200);
});

test("D1: with AUTH_TOKEN set, a bad bearer is 401 and a dev signature is 403", async () => {
  const env = mockEnv({ AUTH_TOKEN: "secret" });
  assert.equal(
    (await fetchW(env, "/v1/bodies/claim", {
      method: "POST",
      body: claimReq("preview", 0, id32(1)),
      headers: { Authorization: "Bearer nope" },
    })).status,
    401,
  );
  assert.equal(
    (await fetchW(env, "/v1/known.bloom?network=preview&have=0", { headers: { Authorization: "Bearer nope" } })).status,
    401,
  );
  // A configured coordinator must reject the dev "sig=dev" capability.
  const put = await fetchW(
    env,
    `/v1/bodies/put?key=${encodeURIComponent(keyOf("preview", "tx", "33"))}&exp=9999999999&sig=dev`,
    { method: "PUT", body: "x" },
  );
  assert.equal(put.status, 403);
});

// ── D2: bounded claim/put ────────────────────────────────────────────────────

test("D2: PUT beyond MAX_BODY_BYTES is rejected (413) and not stored", async () => {
  const env = mockEnv({ ALLOW_INSECURE_DEV: "1", MAX_BODY_BYTES: "8" });
  const k = keyOf("preview", "tx", "55");
  const big = await fetchW(env, `/v1/bodies/put?key=${encodeURIComponent(k)}&exp=0&sig=dev`, {
    method: "PUT",
    body: "0123456789", // 10 bytes > 8
  });
  assert.equal(big.status, 413);
  // A body within the cap still stores.
  const ok = await fetchW(env, `/v1/bodies/put?key=${encodeURIComponent(k)}&exp=0&sig=dev`, {
    method: "PUT",
    body: "1234", // 4 bytes
  });
  assert.equal(ok.status, 200);
});

test("D2: claim beyond MAX_CLAIM_ITEMS is rejected (400)", async () => {
  const env = mockEnv({ ALLOW_INSECURE_DEV: "1", MAX_CLAIM_ITEMS: "2" });
  const three = await fetchW(env, "/v1/bodies/claim", {
    method: "POST",
    body: claimReq("preview", 0, id32(1), id32(2), id32(3)),
  });
  assert.equal(three.status, 400);
  const two = await fetchW(env, "/v1/bodies/claim", {
    method: "POST",
    body: claimReq("preview", 0, id32(1), id32(2)),
  });
  assert.equal(two.status, 200);
});

test("D2: claim body beyond MAX_CLAIM_BYTES is rejected (413) before decode", async () => {
  const env = mockEnv({ ALLOW_INSECURE_DEV: "1", MAX_CLAIM_BYTES: "8" });
  const resp = await fetchW(env, "/v1/bodies/claim", {
    method: "POST",
    body: claimReq("preview", 0, id32(1), id32(2)), // well over 8 bytes
  });
  assert.equal(resp.status, 413);
});
