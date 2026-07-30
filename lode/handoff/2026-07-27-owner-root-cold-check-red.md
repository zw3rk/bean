---
type: Report
title: "Owner-root reviewed cold-proof bundle handoff"
date: 2026-07-27
status: implementation-ready; real reviewed proofs pending
---

# Owner-root reviewed cold-proof bundle handoff

## Landing state

- Archive-authority-rebased base:
  `73d31959985c4865768f732ae51b1175c913d217`.
- Branch/worktree:
  `split/owner-proof-bundles-73d319599` /
  `/Users/angerman/Projects/iohk/cardano-bean-owner-proof-bundles`.
- Strict-template RED/GREEN:
  `524282bf2` / `3925fe646`.
- Owner-proof runner RED/GREEN:
  `76d8825b6` / `742507b91`.
- Backup for the strict-template sub-lane:
  `backup/owner-template-strict-locking-3925fe646`.
- Merge, rebase, real bundle generation, real materialization, publication, push, and deployment:
  not performed.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Full local split handoff](2026-07-26-three-owner-full-local-split.md)
- [Idempotent materializer handoff](2026-07-30-idempotent-local-split-materializer.md)
- [CUT-04 local artifact production](2026-07-26-cut04-local-artifact-production.md)
- `scripts/architecture/verify-owner-cold-proof-bundle.sh`
- `scripts/architecture/run-local-three-owner-split.sh`
- `scripts/test/owner-cold-proof-bundle-test.sh`
- `scripts/test/local-three-owner-split-runner-test.sh`
- `scripts/test/owner-root-templates-test.sh`

## Accepted state

Each owner now has a fail-closed, externally reviewed proof-bundle contract bound to:

- exact owner;
- full 40-hex `CUT_SHA`;
- derived `0.1.0-cut.<first-12>` version;
- exactly 18 zw3rk, 8 Bitgongjakso, or 14 Kalxas project `gradle.lockfile` files;
- exactly one `buildSrc/gradle.lockfile`; and
- exactly one `gradle/verification-metadata.xml`.

`manifest.tsv` canonically binds every payload relative path and SHA-256. The verifier rejects an
incorrect owner/CUT/version, missing or extra inventory, out-of-order or unsafe paths, wrong hashes,
control bytes, symlinks, hard links, special files, writable files/directories, and a repository
that is not the clean true Git top-level at the exact CUT.

The metadata verifier is semantic rather than byte-equal to the blocked template. It requires:

- `verify-metadata=true` and `verify-signatures=false` exactly once;
- the sole exact `com.zw3rk.bean` trust and reviewed settings-ledger reason;
- no pending-proof marker or extra/wildcard trust;
- exact third-party/plugin component coverage for every non-zw3rk locked coordinate;
- reviewed SHA-256 declarations for every listed artifact;
- the exact bundle version for every locked zw3rk coordinate; and
- no dynamic, mutable, placeholder, malformed, control-bearing, or unterminated lock rows.

All three root builds and their independent `buildSrc` builds use dependency locking with
`LockMode.STRICT`. The only plugin repository remains Gradle Plugin Portal. Direct
`cut-cold-preflight` requires an absolute `GRADLE_USER_HOME` path that is wholly absent, including
symlinks; a pre-created empty or reused cache is rejected.

The fresh-output materializer runs independent policy and cold checks after each downstream
history filter. Owner proof bundles remain optional later evidence; they are not pre-cut waiver
inputs.
It validates them before materialization, records caller directory identity and manifest SHA in the
plan, safely captures every regular file into the private transaction, and revalidates caller and
captured copies in later phases. It injects locks and metadata after extraction/legal assembly and
before `commit_assembled_root`, so the proof bytes are part of each accepted Git tree without
self-referencing the source SHA. The three prepare checks receive distinct absent stage-private
Gradle homes.

## Blockers and pickup points

This implementation does not contain real reviewed owner bundles. The committed templates retain
`THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF` deliberately; the runner accepts only an external
marker-free bundle whose locks and exact reviewed component metadata agree.

The remaining evidence work is:

1. generate each real owner bundle from materialized roots at the eventual exact CUT;
2. review every project/buildSrc lock row and every third-party/plugin artifact checksum;
3. verify and preserve all three immutable bundles;
4. produce/accept the exact-CUT local artifact tuple and repository;
5. run the transactional prepare in the pinned shell with three genuinely cold checks; and
6. retain downstream validation before any separate zw3rk prune feature commit.

The scheduler still had `scripts/regen-forge-pdfs.sh` active during this lane. Per project rules, no
Nix, Gradle, Java, or formatter command was started. Therefore Kotlin DSL compilation, real
dependency resolution, and runtime cold-build evidence remain unproved. Do not advance readiness,
publish, deploy, or claim a completed split from these static/fixture results.

## Verification

- `bash scripts/check-owner-root-templates.sh` — PASS, 18/8/14.
- `bash scripts/test/owner-root-templates-test.sh` — PASS, including strict root/buildSrc locks,
  missing buildSrc, disabled metadata, wildcard/extra trust, pending-before-cache, pre-existing
  empty cache, symlink cache, relative cache, and cross-owner reuse rejection.
- `bash scripts/test/owner-cold-proof-bundle-test.sh` — PASS for all three exact inventories and
  adversarial manifest, filesystem, lock, metadata, trust, checksum, version, and source-binding
  cases.
- `bash scripts/test/local-three-owner-split-runner-test.sh` — superseded on 2026-07-30 by the
  fresh-output fixture, which covers strict source gates, byte-exact legal assembly, separate cold
  caches, protected `www`, fail-closed inputs, and deterministic deletion plus rerun.
- Bash syntax checks and `git diff --check` — PASS.
- No Nix/Gradle/Java/formatter or live/external action was run.

## Next safe move

Rebase this branch only onto the exact integration tip chosen by the coordinator, rerun the shell
gates, and preserve a backup ref before integration. Once the scheduler is clear, use a separately
reviewed generator/package lane to produce the three exact-CUT bundles, inspect their complete
metadata, then run `prepare` in the pinned shell. Stop if any owner cold check, captured binding, or
downstream validation differs.
