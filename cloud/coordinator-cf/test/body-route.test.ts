// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.ts";
import type { Env } from "../src/worker.ts";
import { CborWriter, CborReader } from "../src/cbor.ts";
import { txIdOf, blockIdOf } from "../src/verify.ts";
import { blake2b } from "../src/blake2b.ts";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const idHex = (byte: string) => byte.repeat(32);
const hex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");

// A real Preview Conway block (the same fixture the ledger/enricher tests use). Its header hash — the
// block id the sentry claims — is bean's authoritative BlockView.headerHash() value, pinned here as
// the byte-exact golden for the coordinator's independent blockIdOf.
const REAL_BLOCK = new Uint8Array(
  readFileSync(fileURLToPath(new URL("./fixtures/preview-conway-block-txs.cbor", import.meta.url))),
);
const REAL_BLOCK_ID = "8956fc8f23e1f25ff775e8497f9e42d13fab58217cfc92c786dcd6bf60e20f1f";

// A minimal well-formed standalone Conway tx: [ body, witness_set, is_valid, aux ] where the body is
// the CBOR map { 3: 100 } (a ttl-only body). Bytes: 84 (array-4) · a1 03 18 64 (body) · a0 (wits {})
// · f5 (true) · f6 (null). The tx body is bytes [1,5); the txid is Blake2b-256 of exactly those.
const TX_TTL100 = new Uint8Array([0x84, 0xa1, 0x03, 0x18, 0x64, 0xa0, 0xf5, 0xf6]);
const TX_TTL100_BODY = TX_TTL100.slice(1, 5);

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
  // A real block under its TRUE header-hash key verifies at ingest → canonical raw/ + bloom. (The
  // body must now be a genuine block: verify-at-ingest quarantines a placeholder that does not hash
  // to the claimed id — see the block match/mismatch tests below.)
  const key = `raw/preview/block/${REAL_BLOCK_ID}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(key)}&exp=0&sig=dev`,
    { method: "PUT", body: REAL_BLOCK },
  );

  assert.equal(resp.status, 200);
  assert.deepEqual(runtime.objects.get(key), REAL_BLOCK);
  assert.equal(runtime.waits.length, 1);
  await Promise.all(runtime.waits);
  assert.deepEqual(runtime.bloomUpdates, [{ network: "preview", ids: [REAL_BLOCK_ID] }]);
});

// ── verify-and-flag at ingest (D-cloud) ──────────────────────────────────────

test("txIdOf slices the body verbatim and hashes it (incl. nested/tagged/indefinite)", () => {
  // Simple ttl-only body.
  assert.deepEqual(txIdOf(TX_TTL100), blake2b(TX_TTL100_BODY, 32));

  // A body exercising the skipper's harder cases: a definite map whose values are a nested array and
  // a tagged byte string — body = a2 00 82 01 02 01 c2 41 ff. The body is bytes [1, 10).
  const nested = new Uint8Array([
    0x84, 0xa2, 0x00, 0x82, 0x01, 0x02, 0x01, 0xc2, 0x41, 0xff, 0xa0, 0xf5, 0xf6,
  ]);
  assert.deepEqual(txIdOf(nested), blake2b(nested.slice(1, 10), 32));

  // Indefinite-length map body — body = bf 00 01 ff (map { 0: 1 }, break-terminated), bytes [1, 5).
  const indef = new Uint8Array([0x84, 0xbf, 0x00, 0x01, 0xff, 0xa0, 0xf5, 0xf6]);
  assert.deepEqual(txIdOf(indef), blake2b(indef.slice(1, 5), 32));
});

test("PUT of a tx whose body matches the claimed txid is stored canonically + bloomed", async () => {
  const runtime = mockRuntime();
  const id = hex(txIdOf(TX_TTL100)); // the honest txid
  const key = `raw/preview/tx/${id}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(key)}&exp=0&sig=dev`,
    { method: "PUT", body: TX_TTL100 },
  );

  assert.equal(resp.status, 200);
  assert.equal(resp.headers.get("x-body-quarantined"), null);
  assert.deepEqual(runtime.objects.get(key), TX_TTL100); // canonical raw/ key written
  assert.equal(runtime.waits.length, 1);
  await Promise.all(runtime.waits);
  assert.deepEqual(runtime.bloomUpdates, [{ network: "preview", ids: [id] }]); // bloomed
});

