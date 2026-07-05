// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Shared type contract for the live chain view (lode/plan/bean-sentry-live-chain-view.md +
// lode/decisions/0026-observatory-streaming-transport.md). Splits cleanly into two layers so the
// pieces are independent:
//   - the RAW rows that `GET /v1/chain` returns (ClickHouse JSON; uint64s come back as strings);
//   - the MODEL shapes the pure ChainModel (build/diff) produces, consumed by both the DO (server
//     authority) and the client renderer.
// Keeping this contract in one place is why the endpoint and the model can be built in parallel
// without colliding: they meet only here.

// ── Raw rows (the /v1/chain payload) ─────────────────────────────────────────────────────────────

/** One block of the recent per-network prev-hash DAG, aggregated across all sensors that saw it. */
export interface ChainBlockRow {
  block_hash: string;
  prev_hash: string;
  slot_no: number;
  block_no: number;
  pool_id: string; // issuer_vkey_hash (hex Blake2b-224 cold-key hash); == pool_dim.pool_id (same key-space)
  // ticker/pool_name are resolved IN the window query (#2a): a network-scoped LEFT JOIN of the block's
  // pool_id against sentry.pool_dim, with the metadata_anchor fallback the schema's block_header_attributed
  // view uses. They ride the row so a producer OUTSIDE the top-100 /v1/pools panel is still labeled. Both
  // are OPTIONAL: an ingest-PUSH header (chain-hub-do handlePush) carries no attribution — the next alarm
  // poll reconciles the row from ClickHouse and fills them in. Absent ⇒ '' downstream (never blank).
  ticker?: string; // resolved pool ticker ('' when pool_dim + metadata_anchor both lack one)
  pool_name?: string; // resolved human pool name ('' when unresolved)
  first_seen_ns: string; // min(observed_at_unix_nanos) across sensors — uint64 as a string
  sensors: number; // uniqExact(sensor_id) — confidence
  body_size?: number; // header-declared block_body_size (bytes) → fullness; 0/absent for pre-capture blocks
}

/** One branch of a fork, from sentry.fork_branch — which tips are resolved winners/losers. */
export interface ForkBranchRow {
  fork_anchor: string;
  branch_tip: string;
  role: BranchRole;
  block_hashes?: string[]; // the branch's blocks (orphaned set for a loser); OMITTED by the chain's
  //                          fork query for performance (the heavy column) — then no per-block role.
}

export type BranchRole = "winner" | "loser" | "undecided";

/** The full `GET /v1/chain` response: the windowed DAG + the fork verdicts + the settle depth K. */
export interface ChainResponse {
  network: string;
  settle_depth: number; // K — blocks past which a branch is locked (security param; from fork_events)
  blocks: ChainBlockRow[];
  forks: ForkBranchRow[];
}

// ── Model shapes (ChainModel output) ─────────────────────────────────────────────────────────────

/** Lane is the vertical track: 0 = the spine (centre), ±1/±2/… = fork strands above/below. */
export type PlacedRole = "spine" | BranchRole;

/** A block placed by ChainModel.build: its DAG fields plus the assigned lane + role for rendering. */
export interface PlacedBlock {
  hash: string;
  prevHash: string;
  slot: number;
  blockNo: number;
  pool: string; // issuer_vkey_hash (the raw producer id); render short when no ticker (#2a, item 3)
  ticker: string; // window-resolved pool ticker ('' when unresolved — the renderer falls back to `pool`)
  poolName: string; // window-resolved human pool name ('' when unresolved)
  firstSeenNs: string;
  sensors: number;
  bodySize: number; // block_body_size (bytes) → fullness; 0 when the capturing sensor predates the field
  lane: number; // 0 = spine; +1 above, -1 below, ±2… for further competitors
  role: PlacedRole; // 'spine' for on-spine blocks; the fork_branch role for strands
}

/** The laid-out chain: every block placed, the ordered spine, and the block-number window bounds. */
export interface ChainLayout {
  network: string;
  blocks: PlacedBlock[]; // every block in the window, lane assigned
  spine: string[]; // spine block hashes ordered oldest → tip
  tip: string | null; // the best tip's hash (null if empty)
  minBlockNo: number;
  maxBlockNo: number;
}

/**
 * The delta between two successive layouts — the events the DO broadcasts and the client animates:
 *   added    — hashes new to the window (→ tip-extend or fork-strand entry)
 *   demoted  — were on the old spine, no longer on the new (→ centre → strand: a reorg)
 *   promoted — on the new spine, were a strand before (→ strand → centre)
 *   settled  — now deeper than K from the tip (→ lock/fade)
 */
export interface ChainDiff {
  added: string[];
  demoted: string[];
  promoted: string[];
  settled: string[];
}
