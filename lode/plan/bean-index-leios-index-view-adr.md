---
type: Plan
title: "WP8: Leios index-view dimensions"
---

# WP8: Leios index-view dimensions

- **Status:** Proposed
- **Date:** 2026-07-01
- **Grounding:** `lode/plan/bean-index-leios-ready.md`, WP8 "Dimensioned Projection Design Gate"

## Context

Leios work needs speculative state (candidate EB pipelines, observed/certified divergence) without changing current `QueryIndex` semantics.

## Decision

- Introduce a canonical `IndexViewId` with exactly these values:
  - `canonical`
  - `observed`
  - `certified`
  - `speculative(candidateId)`
- Keep existing `QueryIndex`/RocksDB queries canonical-only by default.
- New Leios-aware query surfaces may request the desired view explicitly (`IndexViewId` parameter).
- For speculative-capable reads, dimensioning is mandatory for derived ledger views:
  - `utxo`
  - `asset`
  - `supply`
  - `holder`
- These views are only safe when implemented as overlays or with key-prefix dimensioning in storage.
- DEX, handles, and leaderboards remain canonical until a separate explicit dimensioning decision is made per projection.

## Consequences

- Canonical APIs keep current behavior and backward compatibility.
- Speculative reads are opt-in and explicit, preventing accidental leakage of non-certified state.
- Dimensioning work can be added per projection without forcing a schema break for all views.

## Approval gate

- No existing `RocksDbIndex` keyspace changes (including CF/schema rewrites or key migrations) are allowed until this dimensioned-projection design is approved.
