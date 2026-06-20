// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// BloomState is the pure accumulation core of the BloomDO (incremental bloom). The DO is thin CF
// glue around it; this tests the logic that matters in plain node, with no workers runtime.

import { test } from "node:test";
import assert from "node:assert/strict";
import { BloomState } from "../src/bloom-state.ts";
import { BloomFilter } from "../src/bloom.ts";

const M = 1 << 16;
const K = 7;
// Distinct, well-spread ids (h1=BE64(id[0..8)), h2=BE64(id[8..16)) must differ across ids).
const id = (n: number): Uint8Array => {
  const b = new Uint8Array(32);
  for (let i = 0; i < 32; i++) b[i] = (n * 131 + i * 7 + 1) & 0xff;
  return b;
};

test("accumulates ids into a wire-compatible bloom", () => {
  const s = BloomState.empty("preview", M, K);
  const ids = [id(1), id(2), id(3)];
  for (const x of ids) s.add(x);
  const bloom = BloomFilter.fromBytes(s.snapshot(1n));
  for (const x of ids) assert.ok(bloom.mightContain(x), "added id must be present");
});

test("incremental accumulation equals a batch-built bloom (identical bits)", () => {
  const ids = Array.from({ length: 200 }, (_, i) => id(i + 1));
  const s = BloomState.empty("preview", M, K);
  for (const x of ids) s.add(x);
  const incremental = s.snapshot(7n);

  const batch = BloomFilter.empty(M, K, 7n);
  for (const x of ids) batch.add(x);

  // Whole wire bytes match (same generation 7n) — the DO bloom IS the cron bloom for the same set.
  assert.deepEqual(incremental, batch.toBytes());
});

test("re-adding an id is idempotent (bits unchanged)", () => {
  const s = BloomState.empty("preview", M, K);
  s.add(id(42));
  const once = s.snapshot(1n);
  s.add(id(42));
  const twice = s.snapshot(1n);
  assert.deepEqual(twice, once);
});

test("reloads from persisted bytes and keeps accumulating (cold-start recovery)", () => {
  const s1 = BloomState.empty("preview", M, K);
  s1.add(id(1));
  const persisted = s1.snapshot(1n);

  const s2 = BloomState.fromBytes("preview", persisted);
  s2.add(id(2));
  const bloom = BloomFilter.fromBytes(s2.snapshot(2n));
  assert.ok(bloom.mightContain(id(1)), "id from before the reload survives");
  assert.ok(bloom.mightContain(id(2)), "id added after the reload is present");
});

test("snapshot stamps the supplied generation (so sentries see a newer bloom)", () => {
  const s = BloomState.empty("preview", M, K);
  s.add(id(1));
  assert.equal(BloomFilter.fromBytes(s.snapshot(100n)).generation, 100n);
  assert.equal(BloomFilter.fromBytes(s.snapshot(200n)).generation, 200n);
});

test("dirty tracks unflushed adds", () => {
  const s = BloomState.empty("preview", M, K);
  assert.equal(s.dirty, false, "empty state is clean");
  s.add(id(1));
  assert.equal(s.dirty, true, "an add dirties the state");
  s.markFlushed();
  assert.equal(s.dirty, false, "markFlushed clears it");
});
