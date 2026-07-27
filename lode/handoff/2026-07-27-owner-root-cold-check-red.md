---
type: Report
title: "Owner-root cold check — RED-to-GREEN static handoff"
date: 2026-07-27
status: blocked
---

# Owner-root cold check — RED-to-GREEN static handoff

## Landing state

- Base: KVM integration tip `de7386a0b12fd8c566240477e267bde213581ce5`.
- Branch/worktree:
  `split/owner-root-cold-check-de7386a0b` /
  `/Users/angerman/Projects/iohk/cardano-bean-owner-root-cold-check`.
- RED commits: `3612bfc10`, `122e0418e`, `cec3aad19`, `b36269f42`, and
  `7cdbf9218` (owner evidence-symlink rejection).
- Static GREEN implementations: `9eab65b09e4ed57106a0805e782025c85b1c99a5`
  (`split: wire exact owner-root dependencies`) and `acf470bff`
  (`fix(split): harden owner artifact evidence paths`).
- Merge, rebase, materialization, publication, real cold build, push, and deployment: not
  performed.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Full local split handoff](2026-07-26-three-owner-full-local-split.md)
- [CUT-04 local artifact production](2026-07-26-cut04-local-artifact-production.md)
- [Owner root overlays](../reports/2026-07-27-cut05b-owner-root-overlays.md)
- [Transactional runner handoff](2026-07-27-transactional-local-split-runner.md)
- `config/architecture/owner-root-coordinate-conversion.tsv`
- `buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt`
- `scripts/test/owner-root-templates-test.sh`

## Accepted state

The exact KVM-tip owner frontier contains 51 source-project dependency edges: 30 Bitgongjakso
edges in seven build files and 21 Kalxas edges in eight build files. The committed declarations now
use `zw3rkDependency(":artifact")`; the static dependency-direction parser accounts for the helper
calls as the same graph edges.

The helper selects mode only from the exact committed root identity:

- `cardano-bean` requires and uses the actual checked in-tree zw3rk project;
- `bitgongjakso-cardano-operations` and `kalxas-cardano-data` require the exact
  `ZW3RK_ARTIFACT_VERSION` and use
  `com.zw3rk.bean:<artifact>:${ZW3RK_ARTIFACT_VERSION}`; and
- an unknown root identity, missing in-tree project, missing or malformed version, or artifact
  outside the checked publication family fails.

There is no sibling, composite-build, substitution, Maven Local, dynamic-version, `flatDir`,
`sourceControl`, dummy-project, or project-presence fallback. Owner-local `project(...)`
dependencies remain owner-local.

Each 18-path owner template carries a byte-identical dependency helper, a byte-identical
fail-closed settings policy, and byte-identical dependency-verification metadata. The policy
requires an exact local file URI, exact cut version, and exact producer-ledger SHA; verifies the
ledger, provenance, artifact checksums, and exact zw3rk artifact family; confines the zw3rk group to
the exclusive repository; and rejects project repositories. The evidence directory must be
canonical and repository-confined. Provenance, the checksum ledger, and every ledger-listed
artifact must be canonical, confined to the appropriate repository/evidence tree, and a regular
file under `NOFOLLOW_LINKS`. The transactional runner passes the ledger SHA from the already-checked
artifact tuple.

## Blockers and pickup points

This is static GREEN wiring, not a successful cold owner build. All three Makefiles intentionally
fail `cut-cold-check` while
`THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF` remains in the committed verification metadata.
Their READMEs preserve
`COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF`.

Do not promote `STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED`,
`BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`, the coordinate-conversion catalog's blocked
gate, or any D-01B/cut readiness. The missing evidence is:

1. complete reviewed strict checksums for every third-party dependency resolved by each real
   materialized owner tree;
2. immutable artifacts produced from the exact eventual cut SHA, with the tuple, provenance, and
   ledger accepted;
3. a real empty-cache `--refresh-dependencies --dependency-verification strict clean check` in all
   three materialized roots; and
4. re-run evidence after rebasing this lane onto the eventual integration tip.

The KVM lane expressly prohibited Nix, Gradle, Java, and formatter execution, so Kotlin DSL and
real resolution remain unproved here. `scripts/test/local-three-owner-split-runner-test.sh`
exercised the fixture cold-consumer path with all three environment variables, then stopped at the
test's real-mode preflight because `gitleaks` was unavailable outside the pinned shell.

## Verification already run

- `bash scripts/check-dependency-direction.sh` — PASS: 40 projects, 118 direct main edges,
  18 declared test/integration edges, zero live exceptions.
- `bash scripts/check-owner-root-templates.sh` — PASS: all three 18-path templates.
- `bash scripts/test/owner-root-templates-test.sh` — PASS, including the 51-row reconciliation and
  adversarial root/helper/repository/metadata/Makefile fixtures plus no-follow, canonical,
  provenance confinement, ledger confinement, and ledger-listed-artifact rejection mutations for
  each of the three owner policies.
- `bash scripts/check-shared-path-placement.sh` and
  `bash scripts/test/shared-path-placement-test.sh` — PASS: 188 classified paths/rows.
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final` — PASS at
  `9eab65b09`; 8,655 tracked paths, zero conditionals.
- `bash scripts/test/three-owner-extraction-manifests-test.sh` — PASS.
- Bash syntax checks and `git diff --check` — PASS.
- `bash scripts/test/check-dependency-direction-test.sh` — pre-existing stale fixture assertion
  expects 115 main edges while the authoritative checker reports 118; the parallel fixture lane
  owns that reconciliation.

No Nix, Gradle, Java, formatter, external publication, materialization, or cold build was run.

## Next safe move

Rebase the static implementation onto the current integration tip and rerun all static gates. Then,
inside the pinned shell and against artifacts produced from that exact cut SHA, generate and review
the complete third-party verification metadata. Remove the pending marker only in the reviewed
metadata commit and run the transactional materialization plus real empty-cache cold checks. Keep
every readiness marker blocked unless all three owner checks pass with retained evidence.
