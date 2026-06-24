// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Unit tests for the pure seams of ChainHubDO (the SSE wire format + the empty-layout fallback). The
// Durable Object glue itself needs the workers runtime (smoke-tested via `make sentry-api-cf-dev`),
// but the wire format — what every client parses — is pure and must be exact.

import { test } from "node:test";
import assert from "node:assert/strict";
import { sseFrame, sseComment, emptyLayout, changed, planResume } from "../src/chain-hub-do.ts";
import type { ChainDiff } from "../src/chain-types.ts";

const noDiff: ChainDiff = { added: [], demoted: [], promoted: [], settled: [] };

test("sseFrame: event + id + data, terminated by a blank line", () => {
  assert.equal(sseFrame("init", { a: 1 }, 7), `event: init\nid: 7\ndata: {"a":1}\n\n`);
});

test("sseFrame: omits the id line when no id is given", () => {
  assert.equal(sseFrame("block", { h: "ab" }), `event: block\ndata: {"h":"ab"}\n\n`);
});

test("sseFrame: id 0 is emitted (not treated as absent)", () => {
  assert.equal(sseFrame("init", { x: true }, 0), `event: init\nid: 0\ndata: {"x":true}\n\n`);
});

test("sseComment: a heartbeat is an SSE comment EventSource ignores", () => {
  assert.equal(sseComment("hb"), `: hb\n\n`);
});

test("emptyLayout: a valid empty ChainLayout carrying the network (offline init fallback)", () => {
  const l = emptyLayout("preview");
  assert.equal(l.network, "preview");
  assert.deepEqual(l.blocks, []);
  assert.deepEqual(l.spine, []);
  assert.equal(l.tip, null);
  assert.equal(l.minBlockNo, 0);
  assert.equal(l.maxBlockNo, 0);
});

// ── changed() — only broadcast when there is something to animate ────────────────────────────────

test("changed: a no-op diff broadcasts nothing", () => {
  assert.equal(changed(noDiff), false);
});

test("changed: an add, a reorg, or a settle each triggers a broadcast", () => {
  assert.equal(changed({ ...noDiff, added: ["a"] }), true);
  assert.equal(changed({ ...noDiff, demoted: ["t"] }), true);
  assert.equal(changed({ ...noDiff, promoted: ["t2"] }), true);
  assert.equal(changed({ ...noDiff, settled: ["old"] }), true);
});

// ── planResume() — the Last-Event-ID resume decision (the risky part) ────────────────────────────

const ring = [
  { id: 5, frame: "f5" },
  { id: 6, frame: "f6" },
  { id: 7, frame: "f7" },
];

test("planResume: a fresh client (no Last-Event-ID) gets init", () => {
  assert.deepEqual(planResume(ring, null, 7), { reset: false, replay: [], init: true });
});

test("planResume: a client already current replays nothing and skips init", () => {
  assert.deepEqual(planResume(ring, 7, 7), { reset: false, replay: [], init: false });
});

test("planResume: a client behind but within the ring replays only the missed frames", () => {
  assert.deepEqual(planResume(ring, 5, 7), { reset: false, replay: ["f6", "f7"], init: false });
});

test("planResume: a client past the ring (gap) gets reset + init", () => {
  assert.deepEqual(planResume(ring, 2, 7), { reset: true, replay: [], init: true });
});

test("planResume: empty ring — current client ok; behind client must rebuild", () => {
  assert.deepEqual(planResume([], 3, 3), { reset: false, replay: [], init: false });
  assert.deepEqual(planResume([], 2, 3), { reset: true, replay: [], init: true });
});
