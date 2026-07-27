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
   second, and an zw3rk retained-tree rehearsal last, then publishes one private coordinator
   archive by a single namespace rename in state `PREPARED`. The runner does not claim fsync or
   power-loss durability. Final owner paths remain absent.
2. `publish-downstream` promotes Kalxas and Bitgongjakso from that archive, revalidates the promoted
   roots, and records `DOWNSTREAM_PUBLISHED`. Catchable failure rolls both paths back.
3. `stage-zw3rk-prune` requires a separate exact downstream-acceptance record and publishes only the
   retained zw3rk rehearsal to an explicit staging path. It records
   `ZW3RK_PRUNE_REHEARSAL_STAGED`; a later reviewed feature commit must perform the actual zw3rk
   source removal.

Every phase requires the same original explicit authority arguments and recanonicalizes and
revalidates them. The archive is evidence for those inputs, never substitute authority. The runner
never creates a remote, pushes, deploys, publishes the supplied artifact repository, moves
credentials, selects owner NOTICE wording, selects final paths, or edits the source worktree.

## Explicit inputs

Preparation requires all authority-bearing values on the command line:

- a full lowercase `CUT_SHA` and an exact clean source checkout whose `HEAD` equals it;
- an existing immutable artifact repository and a supplied
  `bean-local-split-artifact-tuple-v1` binding its cut, version, checksum-ledger hash, and full
  repository-tree hash;
- an external immutable `bean-local-split-acceptance-bundle-v1` whose source, accepted R12 table,
  independently repeated artifact builds, candidate manifests, operator review-attestation bytes,
  and three owner proof manifests bind to that exact tuple and cut;
- explicit physical Git, git-filter-repo, and gitleaks executables. Before its first external
  command, the privileged runner drops every caller-writable or non-canonical `PATH` directory.
  It byte-captures the three authorized repository tools into one private command directory,
  verifies their identities and SHA-256 values throughout the phase, and records the three
  original paths and hashes in the transaction plan for later-phase revalidation;
- three regular, non-symlink owner-specific NOTICE files;
- absent Kalxas and Bitgongjakso target paths;
- an absent persistent coordinator archive path;
- an absent zw3rk prune-rehearsal staging path; and
- a supplied `bean-zw3rk-prune-rehearsal-authority-v1` record scoped exactly to
  `ZW3RK_PRUNE_REHEARSAL_ONLY`.

No default path or legal wording exists. Paths containing any C0 or DEL byte or `=`, path
containment, symlink aliases at the final leaf, existing outputs, inside-source outputs, and
cross-filesystem promotions fail before staging. NOTICE files, the artifact tuple, and the prune
authority remain bound to their original caller inode and SHA-256 on every later phase. Preparation
copies their bytes through opened file descriptors into private, owner-only regular files before
validation or legal-root assembly; later phases verify both caller identity and captured bytes.

Normal execution accepts only the ADR-0041 local identities:
`/Users/angerman/Projects/kalxas/cardano-bean` and
`/Users/angerman/Projects/bitgongjakso/cardano-bean`. Fixture mode accepts only their exact
`run/kalxas/cardano-bean` and `run/bitgongjakso/cardano-bean` sandbox mappings. No split output may
contain or be inside the protected `/Users/angerman/Projects/bitgongjakso/www` repository. Normal
preparation records that repository's clean HEAD; every later phase requires the same clean HEAD.

## Fail-closed gates

Normal mode uses only a private detached checkout of the committed cut and requires:

- final three-owner manifests and checked history maps;
- cut-ready shared placement;
- source-ready repository-boundary contracts;
- a unique initially absent Gradle home, exact Gradle 9.4.1, strict dependency verification,
  refreshed dependencies, no build cache, rerun tasks, one worker, and the committed exact
  22-project class task list before the normal R12 bytecode checker;
- a proof-bound supported API at the explicit R12 epoch. The checker removes only IDs emitted by
  the exact machine-proof policy: accepted-family non-`node-app` artifacts with
  `proposed-supported` and remediation `-` or sole `PKG-16B`, exact `CONFIG-*` rows with sole
  `PKG-16C`/`PKG-16D`, and exact `CLOSURE-CURRENT`. All type/API, adapter artifact, `node-app`,
  native, distribution, unknown-ID, wrong-status, and wrong-remediation rows remain fatal;
- the immutable local-publication boundary and exact artifact repository verification;
- complete owner root templates;
- pinned Git 2.54.0, git-filter-repo 2.47.0, gitleaks 8.30.1, and Perl v5.34.1;
- no active forge PDF/Gradle process before cold-consumer checks;
- history-filter output for Kalxas and Bitgongjakso, with no remote and a full-history gitleaks
  scan;
- exact copied `LICENSE` and license-header bytes plus exact supplied NOTICE bytes;
- clean owner-root policy and `cut-cold-check` targets against the supplied immutable artifact URI
  and version; and
- final Git tree ledgers and hashes after legal-root assembly;
- regular owner roots with no internal symlinks, remotes, dirty files, or untracked files; and
- repeat HEAD, recomputed tree-ledger, evidence, policy, cold-consumer, artifact-tuple, and source
  checks before and after each promotion. The zw3rk phase repeats these checks for the current
  published Kalxas and Bitgongjakso roots before it may move the rehearsal.