test("PUT of a tx whose body does NOT match the claimed id is quarantined, not canonical", async () => {
  const runtime = mockRuntime();
  const wrongId = idHex("99"); // a poisoned claim: the body is TX_TTL100 but the key claims id 0x99…
  const rawKey = `raw/preview/tx/${wrongId}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(rawKey)}&exp=0&sig=dev`,
    { method: "PUT", body: TX_TTL100 },
  );

  // Captured-and-flagged: 200, but NOT under the canonical key and NOT bloomed.
  assert.equal(resp.status, 200);
  assert.equal(resp.headers.get("x-body-quarantined"), "1");
  assert.equal(runtime.objects.has(rawKey), false, "the canonical raw/ key is NOT written");
  assert.equal(runtime.waits.length, 0, "a quarantined body is not folded into the bloom");
  const qkeys = [...runtime.objects.keys()].filter((k) => k.startsWith("quarantine/preview/tx/"));
  assert.equal(qkeys.length, 1, "the poisoned body is retained under the quarantine namespace");
  assert.deepEqual(runtime.objects.get(qkeys[0]), TX_TTL100);

  // No shadow: a re-claim for the poisoned id still returns UPLOAD (raw/ stays absent), so the honest
  // body can still be uploaded.
  const claim = await fetchWorker(runtime, "/v1/bodies/claim", {
    method: "POST",
    body: claimRequest("preview", 0, new Uint8Array(32).fill(0x99)),
  });
  const dec = new CborReader(new Uint8Array(await claim.arrayBuffer()));
  dec.readArrayHeader();
  assert.equal(dec.readArrayHeader(), 1);
  dec.readArrayHeader();
  dec.readBytes(); // id
  assert.equal(dec.readUInt(), 1, "decision is UPLOAD (1) — the poisoned body did not shadow the key");
});

test("blockIdOf equals bean's authoritative BlockView.headerHash() (byte-exact golden)", () => {
  // Independently recomputed header hash of the real Preview Conway block must match the golden the
  // Java ledger produced — the guard against a TS-vs-Java divergence in the era-aware extraction.
  assert.equal(hex(blockIdOf(REAL_BLOCK)), REAL_BLOCK_ID);
});

test("PUT of a block whose header hash does NOT match the claimed id is quarantined", async () => {
  const runtime = mockRuntime();
  const wrongId = idHex("77"); // the real block served under a wrong block-id key
  const rawKey = `raw/preview/block/${wrongId}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(rawKey)}&exp=0&sig=dev`,
    { method: "PUT", body: REAL_BLOCK },
  );

  assert.equal(resp.status, 200);
  assert.equal(resp.headers.get("x-body-quarantined"), "1");
  assert.equal(runtime.objects.has(rawKey), false, "the canonical raw/ key is NOT written");
  assert.equal(runtime.waits.length, 0, "a quarantined block is not folded into the bloom");
  const qkeys = [...runtime.objects.keys()].filter((k) => k.startsWith("quarantine/preview/block/"));
  assert.equal(qkeys.length, 1, "the mis-keyed block is retained under the quarantine namespace");
});

test("PUT of a non-block body under a block key is quarantined (undecodable → fail-closed)", async () => {
  const runtime = mockRuntime();
  const key = `raw/preview/block/${idHex("44")}`;

  const resp = await fetchWorker(
    runtime,
    `/v1/bodies/put?key=${encodeURIComponent(key)}&exp=0&sig=dev`,
    { method: "PUT", body: "hello" }, // not a decodable block
  );

  assert.equal(resp.status, 200);
  assert.equal(resp.headers.get("x-body-quarantined"), "1");
  assert.equal(runtime.objects.has(key), false);
  assert.equal(runtime.waits.length, 0);
});
