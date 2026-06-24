// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Unit tests for the pure seams of ChainHubDO (the SSE wire format + the empty-layout fallback). The
// Durable Object glue itself needs the workers runtime (smoke-tested via `make sentry-api-cf-dev`),
// but the wire format — what every client parses — is pure and must be exact.

import { test } from "node:test";
import assert from "node:assert/strict";
import { sseFrame, sseComment, emptyLayout } from "../src/chain-hub-do.ts";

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
