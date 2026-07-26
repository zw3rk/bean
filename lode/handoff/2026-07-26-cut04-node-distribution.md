---
type: Handoff
title: "CUT-04 pinned local node distribution"
date: 2026-07-26
status: active
---

# CUT-04 pinned local node distribution

## Landing state

- Branch: `split/cut04-node-distribution-d4fd7ea7b`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-cut04-node-distribution`
- Original base: `d4fd7ea7b1202f993a6647ab873c8dd749a81e70`
- Accepted rebase base: `b81528168a7d67a7b745f51e38e410175adf3263`
- Rebased 23-commit implementation series through:
  `cbcff86f2308e06029092db5a6811ca70501926d`
- Rebase: complete; semantic inventory/document reconciliation is this handoff's commit
- Merge/push/publication/deployment: not performed
- Authority: `LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08`

## Read first

- [CUT-04 node-distribution report](../reports/2026-07-26-cut04-node-distribution.md)
- [ADR-0041 local cut contracts](../decisions/0041-local-three-repository-cut-contracts.md)
- [Three-owner full local split](2026-07-26-three-owner-full-local-split.md)
- `scripts/test/local-node-distribution-test.sh`
- `scripts/check-local-node-distribution-closure.sh`

## Accepted state

- The node distribution is separate from Maven; `node-app` is still forbidden from publication.
- The exact clean source SHA determines the immutable version and archive name.
- Stage and extract operations accept only absent external destinations and install by atomic rename
  after complete verification.
- Verification requires the supplied source SHA to equal the verifier checkout's exact `HEAD` and
  requires that checkout to be clean.
- Extraction verifies and extracts the same private mode-`0700` snapshot containing exactly the
  allowlisted five repository files.
- GNU tar, gzip, JDK, three native libraries, all runtime JARs, launcher, provenance, CycloneDX, and
  both SHA-256 ledgers are pinned and checked.
- Archive paths and member types are validated before extraction.
- The legacy `make dist` entrypoint now delegates to the pinned stager; it no longer writes mutable
  `dist/`, uses `git describe`, silently skips natives, or chooses an ambient archive format.
- `tx-fuzzer` has no test project edge to `node-app`; its Bitgong-owned runner consumes an already
  verified extracted node externally over local-only N2C. The zw3rk producer/native runner never
  invokes `tx-fuzzer`.
- Runtime closure is derived from the owner inventory and rejects all Bitgongjakso/Kalxas project
  JARs plus shaded fork/provider code, with no manual node-ops forward declaration.

## Blockers and pickup points

- The held package is rebased. The coordinator must review the two semantic conflict resolutions
  and exact range-diff before accepting the branch.
- The accepted base supplies authoritative `node-ops-forge`, `node-ops-perf`, and
  `node-ops-tools` rows and has removed the retained node's `bean-commons`, `forkoracle`, and
  `NetworkForkMain` source closure. An actual rebuilt `node-app:installDist` closure check is still
  required.
- The supported-API census is intentionally not refreshed in this branch. Its combined delta is the
  internal (non-API) native-smoke main, removal of tx-fuzzer's node-app test dependency,
  `distributionTest`, the corrected Bitgong distribution closure, and the new shared documents.
- D-08 is open. No same-host smoke authorizes another OS/architecture cell.
- No final artifact repository, remote, publication, release, or deployment is authorized.

## Verification

- safe trust-boundary fixture (no launcher/stage/materializer/live action): PASS
- exact-HEAD and dirty-checkout verifier mutations: PASS
- private five-file snapshot/public-repository mutation-at-verification fixture: PASS
- separated zw3rk producer and Bitgong consumer ownership checks: PASS
- current dependency graph/inventory: PASS at `38/113/18/0`, 13 applications, 25 unconditional
  libraries, and one conditional project
- provisional three-owner manifests: PASS for 8,555 tracked paths with zero conditionals
- focused ShellCheck, Bash syntax, documentation/index, and diff checks: PASS
- full distribution fixture and Gradle compile: prior behavioral evidence only, deliberately not
  rerun under this pass's no-launcher/no-Gradle constraint
- complete behavioral system proof: PASS at superseded clean tip `fc30fd17e512`, with archive
  `1c14f7beab6e1054fd8e967ea7530f0328fabfff5a6b93df65ba10f423c19d6a` and ledger
  `bdea9363f0abda4058ca023d4ebb9877eae306d4d1dd365fcfa671cd32fc636a`
- final current-tip system/reproducibility proof: pending safe post-rebase Gradle/producer execution

## Next safe move

Keep the rebased branch isolated while the coordinator reviews the range-diff. In a safe Gradle
window, build `node-app:installDist` and require the runtime-closure checker to state that all
inventory-derived Bitgongjakso/Kalxas project JARs and shaded split utilities are absent. Then run
two clean stages at the same commit, compare all bytes, run the separate zw3rk native and Bitgong N2C
proofs, and hand the exact final tuple to the coordinator. Do not merge or create external state
from this worktree.
