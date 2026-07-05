// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- tests for the PURE FLIP planner (planTransitions) — the testable core of the live chain view's
// animator (lode/plan/bean-sentry-live-chain-view.md §6). The DOM-driven connectChainStream is not
// unit-tested here (it needs a browser/EventSource); planTransitions carries the geometry that makes
// the animations correct, so it is where the +/- and regression coverage lives.
//
// We assert the three transitions §6 calls out:
//   (a) tip-extend — the window slides left, so survivors move LEFT and the new tip enters;
//   (c) reorg "track switch" — a demoted block's y goes centre→strand and a promoted block's the
//       opposite, so their toY values SWAP;
//   plus the invariants: an unchanged block has from == to, enter is set for added blocks, exit for
//   removed ones, and the output is deterministic (sorted by hash).

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  planTransitions,
  baselineGeom,
  dispatchChainStreamMessage,
  isFollowingTip,
  layoutRenderSignature,
} from "../public/chain-stream.js";
import { blockX, laneY } from "../public/chain-render.js";
import type { ChainLayout, PlacedBlock } from "../src/chain-types.ts";

// ── fixture helpers (mirrors chain-render.test.ts) ────────────────────────────────────────────────

function placed(
  hash: string,
  prevHash: string,
  blockNo: number,
  opts: Partial<PlacedBlock> = {},
): PlacedBlock {
  return {
    hash,
    prevHash,
    slot: opts.slot ?? blockNo,
    blockNo,
    pool: opts.pool ?? "POOL",
    ticker: opts.ticker ?? "",
    poolName: opts.poolName ?? "",
    firstSeenNs: opts.firstSeenNs ?? String(blockNo * 1000),
    sensors: opts.sensors ?? 1,
    bodySize: opts.bodySize ?? 0,
    lane: opts.lane ?? 0,
    role: opts.role ?? "spine",
  };
}

function layout(blocks: PlacedBlock[]): ChainLayout {
  const nos = blocks.map((b) => b.blockNo);
  const spine = blocks.filter((b) => b.lane === 0).map((b) => b.hash);
  return {
    network: "preview",
    blocks,
    spine,
    tip: blocks.length ? blocks[blocks.length - 1].hash : null,
    minBlockNo: nos.length ? Math.min(...nos) : 0,
    maxBlockNo: nos.length ? Math.max(...nos) : 0,
  };
}

/** Fetch the single move for a hash from a planned set (asserts it exists + is unique). */
function moveFor(
  moves: ReturnType<typeof planTransitions>,
  hash: string,
): (typeof moves)[number] {
  const hits = moves.filter((m) => m.hash === hash);
  assert.equal(hits.length, 1, `expected exactly one move for ${hash}`);
  return hits[0];
}

// ── (a) TIP-EXTEND ─────────────────────────────────────────────────────────────────────────────────

test("tip-extend: window slides left → survivors move LEFT, new tip enters", () => {
  // prev: a,b,c at heights 10,11,12 (min=10). next: adds d at 13 AND drops a (window slides) so
  // min=11 — every surviving block's blockNo→x mapping shifts one spacing to the LEFT.
  const prev = layout([placed("a", "g", 10), placed("b", "a", 11), placed("c", "b", 12)]);
  const next = layout([placed("b", "a", 11), placed("c", "b", 12), placed("d", "c", 13)]);
  const geom = baselineGeom(prev, next);
  const moves = planTransitions(prev, next, geom);

  // Survivors b and c each moved LEFT (toX < fromX) by exactly one spacing.
  for (const h of ["b", "c"]) {
    const m = moveFor(moves, h);
    assert.equal(m.enter, false, `${h} is not an enter`);
    assert.ok(m.toX! < m.fromX!, `${h} moved left (toX ${m.toX} < fromX ${m.fromX})`);
    assert.equal(m.fromX! - m.toX!, geom.spacing, `${h} shifted by exactly one spacing`);
    // Pure spine: no vertical move.
    assert.equal(m.toY, m.fromY, `${h} did not change lane`);
  }

  // The new tip d entered.
  const d = moveFor(moves, "d");
  assert.equal(d.enter, true, "d is a new block");
  assert.equal(d.fromX, null, "an entering block has no fromX");
  assert.equal(d.fromY, null, "an entering block has no fromY");
  assert.equal(typeof d.toX, "number", "d has a target x");

  // a left the window → an exit entry.
  const a = moveFor(moves, "a");
  assert.equal(a.exit, true, "a exited the window");
  assert.equal(a.toX, null, "an exiting block has no toX");
});

