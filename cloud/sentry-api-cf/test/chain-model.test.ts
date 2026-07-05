// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- and regression tests for the pure ChainModel (buildLayout + diffLayout): the correctness core
// of the live chain view. Each fork shape from lode/plan/bean-sentry-live-chain-view.md §4 gets a
// positive assertion AND its negative/edge guard. The depth-1 tip-flip reorg is written FIRST (it
// drives the build/diff logic). node:test, no Cloudflare runtime.

import { test } from "node:test";
import assert from "node:assert/strict";
import { buildLayout, diffLayout } from "../src/chain-model.ts";
import type {
  ChainBlockRow,
  ChainResponse,
  ForkBranchRow,
  ChainLayout,
} from "../src/chain-types.ts";

// ── fixture helpers ──────────────────────────────────────────────────────────────────────────────

/** Build a ChainBlockRow with sane defaults; override only what a test cares about. */
function blk(
  hash: string,
  prev: string,
  blockNo: number,
  opts: Partial<ChainBlockRow> = {},
): ChainBlockRow {
  return {
    block_hash: hash,
    prev_hash: prev,
    slot_no: opts.slot_no ?? blockNo, // slot defaults to height; override for slot battles
    block_no: blockNo,
    pool_id: opts.pool_id ?? "pool",
    ticker: opts.ticker,
    pool_name: opts.pool_name,
    first_seen_ns: opts.first_seen_ns ?? String(blockNo * 1000),
    sensors: opts.sensors ?? 1,
    body_size: opts.body_size,
  };
}

function resp(blocks: ChainBlockRow[], forks: ForkBranchRow[] = [], settle = 6): ChainResponse {
  return { network: "preview", settle_depth: settle, blocks, forks };
}

/** Lane of a placed block by hash (asserts it exists). */
function laneOf(layout: ChainLayout, hash: string): number {
  const b = layout.blocks.find((x) => x.hash === hash);
  assert.ok(b, `block ${hash} must be placed`);
  return b!.lane;
}

function roleOf(layout: ChainLayout, hash: string): string {
  const b = layout.blocks.find((x) => x.hash === hash);
  assert.ok(b, `block ${hash} must be placed`);
  return b!.role;
}

test("buildLayout carries block_body_size → PlacedBlock.bodySize (0 when the row omits it)", () => {
  const layout = buildLayout(resp([blk("A", "ROOT", 1, { body_size: 16427 }), blk("B", "A", 2)]));
  const a = layout.blocks.find((x) => x.hash === "A")!;
  const b = layout.blocks.find((x) => x.hash === "B")!;
  assert.equal(a.bodySize, 16427);
  assert.equal(b.bodySize, 0); // a row with no body_size → 0 (graceful for pre-capture blocks)
});

test("buildLayout carries the window-resolved ticker/pool_name → PlacedBlock (default '' when absent)", () => {
  // #2a: the chain-window query resolves the producer ticker/pool_name (pool_dim + metadata_anchor),
  // so a block carries them directly — no dependency on the top-100 /v1/pools panel. buildLayout must
  // thread them onto PlacedBlock so the renderer can label the producer straight from the layout.
  const layout = buildLayout(
    resp([
      blk("A", "ROOT", 1, { pool_id: "issuerhashA", ticker: "BEAN", pool_name: "Bean Pool" }),
      blk("B", "A", 2, { pool_id: "issuerhashB" }), // no ticker resolved → '' (render short pool id)
    ]),
  );
  const a = layout.blocks.find((x) => x.hash === "A")!;
  const b = layout.blocks.find((x) => x.hash === "B")!;
  assert.equal(a.ticker, "BEAN");
  assert.equal(a.poolName, "Bean Pool");
  assert.equal(a.pool, "issuerhashA");
  assert.equal(b.ticker, ""); // unresolved → empty, never undefined (renderer shows the short pool id)
  assert.equal(b.poolName, "");
});

test("regression #2a: a producer beyond the top-100 still carries its ticker through the layout", () => {
  // The bug: block labeling read window.__poolBy (the top-100-by-block-count /v1/pools panel), so a
  // producer outside the top 100 rendered blank. The fix carries the ticker in the window row itself,
  // so buildLayout surfaces it regardless of any block-count ranking. A low-count producer resolves.
  const layout = buildLayout(
    resp([blk("LOW", "ROOT", 7, { pool_id: "rareissuer", ticker: "RARE", sensors: 1 })]),
  );
  const low = layout.blocks.find((x) => x.hash === "LOW")!;
  assert.equal(low.ticker, "RARE", "a rarely-forging pool's ticker survives — no top-100 gate");
});

// ── 2. DEPTH-1 TIP FLIP / reorg — the marquee, written FIRST (red→green) ─────────────────────────

