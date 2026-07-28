---
type: Report
title: "Three-owner split metadata reconciliation handoff"
date: 2026-07-28
status: implementation in progress
---

# Three-owner split metadata reconciliation handoff

## Landing state

- Frozen base: `bc2bcad94a37cb7e7ec66f6d4221216c494a5ad4`.
- Branch/worktree:
  `split/metadata-reconciliation-bc2bcad94` /
  `/Users/angerman/Projects/iohk/cardano-bean-split-metadata-reconciliation`.
- Fixture RED: `7847ba8d1`.
- Metadata GREEN, generated-history refresh, final verification, integration, push, materialization,
  and deployment: pending.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [Three-owner split scope](../reports/2026-07-23-three-owner-split-scope-and-execution.md)
- [Local three-repository cut contracts](../decisions/0041-local-three-repository-cut-contracts.md)
- [Owner proof generation](2026-07-27-owner-proof-generation-package.md)
- `config/architecture/lode-owner-overrides.tsv`
- `config/architecture/lode-ownership.tsv`
- `config/architecture/shared-path-placement.tsv`
- `config/architecture/kalxas-extraction.paths`
- `config/architecture/bitgongjakso-extraction.paths`
- `config/architecture/zw3rk-bean-retained.paths`

## Accepted state

This lane reconciles split metadata only. It assigns the coordinator proof scripts and their tests
to the split coordinator, makes the R12 census task catalog placement explicit, and corrects
reviewed lode ownership for concrete Kalxas evidence, Bitgongjakso operations/integration
documentation, and explicit cross-owner contracts. It does not change production source placement,
supported API decisions, repository-boundary contracts, native decisions, distribution decisions,
or cold-proof authority.

## Blockers and pickup points

The final cut still depends on the independently owned source/API, native, distribution, artifact,
and cold-proof lanes. Two pre-existing shared-placement authority blockers remain intentional:
coordinate conversion with cold owner proof, and a durable coordinator archive path.

## Verification

The fixture, catalog, manifest, shared-placement, history-filter, and documentation gates will be
recorded here after the generated outputs are committed. Heavy build tools are outside this
metadata-only lane.

## Next safe move

Complete the deterministic catalog/manifests/index/history regeneration, run the final metadata and
documentation gates from a clean commit, create a backup ref, and hand the exact tip to the
coordinator for review and fast-forward integration.
