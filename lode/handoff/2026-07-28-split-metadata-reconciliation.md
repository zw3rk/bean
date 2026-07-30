---
type: Report
title: "Three-owner split metadata reconciliation handoff"
date: 2026-07-28
status: metadata reconciliation complete; integration pending
---

# Three-owner split metadata reconciliation handoff

## Landing state

- Frozen base: `bc2bcad94a37cb7e7ec66f6d4221216c494a5ad4`.
- Branch/worktree:
  `split/metadata-reconciliation-bc2bcad94` /
  `/Users/angerman/Projects/iohk/cardano-bean-split-metadata-reconciliation`.
- Fixture RED: `7847ba8d1`.
- Metadata GREEN: `e18e12c73`.
- Generated-history refresh: `c76516d34`.
- Integration, push, materialization, and deployment: not performed.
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

This lane reconciles split metadata only. It assigns the sixteen previously omitted coordinator
proof paths to the split coordinator, makes the R12 census task catalog placement explicit, and
corrects reviewed lode ownership for concrete Kalxas evidence, Bitgongjakso operations/integration
documentation, and explicit cross-owner contracts. It does not change production source placement,
supported API decisions, repository-boundary contracts, native decisions, distribution decisions,
or cold-proof authority.

The generated lode catalog now resolves 1,868 tracked paths: 1,260 Kalxas, 81 Bitgongjakso,
407 zw3rk, 49 explicit shared contracts, and 71 repository-local generated indexes. The universal
manifest has 3,068 rows with no remaining conditional classifications. The shared-placement
catalog closes 208 generated/shared paths; 117 are split-coordinator-only.

## Blockers and pickup points

The final cut still depends first on source/API and coordinate closure, then on the serialized
native, distribution, artifact, and cold-proof lanes. The former durable coordinator archive input
was removed on 2026-07-30 because fresh local outputs are recovered by deletion and exact rerun.
The coordinate catalog still needs source remediation; it must not be closed by the superseded
acceptance-record machinery. This lane does not grant `D-01B` or source-cut authority.

## Verification

- `check-three-owner-extraction-manifests.sh --require-final`: PASS, 8,695 tracked paths and zero
  conditionals.
- `check-kalxas-extraction-manifest.sh --require-final`: PASS, 2,481 Kalxas paths.
- `check-cut-history-maps.sh`: PASS for both owner maps at `c76516d34`.
- lode ownership classify/resolve checks: PASS and deterministic.
- classifier, resolver, shared-placement, and three-owner manifest fixture suites: PASS.
- shared-path placement: historical PASS for this lane's then-current catalog; rerun after CUT-03
  source remediation rather than carrying its old blocker count forward.
- `lode-check.sh` and `lode-index.sh --check`: PASS; links, anchors, ADR numbering, OKF frontmatter,
  and all 70 per-directory indexes are clean.
- `git diff --check`: PASS.
- Nix, Gradle, Java, formatters, artifact production, materialization, publication, and deployment
  were intentionally not run in this metadata-only lane.

## Next safe move

Review the clean frozen tip and fast-forward it into the coordinator candidate. Then rerun the same
final metadata gates after the independently owned split lanes are integrated; do not treat this
metadata pass as authority to materialize or publish owner repositories.
