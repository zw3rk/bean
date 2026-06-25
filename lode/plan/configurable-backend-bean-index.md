---
type: Plan
title: "Configurable backend plan for one fully capable bean index"
---

# Configurable Backend Plan For One Fully Capable Bean Index

Date: 2026-06-25

## Objective

Build one shared `bean-index` runtime where snapshot and LSM are selectable storage backends, not separate application paths.

## Chosen Defaults

- `--backend=snapshot|lsm` is the primary selector.
- Existing `--snapshot`, `--off-heap-dir`, and `--off-heap-serve` remain compatibility aliases with warnings.
- LSM is the production-complete backend.
- Snapshot remains a fast/degraded backend with the same route set, with historical gaps documented.
- A storage SPI is introduced so RocksDB can be added later without another runtime split.

## Implementation Plan

1. Refactor to a shared runtime.
2. Add backend SPI and CLI.
3. Implement LSM base plus live overlay.
4. Extract shared block projection logic.
5. Make handle, DEX, ledger, and anchor wiring common.
6. Persist LSM projection bundles.
7. Fix block store for live follow.
8. Update ops launchers.

## Test Plan

- Unit tests for `LiveIndex`, `IndexIngestor`, `CompositeBlockStore`, and `LayeredLsmIndex`.
- Runtime tests for snapshot and LSM backend selection plus legacy flag mapping.
- Projection tests for LSM manifest and projection bundle compatibility.
- Integration checks:
  - `nix develop -c gradle :bean-index:test`
  - `nix develop -c make verify-rules`
  - `nix develop -c make docs-check`

## Rollout

1. Refactor interfaces and runtime assembly with snapshot behavior unchanged.
2. Add `LayeredLsmIndex` and tests.
3. Add LSM build manifest/projection bundle.
4. Enable `--backend=lsm` runtime locally against an existing LSM generation.
5. Deploy preview on alternate local ports.
6. Compare preview snapshot vs LSM routes.
7. Switch preview public service to LSM.
8. Repeat for preprod.
9. Repeat for mainnet.
10. Keep snapshot backend and old snapshot data until all three LSM services survive restart, live follow, and rollback-window tests.

## Assumptions

- LSM is the production backend; snapshot is retained for fast startup, development, and rollback.
- RocksDB is not implemented in this work, but the SPI must make it a backend-only addition later.
- Snapshot backend may expose the same routes with degraded historical completeness.
- LSM runtime must fail closed if its base index and projection bundle do not agree on tip.
- No public API routes are intentionally removed.
