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
history filter. Marker-free Kalxas and Bitgongjakso proof bundles are explicit required inputs, not
waivers. The runner validates each bundle against the clean exact CUT before creating either output,
installs its exact lock and metadata payload after history filtering, commits those bytes with the
legal root, then validates the unchanged bundle again after both cold checks. Each downstream cold
check receives a distinct absent private Gradle home. There is no plan, journal, captured
transaction copy, resume phase, or sealed acceptance wrapper.

## Blockers and pickup points

This implementation does not contain real reviewed owner bundles. The committed templates retain
`THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF` deliberately; the runner accepts only an external
marker-free bundle whose locks and exact reviewed component metadata agree.

The remaining work, serialized after source closure, is:

1. finish strict R12 source closure and freeze the exact CUT;
2. produce and compare the exact-CUT immutable zw3rk artifact repositories and tuple;
3. generate, independently review, package, and verify the two downstream proof bundles;
4. run the fresh-output materializer with those bundles in the pinned shell;
5. validate both clean downstream repositories independently from absent caches; and
6. only then implement and review the separate zw3rk source-prune commit.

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

Use the reviewed generator/package lane only after strict source closure freezes the CUT. Inspect
the complete locks and metadata, supply the two downstream bundles plus exact artifact tuple to the
fresh-output materializer, and stop if bundle verification, either cold check, or independent
downstream validation differs.