test("depth-1 tip flip: T demoted, T' promoted, T'' added; lanes switch", () => {
  // prev: G→P→T on the spine, with competitor T' off-spine (a loser fork branch).
  const prevResp = resp(
    [blk("G", "ROOT", 1), blk("P", "G", 2), blk("T", "P", 3), blk("Tp", "P", 3, { sensors: 1 })],
    [{ fork_anchor: "P", branch_tip: "Tp", role: "loser", block_hashes: ["Tp"] }],
  );
  const prev = buildLayout(prevResp);
  // T is the spine tip in prev (higher sensors? no — same blockNo, tie broken by sensors then time).
  // T has sensors default 1, Tp sensors 1, T firstSeen 3000 < Tp firstSeen 3000? equal → hash tiebreak
  // "T" < "Tp" lexicographically, so T wins the spine.
  assert.equal(prev.tip, "T");
  assert.deepEqual(prev.spine, ["G", "P", "T"]);
  assert.equal(laneOf(prev, "T"), 0);
  assert.notEqual(laneOf(prev, "Tp"), 0);

  // next: the competitor extended — G→P→T'→T'' is now the spine; T is demoted off-spine.
  const nextResp = resp(
    [
      blk("G", "ROOT", 1),
      blk("P", "G", 2),
      blk("T", "P", 3),
      blk("Tp", "P", 3),
      blk("Tpp", "Tp", 4),
    ],
    [
      { fork_anchor: "P", branch_tip: "Tpp", role: "winner", block_hashes: ["Tp", "Tpp"] },
      { fork_anchor: "P", branch_tip: "T", role: "loser", block_hashes: ["T"] },
    ],
  );
  const next = buildLayout(nextResp);
  assert.equal(next.tip, "Tpp");
  assert.deepEqual(next.spine, ["G", "P", "Tp", "Tpp"]);
  assert.equal(laneOf(next, "Tp"), 0, "promoted winner T' on the spine");
  assert.notEqual(laneOf(next, "T"), 0, "demoted T off the spine");

  const K = nextResp.settle_depth;
  const d = diffLayout(prev, next, K);
  assert.ok(d.demoted.includes("T"), "T demoted (was spine, now strand)");
  assert.ok(d.promoted.includes("Tp"), "T' promoted (was strand, now spine)");
  assert.ok(d.added.includes("Tpp"), "T'' is new to the window");
});

// ── 1. SIMPLE SPINE (+) ──────────────────────────────────────────────────────────────────────────

test("simple linear spine: A→B→C all lane 0, spine=[A,B,C], tip=C, role spine", () => {
  const layout = buildLayout(resp([blk("A", "ROOT", 1), blk("B", "A", 2), blk("C", "B", 3)]));
  assert.deepEqual(layout.spine, ["A", "B", "C"]);
  assert.equal(layout.tip, "C");
  assert.equal(layout.minBlockNo, 1);
  assert.equal(layout.maxBlockNo, 3);
  for (const h of ["A", "B", "C"]) {
    assert.equal(laneOf(layout, h), 0, `${h} on the spine`);
    assert.equal(roleOf(layout, h), "spine", `${h} role spine`);
  }
});

test("empty network: no blocks → empty spine, null tip", () => {
  const layout = buildLayout(resp([]));
  assert.deepEqual(layout.spine, []);
  assert.equal(layout.tip, null);
  assert.deepEqual(layout.blocks, []);
});

// ── 3. DEPTH-K REORG ─────────────────────────────────────────────────────────────────────────────

