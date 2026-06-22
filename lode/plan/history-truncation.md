---
type: Plan
title: "Configurable history truncation — implementation record"
---

# Configurable history truncation — implementation record

Companion to [ADR-0020](../decisions/0020-history-truncation.md). The *why* and the decision
are there; this is the *what landed* — components, the safety reasoning, and the test map. All
green (storage + node-app suites) on branch `history-truncation-2`.

## Components

| Piece | Where | Role |
|---|---|---|
| `RetentionPolicy` | `storage` | parse `months\|days\|hours\|epochs\|slots\|none` → slot window; `horizonSlot(frontier)` |
| `SealPolicy` | `storage` | when to seal a segment: byte budget / span / epoch-break; `defaultPolicy` = 512MB + epoch |
| `Segment` | `storage` | one `seg-NNNNNNNN.dat`; append (`fsync` flag) / read / scan / restore / inflight-guarded retire+delete |
| `ImmutableDb` | `storage` | directory of segments; batched fsync + `sync()` + `blockCount`; segment-aware `<dir>/index` sidecar (fast open); `pruneBelow` (O(1) unlink); legacy migration; `firstSlot`/`holdsGenesis` |
| `ChainDb` | `storage` | delegates `firstSlot`/`holdsGenesis`/`pruneBelow` (settled store only; volatile k always kept) |
| `Pruner` | `storage` | virtual-thread, frontier-relative, idempotent; checkpoint-floor (`min(horizon, checkpointSlot)`) |
| `HistoryRetention` | `node-app` | builds `RetentionPolicy` + `SealPolicy` from the flags; starts the `Pruner` |
| relay fix | `node-app/.../relay/ChainDbChainReader` | ORIGIN intersect only when `holdsGenesis()` |
| CLI | `NodeConfig`, `Main`, `FullNodeMain`, `FromGenesisSyncMain`, `NetworkTarget` | `--history-retention` / `--immutable-chunk`; epoch/slot lengths per network |

## Safety reasoning (per consumer)

- **snapshot follow (`FullNodeMain`)**: ledger state is the snapshot + the forward-applied,
  checkpointed UTxO overlay. Pruner floor = the overlay checkpoint slot ⇒ a restart's resume
  point is never pruned. The volatile k-window + active segment are never pruned anyway.
- **from-genesis (`FromGenesisSyncMain`)**: `MultiEraReplay`/`ChainStore` build the ledger
  forward from the live stream and never re-read stored blocks; `resumePoint()` is the tip
  (active segment, never pruned). So pruning behind the frontier is safe with **no floor** —
  the sync reaches the tip in near-constant disk.
- **relay / N2C serving**: the only thing lost is the ability to serve below the horizon — the
  accepted non-archival tradeoff; the relay reports `IntersectNotFound` honestly.

## Test map

- `RetentionPolicyTest` (+`Properties`), `SealPolicyTest`, `PrunerTest` — units + jqwik
  (horizon math, seal triggers, checkpoint cap).
- `SegmentTest` — append/read/scan, batched-fsync, truncated tail, concurrent reads, delete.
- `ImmutableDbTest` — master's behavioral + sidecar tests **unchanged**; new: segment rollover,
  legacy migration, `firstSlot`/`holdsGenesis`, prune (drop-below / straddle / never-active /
  reopen / crash-mid-prune / concurrent-read-while-prune / batched-append-then-prune);
  `ImmutableDbPruneProperties` (jqwik: nothing ≥ horizon dropped, tip kept, survives reopen).
- `ChainDbTest` — new: `holdsGenesis`/`firstSlot` across the boundary, prune delegation.
- `ChainDbChainReaderTest` — genesis ⇒ origin; non-genesis ⇒ not-found; recent point ⇒ served.
  `ForgeDiffuseTest` re-rooted to block 0 (genesis-rooted diffusion).
- `NodeConfigTest`, `HistoryRetentionTest` — flag parsing + policy/seal resolution + pruner start.

## Open / future

- **Live soak** (owner-run): a Preview/from-genesis sync under `--history-retention 1d
  --immutable-chunk 256MB` showing bounded disk + correct queries vs a node oracle.
- **From-genesis ledger checkpoint**: the engine currently rebuilds ledger state per run; a
  durable ledger+nonce checkpoint would let a *snapshot-less node* restart near the tip without
  re-syncing — orthogonal to pruning (pruning is already safe), tracked with the from-genesis
  engine.
