// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Unit tests for the pure seams of ChainHubDO (the SSE wire format + the empty-layout fallback). The
// Durable Object glue itself needs the workers runtime (smoke-tested via `make sentry-api-cf-dev`),
// but the wire format — what every client parses — is pure and must be exact.

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  sseFrame,
  sseComment,
  emptyLayout,
  changed,
  planResume,
  wsMessage,
  authMatches,
  isPendingOrderEvent,
} from "../src/chain-hub-do.ts";
import { buildLayout } from "../src/chain-model.ts";
import type { ChainDiff, ChainBlockRow, ChainResponse } from "../src/chain-types.ts";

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

// ── wsMessage() — the WebSocket wire format (#21, the Hibernation transport) ──────────────────────

test("wsMessage: event + data + id as a single-line JSON object", () => {
  assert.equal(wsMessage("init", { a: 1 }, 3), `{"event":"init","data":{"a":1},"id":3}`);
});

test("wsMessage: omits the id field when no id is given (unsequenced event)", () => {
  assert.equal(wsMessage("panels", { x: true }), `{"event":"panels","data":{"x":true}}`);
});

test("wsMessage: id 0 is emitted (not treated as absent)", () => {
  assert.equal(wsMessage("init", { x: true }, 0), `{"event":"init","data":{"x":true},"id":0}`);
});

// ── authMatches() — the ingest-push bearer gate (#20); closed by default ──────────────────────────

test("authMatches: an unset token closes the endpoint (every header → false)", () => {
  assert.equal(authMatches("Bearer s3cret", undefined), false);
  assert.equal(authMatches("Bearer s3cret", ""), false);
});

test("authMatches: a missing header → false", () => {
  assert.equal(authMatches(null, "s3cret"), false);
});

test("authMatches: a mismatched bearer → false", () => {
  assert.equal(authMatches("Bearer wrong", "s3cret"), false);
  assert.equal(authMatches("s3cret", "s3cret"), false); // missing the `Bearer ` scheme
  assert.equal(authMatches("Bearer s3cre", "s3cret"), false); // shorter (length-diff folded in)
  assert.equal(authMatches("Bearer s3cretX", "s3cret"), false); // longer
});

test("authMatches: the exact `Bearer <token>` → true", () => {
  assert.equal(authMatches("Bearer s3cret", "s3cret"), true);
});

// ── pending_order stream overlay ───────────────────────────────────────────────────────────────

test("isPendingOrderEvent: accepts the minimal pending DEX order payload", () => {
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
      last_seen: "2026-06-29T00:00:00.123456789Z",
    }),
    true,
  );
});

test("isPendingOrderEvent: accepts a bounded decoded intent payload", () => {
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V1",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "9000000",
      intent: {
        kind: "swap_exact_in",
        offer: { asset: "lovelace", amount: "5000000" },
        minimum_receive: {
          asset: "00".repeat(28) + ".0102",
          amount: "42",
        },
      },
    }),
    true,
  );
});

test("isPendingOrderEvent: rejects malformed pending order payloads", () => {
  assert.equal(isPendingOrderEvent({ status: "pending" }), false);
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "unknown",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "NOT_A_DEX",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "not-hex",
      output_index: 1,
      coin: "2500000",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
      last_seen: "not-a-time",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: -1,
      coin: "2500000",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "-1",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V2",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "0",
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V1",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
      intent: {
        kind: "swap_exact_in",
        offer: { asset: "lovelace", amount: "-1" },
        minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "42" },
      },
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V1",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
      intent: {
        kind: "swap_exact_in",
        offer: { asset: "lovelace", amount: "0" },
        minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "42" },
      },
    }),
    false,
  );
  assert.equal(
    isPendingOrderEvent({
      network: "mainnet",
      status: "pending",
      dex: "MINSWAP_V1",
      tx_id: "ab".repeat(32),
      output_index: 1,
      coin: "2500000",
      intent: {
        kind: "swap_exact_in",
        offer: { asset: "lovelace", amount: "5000000" },
        minimum_receive: { asset: "00".repeat(28) + ".0102", amount: "0" },
      },
    }),
    false,
  );
});

test("pending_order SSE frame is an unsequenced overlay event, not a chain update", () => {
  const order = {
    network: "mainnet",
    status: "pending",
    dex: "MINSWAP_V2",
    tx_id: "ab".repeat(32),
    output_index: 1,
    coin: "2500000",
  };
  assert.equal(
    sseFrame("pending_order", order),
    `event: pending_order\ndata: ${JSON.stringify(order)}\n\n`,
  );
});

// ── push-fold smoke (#20) — at the PURE level: a new block appears after a rebuild ────────────────
//
// The DO folds an ingest push by setting rawByHash[hash]=block and rebuilding via buildLayout over the
// raw set. The runtime glue needs the workers runtime, but its CORE — "the pushed block is in the new
// layout" — is buildLayout over a grown block set. We assert exactly that pre/post the fold.

const blk = (block_no: number, block_hash: string, prev_hash: string): ChainBlockRow => ({
  block_hash,
  prev_hash,
  slot_no: block_no * 20,
  block_no,
  pool_id: "pool",
  first_seen_ns: String(block_no),
  sensors: 1,
});

test("push-fold: a block added to the raw set appears (as the tip) in the rebuilt layout", () => {
  const before: ChainBlockRow[] = [blk(10, "h10", "h09"), blk(11, "h11", "h10")];
  const resp = (blocks: ChainBlockRow[]): ChainResponse => ({
    network: "preview",
    settle_depth: 12,
    blocks,
    forks: [],
  });

  const layout0 = buildLayout(resp(before));
  assert.equal(layout0.tip, "h11");
  assert.equal(layout0.blocks.some((b) => b.hash === "h12"), false);

  // Fold one freshly-pushed block extending the tip, then rebuild from the grown raw set.
  const after = [...before, blk(12, "h12", "h11")];
  const layout1 = buildLayout(resp(after));
  assert.equal(layout1.blocks.some((b) => b.hash === "h12"), true); // the pushed block is present
  assert.equal(layout1.tip, "h12"); // and it is the new tip (spine extended)
  assert.deepEqual(layout1.spine, ["h10", "h11", "h12"]);
});
