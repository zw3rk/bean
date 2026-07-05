// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";
import type { Env } from "../src/worker.ts";
import { CborWriter } from "../src/cbor.ts";

const idHex = (byte: string) => byte.repeat(32);

function mockRuntime(initialObjects: Record<string, Uint8Array> = {}) {
  const objects = new Map<string, Uint8Array>(Object.entries(initialObjects));
  const bloomUpdates: unknown[] = [];
  const waits: Promise<unknown>[] = [];
  const env = {
    // These tests drive the no-AUTH_TOKEN dev path (sig=dev); after the D1 hardening that path is
    // fail-closed unless ALLOW_INSECURE_DEV=1 is set explicitly (as local `wrangler dev` does).
    ALLOW_INSECURE_DEV: "1",
    BUCKET: {
      async get(key: string) {
        const body = objects.get(key);
        return body ? { body: new Blob([body]) } : null;
      },
      async head(key: string) {
        return objects.has(key) ? {} : null;
      },
      async put(key: string, body: ReadableStream | null) {
        const bytes = body ? new Uint8Array(await new Response(body).arrayBuffer()) : new Uint8Array();
        objects.set(key, bytes);
      },
    },
    BLOOM_KV: {
      async get() {
        return null;
      },
    },
    BLOOM_DO: {
      idFromName(name: string) {
        return name;
      },
      get() {
        return {
          async fetch(_url: string, init: RequestInit) {
            bloomUpdates.push(JSON.parse(String(init.body ?? "{}")));
            return new Response(null, { status: 200 });
          },
        };
      },
    },
  } as unknown as Env;
  const ctx = {
    waitUntil(promise: Promise<unknown>) {
      waits.push(promise);
    },
  } as unknown as ExecutionContext;
  return { env, ctx, objects, bloomUpdates, waits };
}

async function fetchWorker(runtime: ReturnType<typeof mockRuntime>, path: string, init?: RequestInit) {
  return worker.fetch(new Request(`https://coordinator.test${path}`, init), runtime.env, runtime.ctx);
}

function claimRequest(network: string, kind: number, id: Uint8Array): Uint8Array {
  return new CborWriter()
    .writeArrayHeader(2)
    .writeText(network)
    .writeArrayHeader(1)
    .writeArrayHeader(2)
    .writeUInt(kind)
    .writeBytes(id)
    .toBytes();
}

test("body GET and HEAD share the strict public body route", async () => {
  const key = `raw/preview/tx/${idHex("11")}`;
  const body = new Uint8Array([1, 2, 3, 4]);
  const runtime = mockRuntime({ [key]: body });

  const get = await fetchWorker(runtime, `/v1/bodies/preview/tx/${idHex("11")}`);
  assert.equal(get.status, 200);
  assert.deepEqual(new Uint8Array(await get.arrayBuffer()), body);
  assert.equal(get.headers.get("content-type"), "application/octet-stream");
  assert.equal(get.headers.get("cache-control"), "public, max-age=31536000, immutable");

  const head = await fetchWorker(runtime, `/v1/bodies/preview/tx/${idHex("11")}`, {
    method: "HEAD",
  });
  assert.equal(head.status, 200);
  assert.equal((await head.arrayBuffer()).byteLength, 0);
  assert.equal(head.headers.get("content-type"), "application/octet-stream");
  assert.equal(head.headers.get("cache-control"), "public, max-age=31536000, immutable");
});

test("body route rejects malformed public body keys", async () => {
  const runtime = mockRuntime();
  const badPaths = [
    `/v1/bodies/pre-view/tx/${idHex("22")}`,
    `/v1/bodies/Preview/tx/${idHex("22")}`,
    `/v1/bodies/preview/header/${idHex("22")}`,
    `/v1/bodies/preview/swap/${idHex("22")}`,
    `/v1/bodies/preview/tx/${idHex("AA")}`,
    `/v1/bodies/preview/tx/${"22".repeat(31)}`,
    `/v1/bodies/preview/tx/${idHex("22")}/extra`,
    `/v1/bodies/preview//${idHex("22")}`,
    `/v1/bodies//tx/${idHex("22")}`,
  ];

  for (const path of badPaths) {
    const resp = await fetchWorker(runtime, path);
    assert.equal(resp.status, 400, path);
  }
});

test("body control routes are not treated as body keys", async () => {
  const runtime = mockRuntime();

  assert.equal((await fetchWorker(runtime, "/v1/bodies/claim")).status, 405);
  assert.equal((await fetchWorker(runtime, "/v1/bodies/put")).status, 405);
  assert.equal((await fetchWorker(runtime, "/v1/bodies/claim/extra")).status, 400);
  assert.equal((await fetchWorker(runtime, "/v1/bodies/put/extra")).status, 400);
});

test("PUT rejects malformed body-store keys before storage", async () => {
  const runtime = mockRuntime();
  const badKeys = [
    `raw/preview/tx/${"zz".repeat(32)}`,
    `raw/preview/tx/${idHex("AA")}`,
    `raw/preview/header/${idHex("33")}`,
    `raw/pre-view/tx/${idHex("33")}`,
    `raw/preview/tx/${idHex("33")}/extra`,
  ];

  for (const key of badKeys) {
    const resp = await fetchWorker(
      runtime,
      `/v1/bodies/put?key=${encodeURIComponent(key)}&exp=0&sig=dev`,
      { method: "PUT", body: "bad" },
    );
    assert.equal(resp.status, 400, key);
    assert.equal(runtime.objects.has(key), false, key);
  }
  assert.equal(runtime.objects.size, 0);
  assert.equal(runtime.waits.length, 0);
});

test("claim rejects generated body keys outside the shared contract", async () => {
  const runtime = mockRuntime();
  const badClaims = [
    claimRequest("pre-view", 0, new Uint8Array(32).fill(0x51)),
    claimRequest("preview", 2, new Uint8Array(32).fill(0x52)),
    claimRequest("preview", 0, new Uint8Array([0x53])),
  ];

  for (const body of badClaims) {
    const resp = await fetchWorker(runtime, "/v1/bodies/claim", { method: "POST", body });
    assert.equal(resp.status, 400);
  }
  assert.equal(runtime.objects.size, 0);
});

test("PUT stores valid body keys and notifies the matching network bloom", async () => {
  const runtime = mockRuntime();
  const key = `raw/preview/block/${idHex("44")}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(key)}&exp=0&sig=dev`,
    { method: "PUT", body: "hello" },
  );

  assert.equal(resp.status, 200);
  assert.deepEqual(runtime.objects.get(key), new TextEncoder().encode("hello"));
  assert.equal(runtime.waits.length, 1);
  await Promise.all(runtime.waits);
  assert.deepEqual(runtime.bloomUpdates, [{ network: "preview", ids: [idHex("44")] }]);
});
