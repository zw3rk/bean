---
type: Report
title: "Fail-closed transactional local split runner"
date: 2026-07-27
---

# Fail-closed transactional local split runner

## Outcome

`scripts/architecture/run-local-three-owner-split.sh` is the bounded final-local-cut orchestrator
for ADR-0041. It does not grant cut authority and it cannot prune the zw3rk source repository.
Instead, it makes the irreversible boundary explicit as three states:

1. `prepare` verifies one clean exact `CUT_SHA`, stages Kalxas history first, Bitgongjakso history
   second, and an zw3rk retained-tree rehearsal last, then atomically publishes one private
   coordinator archive in state `PREPARED`. Final owner paths remain absent.
2. `publish-downstream` promotes Kalxas and Bitgongjakso from that archive, revalidates the promoted
   roots, and records `DOWNSTREAM_PUBLISHED`. Catchable failure rolls both paths back.
3. `stage-zw3rk-prune` requires a separate exact downstream-acceptance record and publishes only the
   retained zw3rk rehearsal to an explicit staging path. It records
   `ZW3RK_PRUNE_REHEARSAL_STAGED`; a later reviewed feature commit must perform the actual zw3rk
   source removal.

The runner never creates a remote, pushes, deploys, publishes the supplied artifact repository,
moves credentials, selects owner NOTICE wording, selects final paths, or edits the source
worktree.

## Explicit inputs

Preparation requires all authority-bearing values on the command line:

- a full lowercase `CUT_SHA` and an exact clean source checkout whose `HEAD` equals it;
- an existing immutable artifact repository and a supplied
  `bean-local-split-artifact-tuple-v1` binding its cut, version, checksum-ledger hash, and full
  repository-tree hash;
- three regular, non-symlink owner-specific NOTICE files;
- absent Kalxas and Bitgongjakso target paths;
- an absent persistent coordinator archive path;
- an absent zw3rk prune-rehearsal staging path; and
- a supplied `bean-zw3rk-prune-rehearsal-authority-v1` record scoped exactly to
  `ZW3RK_PRUNE_REHEARSAL_ONLY`.

No default path or legal wording exists. Paths containing control bytes or `=`, path containment,
case-independent symlink aliases at the final leaf, existing outputs, inside-source outputs, and
cross-filesystem promotions fail before staging.

## Fail-closed gates

Normal mode uses only a private detached checkout of the committed cut and requires:

- final three-owner manifests and checked history maps;
- cut-ready shared placement;
- source-ready repository-boundary contracts;
- a fully remediated supported API;
- the immutable local-publication boundary and exact artifact repository verification;
- complete owner root templates;
- pinned Git 2.54.0, git-filter-repo 2.47.0, gitleaks 8.30.1, and Perl v5.34.1;
- no active forge PDF/Gradle process before cold-consumer checks;
- history-filter output for Kalxas and Bitgongjakso, with no remote and a full-history gitleaks
  scan;
- exact copied `LICENSE` and license-header bytes plus exact supplied NOTICE bytes;
- clean owner-root policy and `cut-cold-check` targets against the supplied immutable artifact URI
  and version; and
- final Git tree ledgers and hashes after legal-root assembly.

Fixture mode is mechanically useful but is not history evidence. It is available only to a
committed source carrying the exact `bean-local-three-owner-split-fixture-v1` marker. Its evidence
records `FIXTURE_SNAPSHOT_NOT_HISTORY` and `FIXTURE_STATIC_NO_SCAN`; it cannot be used to relax a
real cut.

## Transaction truth

Publishing directories under three different parents cannot be one filesystem transaction. The
runner does not claim otherwise.

- `prepare` is one atomic rename of a complete private archive.
- every state record binds the exact plan SHA-256, and promotion rechecks the three staged Git
  heads recorded by that plan;
- downstream promotion is journaled as `PUBLISHING`, restricted to one filesystem, and traps
  `EXIT`, `INT`, `TERM`, and `HUP` to move promoted roots back into the archive.
- a later invocation recognizes `PUBLISHING`, recovers recognizable moved roots, restores
  `PREPARED`, and stops for inspection.
- abrupt `SIGKILL`, kernel failure, or power loss can interrupt between cross-directory renames.
  The safe continuation is to rerun `publish-downstream`; never accept a target while the journal
  says `PUBLISHING`.
- zw3rk staging is a separate one-directory promotion after external downstream validation. Actual
  zw3rk pruning remains a separate commit/review/fast-forward operation.

## TDD and verification

Red commit `c739e7617` introduced the positive state-machine fixture and stale-SHA, collision,
symlink, preparation-interruption, pre-existing partial-target, and mid-publish interruption
negatives before the runner existed. Green commit `5e2756120` implements the runner. The final
trust audit adds plan-tamper and mid-zw3rk-promotion rollback coverage, confines fixture outputs to
their fixture sandbox, binds promoted Git heads, and rechecks the immutable artifact tuple after
cold-consumer validation.

Verified:

- `nix develop -c bash scripts/test/local-three-owner-split-runner-test.sh`
- `bash scripts/test/shared-path-placement-test.sh`
- `bash scripts/check-shared-path-placement.sh`
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final`
- `bash -n scripts/architecture/run-local-three-owner-split.sh
  scripts/test/local-three-owner-split-runner-test.sh`
- `nix develop -c shellcheck -x scripts/architecture/run-local-three-owner-split.sh
  scripts/test/local-three-owner-split-runner-test.sh`
- `git diff --check`

No Gradle task, final target, persistent coordinator archive, zw3rk prune staging path, remote, live
service, or deployment was created by this package.

## Current blocker

The runner is executable machinery, not permission to bypass the current honest blockers. Normal
`prepare` must continue to fail until the committed cut itself passes cut-ready placement,
source-ready contract/API/artifact gates, and cold standalone owner roots. The operator must then
supply the literal persistent archive path and owner-approved NOTICE files. Only after both
promoted downstream trees are independently accepted may the separate zw3rk rehearsal phase run.
