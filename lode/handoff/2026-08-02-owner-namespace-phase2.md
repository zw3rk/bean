---
type: Report
title: "Owner namespace alignment — Phase 2 landing"
date: 2026-08-02
---

# Owner namespace alignment — Phase 2 landing

## Landing state

- zw3rk Phase 2 producer source is
  `05568ff73ea693944357deba23d846ad419b6919`, based linearly on the post-Leios master
  `8860b6318f7b4f417eeb2178e1f31caf1f3cc7fe`.
- Kalxas local `master` is `3ec75640d4d2a5f2f7cfd1593892c8d216839606`, tree
  `4424ac390ab8430ad7e60249ecf283693954eeb9`.
- Bitgongjakso local `master` is `8261dbfcda421c3aa2bd5d5393791e35f9e0b572`, tree
  `754fe59e98124240ced446f51ba29f08731d57cf`.
- The downstream repositories were advanced from their exact pre-Phase-1 tips by local
  fast-forward only. They remain single-worktree, single-branch, clean repositories without remotes.
  Nothing was pushed, published, deployed, or changed in live infrastructure.
- Protected `fix/leios-committee-ordering` remained at
  `3aa9981868d6d1976201f0da17740e8585ac18e7` throughout the work and was not replayed, rebased,
  modified, or reviewed as split work.

## Read first

1. [zw3rk node-only repository overview](../../README.md)
2. [Three-owner repository boundary](../reports/2026-07-23-three-owner-repository-boundary.md)
3. [Three-owner execution handoff](2026-07-23-three-owner-repository-boundary.md)

## Accepted state

- zw3rk-owned declarations and source paths use `com.zw3rk.bean`; the root Gradle group is
  `com.zw3rk.bean`.
- Kalxas-owned declarations and paths use `com.kalxas.cardano`; Bitgongjakso-owned declarations and
  paths use `kr.co.bitgongjakso.cardano`. Their remaining zw3rk imports use `com.zw3rk.bean`.
- The only active old IOHK coordinate in the zw3rk tree is the deliberate Maven Central exclusion of
  `io.iohk.cardano.bean`. Kalxas preserves four immutable operational captures containing the old
  namespace under its exact hash/count allowlist; they are evidence, not active configuration.
- The hand-curated Kalxas and Bitgongjakso mock external consumers were retired after the real
  downstream repositories became the artifact contract tests. The zw3rk-owned
  `external-consumer-node-diagnostics` fixture remains and is green.
- Ordinary retained-node builds do not require owner-artifact environment variables. The variables
  are evaluated only when an external `com.zw3rk.bean` coordinate is resolved. Exclusive
  content routing, Maven Central exclusion, exact version enforcement, ledger-byte validation, and
  `FAIL_ON_PROJECT_REPOS` remain fail-closed.

## Immutable artifact tuple

The exact accepted tuple is stored locally at `/private/tmp/bean-phase2-artifact-tuple.properties`
(SHA-256 `73d9adf0da4724d9552df7ea062e361806c5078ca465e8c3fff80c1912f2fce5`):

```text
cut_sha=05568ff73ea693944357deba23d846ad419b6919
version=0.1.0-cut.05568ff73ea6
ledger_sha256=d11ed100d6feb19f9f378ed5dad1136e580a6abfd4f24f59c9dfe4c3dd25490d
repository_tree_sha256=799b81c9e1c56c4adb5b086b6ced1995b262c354be7dc7a60fbe7014d68a5ce7
```

Two independent source checkouts produced byte-identical 365-file repositories at
`/private/tmp/bean-phase2-artifact-repository-a` and
`/private/tmp/bean-phase2-artifact-repository-b`. Both contain exactly 15 zw3rk coordinates and no
unexpected repository root. For local reuse, set `ZW3RK_ARTIFACT_REPOSITORY_URI` to the `file:` URI
of either surviving repository and use the exact version and ledger digest above.

## Verification

- zw3rk producer source: fresh-cache, environment-free `gradle --no-daemon --max-workers=1 check`,
  90/90 tasks, green in 5m14s. Log:
  `/private/tmp/bean-phase2-iohk-final2-run.MHdS7z/gradle-check.log`, SHA-256
  `1c76449eaec09bb112d8c27ec05ae226cc58c8263a288f437197ef2972041905`.
- Artifact builds A/B: green from separate no-remote source checkouts and absent caches. Stage-log
  SHA-256 values are `affc8b173259775ca6a7a352345f2c399e437f8a8d637c77d230e487b2d13ecf`
  and `fdbc8327e495adf00c3e68131bddde73143afe7faf0e7ef1d63ff49fb9209511`.
- Bitgongjakso independent acceptance: fresh-cache strict `clean check assemble`, 76 tasks, green in
  3m02s; its regenerated 19-row artifact manifest is byte-identical. Log:
  `/private/tmp/bean-phase2-bitgong-verify2-run.3IOBzq/gradle-clean-check-assemble.log`, SHA-256
  `41e25161224402008a734fbc734a94ad4796a9955fa7b71b28b41f292f8504f4`.
- Kalxas independent acceptance: fresh-cache strict `clean check assemble`, 109 tasks, green in
  4m39s; its regenerated 28-row artifact manifest is byte-identical. Log:
  `/private/tmp/bean-phase2-kalxas-verify2-run.5N7ssz/gradle-clean-check-assemble.log`, SHA-256
  `ead44796466189ae1b106ce20b0f40a4513c109f191b7683d04c2dbfbce162f2`.
- zw3rk policy, Bash, ShellCheck, staging/publication fixtures, native proof, node-diagnostics fixture,
  package/path bijection, NOTICE/license, cold-owner positive and fail-closed negative checks are
  green. Independent range review found no node semantic edit beyond the required namespace/path
  correction.

## Recovery and next safe move

All three changes are local fast-forward history. The two downstream source tips and both immutable
artifact repositories survive independently of disposable candidate checkouts. No remote recovery
or deployment action is required. Future source changes must publish a new immutable artifact
version and repin both downstream repositories; do not reuse this version for changed producer bytes.
