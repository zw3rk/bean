// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// ChainModel — the pure correctness core of the live chain view (lode/plan/bean-sentry-live-chain-view.md
// §4). `buildLayout` folds the windowed prev-hash DAG into a spine (best chain) + fork strands (lanes),
// and `diffLayout` derives the reorg events (added/demoted/promoted/settled) between two successive
// layouts. Both are pure: immutable inputs, deterministic output ordering, no I/O, no Cloudflare runtime.
// This is where reorg correctness lives — the renderer is a thin consumer of these shapes.

import type {
  ChainResponse,
  ChainBlockRow,
  ForkBranchRow,
  PlacedBlock,
  PlacedRole,
  ChainLayout,
  ChainDiff,
} from "./chain-types.ts";

// ── buildLayout ──────────────────────────────────────────────────────────────────────────────────

/**
 * Fold a windowed DAG into a laid-out chain: every block placed on a lane (0 = spine), the ordered
 * spine (oldest → tip), the best tip, and the block-number window bounds.
 *
 * Pure: `resp` is never mutated.
 */
export function buildLayout(resp: ChainResponse): ChainLayout {
  const blocks = resp.blocks;

  // Empty window → empty layout (tip null). minBlockNo/maxBlockNo are 0 by convention.
  if (blocks.length === 0) {
    return { network: resp.network, blocks: [], spine: [], tip: null, minBlockNo: 0, maxBlockNo: 0 };
  }

  // 1. Index by hash. If duplicate hashes appear, first wins (deterministic, defensive — the SQL
  //    GROUP BY block_hash should make these unique, but we never trust the input to throw).
  const byHash = new Map<string, ChainBlockRow>();
  for (const b of blocks) {
    if (!byHash.has(b.block_hash)) byHash.set(b.block_hash, b);
  }

  // children: parent hash → set of child hashes (only for parents present in the window).
  const children = new Map<string, string[]>();
  for (const b of byHash.values()) {
    if (byHash.has(b.prev_hash)) {
      const arr = children.get(b.prev_hash);
      if (arr) arr.push(b.block_hash);
      else children.set(b.prev_hash, [b.block_hash]);
    }
  }

  // 2. Tips = blocks with no observed child in the window.
  const tips: ChainBlockRow[] = [];
  for (const b of byHash.values()) {
    if (!children.has(b.block_hash)) tips.push(b);
  }

  // Resolve which tip hashes are fork winners (tie-break (b)).
  const winnerTips = new Set<string>();
  for (const f of resp.forks) {
    if (f.role === "winner") winnerTips.add(f.branch_tip);
  }

  // 3. Pick the BEST tip via the exact tie-break order.
  const bestTip = pickBestTip(tips, winnerTips);

  // 4. Spine = walk prevHash backward from the best tip until the parent is not in the window.
  //    A dangling parent simply stops the walk; the current block stays on the spine (never throw).
  const spine: string[] = [];
  const onSpine = new Set<string>();
  {
    let cur: ChainBlockRow | undefined = bestTip;
    const guard = new Set<string>(); // cycle guard — adversarial DAGs must not loop forever
    while (cur && !guard.has(cur.block_hash)) {
      guard.add(cur.block_hash);
      spine.push(cur.block_hash);
      onSpine.add(cur.block_hash);
      cur = byHash.get(cur.prev_hash); // undefined when the parent dangles off the window → stop
    }
  }
  spine.reverse(); // collected tip → oldest; flip to oldest → tip

  // Role lookup: the fork_branch role whose block_hashes contains a given block (undecided default).
  const roleByHash = buildRoleIndex(resp.forks);

  // 5. Lanes. Spine blocks → lane 0, role 'spine'. Every off-spine block inherits the lane of its
  //    fork subtree (the maximal off-spine chain hanging off one anchor child).
  const laneByHash = assignLanes(byHash, children, onSpine);

  // Assemble placed blocks. Iterate in a deterministic order (blockNo asc, then hash asc) so the
  // output array is stable across runs — the tests and the renderer rely on this.
  const ordered = [...byHash.values()].sort(cmpBlockNoThenHash);
  const placed: PlacedBlock[] = ordered.map((b) => {
    const onTheSpine = onSpine.has(b.block_hash);
    const role: PlacedRole = onTheSpine ? "spine" : roleByHash.get(b.block_hash) ?? "undecided";
    return {
      hash: b.block_hash,
      prevHash: b.prev_hash,
      slot: b.slot_no,
      blockNo: b.block_no,
      pool: b.pool_id,
      // #2a: carry the window-resolved producer attribution straight through to the renderer. Absent on
      // a raw ingest-PUSH header (reconciled by the next poll) → default '' so it is never undefined.
      ticker: b.ticker ?? "",
      poolName: b.pool_name ?? "",
      firstSeenNs: b.first_seen_ns,
      sensors: b.sensors,
      bodySize: Number(b.body_size) || 0,
      lane: onTheSpine ? 0 : laneByHash.get(b.block_hash) ?? 0,
      role,
    };
  });

  let minBlockNo = Infinity;
  let maxBlockNo = -Infinity;
  for (const b of byHash.values()) {
    if (b.block_no < minBlockNo) minBlockNo = b.block_no;
    if (b.block_no > maxBlockNo) maxBlockNo = b.block_no;
  }

  return {
    network: resp.network,
    blocks: placed,
    spine,
    tip: bestTip.block_hash,
    minBlockNo,
    maxBlockNo,
  };
}