test("depth-k reorg: 2-block losing tail vs 3-block winning branch", () => {
  // prev spine: G→P→L1→L2 (the 2-block tail) — but the competing branch W1→W2 ALREADY exists off P
  // as strands (it just hasn't outrun the tail yet at this height: L2 blockNo 4 == W2 blockNo 4, and
  // L2 wins the spine tie-break, so L1/L2 are the spine). This is the honest precondition for a
  // *promotion*: the winners must exist in prev as non-spine blocks.
  const prevResp = resp(
    [
      blk("G", "ROOT", 1),
      blk("P", "G", 2),
      blk("L1", "P", 3, { sensors: 9 }), // higher sensors → L tail holds the spine at this height
      blk("L2", "L1", 4, { sensors: 9 }),
      blk("W1", "P", 3, { sensors: 2 }),
      blk("W2", "W1", 4, { sensors: 2 }),
    ],
    [{ fork_anchor: "P", branch_tip: "W2", role: "undecided", block_hashes: ["W1", "W2"] }],
  );
  const prev = buildLayout(prevResp);
  assert.deepEqual(prev.spine, ["G", "P", "L1", "L2"], "the 2-block tail holds the spine in prev");
  assert.notEqual(laneOf(prev, "W1"), 0, "W1 is an off-spine strand in prev");

  // next: the W branch extends to W3 (blockNo 5) and now outruns the 2-block tail → spine flips.
  const nextResp = resp(
    [
      blk("G", "ROOT", 1),
      blk("P", "G", 2),
      blk("L1", "P", 3, { sensors: 9 }),
      blk("L2", "L1", 4, { sensors: 9 }),
      blk("W1", "P", 3, { sensors: 2 }),
      blk("W2", "W1", 4, { sensors: 2 }),
      blk("W3", "W2", 5, { sensors: 2 }),
    ],
    [
      { fork_anchor: "P", branch_tip: "W3", role: "winner", block_hashes: ["W1", "W2", "W3"] },
      { fork_anchor: "P", branch_tip: "L2", role: "loser", block_hashes: ["L1", "L2"] },
    ],
  );
  const next = buildLayout(nextResp);
  assert.deepEqual(next.spine, ["G", "P", "W1", "W2", "W3"]);

  const d = diffLayout(prev, next, nextResp.settle_depth);
  assert.deepEqual(d.demoted.slice().sort(), ["L1", "L2"], "the old-spine tail is demoted");
  // W1, W2 existed off-spine in prev → promoted; W3 is brand-new → added (never promoted).
  assert.ok(d.promoted.includes("W1"), "W1 promoted onto the spine (was a strand)");
  assert.ok(d.promoted.includes("W2"), "W2 promoted onto the spine (was a strand)");
  assert.ok(d.added.includes("W3"), "W3 is new to the window (added, not promoted)");
  assert.ok(!d.promoted.includes("W3"), "W3 was never in prev so it cannot be 'promoted'");
});

// ── 4. FLIP-BACK (regression) ────────────────────────────────────────────────────────────────────

test("flip-back regression: reorg then reorg back — model does not get stuck", () => {
  // state 0: G→P→A is the spine; B is an off-spine competitor at the same height.
  const s0 = buildLayout(
    resp(
      [blk("G", "ROOT", 1), blk("P", "G", 2), blk("A", "P", 3, { sensors: 5 }), blk("B", "P", 3, { sensors: 1 })],
      [{ fork_anchor: "P", branch_tip: "B", role: "undecided", block_hashes: ["B"] }],
    ),
  );
  assert.equal(s0.tip, "A");

  // state 1: B extends to B2 and wins → spine flips to G→P→B→B2; A demoted.
  const s1 = buildLayout(
    resp(
      [
        blk("G", "ROOT", 1),
        blk("P", "G", 2),
        blk("A", "P", 3, { sensors: 5 }),
        blk("B", "P", 3, { sensors: 1 }),
        blk("B2", "B", 4),
      ],
      [
        { fork_anchor: "P", branch_tip: "B2", role: "winner", block_hashes: ["B", "B2"] },
        { fork_anchor: "P", branch_tip: "A", role: "loser", block_hashes: ["A"] },
      ],
    ),
  );
  assert.equal(s1.tip, "B2");
  const d01 = diffLayout(s0, s1, 6);
  assert.ok(d01.demoted.includes("A"), "first reorg demotes A");
  assert.ok(d01.promoted.includes("B"), "first reorg promotes B");

  // state 2: A's branch catches back up A2→A3 and wins again → spine flips back to A's side.
  const s2 = buildLayout(
    resp(
      [
        blk("G", "ROOT", 1),
        blk("P", "G", 2),
        blk("A", "P", 3, { sensors: 5 }),
        blk("B", "P", 3, { sensors: 1 }),
        blk("B2", "B", 4),
        blk("A2", "A", 4),
        blk("A3", "A2", 5),
      ],
      [
        { fork_anchor: "P", branch_tip: "A3", role: "winner", block_hashes: ["A", "A2", "A3"] },
        { fork_anchor: "P", branch_tip: "B2", role: "loser", block_hashes: ["B", "B2"] },
      ],
    ),
  );
  assert.equal(s2.tip, "A3");
  const d12 = diffLayout(s1, s2, 6);
  // the swap of the first: B is demoted again, A promoted again. The model changed its mind cleanly.
  assert.ok(d12.demoted.includes("B"), "flip-back demotes B (the swap of the first reorg)");
  assert.ok(d12.promoted.includes("A"), "flip-back promotes A again — not stuck");
});

// ── 5. DANGLING PARENT (edge/negative) ───────────────────────────────────────────────────────────

test("dangling parent: prev_hash not in window — no throw, block on spine, minBlockNo reflects it", () => {
  // X's parent "OFFWINDOW" is not present; the walk stops at X but X stays on the spine.
  let layout!: ChainLayout;
  assert.doesNotThrow(() => {
    layout = buildLayout(resp([blk("X", "OFFWINDOW", 10), blk("Y", "X", 11), blk("Z", "Y", 12)]));
  });
  assert.deepEqual(layout.spine, ["X", "Y", "Z"], "spine enters from the dangling root X");
  assert.equal(layout.tip, "Z");
  assert.equal(layout.minBlockNo, 10, "minBlockNo reflects the dangling-rooted block");
  assert.equal(laneOf(layout, "X"), 0, "X (dangling root) is on the spine");
});

