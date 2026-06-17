---
type: ADR
title: "ADR-0004: Bootstrap from a Conway ledger snapshot (skip Byron)"
---

# ADR-0004: Bootstrap from a Conway ledger snapshot (skip Byron)

- **Status:** **Superseded by [ADR-0018](0018-genesis-sync-full-historical-validation.md)**
  (full sync from genesis, 2026-06-17). Originally Accepted (2026-06-07). The snapshot
  fast path it introduced lives on as the default "turbodaedalus" bootstrap; only its
  "never implement Byron / no genesis sync" thesis is reversed.
- **Date:** 2026-06-07
- **Related:** [amaru-rust](../research/reference-nodes/amaru-rust.md),
  [ADR-0013](0013-genesis-sync-and-bootstrap-trust.md),
  [ADR-0018](0018-genesis-sync-full-historical-validation.md)

## Context

Replaying from genesis means implementing Byron's distinct block format and
Ouroboros-Classic/BFT rules, plus every subsequent era — a huge surface for a
node that only needs to operate at the chain tip. Amaru avoids this by loading a
trusted ledger-state snapshot and validating forward.

## Decision

We will **bootstrap from a Conway-era ledger-state snapshot** and validate only
Conway (and later eras) forward. Byron and the intermediate eras are never
implemented. Snapshots come from **Mithril** (signed) or a synced cardano-node
(`cardano-cli query ledger-state` / `DebugEpochState`) as a reference oracle.

## Consequences

- Dramatically smaller implementation surface; fast bootstrap.
- We depend on a trusted snapshot source (Mithril) for genesis-of-trust.
- The era codecs are structured so adding Dijkstra is a new union arm, not a
  rewrite.
- Decoding the Conway `NewEpochState` CBOR is the single highest-risk task (its
  encoding is defined by cardano-ledger's `EncCBOR`, not the disk CDDL). De-risk
  with a field-by-field golden round-trip first (M2.0).

## Alternatives considered

- Full sync from genesis — rejected: enormous legacy surface, slow, off-mission.