/** The best-tip tie-break, applied in the exact order the spec mandates. */
function pickBestTip(tips: ChainBlockRow[], winnerTips: Set<string>): ChainBlockRow {
  // tips is non-empty here (caller guarantees the window is non-empty; a non-empty DAG has ≥1 tip).
  let best = tips[0];
  for (let i = 1; i < tips.length; i++) {
    if (betterTip(tips[i], best, winnerTips)) best = tips[i];
  }
  return best;
}

/** True iff candidate `a` is a strictly better tip than incumbent `b`, by the ordered tie-break. */
function betterTip(a: ChainBlockRow, b: ChainBlockRow, winnerTips: Set<string>): boolean {
  // (a) greatest blockNo
  if (a.block_no !== b.block_no) return a.block_no > b.block_no;
  // (b) a tip that is a resolved fork winner beats one that is not
  const aw = winnerTips.has(a.block_hash);
  const bw = winnerTips.has(b.block_hash);
  if (aw !== bw) return aw;
  // (c) greatest sensors
  if (a.sensors !== b.sensors) return a.sensors > b.sensors;
  // (d) smallest firstSeenNs (uint64 string → compare as BigInt)
  const an = BigInt(a.first_seen_ns);
  const bn = BigInt(b.first_seen_ns);
  if (an !== bn) return an < bn;
  // (e) lexicographically smallest hash (total order, deterministic)
  return a.block_hash < b.block_hash;
}

/** Map block hash → its fork_branch role (winner/loser/undecided). Earlier fork rows win on overlap.
 * `block_hashes` is optional: the chain's fork query drops it for performance (it's the heavy column —
 * see chainForksSql), in which case there is no per-block role index and off-spine blocks stay
 * 'undecided'; callers that DO provide it (or fixtures) still get precise colouring. */
function buildRoleIndex(forks: ForkBranchRow[]): Map<string, PlacedRole> {
  const m = new Map<string, PlacedRole>();
  for (const f of forks) {
    // The branch TIP is always known (cheap column) — colour it even when block_hashes was dropped,
    // so an orphaned strand's tip still shows as 'loser' (red) in the hero. Tips take precedence.
    if (f.branch_tip) m.set(f.branch_tip, f.role);
    for (const h of f.block_hashes ?? []) {
      if (!m.has(h)) m.set(h, f.role);
    }
  }
  return m;
}

