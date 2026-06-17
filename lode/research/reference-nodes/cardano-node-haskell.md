---
type: Research
title: "cardano-node (Haskell) — the canonical node"
---

# cardano-node (Haskell) — the canonical node

Local: `/Users/angerman/Projects/iohk/cardano-node` (+ `cardano-base`,
`cardano-ledger`, `ouroboros-consensus`). This is our ground truth.

## Layering

- **ouroboros-network** — diffusion: mux + mini-protocols + peer management.
- **ouroboros-consensus** — Praos, chain selection, **ChainDB**, HFC.
- **cardano-ledger** — era rules (STS), tx/block types, CDDL.
- **cardano-base** — crypto (Blake2b, Ed25519, VRF via libsodium fork, KES).

## ChainDB (the storage model we mirror, leaner)

- **ImmutableDB** — append-only finalized blocks, chunked per epoch, with a
  primary index (relativeSlot → offset) and a fixed-width secondary index
  (offset/headerOffset/size/CRC/hash/blockNo). Immutable past depth `k`.
- **VolatileDB** — recent blocks (hash-indexed), may be rolled back; GC'd once
  immutabilized.
- **LedgerDB** — ledger state: an anchor snapshot + a sequence of in-memory
  diffs (UTxO-HD `DbChangelog`). Backends: `V2InMemory` (full UTxO in RAM,
  ~24 GB on mainnet — what we avoid) or `V1LMDB` (UTxO on disk).

## What we take

The ChainDB *shape*, but with the UTxO **off-heap on disk** by default (our own
mmap/FFM backing store) so the resident set stays small regardless of UTxO size.
