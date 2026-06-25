---
type: Plan
title: "Configurable backend bean index todos"
---

# Configurable Backend Bean Index Todos

Date: 2026-06-25

Detailed remaining-work plan:
[`configurable-backend-bean-index-remaining.md`](configurable-backend-bean-index-remaining.md).

## In Progress

- [x] Refactor `bean-index` around a shared runtime with backend selection.

## Core Runtime

- [x] Add `LiveIndex` and make `InMemoryIndex` implement it.
- [x] Change `IndexIngestor` to depend on `LiveIndex`.
- [x] Add `IndexBackend`, `BackendFactory`, and backend capability metadata.
- [x] Add snapshot backend factory.
- [x] Add LSM backend factory.
- [x] Add `LayeredLsmIndex` for read-only LSM base plus rollback-aware live overlay.
- [x] Add `CompositeBlockStore` for settled ImmutableDB plus volatile live blocks.
- [x] Wire `--backend=snapshot|lsm`, `--build`, `--lsm-dir`, and compatibility aliases.

## Shared Projections

- [x] Ensure handle, DEX pool, DEX trade, ledger projection, and anchor archive are wired by the shared runtime.
- [x] Run one anchor reconcile immediately after projection seeding when archive output is configured.
- [ ] Persist LSM projection snapshots under `<lsm-dir>/projections/`.
- [x] Add a versioned LSM manifest and runtime fail-closed checks.

## Follow-Ups

- [ ] Extract `BlockProjector` mutation stream from `InMemoryIndex` and `OffHeapIndex`.
- [ ] Add RocksDB backend using only the storage SPI.
- [x] Update packaged bean-index distribution docs for snapshot and LSM backend commands.
- [ ] Update `modules/bean-index.nix` launcher defaults to `BEAN_BACKEND=lsm` when that module is present in the deployment repo.
- [ ] Run preview smoke checks against `/health`, `/matches`, CNT token routes, DEX routes, UtxoRPC, and Ogmios.
