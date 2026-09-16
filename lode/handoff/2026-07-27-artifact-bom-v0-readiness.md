---
type: Report
title: "ARTIFACT-BOM-V0 accepted family readiness — handoff"
date: 2026-07-27
status: accepted
---

# ARTIFACT-BOM-V0 accepted family readiness — handoff

## Landing state

- Branch: `split/artifact-bom-proof-tooling-be37cfaf7`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-artifact-proof-tooling`
- Base: `be37cfaf7ab470cc0bbe0365866c5d8afff5284a`
- Accepted-family predecessor: branch `split/artifact-bom-v0-2407350c0`, based on
  `2407350c0d287f28d754273867aa7609a61a080f`
- Proof-tooling red: `3ed7c45b0` (`test(architecture): require shared artifact proof tuple`)
- Proof-tooling implementation: `14e2ca91e`, `63677dc70`, `dc390f276`, and `45d589d08`
- Source-binding review red: `2f4a874d5` (`test(architecture): reject unbound artifact proof
  sources`)
- Source-binding review fix: `0246c9bf9` (`fix(architecture): bind artifact proof to source roots`)
- Handoff update: the commit containing this update; record its exact SHA in the coordinator before
  integration
- Merge/push: not performed by this package
- Authority: local source/configuration work only; no runtime staging, publication, remote, or
  deployment

## Read first

- [Accepted readiness report](../reports/2026-07-27-artifact-bom-v0-readiness.md)
- ADR-0041 (local three-repository cut contracts; not retained in this repository). Its
  acceptance-relevant substance — §2 *Local artifact identity* — is restated inline in
  [ADR-0042](../decisions/0042-artifact-family-acceptance-basis.md) (2026-09-16), which also
  gives the exact history coordinate
  (`ee45c36b1^:lode/decisions/0041-local-three-repository-cut-contracts.md`) and resolves the
  `LEAN05` and `R12` tokens to retained files.
- The original provisional CUT-04 report and handoff (not retained in this repository)
- `config/architecture/zw3rk-artifact-family.tsv`

## Accepted state

- The table contains exactly 15 accepted coordinates: one platform and 14 libraries.
- The only final-table status is `accepted`; provisional, mixed, and unknown states fail closed.
- `acceptance_basis` replaces the obsolete refresh trigger and is limited to the ADR-0041/R12 basis,
  with LEAN-05 included where it affected the accepted boundary.
- Group, source-derived version, artifact ids, plugins, and platform constraints are statically
  bound to the table.
- Maven Local, composite, dependency substitution, flat-directory, source-control, file, sibling,
  project-platform, snapshot, latest, range, and dynamic fallbacks fail closed.
- Generated provenance and verification require `artifact_family_status=accepted`.
- `node-app` remains forbidden from Maven publication.
- `verify-local-artifact-repository.sh` can compare two independently produced repositories,
  requires complete path/type/file-byte identity, and writes a runner-compatible
  `bean-local-split-artifact-tuple-v1` only after both repositories pass the accepted-family
  verifier.
- The tuple binds the exact `cut_sha`, derived version, evidence-ledger SHA-256, and runner-compatible
  repository-tree SHA-256. It is atomically published without overwrite, read-only, canonical,
  strict-order, and rejected when writable, symlinked, malformed, or mismatched.
- The verifier script root and supplied `--source-repository` must each name their canonical Git
  top-level, be clean, and have `HEAD` exactly equal to `--source-sha`. A distinct clean checkout at
  that same commit remains supported; an unrelated repository, a repository subdirectory, or a
  verifier root at another commit fails before artifact verification. Tuple output is excluded from
  both source top-levels as well as both artifact repositories.
- Both Bitgongjakso and Kalxas standalone runners accept the same
  `--artifact-repository`/`--artifact-tuple` pair, verify it before invoking Gradle, and leave the
  supplied repository untouched. Supplying only half of the pair fails.

## Blockers and pickup points

- `ARTIFACT-BOM-V0` intentionally remains `SOURCE-BLOCKED`; do not edit the boundary-contract row
  until the final producer and cold-consumer proof is reviewed.
- No real repository was staged, no real two-build comparison was run, and no runtime tuple or final
  `CUT_SHA` was produced here. The new tests use deterministic synthetic repositories and a rejecting
  fake Gradle only.
- The accepted family must be replayed on the final combined source tip if this branch is rebased;
  rerun all static fixtures after conflict resolution.
- Runtime pickup is the existing clean-tree producer path run twice into separate new directories,
  followed by the comparator and both standalone owner consumers in exact-repository mode. Record
  the actual source SHA/version/ledger/tree tuple outside the source and artifact repositories so
  recording it does not change the version or either compared tree.

## Verification

- publication checker: PASS, 15 accepted coordinates
- publication fixtures: PASS
- fake-repository staging/evidence fixtures: PASS
- clean-source identity, dirty-source rejection, and wrong-HEAD rejection: PASS
- independent source-binding review: RED at `2f4a874d5` with both the unrelated-clean-repository and
  repository-subdirectory exploits accepted; GREEN at `0246c9bf9` with both rejected while the
  distinct clean checkout at the same commit remains accepted
- complete two-repository byte comparison and empty-directory mismatch rejection: PASS
- exact tuple generation/validation plus writable, symlinked, mismatched, and overwrite rejection:
  PASS
- shared Bitgongjakso/Kalxas exact-repository mode with rejecting fake Gradle: PASS
- standalone external-consumer fixture/checker: PASS
- standalone local-artifact publication fixture/checker: PASS
- three-owner runner fixture: architecture checks PASS; the wider fixture then stopped because
  `gitleaks` is unavailable outside the pinned development shell
- changed-shell Bash syntax: PASS
- `git diff --check`: PASS
- ShellCheck: unavailable outside the pinned development shell
- Nix/Gradle/Java/network/real staging/materialization: intentionally not run

## Next safe move

Review and integrate this source/configuration package. On the final combined clean tip, enter the
pinned development shell, run the real producer twice into distinct new repositories, compare them
with `verify-local-artifact-repository.sh --compare-repository ... --tuple-output ...`, and pass that
one first repository and tuple to both owner wrappers. Preserve the tuple and platform evidence
outside the source checkout. Only after the two cold consumers succeed against that exact accepted
repository should a separate `ARTIFACT-BOM-V0` `SOURCE-READY` transition be prepared.