// ── (c) REORG — the marquee track-switch ─────────────────────────────────────────────────────────────

test("reorg track-switch: T (centre→strand) and T′ (strand→centre) SWAP their toY", () => {
  // prev: T on lane 0 (spine), T' on lane -1 (a loser strand below). Both at height 12 (a slot battle).
  const prev = layout([
    placed("P", "g", 11),
    placed("T", "P", 12, { lane: 0, role: "spine" }),
    placed("Tp", "P", 12, { lane: -1, role: "loser" }),
  ]);
  // next: the verdict flips — T' promoted to the spine (lane 0), T demoted to the strand (lane -1).
  const next = layout([
    placed("P", "g", 11),
    placed("T", "P", 12, { lane: -1, role: "loser" }),
    placed("Tp", "P", 12, { lane: 0, role: "spine" }),
  ]);
  const geom = baselineGeom(prev, next);
  const moves = planTransitions(prev, next, geom);

  const t = moveFor(moves, "T");
  const tp = moveFor(moves, "Tp");

  // T moved centre → strand: lane 0 → -1 is DOWN (larger y) → fromY < toY.
  assert.ok(t.fromY! < t.toY!, `T moved centre→strand, down (fromY ${t.fromY} < toY ${t.toY})`);
  // T' moved strand → centre: lane -1 → 0 is UP (smaller y) → fromY > toY (the opposite).
  assert.ok(tp.fromY! > tp.toY!, `T' moved strand→centre, up (fromY ${tp.fromY} > toY ${tp.toY})`);

  // The toY values SWAP: T ends where T' started, and vice versa.
  assert.equal(t.toY, tp.fromY, "T ends where T' began");
  assert.equal(tp.toY, t.fromY, "T' ends where T began");

  // Same height → no horizontal move; the switch is purely vertical.
  assert.equal(t.toX, t.fromX, "T did not move horizontally");
  assert.equal(tp.toX, tp.fromX, "T' did not move horizontally");
});

// ── invariants ──────────────────────────────────────────────────────────────────────────────────────

test("an unchanged block (same blockNo, same lane, same window) has from == to", () => {
  const prev = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  const next = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  const geom = baselineGeom(prev, next);
  const moves = planTransitions(prev, next, geom);
  for (const h of ["a", "b"]) {
    const m = moveFor(moves, h);
    assert.equal(m.enter, false, `${h} is not an enter`);
    assert.equal(m.exit, false, `${h} is not an exit`);
    assert.equal(m.fromX, m.toX, `${h} did not move in x`);
    assert.equal(m.fromY, m.toY, `${h} did not move in y`);
  }
});

test("enter is set for an added block, exit for a removed one", () => {
  // prev has x; next drops x and adds y.
  const prev = layout([placed("a", "g", 10), placed("x", "a", 11)]);
  const next = layout([placed("a", "g", 10), placed("y", "a", 11)]);
  const moves = planTransitions(prev, next, baselineGeom(prev, next));

  const y = moveFor(moves, "y");
  assert.equal(y.enter, true, "y was added → enter");
  assert.equal(y.exit, false);
  assert.equal(y.fromX, null);

  const x = moveFor(moves, "x");
  assert.equal(x.exit, true, "x was removed → exit");
  assert.equal(x.enter, false);
  assert.equal(x.toX, null);
});

test("a null prev (first frame) makes every block an enter", () => {
  const next = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  const moves = planTransitions(null, next, baselineGeom(null, next));
  assert.equal(moves.length, 2, "one move per next block, no exits");
  for (const m of moves) {
    assert.equal(m.enter, true, `${m.hash} enters on the first frame`);
    assert.equal(m.fromX, null);
    assert.equal(m.fromY, null);
    assert.equal(typeof m.toX, "number");
  }
});

test("output is deterministic — sorted by hash", () => {
  const prev = layout([placed("zzz", "g", 10), placed("aaa", "zzz", 11)]);
  const next = layout([
    placed("zzz", "g", 10),
    placed("aaa", "zzz", 11),
    placed("mmm", "aaa", 12),
  ]);
  const moves = planTransitions(prev, next, baselineGeom(prev, next));
  const hashes = moves.map((m) => m.hash);
  const sorted = [...hashes].sort();
  assert.deepEqual(hashes, sorted, "moves are sorted by hash");
});

// ── coordinate sanity — the FLIP geometry agrees with the renderer's helpers ────────────────────────

