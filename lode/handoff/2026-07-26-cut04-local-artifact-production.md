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
- Verified implementation tip before this report/handoff integration: `9ce5324cd`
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
- Twenty-six Java files changed only in Javadoc/comment text to remove broken or upward links exposed
  by `javadocJar`; the report enumerates the module-by-module reasons.

## Blockers and pickup points

- This does not close D-01B, D-02B, D-06, or D-08 and creates no durable/final repository.
- The cross-host matrix is open: macOS/aarch64, Linux/x86_64, Linux/aarch64.
- Re-run the checked table, platform, metadata, evidence, and reproducibility tests after LEAN-05,
  R5, and R6. Do not hand-edit the platform constraint set independently of the table.
- Standalone downstream clean-cache compile/package/launch belongs to its consumer package, not this
  production-only slice.

## Verification already run

- local publication and staging fixture suites: PASS
- focused ShellCheck: PASS
- full 13-coordinate Gradle publication: PASS
- real repository evidence and POM/Gradle parity verification: PASS
- two clean-tree atomic staging runs and all-file SHA-256 comparison: PASS
- comment-only Java staged-diff assertion: PASS

The final branch handoff must append the remaining focused module, extraction-manifest, ownership,
lode-index, and documentation gate results.

## Next safe move

Integrate this branch only after the remaining local policy gates are green. Then let the structural
owner refresh `zw3rk-artifact-family.tsv` after LEAN-05/R5/R6 before any consumer or durable
publication package treats the family as authoritative.