/**
 * Assign a non-zero lane to every off-spine block.
 *
 * A fork *subtree* is the maximal connected set of off-spine blocks rooted at one off-spine child of
 * an anchor (a spine block, or a dangling root, with ≥1 off-spine child). For each anchor we order its
 * competing subtrees by:
 *   (1) descending max(sensors) in the subtree,
 *   (2) ascending min(firstSeenNs) in the subtree,
 *   (3) ascending subtree-tip hash,
 * and assign lanes +1, -1, +2, -2, +3, … in that order. Every block in a subtree inherits that lane.
 *
 * Lane numbering restarts per anchor (the §4 "above = first competitor, below = second" reading).
 */
function assignLanes(
  byHash: Map<string, ChainBlockRow>,
  children: Map<string, string[]>,
  onSpine: Set<string>,
): Map<string, number> {
  const laneByHash = new Map<string, number>();

  // Group off-spine subtree roots by their anchor (the parent hash they hang off of). An off-spine
  // root is an off-spine block whose parent is on the spine OR not in the window (dangling). The
  // anchor key is the parent hash either way.
  const rootsByAnchor = new Map<string, string[]>();
  for (const b of byHash.values()) {
    if (onSpine.has(b.block_hash)) continue;
    const parent = byHash.get(b.prev_hash);
    const parentOnSpine = parent !== undefined && onSpine.has(parent.block_hash);
    const parentDangling = parent === undefined;
    if (parentOnSpine || parentDangling) {
      const arr = rootsByAnchor.get(b.prev_hash);
      if (arr) arr.push(b.block_hash);
      else rootsByAnchor.set(b.prev_hash, [b.block_hash]);
    }
  }

  // For deterministic anchor iteration, process anchors in ascending hash order.
  const anchors = [...rootsByAnchor.keys()].sort();

  for (const anchor of anchors) {
    const roots = rootsByAnchor.get(anchor)!;
    // Materialise each competing subtree (the set of off-spine blocks reachable downward from a root).
    const subtrees = roots.map((root) => collectSubtree(root, byHash, children, onSpine));
    // Order the competing subtrees by the spec's key.
    subtrees.sort((x, y) => {
      if (x.maxSensors !== y.maxSensors) return y.maxSensors - x.maxSensors; // (1) desc sensors
      const xn = x.minFirstSeen;
      const yn = y.minFirstSeen;
      if (xn !== yn) return xn < yn ? -1 : 1; // (2) asc firstSeenNs
      return x.tipHash < y.tipHash ? -1 : x.tipHash > y.tipHash ? 1 : 0; // (3) asc tip hash
    });
    // Assign lanes +1, -1, +2, -2, … per the sorted order; every block in the subtree inherits it.
    subtrees.forEach((st, i) => {
      const lane = laneForRank(i); // 0→+1, 1→-1, 2→+2, 3→-2, …
      for (const h of st.hashes) laneByHash.set(h, lane);
    });
  }

  return laneByHash;
}

/** rank 0,1,2,3,4… → lane +1,-1,+2,-2,+3,…  (first competitor above, second below, then further out). */
function laneForRank(rank: number): number {
  const step = Math.floor(rank / 2) + 1; // 0,1→1 ; 2,3→2 ; 4,5→3 …
  return rank % 2 === 0 ? step : -step; // even rank above (+), odd below (-)
}

interface Subtree {
  hashes: string[]; // every off-spine block in the subtree (root downward)
  maxSensors: number;
  minFirstSeen: bigint;
  tipHash: string; // the subtree's tip: greatest blockNo, tie → smallest hash
}

