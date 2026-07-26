---
type: Report
title: "CUT-04 provisional local artifact production — handoff"
date: 2026-07-26
status: provisional
---

# CUT-04 provisional local artifact production — handoff

## Landing state

- Branch: `split/cut04-publication-653f6d4bd`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-cut04-publication`
- Base: `653f6d4bde1aedcbdb6bade506510061fdaa7e69`
- Verified pre-evidence consumer implementation tip:
  `b5adfaad89476c1b94edd6cc3e57fe30648182c0`
- Merge/push: not performed
- Authority: `LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08`

## Read first

- [CUT-04 report](../reports/2026-07-26-cut04-local-artifact-production.md)
- [Local cut contract](../decisions/0041-local-three-repository-cut-contracts.md)
- [Repository-boundary execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
- `config/architecture/zw3rk-artifact-family.tsv`

## Accepted state

- One checked provisional table generates `bean-platform` plus 12 explicitly published libraries.
- Publication is confined to `build/cut04/maven-staging`; `node-app`, `testkit`, applications, and
  downstream-owner modules cannot publish.
- Exact source SHA determines the immutable local version.
- The clean-tree wrapper builds, verifies deterministic checksums/provenance/CycloneDX/dependency
  evidence, and atomically installs only into a new directory outside the checkout.
- The actual 13-coordinate repository passed POM/Gradle dependency parity and two complete staging
  runs were byte-identical.
- Standalone Kalxas and Bitgongjakso fixtures are independent Gradle builds with strict checked
  third-party verification metadata. Each passed the full missing/wrong property, tamper,
  missing-checksum, and fallback negative corpus before a cold-cache compile/test/installDist,
  deterministic application launch, and deterministic native smoke.
- Per-run zw3rk verification entries are materialized only from a freshly verified producer ledger;
  the exact version and ledger digest are mandatory consumer inputs.
- Twenty-six Java files changed only in Javadoc/comment text to remove broken or upward links exposed
  by `javadocJar`; the report enumerates the module-by-module reasons.

## Blockers and pickup points

- This does not close D-01B, D-02B, D-06, or D-08 and creates no durable/final repository.
- The cross-host matrix is open: macOS/aarch64, Linux/x86_64, Linux/aarch64.
- Re-run the checked table, platform, metadata, evidence, and reproducibility tests after LEAN-05,
  R5, and R6. Do not hand-edit the platform constraint set independently of the table.
- Re-materialize both fixtures' zw3rk checksum entries from the new producer ledger and rerun both
  cold-cache owner consumers after every rebase or final-cut source change. Review any Maven Central
  verification-metadata change independently rather than accepting generated metadata blindly.

## Verification already run

- local publication and staging fixture suites: PASS
- focused ShellCheck: PASS
- full 13-coordinate Gradle publication: PASS
- real repository evidence and POM/Gradle parity verification: PASS
- two clean-tree atomic staging runs and all-file SHA-256 comparison: PASS
- standalone Kalxas and Bitgongjakso cold-cache consumer runners, including strict dependency
  verification, fail-closed negative corpus, compile/test/installDist, deterministic application
  launch, and deterministic native libsodium smoke: PASS at
  `b5adfaad89476c1b94edd6cc3e57fe30648182c0`
- standalone fixture structural/policy suite: PASS
- comment-only Java staged-diff assertion: PASS
- `:bean-platform:check` and all eight modules touched by the comment-only cleanup: PASS in one
  Nix/Gradle run with one worker
- dependency direction and project inventory, including fixture suites: PASS
- lode ownership classification/resolution and three-owner extraction manifests, including fixture
  suites: PASS
- full documentation link/anchor/ADR/OKF/index gate: PASS
- license headers, commit trailers, Helidon confinement, relay proxy parity, NUL-byte scan, and the
  repository-wide ShellCheck corpus: PASS
- supported-API checker: expected FAIL on post-R4 `bean-platform` and main-source drift; CUT-04 must
  not regenerate or claim R5/D-02B
- full `verify-rules`: blocked outside CUT-04 by the due repository-wide tech-debt sweep and the
  existing `relay-app`/`relay-runtime` native-access allow-list mismatch

The final branch message must record the clean-tip reproducibility rerun because putting that tip
inside this committed document would change the source SHA and artifact version again.

## Next safe move

Integrate this branch only after the remaining local policy gates are green. Then let the structural
owner refresh `zw3rk-artifact-family.tsv` after LEAN-05/R5/R6 before any consumer or durable
publication package treats the family as authoritative.