test("to-coordinates match blockX/laneY on the next layout (shared baseline)", () => {
  const prev = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  const next = layout([
    placed("a", "g", 10),
    placed("b", "a", 11),
    placed("c", "a", 11, { lane: 1, role: "undecided" }),
  ]);
  const geom = baselineGeom(prev, next);
  const moves = planTransitions(prev, next, geom);

  // c is on lane +1 at height 11 → its toX/toY must equal the renderer's helpers with this baseline.
  const c = moveFor(moves, "c");
  assert.equal(c.toX, blockX(11, next.minBlockNo, geom.spacing, geom.marginX));
  assert.equal(c.toY, laneY(1, geom.centerY, geom.laneHeight));
  // lane +1 is ABOVE centre → smaller y than a spine block at the same height.
  const a = moveFor(moves, "a");
  assert.ok(c.toY! < a.toY!, "lane +1 sits above the spine (smaller y)");
});

test("layoutRenderSignature changes for same-tip SVG-visible block updates", () => {
  const base = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  const same = layout([placed("a", "g", 10), placed("b", "a", 11)]);
  assert.equal(layoutRenderSignature(base), layoutRenderSignature(same));

  const richerSensor = layout([placed("a", "g", 10), placed("b", "a", 11, { sensors: 4 })]);
  assert.notEqual(layoutRenderSignature(base), layoutRenderSignature(richerSensor));

  const reclassified = layout([placed("a", "g", 10), placed("b", "a", 11, { lane: -1, role: "loser" })]);
  assert.notEqual(layoutRenderSignature(base), layoutRenderSignature(reclassified));

  const withBody = layout([placed("a", "g", 10), placed("b", "a", 11, { bodySize: 42_000 })]);
  assert.notEqual(layoutRenderSignature(base), layoutRenderSignature(withBody));

  // #2a: a newly-resolved ticker (e.g. a pushed block's ticker filled in by the next poll) is an
  // SVG-visible change — the signature must move so the FLIP re-renders and the label appears.
  const withTicker = layout([placed("a", "g", 10), placed("b", "a", 11, { ticker: "BEAN" })]);
  assert.notEqual(layoutRenderSignature(base), layoutRenderSignature(withTicker));
});

// ── #64: isFollowingTip — the "snap to newest vs hold the viewport" decision (pure scroll geometry) ─

test("isFollowingTip: pinned to the right edge → following", () => {
  assert.equal(isFollowingTip(1000, 700, 300), true); // gap 1000-700-300 = 0 ≤ slack
});

test("isFollowingTip: within slack of the edge → still following", () => {
  assert.equal(isFollowingTip(1000, 660, 300, 48), true); // gap 40 ≤ 48
});

test("isFollowingTip: content fits (no scroll) → following", () => {
  assert.equal(isFollowingTip(300, 0, 300), true); // gap 0
});

test("isFollowingTip: slack boundary is inclusive, one px past is not", () => {
  assert.equal(isFollowingTip(1000, 652, 300, 48), true); // gap exactly 48
  assert.equal(isFollowingTip(1000, 651, 300, 48), false); // gap 49 > 48
});

test("isFollowingTip: scrolled back beyond slack → NOT following (hold viewport)", () => {
  assert.equal(isFollowingTip(1000, 400, 300, 48), false); // gap 300
});

test("isFollowingTip: scrolled to the far left → NOT following", () => {
  assert.equal(isFollowingTip(1000, 0, 300), false); // gap 700
});

// ── pending_order overlay dispatch ───────────────────────────────────────────────────────────────

test("dispatchChainStreamMessage forwards pending_order frames to the overlay handler", () => {
  const order = {
    network: "mainnet",
    status: "pending",
    dex: "MINSWAP_V1",
    tx_id: "ab".repeat(32),
    output_index: 0,
    coin: "7000000",
    intent: {
      kind: "swap_exact_in",
      offer: { asset: "lovelace", amount: "5000000" },
      minimum_receive: { asset: "00".repeat(28) + ".504157", amount: "42" },
    },
  };
  const seen: unknown[] = [];

  const event = dispatchChainStreamMessage(JSON.stringify({ event: "pending_order", data: order }), {
    onPendingOrder: (o) => seen.push(o),
  });

  assert.equal(event, "pending_order");
  assert.deepEqual(seen, [order]);
});

test("dispatchChainStreamMessage ignores pongs and malformed frames", () => {
  assert.equal(dispatchChainStreamMessage("pong", { onReset: () => assert.fail("unexpected reset") }), null);
  assert.equal(dispatchChainStreamMessage("{not-json", { onReset: () => assert.fail("unexpected reset") }), null);
  assert.equal(dispatchChainStreamMessage(JSON.stringify({ data: {} }), { onReset: () => assert.fail("unexpected reset") }), null);
});