/** Collect the off-spine subtree hanging off `root` (downward via children, never crossing the spine). */
function collectSubtree(
  root: string,
  byHash: Map<string, ChainBlockRow>,
  children: Map<string, string[]>,
  onSpine: Set<string>,
): Subtree {
  const hashes: string[] = [];
  let maxSensors = -Infinity;
  let minFirstSeen = (1n << 128n); // larger than any uint64
  let tipBlockNo = -Infinity;
  let tipHash = root;

  const stack = [root];
  const seen = new Set<string>(); // cycle guard
  while (stack.length > 0) {
    const h = stack.pop()!;
    if (seen.has(h) || onSpine.has(h)) continue;
    seen.add(h);
    const b = byHash.get(h);
    if (!b) continue;
    hashes.push(h);
    if (b.sensors > maxSensors) maxSensors = b.sensors;
    const fs = BigInt(b.first_seen_ns);
    if (fs < minFirstSeen) minFirstSeen = fs;
    // Track the subtree tip (greatest blockNo, tie → smallest hash) for the ordering key.
    if (b.block_no > tipBlockNo || (b.block_no === tipBlockNo && h < tipHash)) {
      tipBlockNo = b.block_no;
      tipHash = h;
    }
    const kids = children.get(h);
    if (kids) for (const k of kids) if (!onSpine.has(k)) stack.push(k);
  }

  return { hashes, maxSensors, minFirstSeen, tipHash };
}

/** Deterministic ordering for the placed-blocks array: blockNo ascending, then hash ascending. */
function cmpBlockNoThenHash(a: ChainBlockRow, b: ChainBlockRow): number {
  if (a.block_no !== b.block_no) return a.block_no - b.block_no;
  return a.block_hash < b.block_hash ? -1 : a.block_hash > b.block_hash ? 1 : 0;
}

// ── diffLayout ───────────────────────────────────────────────────────────────────────────────────

/**
 * Derive the reorg events between two successive layouts.
 *
 *   added    — hashes present in `next` but not in `prev` (prev null ⇒ every next hash).
 *   demoted  — hashes on prev.spine but NOT on next.spine (centre → strand).
 *   promoted — hashes on next.spine that existed in prev as a NON-spine block (strand → centre).
 *   settled  — hashes in `next` whose depth-from-tip ≥ settleDepth that were NOT already that deep in
 *              `prev` (newly crossed K); prev null ⇒ [].
 *
 * Each result list is sorted ascending for stable, testable output. Pure: inputs are never mutated.
 */
export function diffLayout(
  prev: ChainLayout | null,
  next: ChainLayout,
  settleDepth: number,
): ChainDiff {
  const nextHashes = new Set(next.blocks.map((b) => b.hash));
  const nextSpine = new Set(next.spine);

  // prev null ⇒ a cold start: everything in next is new; nothing demoted/promoted/settled.
  if (prev === null) {
    return { added: sortedArr(nextHashes), demoted: [], promoted: [], settled: [] };
  }

  const prevHashes = new Set(prev.blocks.map((b) => b.hash));
  const prevSpine = new Set(prev.spine);

  // added = next − prev
  const added: string[] = [];
  for (const h of nextHashes) if (!prevHashes.has(h)) added.push(h);

  // demoted = prev.spine − next.spine
  const demoted: string[] = [];
  for (const h of prevSpine) if (!nextSpine.has(h)) demoted.push(h);

  // promoted = (next.spine ∩ prevBlocks) − prev.spine
  const promoted: string[] = [];
  for (const h of nextSpine) {
    if (prevHashes.has(h) && !prevSpine.has(h)) promoted.push(h);
  }

  // settled = blocks in next at depth ≥ K from the next tip that were NOT already ≥ K deep in prev.
  // Depth-from-tip uses the layout's own maxBlockNo (the tip height of that layout).
  const prevDepthByHash = new Map<string, number>();
  for (const b of prev.blocks) prevDepthByHash.set(b.hash, prev.maxBlockNo - b.blockNo);

  const settled: string[] = [];
  for (const b of next.blocks) {
    const nextDepth = next.maxBlockNo - b.blockNo;
    if (nextDepth < settleDepth) continue; // not deep enough now
    const prevDepth = prevDepthByHash.get(b.hash);
    const wasAlreadySettled = prevDepth !== undefined && prevDepth >= settleDepth;
    if (!wasAlreadySettled) settled.push(b.hash); // newly crossed K (or brand-new at ≥K depth)
  }

  added.sort();
  demoted.sort();
  promoted.sort();
  settled.sort();
  return { added, demoted, promoted, settled };
}

/** A Set<string> as a sorted array (deterministic output). */
function sortedArr(s: Set<string>): string[] {
  return [...s].sort();
}