// ── 6. SLOT BATTLE ───────────────────────────────────────────────────────────────────────────────

test("slot battle: two blocks same slot/blockNo, same parent — both placed, one spine one strand", () => {
  let layout!: ChainLayout;
  assert.doesNotThrow(() => {
    layout = buildLayout(
      resp([
        blk("G", "ROOT", 1),
        blk("P", "G", 2),
        blk("S1", "P", 3, { slot_no: 100, sensors: 9 }),
        blk("S2", "P", 3, { slot_no: 100, sensors: 2 }),
      ]),
    );
  });
  // exactly one of S1/S2 on the spine (lane 0), the other on a non-zero lane.
  const l1 = laneOf(layout, "S1");
  const l2 = laneOf(layout, "S2");
  assert.notEqual(l1, l2, "the two same-slot blocks occupy different lanes");
  const onSpine = [l1, l2].filter((l) => l === 0).length;
  assert.equal(onSpine, 1, "exactly one of the slot-battle pair is on the spine");
  // S1 has more sensors so it wins the spine tie-break (greater sensors).
  assert.equal(laneOf(layout, "S1"), 0, "the higher-sensor block takes the spine");
  assert.notEqual(laneOf(layout, "S2"), 0);
});

// ── 7. NO-WINNER UNDECIDED (honesty) ─────────────────────────────────────────────────────────────

test("no-winner undecided: longest chain still picked, competing tip stays 'undecided'", () => {
  // No fork_branch row has role 'winner'. The spine must still pick the longest chain via tie-breaks,
  // and the competing tip's role must NOT be silently upgraded to 'winner'.
  const layout = buildLayout(
    resp(
      [
        blk("G", "ROOT", 1),
        blk("P", "G", 2),
        blk("A", "P", 3),
        blk("A2", "A", 4), // A's branch is longer → wins the spine by blockNo
        blk("B", "P", 3),
      ],
      [{ fork_anchor: "P", branch_tip: "B", role: "undecided", block_hashes: ["B"] }],
    ),
  );
  assert.equal(layout.tip, "A2", "longest chain wins even with no resolved winner");
  assert.deepEqual(layout.spine, ["G", "P", "A", "A2"]);
  assert.equal(roleOf(layout, "B"), "undecided", "competing tip stays undecided, never silent winner");
  // off-spine A-side has no fork row → defaults to 'undecided', never 'winner'.
  assert.notEqual(roleOf(layout, "B"), "winner");
});

// ── diffLayout extras: prev null, settled crossing K ─────────────────────────────────────────────

test("diff with prev null: everything added, nothing demoted/promoted/settled", () => {
  const next = buildLayout(resp([blk("A", "ROOT", 1), blk("B", "A", 2)]));
  const d = diffLayout(null, next, 6);
  assert.deepEqual(d.added.slice().sort(), ["A", "B"]);
  assert.deepEqual(d.demoted, []);
  assert.deepEqual(d.promoted, []);
  assert.deepEqual(d.settled, []);
});

test("settled: blocks newly crossing K from the tip are reported once", () => {
  // prev tip at blockNo 5 (A is depth 4); next extends to blockNo 7 so A is depth 6 ≥ K=5.
  const prev = buildLayout(resp(genLinear("A", 5)));
  const next = buildLayout(resp(genLinear("A", 7)));
  const K = 5;
  const d = diffLayout(prev, next, K);
  // In prev, A (blockNo 1) is depth 5-1=4 < 5 (not settled). In next, depth 7-1=6 ≥ 5 → newly settled.
  assert.ok(d.settled.includes("A1"), "A1 newly crosses K");
  // B at blockNo 2 in prev depth 3 <5; in next depth 5 ≥5 → newly settled too.
  assert.ok(d.settled.includes("A2"), "A2 newly crosses K");
  // A block already past K in prev must NOT be re-reported. Re-diffing identical layouts: nothing.
  const d2 = diffLayout(next, next, K);
  assert.deepEqual(d2.settled, [], "no double-report when depth unchanged");
});

/** Linear chain prefix-named blocks: <p>1 → <p>2 → … → <p>n (blockNo i). */
function genLinear(p: string, n: number): ChainBlockRow[] {
  const out: ChainBlockRow[] = [];
  for (let i = 1; i <= n; i++) {
    out.push(blk(`${p}${i}`, i === 1 ? "ROOT" : `${p}${i - 1}`, i));
  }
  return out;
}