The coordinator archive is recursively inspected with `lstat` without following links during every
phase and must contain no symlink, including below Git metadata and evidence directories. Both
downstream-validation evidence destinations must be absent and non-symlink before zw3rk staging and
again immediately before evidence promotion.

Fixture mode is mechanically useful but is not history evidence. It is available only to a
committed source carrying the exact `bean-local-three-owner-split-fixture-v1` marker. Its evidence
records `FIXTURE_SNAPSHOT_NOT_HISTORY` and `FIXTURE_STATIC_NO_SCAN`; it cannot be used to relax a
real cut.

## Transaction truth

Publishing directories under three different parents cannot be one filesystem transaction. The
runner does not claim otherwise.

- `prepare` uses one same-filesystem namespace rename of a complete private archive. No directory,
  plan, state, or rename is fsynced, so this is atomic visibility only, not a power-loss durability
  claim.
- every state record binds the exact plan SHA-256. Promotion rechecks the staged inode, Git HEAD,
  clean worktree, absence of internal symlinks, and a freshly generated tree ledger against the
  accepted evidence;
- downstream promotion is journaled as `PUBLISHING`, restricted to one filesystem, and traps
  `EXIT`, `INT`, `TERM`, and `HUP` to attempt exact-object rollback, then exits with the original
  failure or signal status.
- rollback or recovery moves a target only when its inode, HEAD, clean tree, and recomputed
  tree-ledger hash all match the prepared object and its archive stage is absent. An unexpected
  replacement or partial target is preserved and reported. `PREPARED` is written only after both
  exact stages are back and both final paths are absent; a failed move leaves `PUBLISHING`.
- a later invocation recognizes `PUBLISHING`, revalidates every original explicit input, and
  attempts the same exact-object recovery. Successful recovery stops for operator inspection.
- abrupt `SIGKILL`, kernel failure, or power loss can interrupt between cross-directory renames.
  Because the journal is not fsynced, its on-disk state after such an event is only best-effort.
  Rerun with the original explicit arguments and inspect; never accept a target while the journal
  says `PUBLISHING`, and never move an unexpected path into the archive.
- zw3rk staging uses its own `ZW3RK_REHEARSAL_STAGING` catchable-failure journal and exact-object
  rollback after external downstream validation. Validation bytes and their checksum record are
  promoted from private captures; catchable cleanup removes only their recorded inode and SHA-256.
  An unexpected replacement is preserved and reported, and the journal does not claim
  `DOWNSTREAM_PUBLISHED`. Exact cleanup leaves neither official validation-evidence path behind.
  Actual zw3rk pruning remains a separate commit/review/fast-forward operation.

## TDD and verification

Red commit `c739e7617` introduced the positive state-machine fixture and stale-SHA, collision,
symlink, preparation-interruption, pre-existing partial-target, and mid-publish interruption
negatives before the runner existed. Green commit `5e2756120` implemented the first runner.
Adversarial red `8eb4b066d` added caller-file swaps, missing/replaced published roots, coherent
archive redirection, C0/DEL paths, a real `TERM` barrier, and `SIGKILL` replacement recovery.
Green `0284ea837` binds every phase to original explicit inputs, captures legal/authority bytes,
recomputes accepted roots, and restricts rollback/recovery to exact objects.
Caller-capture follow-up `f908000a6` records each caller inode before opening the private capture
and repeats the identity check after hashing.
Archive-boundary red `a818bb322` reproduces an external-sentinel overwrite through an
archive-internal evidence symlink, a forbidden protected-`www` target, exact validation-evidence
cleanup, and unexpected evidence replacement. Green `e554c562f` closes those paths.
Startup-authority red `bc37f1c92` proves that a caller-writable `PATH` tool can otherwise execute
inside the privileged transaction. Its green closes caller `PATH` inheritance, captures the
three repository executables instead of exposing their sibling directory, binds their hashes in
the journal, and corrects the fixture's signal tests to target the actual runner child rather
than their background shell-function wrapper.

The proof-bound amendment adds RED commits `392d1a8c3`, `5b05735db`, `5ee2b5e4e`, `5c98dcecd`,
`5c192f7de`, and `772dd271b`, followed by GREEN commits `db44ca2ca`, `e4a091819`, `e21b41286`,
and `cd99e04ba`. Two artifact builds now run in separate `git clone --no-local` source trees with
separate absent build caches and repositories. Their proof binds source/tool/tree/inode identities,
Gradle 9.4.1 and executable bytes, and a dedicated initially absent version-probe cache. The
acceptance bundle permits C-to-T replay only when the fresh R12 table differs solely in column 3
`base_sha`; all other bytes, row order, observations, and final newline remain exact.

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

The amended Bash/Perl fixture suites are green. A real run of the new 22-task compile helper
remains deferred because the scheduled forge-PDF process was active at the immediate process
preflight; the helper was not allowed to compete for Gradle.

## Current blocker

The runner is executable machinery, not permission to bypass the current honest blockers. Normal
`prepare` must continue to fail until the committed cut itself passes cut-ready placement,
source-ready contract/API/artifact gates, and cold standalone owner roots. The operator must then
supply the literal persistent archive path and owner-approved NOTICE files. Only after both
promoted downstream trees are independently accepted may the separate zw3rk rehearsal phase run.

The current acceptance bundle does not prove native or application/node distributions. Those rows
must remain fatal until an independently reviewed source-bound distribution proof is integrated;
an attestation reviewer string is only an operator-supplied byte binding and is not a
cryptographically authenticated identity.
