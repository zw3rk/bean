---
type: Report
title: "Three-owner repository split — coordination ledger"
date: 2026-07-23
---

# Three-owner repository split — coordination ledger

## Landing state

- Program base: `1e24d1e5c903b655edc556e50e39206e7f14a6be`.
- Historical opening coordinator branch: `split/scope-coordination-20260723` (integrated and
  deleted).
- Historical opening coordinator worktree:
  `/Users/angerman/Projects/iohk/bean-split-coordination` (deleted).
- Latest merged implementation checkpoint:
  `a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`.
- Program opened: `2026-07-23T05:37:05Z`.
- Source-of-truth plan:
  [repository boundaries and lean execution](../plan/2026-07-18-repository-boundaries-and-lean-execution.md).
- State at opening: local `master` was clean and was the only branch and registered worktree; the
  stash list was empty and the documentation gate was green.
- Nothing has been pushed, published, released, deployed, removed from `master`, or written to an
  external repository. No live service, secret, DNS record, database, or infrastructure was accessed
  or changed.

This file is the canonical package and lane lease ledger. A package may move from `READY` to `LEASED`
only when its exact branch, worktree, base, write paths, lanes, agent, start time, and satisfied
decisions/dependencies are written here in the same coordinator action that issues its assignment.
Allowed states are `BLOCKED`, `READY`, `LEASED`, `RETURNED`, `REVIEWED`, `MERGED`, and `REJECTED`.

## Read first

1. [Three-owner boundary](../reports/2026-07-23-three-owner-repository-boundary.md)
2. [Execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
3. [Current-state refresh](../reports/2026-07-23-repository-boundaries-current-state-refresh.md)
4. [Post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
5. [Clean-slate audit](2026-07-23-pre-split-worktree-audit.md)
6. [Prior execution handoff](2026-07-23-three-owner-repository-boundary.md)

## Program authority and non-authority

The owner direction accepted for planning is:

- zw3rk owns the Bean node correctness product.
- Bitgongjakso owns wallet, relay swarm, node operations/control plane, operational forge/fork
  analysis, and cross-repository integration.
- Kalxas owns sentries, indexer, ClickHouse, public data APIs, and Kalxas operations.

This program is authorized to scope, characterize, repair internal boundaries, build local
publication fixtures, create checked manifests, and rehearse disposable local repository trees.
It is not authorized to create or push remote repositories, publish durable artifacts, perform the
real source cuts, deploy, transfer credentials, or change live infrastructure. PKG-16B, PKG-21K,
PKG-21B, DEP-01..05, and BDEP-01..03 remain owner-gated.

## Preparatory read-only probes

The following probes inspect the frozen base and do not edit files, create package worktrees, or hold
lanes. Their results are inputs to PKG-00/PKG-00B and the exact manifest packages, not accepted
manifests by themselves.

| Probe | Agent | Base | Scope | Started | State |
|---|---|---|---|---|---|
| zw3rk retained boundary | `zw3rk_boundary_inventory` | `1e24d1e5c903b655edc556e50e39206e7f14a6be` | Core modules, mixed `node-app`, correctness tests/benchmarks, supported seams | 2026-07-23 | RETURNED |
| Bitgongjakso moved boundary | `bitgong_boundary_inventory` | `1e24d1e5c903b655edc556e50e39206e7f14a6be` | Wallet, relay, tools, integration, control plane, node operations | 2026-07-23 | RETURNED |
| Kalxas moved boundary | `kalxas_boundary_inventory` | `1e24d1e5c903b655edc556e50e39206e7f14a6be` | Index, sentry, ClickHouse, Workers, analytics and operations | 2026-07-23 | RETURNED |

## Decision ledger

`BLOCKED` means the plan must preserve the gate; it does not mean safe earlier work must stop.

| ID | State | Accepted or required evidence | Gates |
|---|---|---|---|
| D-01A | ACCEPTED FOR PREPARATION | Mutually exclusive zw3rk, Bitgongjakso, Kalxas, generated/replaced, and conditional path rules are recorded in ADR-0040 and the split-scope dossier; machine-resolved tuples remain D-01B | PKG-06/06C |
| D-01B | BLOCKED | Final repository-specific freeze SHA plus manifest, resolved-set, root-template, and contract-catalog hashes with zero conditionals | PKG-20/21 |
| D-02A | ACCEPTED | Explicitly allowlisted lockstep `0.x` zw3rk surface; no support inferred from `public`; narrow stable N2C/follow/sync SPIs before `1.0` | PKG-07 |
| D-02B | BLOCKED | Final exact supported package/type/dependency budget after boundary repairs | PKG-16 |
| LP-DEC | BLOCKED | Owner-approved immutable ledger consumer projections, with era/CBOR vectors, rollback/replay semantics, malformed-input behavior, and signatures that expose no mutable ledger/application state | PKG-07B-R1 LEDGER cards |
| D-03 | ACCEPTED DIRECTION | Transaction submission leaves the Kalxas public data plane for zw3rk N2C/Bitgongjakso control-plane use; RocksDB checkpoint admin stays Kalxas-owned, loopback/default-off and authenticated if remotely exposed | PKG-10C/cut |
| D-04A | ACCEPTED | Kalxas owns index-specific Leios profiling; from-genesis options remain supported sync runtime, narrow plugin/wire stream, or retirement, to be chosen after characterization | PKG-09/10A |
| D-04B | BLOCKED | Accepted from-genesis sync/stream seam or retirement after characterization | PKG-10B/cut |
| D-05 | ACCEPTED | The Java sentry coordinator is a supported Kalxas application; its exact release artifact/application matrix is produced by PKG-05A | PKG-05/18 |
| D-06 | BLOCKED | Durable artifact repository, coordinates, signing/checksum/SBOM and retention owner | PKG-16B onward |
| D-07 | BLOCKED | Kalxas remote, repository/release/security/operations owners and escalation path | remote/cut |
| D-08 | ACCEPTED FOR LOCAL PREPARATION | First-release baseline is the frozen program SHA; required artifact/runtime cells are macOS/aarch64, Linux/x86_64, and Linux/aarch64; compatibility is current plus previous released `0.x` line after one exists. Publication remains blocked until every runner is green | PKG-03/04 now; PKG-16 onward blocked by evidence/D-06 |
| D-09 | ACCEPTED DIRECTION | Wallet and `flood` move to Bitgongjakso; exact checked closure remains to be produced | PKG-06C/cut |
| D-10 | ACCEPTED | All 29 projects, target owners, roles, dispositions, and temporary exceptional edges are classified in `config/architecture/module-layers.tsv` | PKG-01 |
| D-11 | ACCEPTED DIRECTION | Kalxas provides `/v1/chain`; Bitgongjakso owns passive clients/analysis; zw3rk owns active node fork choice/adoption correctness | PKG-03B/06C |
| D-12 | BLOCKED | Bitgongjakso remote, release/security/integration/operations owners, protected checks and escalation path | remote/cut |

## Package ledger

An em dash in lease fields means the package is not issued. Split cards such as PKG-05A/B/C and
PKG-20K/B receive separate leases even where the source plan describes them under one heading.

| Package | State | Branch / worktree / base | Exact write paths | Lanes | Agent / start | Satisfied inputs | Return / review / merge / release |
|---|---|---|---|---|---|---|---|
| SWEEP-73 | MERGED | `maintenance/tech-debt-sweep-73-8ef0b4db7` / `bean-maint-tech-debt-73` / `8ef0b4db79f8f826f53135971aee86961cd178ff` | `lode/reports/2026-07-23-tech-debt-sweep-73.md`; `lode/runbooks/tech-debt-ritual.md` only for corrections proven necessary by this sweep; `.tech-debt-baseline` only after every required audit is complete; no product/build/source changes without a recorded scope transfer | G maintenance | `tech_debt_sweep_73` / 2026-07-23 | clean-baseline requirement; pre-existing 995-commit due gate reproduced on untouched master | returned `60254a896f96c4bb22644d215eb6f06503fe134e` without resetting the baseline; backed up `backup/tech-debt-sweep-73-60254a8`; rebased and reviewed `ddebc2ec7`; audit evidence accepted; ff-merged `cad0182b4790cf26a511a97ebf02db24b6ea927f`; lane released; F1/F2/F3 are merged and SWEEP73-CLOSE now owns the audited baseline reset |
| SWEEP73-F1 | MERGED | `maintenance/sweep73-f1-flake-format-2cec308cd` / `bean-maint-sweep73-f1` / `2cec308cd9bfebd8db72b2038654dd2dba017eaa` | `flake.nix` only | A maintenance | `pkg02_worker_ci` / 2026-07-23 | SWEEP-73 pinned-format blocker | returned `3c6fa5771`; backed up `backup/sweep73-f1-flake-3c6fa57`; rebased and reviewed `e83bca907`; pinned `nixpkgs-fmt 1.3.0` check and no-build flake evaluation green; ff-merged `e83bca907000448984fae83cd6b95d42b67b1050`; lane released |
| SWEEP73-F2 | MERGED | `maintenance/sweep73-f2-clickhouse-regression-9247686fa` / `bean-maint-sweep73-f2` / `9247686fa78c9faf00b240e6a1c1c7336a24fca3` | `bean-index/src/test/java/com/zw3rk/bean/index/anchor/ClickHouseFailedAnchorSourceTest.java` only | C tests-only | `tech_debt_sweep_73` / 2026-07-23 | SWEEP-73 finding; production fix `bad3db639` | returned `613a047c3`; backed up `backup/sweep73-f2-clickhouse-613a047`; rebased and reviewed `5e868dc19`; historical red, focused current and anchor-package tests green; one full-check timing failure reproduced as unrelated/flaky and its forced current-master rerun passed; ff-merged `ff00c8c621e902ac02b41ef9b01c53b72202488a`; lane released |
| SWEEP73-F3 | MERGED | `maintenance/sweep73-f3-launcher-test-41cac2797` / `bean-maint-sweep73-f3` / `41cac2797d20814157d9c735b83844785f78a795` | `scripts/test/darwin-bean-node-launcher-test.sh`; `scripts/test/leios-relay-topology-test.sh`; `ops/darwin-2/README.md`; `cloud/relay-fly/README.md` | A+F maintenance tests/docs | `pkg03_wallet_index_contract` / 2026-07-23 | SWEEP73-F1 exposed stale assertion; production default intentionally changed by `c44e4062e`; first exact scope transfer covered stale Leios suicide-gate assertions/docs missed by intentional removal `32614d02e`; second test-only transfer covered the next lint failure, whose topology test still executed `entrypoint-leios-relay.sh` after intentional unification/removal `a5173397b` | returned `8374d57c7`; backed up `backup/sweep73-f3-launcher-topology-8374d57`; rebased and reviewed `4f42f0f1e`; isolated launcher/topology tests, ShellCheck, docs gate, and full lint green; ff-merged `4f42f0f1e85d299b9235cae50e9d6e992ed119a5`; lanes released |
| SWEEP73-CLOSE | MERGED | `maintenance/sweep73-close-4f42f0f1e` / `bean-maint-sweep73-close` / `4f42f0f1e85d299b9235cae50e9d6e992ed119a5` | `.tech-debt-baseline`; `lode/reports/2026-07-23-tech-debt-sweep-73.md`; `lode/runbooks/tech-debt-ritual.md`; generated `lode/README.md`; generated `lode/reports/index.md` | G maintenance | `tech_debt_sweep_73` / 2026-07-23 | SWEEP-73 and F1/F2/F3 merged; closing audit must be green before baseline write | returned `1dd33840f`; backed up `backup/sweep73-close-1dd3384`; rebased, recomputed the audited-parent count, amended and reviewed `e57d74b77`; full lint, benchmark, dependency, docs and `make verify-rules` gates green; baseline `4348` reports 1/50; ff-merged `e57d74b77c5e2f517a8d7ccfdcaa2d9a7b564c49`; lane released |
| SWEEP-74 | MERGED | `maintenance/tech-debt-sweep-74-2a889deee` / `bean-maint-tech-debt-74` / `2a889deee09b89258875c7333abc75aa4508805e` | this ledger for complete audit evidence; `.tech-debt-baseline` only after every ritual gate is green; `lode/research/performance/chain-sync-and-block-adoption.md` only for the 2026-07-23T15:05:16Z scope transfer that closes the stale SWEEP73-F7 mempool-revalidation question from already-landed profiling evidence; no new report, product, build, checker, manifest, generated index, live, deployment or remote edits | G maintenance | `split-coordinator` / 2026-07-23T14:57:41Z | the combined PKG-13A/R2/fan-out train crossed the checked 50-commit cadence at 61/50; perform the full dead-code marker, production-size, lint/test-pairing, dependency, docs and performance-harness ritual in a dedicated worktree; actual throughput/RSS/heap remains NOT MEASURED without a committed corpus and snapshot; triage every finding and stop for an explicit scope transfer before any non-ledger/non-baseline edit | returned `4e12f21595ca4963bbec1b868a858f4d6d8ca3e6`; complete history/marker/large-source/regression/dependency/docs review accepted; required lint passed twice; six-case benchmark comparison, four-case performance diff, and forced 41-task benchmark module gate green; stale SWEEP73-F7 research question closed under the recorded scope transfer; no product or runtime edit; audited parent `006d19baeb0ed9a40b5a7f7f9d4eb807dc705d32` recorded as baseline `4414`; bookkeeping tip reports `1/50`; full governance gate green; ff-merged `89b73f91cde05926505b09ecab8aedfceef30fdc`; G released |
| FIX-LB1 | MERGED | `fix/leaderboard-supply-cache-45a451cd7` / `bean-fix-leaderboard-supply-cache` / `45a451cd7ad44f8312f9c11586c3868326dd610c` | `bean-index/src/test/java/com/zw3rk/bean/index/regression/Regression_leaderboard_supply_stale_after_remint.java`; `bean-index/src/test/java/com/zw3rk/bean/index/LeaderboardCacheInvalidationTest.java`; `bean-index/src/main/java/com/zw3rk/bean/index/RocksDbIndex.java` | C | `tech_debt_sweep_73` / 2026-07-23 | PKG-09 full-check discovery; coordinator reproduced the saved jqwik sample on untouched `e57d74b77`; read-only root cause proves memory-cache invalidation only | returned `cad68def1`; backed up `backup/fix-lb1-cad68de`; rebased and reviewed `6df66d479`; deterministic RED exposed stale MOST_HOLDERS/NEWEST supply, then focused regression, holder-count, rollback-equivalence and full rollback-property gates green; full module gate retained only the known timing-sensitive `ConcurrentReadBenchmark` failure and its isolated rerun failed a different timing predicate; ff-merged `6df66d4793535f9fd98c1747db43e3427bc75e72`; lane released |
| PKG-00 | MERGED | `split/scope-coordination-20260723` / `bean-split-coordination` / `1e24d1e5c…` | `lode/decisions/0040-three-owner-repository-boundary.md`; `lode/reports/2026-07-23-three-owner-split-scope-and-execution.md`; this ledger; `config/architecture/module-layers.tsv`; execution-plan status/index links | G+H (coordinator) | coordinator / 2026-07-23T05:37:05Z | owner direction, clean base, three probes returned | returned `b3f26f7384b4d5ef91f4f44a84bbf4cdb7847271`; reviewed green; ff merge `3a522d9ac3bd48fb4f219fa4cbabf1800b32746d`; released 2026-07-23T05:47:43Z |
| PKG-00B | MERGED | `split/pkg-00b-baseline-3a522d9ac` / `bean-split-pkg00b-baseline` / `3a522d9ac3bd48fb4f219fa4cbabf1800b32746d` | `lode/reports/2026-07-23-repository-boundary-baseline-3a522d9ac.md` | G | `pkg00b_baseline` / 2026-07-23T05:47:43Z | PKG-00, D-01A, D-10 | returned `b3c39417815db672d6b58b12d244bb340936a47f`; rebased report `3ec3434bace29bbe5e8c1879ae49fdaaa9b76e9a`; integrated/indexed and ff-merged `dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f`; released 2026-07-23T06:08:13Z |
| PKG-01 | MERGED | `split/pkg-01-dependency-truth-dc1bfe7fc` / `bean-split-pkg01-dependency` / `dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f` | `scripts/check-dependency-direction.sh`; `scripts/test/check-dependency-direction-test.sh`; `scripts/test/fixtures/dependency-direction/**`; `config/architecture/module-layers.tsv` limited to normalizing the `bean-commons` and `ledger-api` exception owner/package/predicate cells to `-` because both declare no exceptional edge | H | `pkg01_dependency_truth` / 2026-07-23T06:08:13Z | PKG-00B, D-10; exact scope transfer 2026-07-23 after pre-edit stop | returned `980f525b2d1f4edad9ac03100eef9258a3549311`; backed up `backup/pkg-01-dependency-truth-980f525`; rebased and reviewed `fb079c7c9`; independent fixture/checker/make/shellcheck/governance reproduction green except the tech-debt ritual already due identically on untouched `master`; ff-merged `d2c8f486e7677d354121e56b133e89ffd152b539`; lane released |
| PKG-01B | BLOCKED | — | generator/checker, tests, unique generated report | G+H | — | PKG-01, D-10 | — |
| PKG-02 | MERGED | `split/pkg-02-worker-ci-285d236f9` / `bean-split-pkg02-worker-ci` / `285d236f9baac7efa1a4053c5ac3e7c54438790f` | `.github/workflows/ci.yml` only; both Worker package manifests and locks remain read-only because deterministic commands already exist | A | `pkg02_worker_ci` / 2026-07-23T06:47:37Z | baseline Worker commands; PKG-04 shared fixtures; no E-lane metadata change approved | returned `44e779bebfa9ba6b5cf67cd06ef6a105523cda2e`; backed up `backup/pkg-02-worker-ci-44e779b`; rebased and reviewed `fe59dc8bc`; YAML/static-policy checks and full coordinator/API Worker suites green; ff-merged `bdb04c6b4600b99087b46ce7f02b40cc79216f5c`; lane released |
| PKG-02B | BLOCKED | — | CI workflow, dependency-closure selector/tests, exact test metadata | A+H | — | PKG-01, PKG-02, provisional PKG-06B | — |
| PKG-03 | MERGED | `split/pkg-03-wallet-index-contract-dc1bfe7fc` / `bean-split-pkg03-wallet-index` / `dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f` | `bean-wallet/src/test/java/com/zw3rk/bean/wallet/node/WalletIndexHttpContractTest.java`; `bean-wallet/src/test/resources/contracts/kalxas-index/**`; `bean-index/src/test/java/com/zw3rk/bean/index/http/WalletHttpContractTest.java`; `bean-index/src/test/resources/contracts/wallet/**` | F+C tests-only | `pkg03_wallet_index_contract` / 2026-07-23T06:08:13Z | PKG-00B, D-08 first-release baseline | returned `2ab2432e038b7a4c7255e15cd0ec21c66e78c697`; backed up `backup/pkg-03-wallet-index-contract-2ab2432`; rebased and reviewed `61b8551d8`; 16 focused contract tests, existing wallet/index HTTP tests, both module checks, fixture identity and diff checks green; ff-merged `eebb7d11ff906cc1c8d8806b30951db41bfd9f23`; lanes released |
| PKG-03B | MERGED | `split/pkg-03b-chain-contract-285d236f9` / `bean-split-pkg03b-chain-contract` / `285d236f9baac7efa1a4053c5ac3e7c54438790f` | `node-app/src/test/java/com/zw3rk/bean/node/forkoracle/SentryChainHttpContractTest.java`; `node-app/src/test/java/com/zw3rk/bean/node/forge/SentryAdoptionContractTest.java`; `node-app/src/test/resources/contracts/kalxas-chain/**`; `cloud/sentry-api-cf/test/chain-contract.test.ts`; `cloud/sentry-api-cf/test/fixtures/chain-boundary/**` | B+E tests-only | `pkg03b_chain_contract` / 2026-07-23T06:47:37Z | D-08 first-release baseline; D-11 Kalxas-provider/Bitgongjakso-passive-consumer closure | returned `7e7a4b282`; backed up `backup/pkg-03b-chain-contract-7e7a4b2`; rebased and reviewed `41cac2797`; forced full node-app gate and full API Worker suite green; ff-merged `41cac2797d20814157d9c735b83844785f78a795`; lanes released |
| PKG-04 | MERGED | `split/pkg-04-sentry-wire-dc1bfe7fc` / `bean-split-pkg04-sentry-wire` / `dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f` | `sentry-event/src/test/java/com/zw3rk/bean/sentry/event/RepositoryBoundaryWireContractTest.java`; `sentry-event/src/test/resources/contracts/repository-boundary/**`; `sentry-protocol/src/test/java/com/zw3rk/bean/sentry/protocol/RepositoryBoundarySpoolContractTest.java`; `sentry-protocol/src/test/java/com/zw3rk/bean/sentry/protocol/RepositoryBoundaryCaptureContractTest.java`; `cloud/coordinator-cf/test/wire.test.ts`; `cloud/coordinator-cf/test/fixtures/repository-boundary/**` | D | `pkg04_sentry_wire` / 2026-07-23T06:08:13Z | PKG-00B, D-08 first-release baseline | returned `4845383b8abb0295d477e1d1f614c430bea73af2`; backed up `backup/pkg-04-sentry-wire-4845383`; rebased and reviewed `85aff9b36`; forced sentry module checks, full 37-test Worker suite, byte-identity and diff checks green; ff-merged `8cb7eb271e1a60634ce9ab3db6dbae4327b59a2f`; lane released |
| PKG-05A | BLOCKED | — | exact release-identity matrix/test paths | A+D+H | — | D-05, D-06, D-08, PKG-02 | — |
| PKG-05B | BLOCKED | — | accepted Nix/package identity paths | A+D+H | — | PKG-05A | — |
| PKG-05C | BLOCKED | — | release workflow and non-mutating Fly identity paths | A+D+H | — | PKG-05B | — |
| PKG-06 | MERGED | `split/pkg-06-kalxas-manifest-106253d90` / `bean-split-pkg06-kalxas-manifest` / `106253d90574cc14cd71e635c0454f8f60725436` | `config/architecture/kalxas-extraction.paths`; `scripts/check-kalxas-extraction-manifest.sh`; `scripts/test/kalxas-extraction-manifest-test.sh` | H | `pkg03_wallet_index_contract` / 2026-07-23 | D-01A, PKG-01; H-only checked inventory, no product/CI/Make edits | returned `95f258082`; backed up `backup/pkg-06-kalxas-manifest-95f2580`; rebased and reviewed `cc2fcfb20`; fixture suite, real-tree exactly-once check, expected final-mode rejection, ShellCheck and diff gates green; ff-merged `cc2fcfb2097816a7d3ce2197f95d48ca9ba6cc88`; lane released |
| PKG-06F1 | MERGED | `fix/pkg-06-manifest-safety-f03933026` / `bean-fix-pkg06-manifest-safety` / `f039330267d11fa6d075b8a6aa92ffa49ee4db15` | `scripts/check-kalxas-extraction-manifest.sh`; `scripts/test/kalxas-extraction-manifest-test.sh`; `config/architecture/kalxas-extraction.paths` limited to the literal LEAN-01A report classification required by the real-tree gate | H | `tech_debt_sweep_73` / 2026-07-23 | Independent PKG-06 audit: bind final mode to one committed snapshot; reject destination collisions/unsafe destinations/nested forbidden artifacts; enforce disposition authority; scope transfer 2026-07-23 after the checker correctly rejected the post-PKG-06 LEAN-01A report as unclassified | returned `f8358065b`; backed up `backup/pkg-06f1-manifest-safety-f835806`; rebased and reviewed `3959531d8`; red fixtures and implementation cover committed-snapshot binding, exact/case-fold destination collision, source/destination nested state/secret paths, `.git`/NUL/control bytes and authority mismatch; fixture, real-tree, expected final-mode, Bash, ShellCheck and diff gates green; ff-merged `3959531d860a706223d17567b46722a6ba64a637`; lane released |
| PKG-06B | BLOCKED | — | contract catalog, checker/test, unique report | G+H | — | D-01A, D-03..08, D-12, characterization | — |
| PKG-06C | MERGED | `split/pkg-06c-three-owner-manifests-3039ecfce` / `bean-split-pkg06c-three-owner-manifests` / `3039ecfce7ddad5468e5a39068316e8cb2010c1f` | `config/architecture/kalxas-extraction.paths`; `config/architecture/bitgongjakso-extraction.paths`; `config/architecture/zw3rk-bean-retained.paths`; `scripts/check-three-owner-extraction-manifests.sh`; `scripts/test/three-owner-extraction-manifests-test.sh`; `config/architecture/bitgongjakso-root-template/.gitignore`; `config/architecture/bitgongjakso-root-template/.github/workflows/ci.yml`; `config/architecture/bitgongjakso-root-template/AGENTS.md`; `config/architecture/bitgongjakso-root-template/CLAUDE.md`; `config/architecture/bitgongjakso-root-template/Makefile`; `config/architecture/bitgongjakso-root-template/README.md`; `config/architecture/bitgongjakso-root-template/build.gradle.kts`; `config/architecture/bitgongjakso-root-template/settings.gradle.kts`; `config/architecture/bitgongjakso-root-template/gradle.properties`; `config/architecture/bitgongjakso-root-template/buildSrc/build.gradle.kts`; `config/architecture/bitgongjakso-root-template/buildSrc/settings.gradle.kts`; `config/architecture/bitgongjakso-root-template/buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts`; `config/architecture/bitgongjakso-root-template/flake.nix`; `config/architecture/bitgongjakso-root-template/flake.lock`; `lode/reports/2026-07-23-pkg-06c-bitgongjakso-zw3rk-manifests.md` | A+F+G+H | `pkg04_sentry_wire` / 2026-07-23 | D-01A, PKG-01, PKG-06/F1, LEAN-01A/05A; provisional package only, must emit `NOT_D01B_NOT_CUT_AUTHORITY`; no product/current-root/generated-index/live/remote edits | returned `bf146a58b`; backed up `backup/pkg-06c-three-owner-bf146a5`; independent audit caught and closed nine blank-EOF defects, then verified the exact 20-path diff; rebased and reverified `15ff579ae`; both manifest suites, real checks, Bash/ShellCheck, template policy/fail-closed targets, lode content, diff and expected 1,974-conditional final rejection green; ff-merged `15ff579ae94d682ad01fc2a453ff209ebafd3228`; lanes released |
| PKG-07 | MERGED | `split/pkg-07-supported-api-6ed2bc236` / `bean-split-pkg07-supported-api` / `6ed2bc236da11e011dbfedf4f6b228a4eee613ec` | `config/architecture/bean-supported-api.tsv`; `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; `lode/reports/2026-07-23-pkg-07-supported-zw3rk-api-census-6ed2bc236.md` | G+H | `pkg07_checker_design` / 2026-07-23 | D-02A, PKG-01, PKG-06C and three independent read-only design/consumer inventories; metadata/checker/report only; must emit `PROPOSES_D02B_NOT_ACCEPTED`; no product/build/generated-index/manifest/live/remote edits | returned `a5d280245739121c4fc05169486c4d248499f11a` after two independent audits closed nested-signature, raw-N2C, Leios, native-closure, and owner-package defects; backed up `backup/pkg-07-supported-api-a5d2802`; rebased patch-identically and reviewed `59f3ed85c`; exact census, fixtures, build, ShellCheck, docs, deterministic output, expected remediation failure, and both owner re-audits green; ff-merged `59f3ed85c3f84969b5c97156f5ddbf7ac203a6eb`; coordinator added the exact three generated/shared manifest rows and refreshed indexes; lanes released |
| PKG-07B | REJECTED | `split/pkg-07b-remediation-fanout-19777e6c5` / `bean-split-pkg07b-remediation` / `19777e6c5e2ff0e086c21f5f9e88a95a47fc5fd9` | `lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-19777e6c5.md` only | G coordination | `pkg07b_fanout` / 2026-07-23 | PKG-07; documentation-only exact grouping of every remediation row; no product/build/checker/table/generated-index/manifest/live/remote edits; child code paths remain separately leased | returned `8e66ef396484dae8876f902ffca73dc4294921ff`; exactly 1,247 non-proposed rows assigned once across 58 bounded cards with map SHA-256 `4124a5c1a66565888b07d462e1a6affaa8c0edb686de4fbd39f48714aed95bf0`; superseded by the refreshed PKG-07B-R1 map after PKG-07R1 changed the pinned census; never merged; clean worktree and branch deleted after PKG-07B-R1 integration |
| PKG-07B-R1 | MERGED | `split/pkg-07b-r1-remediation-fanout-2b7b5ca21` / `bean-split-pkg07b-r1-remediation` / `2b7b5ca21df9d678547d83b2ab0958ef0f252fc4` | `lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-2b7b5ca21.md` only | G coordination | `pkg07b_r1_regeneration` / 2026-07-23 | PKG-07B, PKG-07R1 and independent PKG-07B audit; regenerate every row/card/hash from the refreshed table; add canonical full-row semantic hashes; require coordinator-reviewed literal new production and test paths; split B11/K05/K09 and explicitly stage K02/K03/K06; reconcile prose prerequisites with the normative DAG for M08A, K12 and M01; no product/build/checker/table/generated-index/manifest/live/remote edits; child code paths remain separately leased | returned `14f7d8dfe915598f18dc5263ccc2961c40e9b16e`; exact one worker path; independent final audit accepted 1,247 exact rows across 86 cards with map SHA-256 `3a00b78a7c365eab4b40ccb94d7a4aabe497359c402f916708ba3b0721538dea` and ten-field hash-block SHA-256 `dcc38b4bdbd59a786cfa0f9d0f654708b7d1f0696c913792ae8a038a0a1cf42f`; all full-row/path/prerequisite/lane hashes, aggregates, DAG ranks and 14-path maximum reproduce; integrated atomically with PKG-07B-R1F1 and ff-merged through `9dda9aaf4a4844cc084370c68ea5e955b51267f5`; clean branch, worktree and backup deleted; G released |
| PKG-07B-R1F1 | MERGED | same branch/worktree / `14f7d8dfe915598f18dc5263ccc2961c40e9b16e` | `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; coordinator-only `config/architecture/kalxas-extraction.paths`; `lode/README.md`; `lode/reports/index.md`; this ledger | G+H | `pkg07br1_manifest_closure` / 2026-07-23 | returned and independently accepted PKG-07B-R1; extend the pinned-base universal-manifest delta from exactly the PKG-07R1 report to exactly the PKG-07R1 plus PKG-07B-R1 reports, with negative fixture coverage; do not change the census table/base/counts, product/build/generated classes, authority, publication, source-cut, live, deployment or remote state | returned `0c471c9ce0ed268db991bcdee90204c73033318b`; committed TDD covers exact-two success plus missing-both, each missing singleton, sorted extra and mutated new-row rejection; an independent nine-state audit additionally covered duplicate, mutated historical-row and missing-LF rejection and caught the initial equality short-circuit before amendment; exact manifest SHA-256 `b213277998104abbd8744f2e9906711f2ae9814511d3373a55aa036b0eb081ee`; focused gates and full `make verify-rules` green; ff-merged through `9dda9aaf4a4844cc084370c68ea5e955b51267f5`; lanes released |
| PKG-07B-R2 | MERGED | `split/pkg-07r2-supported-api-381d1907e` / `bean-split-pkg07r2` / `8858195ccc2bdbe4e4616de1dd89b049541718a6` | `lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-8858195cc.md` only | G coordination | `split_frontier` / 2026-07-23T14:25:13Z | PKG-07B-R1 and returned, independently accepted, coordinator-integrated PKG-07R2; regenerate from the raw 1,729-row table at census base `381d1907e`; preserve the exact 1,247-row, 86-card map and normative DAG with expanded map SHA-256 `3a00b78a7c365eab4b40ccb94d7a4aabe497359c402f916708ba3b0721538dea`; recompute all full raw 18-field-row and aggregate hashes; pin the report fan-out base and filename to `8858195ccc2bdbe4e4616de1dd89b049541718a6`; no product/build/checker/table/manifest/index/ledger/publication/source-cut/live/remote edits; return the exact one report path unmerged for independent audit and final two-report manifest closure | returned `fa1a5f00d2d1467ff837335f847df0e05a5327a1`; exact one report path; table SHA-256 `a5b440ff78e96a1d8f6bde6e36f3bb2654dcf770d3ab9f0d31a4b1c3b9d72186`; exact 1,247-row domain across 86 cards with unchanged map SHA-256 `3a00b78a7c365eab4b40ccb94d7a4aabe497359c402f916708ba3b0721538dea`; independent Appendix reconstruction reproduced SHA-256 `705e90aac9d3b9dd3442c19716652540f8cc1a9baf1159d8caa0a501baf3889c`, with fields 1-7 and 9-10 unchanged and all 86 full-row hashes changed; adversarial audit rejected missing, duplicate, reassigned, reversed, unknown, cyclic, lane, table-row, hash-block and final-LF tampering; embedded audit deterministic; supported-API and lode gates green; inherited PKG-07C/07C2 prose defect corrected; ff-merged `89b73f91cde05926505b09ecab8aedfceef30fdc`; G released |
| PKG-07B-R2F1 | MERGED | `split/pkg-07r2-supported-api-381d1907e` / `bean-split-pkg07r2` / `fa1a5f00d2d1467ff837335f847df0e05a5327a1` | `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; coordinator-only `config/architecture/kalxas-extraction.paths`; `lode/README.md`; `lode/reports/index.md`; this ledger | G+H | `bitgong_first_train` / 2026-07-23T14:43:05Z | returned and independently accepted PKG-07R2 and PKG-07B-R2; extend the pinned-base universal-manifest delta from exactly the R2 census report to exactly the R2 census plus R2 fan-out reports; retain the full missing-singleton, missing-both, extra, duplicate, mutated-new, mutated-historical and missing-final-LF fixture matrix; do not change the table, reports, product, build, real manifest, generated indexes, ledger, authority, publication, source-cut, live, deployment or remote state; return the exact two checker/fixture paths unmerged for independent review and coordinator closure | returned `005e94dbead0141cbd8d8af6b7f771b5eb06c82f`; exact two-path test-first line; fixture accepts only the sorted R2 census and fan-out rows and rejects missing both, each missing singleton, extra, duplicate census/fan-out/both, mutated census/fan-out/historical rows, CR/CRLF and missing final LF; independent audit confirmed provider-signature and exact-class enforcement byte-unchanged; exact temporary manifest passes all later real checks with 81/37 API classes, 81/95 bytecode, 82/95 source and 1,247 remediation rows; Bash, ShellCheck, diff and clean-tree gates green; coordinator added exactly the fan-out row and refreshed indexes; ff-merged `89b73f91cde05926505b09ecab8aedfceef30fdc`; G+H released |
| PKG-07C | MERGED | `split/pkg-07c-testkit-closure-19777e6c5` / `bean-split-pkg07c-testkit` / `19777e6c5e2ff0e086c21f5f9e88a95a47fc5fd9` | `bean-index/build.gradle.kts`; `sentry-protocol/build.gradle.kts`; `from-genesis-indexer/build.gradle.kts`; `tx-fuzzer/build.gradle.kts`; `scripts/check-dependency-direction.sh`; `scripts/test/check-dependency-direction-test.sh` | C+D+F+H | `pkg07c_testkit_closure` / 2026-07-23 | PKG-01, PKG-07, D-01A; exact scope transfer after current-tree inspection found the fourth unused `tx-fuzzer -> testkit` edge; remove only those four test-fixture edges with historical-red/current-green evidence; generic fail-closed non-zw3rk-owner to retained-test-fixture rule; the used `tx-fuzzer -> node-app` integration harness is explicitly out of scope and moves to PKG-07C2; no source/settings/module-layer/API-table/report/manifest/index/live/remote edits; return without merge so PKG-07R1 can refresh the pinned census before final integration | returned `fef09c4fa85558274d6ae65fb06691619e807fc0`; backed up `backup/pkg-07c-testkit-fef09c4`; rebased patch-identically and independently reviewed as `658c9b93d60b980da00a896868afe8b248f5487f`; final adversarial review found a one-level project-alias parser gap, closed and reverified as `b753d276184d8b1c1438937b23df866d52e87238`; exactly four unused testkit edges removed, fail-closed declared-edge fixtures and real `29/82/9/7` graph green, Gradle resolution proves no affected testkit dependency and preserves the used `tx-fuzzer -> node-app` integration edge; two timing/network tests fail identically with the original dependencies restored and on master; full governance gate green; ff-merged atomically with PKG-07R1 through `2b7b5ca21df9d678547d83b2ab0958ef0f252fc4`; branch, worktree and backups deleted; lanes released |
| PKG-07R1 | MERGED | `split/pkg-07r1-supported-api-refresh-b753d2761` / `bean-split-pkg07r1-supported-api` / `b753d276184d8b1c1438937b23df866d52e87238` | `config/architecture/bean-supported-api.tsv`; `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; `lode/reports/2026-07-23-pkg-07r1-supported-zw3rk-api-census-b753d2761.md`; coordinator-only `config/architecture/kalxas-extraction.paths`; `lode/README.md`; `lode/reports/index.md`; this ledger | G+H | `pkg07r1_refresh` / 2026-07-23 | returned and independently approved PKG-07C; released PKG-07B G lane; refresh only the pinned census/evidence required by the exact six-path cleanup and one-level alias-parser hardening, keep normalized production type rows byte-identical, retain `PROPOSES_D02B_NOT_ACCEPTED`, and integrate atomically with PKG-07C; no product/generated classes/publication/source-cut/live/remote edits | returned `243042da10290ed5d8a700c18ce5714c9d374a76`; exact four worker paths; all 1,709 rows pin `b753d2761`, only six non-base semantic rows changed, normalized 1,625 type rows are identical with SHA-256 `737931a0795a01a4bbc8aad8ccf6bc1c510255685df4032c4005831ae21b033c`; independent table/checker/report audit green; classes, fixtures, deterministic real checker, expected remediation rejection, dependency `29/82/9/7`, Bash, ShellCheck, lode content and diff gates green; coordinator added the exact one-row universal-manifest delta and refreshed indexes; full governance gate green; ff-merged atomically with PKG-07C through `2b7b5ca21df9d678547d83b2ab0958ef0f252fc4`; branch, worktree and backup deleted; lanes released |
| PKG-07R2 | MERGED | `split/pkg-07r2-supported-api-381d1907e` / `bean-split-pkg07r2` / `381d1907e7e4e7f2fc36495c9b60b5bf45d53215` | `config/architecture/bean-supported-api.tsv`; `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; `lode/reports/2026-07-23-pkg-07r2-supported-zw3rk-api-census-381d1907e.md`; coordinator-only `config/architecture/kalxas-extraction.paths`; `lode/README.md`; `lode/reports/index.md`; this ledger | G+H | `bitgong_first_train` / 2026-07-23T13:55:58Z | returned, independently accepted and patch-identically rebased PKG-13A; pin every table row to the exact code-only base; preserve all 1,625 normalized production type rows and all 1,247 remediation rows; add proposal-only exact provider-signature closure for `NodeToClientSession` and all 19 emitted nested classes; retain `PROPOSES_D02B_NOT_ACCEPTED`; fixture must require exactly the one new R2 census-report manifest row while the real checker intentionally remains red until coordinator integration; no product/build/fan-out/manifest/index/ledger/publication/source-cut/live/remote edits; discovery of another path stops for amendment | returned `ee603818355521e0da23f6412700c02eba28f9d1`; exact four worker paths and clean three-commit TDD line; all 1,729 rows pin `381d1907e`, normalized 1,625 type rows and all 1,247 non-proposed rows remain byte-identical with SHA-256 `737931a0795a01a4bbc8aad8ccf6bc1c510255685df4032c4005831ae21b033c` and `f058e7d388c2889d84b6f3d80a65466f7f7c4e46817dc4eec302572cc7d99ff4`; exact 20 public facade classes and 25 API-only edges reproduce independent hashes `fc334fcf5afc047f305334a698be433507ea9845aeedcd9e7a6ff70232ba054f` and `a0f83f0ee01711c9348b45dc64eedfbe415d9d07ffa179e8aeb1ac2468ed01ff`; independent audit accepted the checker, fixture matrix and report; classes, fixtures, two byte-identical temporary exact-manifest checker runs, dependency `29/82/9/7`, Bash, ShellCheck, lode content and diff gates green; coordinator added the exact one-row manifest delta and refreshed indexes; fan-out refresh accepted; ff-merged `89b73f91cde05926505b09ecab8aedfceef30fdc`; G+H released |
| PKG-07R3 | MERGED | `split/pkg-07r3-supported-api-c3a432a6d` / `bean-split-pkg07r3` / `c3a432a6d9665e097225efc276faf43e27dddd35` | `config/architecture/bean-supported-api.tsv`; `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; new `lode/reports/2026-07-23-pkg-07r3-supported-zw3rk-api-census-c3a432a6d.md`; coordinator-only exact census row in `config/architecture/kalxas-extraction.paths`, generated `lode/README.md`, generated `lode/reports/index.md`, and this ledger | G+H | `pkg07r3_supported_api` / 2026-07-23T16:23:24Z | independently accepted PKG-13B/C; backed-up, patch-identical rebases combine at immutable code base `c3a432a6d`; remove exactly the 43 B01 and 15 K01 non-PROPOSED rows, yielding 1,189 remediation rows with ID hash `2b51c2c162791a7c66f44d9b4ec9fbb20e605a39c805535c28c3f181855357cd`; measure all proposed stale/new keys twice from compiled observations; every new key must belong to the exact 20-class `NodeToClientSession` closure and remain PROPOSED; no replacement remediation; change the universal-manifest fixture from historical R2 exact-two additions to exactly one R3 census addition; retain fail-closed API/signature/authority enforcement; no product/build/fan-out/real-manifest/index/ledger/publication/source-cut/live/deploy/remote edits; return unmerged for independent audit and coordinator one-row integration | returned `95bc87b48f6fcd5c6e8cde9f41f8526a06e1b484`; exact four-path package; independent audit reproduced the 72-row removal, 49-row facade-only addition, all census/delta hashes, 2,545-row observation stream and byte-identical exact-one checker output; all 1,189 remaining remediation rows fail closed with authority unchanged; fixtures, dependency `29/82/9/7`, Bash, ShellCheck and docs content gates green; coordinator ff-integrated the package, added the exact one-row manifest delta and refreshed generated indexes; G+H released pending the R3 fan-out train |
| PKG-07B-R3 | MERGED | `split/pkg-07b-r3-remediation-fanout-b3acb8fae` / `bean-split-pkg07b-r3` / `b3acb8fae738d23c82a07e0f0378cab2031fe963` | new `lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-b3acb8fae.md` only | G | `reconstruct_r3_fanout` / 2026-07-23T16:55:20Z | returned, independently accepted and coordinator-integrated PKG-07R3; regenerate exactly the 1,189 non-`PROPOSED` rows from the raw R3 table across 84 cards (17 Bitgongjakso, 52 Kalxas, 15 META); map is R2 minus B01's 43 rows and K01's 15 rows only; pin fan-out base/filename to `b3acb8fae`, keep the table census base `c3a432a6d`; map SHA-256 `59f76de2d52121c622bbf1ff01ad7c3b0a33cf9e91b020ab47319799e9c132fd`; row-ID SHA-256 `2b51c2c162791a7c66f44d9b4ec9fbb20e605a39c805535c28c3f181855357cd`; DAG changes only B02, B03, M05 and M08A; regenerate Appendix B twice and preserve authority closed; no product/build/checker/table/manifest/index/ledger/publication/source-cut/live/deploy/remote edits; return the exact one report path unmerged for independent audit and final exact-two manifest closure | returned `631ad6c7f36653335da5519c69c8a973d640c77d`; exact one-path, 812-line report; independent audit proved all 1,189 rows exactly once across 84 cards, R2 minus only B01/K01, exact four-row DAG delta, all per-card and aggregate hashes, byte-identical embedded audits, adversarial fail-closed tamper cases and closed authority; backed up as `backup/pkg07br3-631ad6c7f`, rebased patch-identically to `bda5ca228`; coordinator ff-integrated; G released |
| PKG-07B-R3F1 | MERGED | `split/pkg-07b-r3f1-manifest-bda5ca228` / `bean-split-pkg07b-r3f1` / `bda5ca2286441677fdadb166bc0ebe2bed7882b3` | `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; coordinator-only exact fan-out row in `config/architecture/kalxas-extraction.paths`, generated `lode/README.md`, generated `lode/reports/index.md`, and this ledger | G+H | `audit_pkg07r3` / 2026-07-23T17:21:36Z | returned, independently accepted and coordinator-integrated PKG-07B-R3; extend the universal-manifest delta from exactly the R3 census report to exactly the R3 census plus R3 fan-out reports; retain missing-both, each missing singleton, extra, duplicate, mutated-new, mutated-historical, CR/CRLF and missing-final-LF fixture coverage; preserve table/base/counts, exact-class/signature enforcement and `PROPOSES_D02B_NOT_ACCEPTED`; no product/build/table/report/real-manifest/index/ledger/publication/source-cut/live/deploy/remote edits; return the exact two worker paths unmerged for independent audit and coordinator closure | returned `2850c4e977ab6af4a9fbc39c0590ff41d27f765a`; exact two-path closure; independent audit accepted the complete exact-two/negative manifest matrix, byte-unchanged exact-class/signature/hard-deny authority enforcement, expected real-manifest RED, disposable exact-two PASS and exact 1,189-row remediation rejection; backed up as `backup/pkg07br3f1-2850c4e97`, rebased patch-identically to `400a39f18`; coordinator ff-integrated, added the exact fan-out manifest row and refreshed indexes; G+H released pending the combined train gate |
| PKG-07C2 | BLOCKED | — | exact `tx-fuzzer` integration harness/build/tests and any separately approved core test fixture | F (+B only if a core harness is approved) | — | PKG-07C, PKG-13A or an owner-approved standalone N2C harness | — |
| PKG-08A | BLOCKED | — | exact pending-order capability types/tests | C | — | Kalxas DEX owner | — |
| PKG-08B | BLOCKED | — | approved narrow module closure/build/tests/D-10 row | A+C+D+H | — | PKG-08A, module owner | — |
| PKG-09 | MERGED | `split/pkg-09-leios-index-profile-e57d74b77` / `bean-split-pkg09-leios-profile` / `e57d74b77c5e2f517a8d7ccfdcaa2d9a7b564c49` | `benchmark/src/main/java/com/zw3rk/bean/benchmark/LeiosIndexProfileMain.java`; `bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosIndexProfileMain.java`; `bean-index/src/test/java/com/zw3rk/bean/index/leios/LeiosIndexProfileMainTest.java`; `benchmark/build.gradle.kts`; `bean-index/build.gradle.kts`; `scripts/bean-index-leios-profile.sh`; `scripts/test/bean-index-leios-profile-test.sh`; `config/architecture/module-layers.tsv`; `lode/plan/bean-index-leios-ready.md` | C+G+H | `pkg04_sentry_wire` / 2026-07-23 | D-04A; read-only characterization at `50e8b6041`; SWEEP73-CLOSE released G | returned `971d61c45`; backed up `backup/pkg-09-leios-profile-971d61c`; rebased and reviewed through clean-tree amendment `45a451cd7`; focused Java/shell tests, real bounded profile, benchmark check, dependency direction, docs and diff gates green; one full bean-index property defect proved pre-existing and transferred to FIX-LB1; ff-merged `45a451cd7ad44f8312f9c11586c3868326dd610c`; lanes released |
| PKG-10A | BLOCKED | — | from-genesis characterization tests/fixtures and unique report | B+C+G | — | D-04A, core quiet window | — |
| PKG-10B | BLOCKED | — | exact D-04B accepted closure/build/tests | A+B+C+H as required | — | PKG-10A, D-04B | — |
| PKG-10C | BLOCKED | — | exact submit/admin security boundary paths/tests | C (+A/B if required) | — | D-03 | — |
| PKG-11 | BLOCKED | — | two wallet clients/DTOs, two index routes/DTOs, fixtures/tests | F+C | — | PKG-03, D-08, PKG-13B/C | — |
| PKG-12 | BLOCKED | — | accepted sentry compatibility paths/tests/fixtures | D (+E if required) | — | PKG-04, D-08, protocol owner | — |
| PKG-12B | BLOCKED | — | ClickHouse migrations/harness/checks/runbook | A+E+G+H | — | PKG-06B, schema owner/window | — |
| PKG-12C | BLOCKED | — | public contracts/fixtures/tests; production separately leased | E | — | PKG-06B, API policy, PKG-03B | — |
| PKG-13A | MERGED | `split/pkg-13a-n2c-facade-4488ebf75` / `bean-split-pkg13a-n2c` / `4488ebf758ab006aeaa6c6164b5a8c8c63b587d5` | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java`; `network-protocols/src/test/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSessionTest.java` | B | `split_frontier` / 2026-07-23T13:15:14Z | D-02A, PKG-07/07B-R1; fresh quiet window: exact base and master clean, only pristine package/coordinator worktrees, no other source-writing agent, no live/deploy/remote work; both literal paths absent at base; existing mux/handshake/LSQ/TxMonitor/TxSubmission/ChainSync sources and wallet/index consumers read-only; one facade owns UDS/mux/handshake/cleanup and exposes typed query, submission, monitor and chain-sync capabilities without application state, raw mux/channel/handshake/message signatures, or build/module changes; TDD must cover accepted/refused handshake and submission, LSQ success/failure, era bytes, monitor, chain-sync, cancellation, idempotent close, socket/thread cleanup, and negative exported-signature checks; discovery of another write path stops for amendment; return unmerged for independent audit and mandatory PKG-07R2 census/fan-out refresh | returned `cddaea5272d8074b95c7d8dd8d2ecd16e1e956aa`; exact two-file scope and three-commit test-first line; independent audit initially rejected whole-block naming, deep-path UDS behavior, monitor agency, accepted-handshake validation, LSQ acquire-failure and worker-join gaps, all closed by the final commit; two independent final audits accepted 11/11 forced facade tests, 24-task forced module checks, API-only `jdeps`/`javap`, no raw public signature leaks and exact 20-class closure; backed up as `backup/pkg13a-cddaea527`; rebased with identical patch IDs as `381d1907e7e4e7f2fc36495c9b60b5bf45d53215`; post-rebase module, dependency, manifest and diff gates green; supported-API checker rejects only the intended census-relevant facade drift; PKG-07R2 and refreshed fan-out accepted; ff-merged `89b73f91cde05926505b09ecab8aedfceef30fdc`; B released |
| PKG-13B | MERGED | `split/pkg-13b-wallet-n2c-2f30683e6` / `bean-split-pkg13b-wallet-n2c` / `2f30683e6f1ea0e1318dfec44b20b557cd7844e2` | `bean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/cli/BeanNodeSession.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/engine/ChainFollower.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/engine/SyncEngine.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/node/BeanConnection.java` (delete); `bean-wallet/src/main/java/com/zw3rk/bean/wallet/node/LocalStateQueryClient.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/node/WalletSubmitter.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/reg/PoolRegMain.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/reject/RejectDifferentialMain.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/ui/SendPanel.java`; `bean-wallet/src/main/java/com/zw3rk/bean/wallet/ui/UtxoGraphView.java`; `bean-wallet/src/test/java/com/zw3rk/bean/wallet/node/BeanConnectionTest.java` (delete); new `bean-wallet/src/test/java/com/zw3rk/bean/wallet/node/WalletNodeToClientSessionTest.java` | F only; B provider read-only | `pkg13b_wallet_n2c` / 2026-07-23T15:30:10Z | PKG-13A and refreshed R2 fan-out; three independent read-only reconstructions prove the merged facade covers all 43 B01 rows without a provider edit; remove raw UDS/mux/handshake/LSQ/submission/monitor/chain-sync lifecycle from wallet main classes while preserving query/result bytes, exact Conway GenTx/reject bytes, monitor ordering, whole-block chain forward/rollback semantics, reconnect/stop cancellation and cleanup; test-first loopback coverage; no build/provider/checker/table/report/manifest/index/ledger/live/deploy/remote edits; any facade gap stops for a new serialized B-lane lease; return unmerged for independent audit and mandatory combined PKG-07R3 census/fan-out refresh | returned `6eccec705da46fbbc5faa638a979c36644c701f0`; exact 13-path, five-commit RED/GREEN/hardening line; first independent audit rejected facade-only verification, then accepted 7/7 consumer-focused tests covering exact BeanNodeSession accept/reject bytes, initial/later rollback, complete block forward, reconnect, blocked-stop cleanup, successful and cancelled query/monitor flows, and a mutation-red stale-mempool-publication guard; raw lifecycle source/jdeps closure is empty across all ten consumers and `BeanConnection` is absent; final forced mux/protocol/wallet gate green at 37/37 tasks and 972 tests with zero failures/errors/skips; dependency `29/82/9/7` green; supported-API checker fails closed on the intended 43 remediation removals plus proposed facade churn; F released 2026-07-23T16:16:36Z pending combined R3 train |
| PKG-13C | MERGED | `split/pkg-13c-index-n2c-2f30683e6` / `bean-split-pkg13c-index-n2c` / `2f30683e6f1ea0e1318dfec44b20b557cd7844e2` | `bean-index/src/main/java/com/zw3rk/bean/index/node/N2cClient.java`; new `bean-index/src/test/java/com/zw3rk/bean/index/node/N2cClientTest.java` | C only; B provider read-only | `pkg13c_index_n2c` / 2026-07-23T15:30:10Z | PKG-13A, refreshed R2 fan-out and D-03 direction; three independent read-only reconstructions prove all API-1363..API-1377 raw lifecycle dependencies can delegate to the merged facade without a provider edit; preserve negotiated version, current LSQ failure messages, byte-exact accepted/rejected submission mapping, per-submit connection lifecycle, route/bind/auth/index-lock/checkpoint behavior and default-off `--n2c-socket` gate; test-first loopback coverage; no build/provider/checker/table/report/manifest/index/ledger/live/deploy/remote edits; any facade gap stops for a new serialized B-lane lease; return unmerged for independent audit and mandatory combined PKG-07R3 census/fan-out refresh | returned `e0bd78a8571758bd5a7a61ab7ec7b715ce6b2acc`; exact two-file, two-commit RED/GREEN line; independent audit accepted 5/5 N2C, 4/4 Ogmios submit, 1/1 submit-lock and 6/6 bind-default focused tests, facade-only source/javap/jdeps closure, byte-exact query/rejection mapping, exact LSQ stage messages, idempotent close and unchanged D-03 call sites; forced mux and protocol gates plus bean-index properties green; sole broad unit failure was the known timing-sensitive `ConcurrentReadBenchmark` scaling assertion and the coordinator reproduced it on untouched base `bd084038e`; supported-API checker fails closed only on intended `N2cClient.java` drift; C released 2026-07-23T15:53:38Z pending combined R3 train |
| PKG-14 | BLOCKED | — | neutral TxRef closure/build/tests/D-10 row | B+H | — | D-02A, quiet window | — |
| PKG-15 | BLOCKED | — | approved sentry contract/domain module closure/build/tests | D+H (+A if needed) | — | contract owner, no D-wire writer | — |
| PKG-16 | BLOCKED | — | publication convention/core builds/BOM/API metadata/tests | A+B | — | D-02B, D-06, D-08 | — |
| PKG-16B | BLOCKED | — | authorized durable publication workflow/evidence only | A+B+G | — | PKG-16/17A, explicit owner authority | — |
| PKG-16C | BLOCKED | — | Kalxas moved-module coordinate conversions and verification files | A+C+D | — | PKG-16B, D-01A | — |
| PKG-16D | BLOCKED | — | Bitgongjakso moved-module coordinate conversions and verification files | A+B+F | — | PKG-16B, separations, D-12 | — |
| PKG-17A | BLOCKED | — | standalone local-consumer fixtures/runners and unique report | G+H | — | PKG-16 | — |
| PKG-17B | BLOCKED | — | unique durable-coordinate verification report | G+H | — | PKG-16B/C/D | — |
| PKG-18 | BLOCKED | — | local materializers/root templates/tests/report plus disposable trees | G+H | — | manifests/contracts/artifacts/separations | — |
| PKG-19 | BLOCKED | — | disposable-tree CI and unique report | G | — | PKG-11/03B/04/18/17B | — |
| PKG-19B | BLOCKED | — | three workflow definitions/selectors/tests/runbook | A+G+H | — | PKG-19, D-07/D-12 | — |
| PKG-20K | BLOCKED | — | fresh disposable Kalxas repository only | G rehearsal | — | final Kalxas D-01B tuple | — |
| PKG-20B | BLOCKED | — | fresh disposable Bitgongjakso repository only | G rehearsal | — | final Bitgongjakso D-01B tuple | — |
| PKG-21K | BLOCKED | — | exact owner-authorized Kalxas cut sets in two repositories | owner freeze | — | all Kalxas cut gates and explicit authority | — |
| PKG-21B | BLOCKED | — | exact owner-authorized Bitgongjakso cut sets in two repositories | owner freeze | — | PKG-21K, all Bitgongjakso gates, explicit authority | — |
| LEAN-01A | MERGED | `split/lean-01a-relay-inventory-c0b873f5f` / `bean-split-lean01a-relay-inventory` / `c0b873f5fa84c0a41439450850dd9cde5d6a28c3` | `lode/reports/2026-07-23-lean-01-relay-closure-c0b873f5f.md` | G | `pkg04_sentry_wire` / 2026-07-23 | Read-only relay/follow closure inventory; no code, build, generated-index, runtime, or live-system edits | returned `c41cd541e`; backed up `backup/lean-01a-relay-inventory-c41cd54`; rebased and reviewed `11ca0d749`; focused relay/follow regressions, installDist, five fixture-backed scripts, docs/content/count/dedup/column/disposition and diff gates green; ff-merged `11ca0d74963dd0a76e5afa3fecfdaaae7c67a96b`; lane released |
| LEAN-01 | BLOCKED | — | relay closure report, then separately leased stages | B+F+A | — | quiet window, supported zw3rk follow seam | — |
| LEAN-02 | BLOCKED | — | separately leased index responsibility stages | C | — | PKG-08B | — |
| LEAN-03 | BLOCKED | — | separately leased BeanIndexMain/RocksDbIndex stages | C | — | LEAN-02 | — |
| LEAN-04 | BLOCKED | — | separately leased FullNodeMain/MultiPeerFollower stages | B | — | broad characterization, quiet window | — |
| LEAN-05A | MERGED | `split/lean-05a-executable-inventory-f03933026` / `bean-split-lean05a-executable-inventory` / `f039330267d11fa6d075b8a6aa92ffa49ee4db15` | agent: `lode/reports/2026-07-23-lean-05-executable-root-inventory-f03933026.md`; coordinator integration only: generated `lode/README.md`, generated `lode/reports/index.md`, and `config/architecture/kalxas-extraction.paths` limited to the literal LEAN-05A report classification | G+H | `pkg03_wallet_index_contract` / 2026-07-23 | Read-only executable/tool ownership inventory; no code, build, runtime, or live-system edits; coordinator scope transfer 2026-07-23 keeps generated indexes and the fail-closed literal lode manifest current | returned `e4d49e40c`; backed up `backup/lean-05a-executable-inventory-e4d49e4`; rebased and reviewed `d0dbacc4e`; exact 14-column table, 71-main source diff, 64 JavaExec mappings, 11 defaults, role enum, D-11 closure, docs and diff gates green; ff-merged `d0dbacc4ead6977f736dc8bc0215e60ec68ea9ee`; coordinator added only the leased literal manifest row and generated indexes; lanes released |
| LEAN-05 | BLOCKED | — | tool inventory then separately leased distributions | B/C/F+A | — | quiet window and owner closure | — |
| LEAN-06 | BLOCKED | — | capability suite then accepted backend contracts | C | — | index structural stability | — |
| LEAN-07 | BLOCKED | — | bean-commons/ledger-api decisions then bounded child | owner/lead | — | fresh consumers/closure | — |
| LEAN-08 | BLOCKED | — | separately leased test/script/evidence cleanup | A or product lane | — | source-cut lanes stable | — |
| DEP-01..05 | BLOCKED | — | exact owner-authorized Kalxas deployment package only | owner deploy | — | PKG-21K plus component gates | — |
| BDEP-01..03 | BLOCKED | — | exact owner-authorized Bitgongjakso deployment package only | owner deploy | — | PKG-21B plus component gates | — |

## Post-consumer R3 landing state

The combined wallet/index/R3 train fast-forwarded to `master` at
`a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`. The detailed package rows retain their historical
return/rebase narrative, but PKG-13B, PKG-13C, PKG-07R3, PKG-07B-R3, and PKG-07B-R3F1 are now
`MERGED`.

Before the plan refresh, all six absorbed split worktrees and branches, the four patch-equivalent
backup branches, and the dirty disposable R3 audit worktree were deleted after ancestry or
`git cherry` proof. At that boundary only a clean `master` worktree remained. The isolated
post-consumer R3 documentation worktree is delete-on-integrate and holds no product lane.

## Active lane leases

| Lane | Holder | Exact write paths | Since |
|---|---|---|---|

The coordinator alone may write this ledger; no implementation
agent may widen its paths without a recorded scope transfer.

## PKG-13B/13C consumer lane refresh

The immutable R2 fan-out conservatively assigns B01 `B+F` and K01 `B+C`, while the older execution
dossier says the two adapters may follow PKG-13A in parallel. Three independent read-only
reconstructions resolve that tension at clean master
`2f30683e6f1ea0e1318dfec44b20b557cd7844e2`: all 43 wallet rows and all 15 index rows can migrate
through the already-merged `NodeToClientSession` without changing that facade or any raw provider
source. The actual write sets are disjoint.

This ledger therefore narrows PKG-13B to F-only and PKG-13C to C-only. Every `network-mux`,
`network-protocols`, provider test, build, census, fan-out, checker and manifest path is read-only
for both workers. A discovered facade gap is not an implicit B lease: the discovering worker stops,
both consumer packages remain unmerged, and the coordinator records a new serialized provider
package. The expected fail-closed supported-API drift is accepted only as return evidence; a
separate combined PKG-07R3 census and fan-out refresh must make the train green before integration.

## PKG-13B/13C combined code base

The accepted wallet line was backed up as `backup/pkg13b-6eccec705` and patch-identically rebased
from `6eccec705da46fbbc5faa638a979c36644c701f0` to
`609ccaff37926a9e5229a90f2d8b6bf17f1b4fb7`. The accepted index line was backed up as
`backup/pkg13c-e0bd78a85` and patch-identically rebased from
`e0bd78a8571758bd5a7a61ab7ec7b715ce6b2acc` to
`c3a432a6d9665e097225efc276faf43e27dddd35`. Both range-diffs report `=` for every commit.

The combined four-module forced rerun made mux, protocols, wallet, and bean-index property tests
green. Bean-index completed 1,715 unit tests with exactly one failure and three skips: the same
timing-sensitive `ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` assertion at line
136 that failed in isolation on untouched coordinator base `bd084038e`. No N2C, wallet, D-03, or
other index test failed. Dependency direction remains `29/82/9/7`; the pinned supported-API checker
fails closed at the first intended consumer drift and retains `PROPOSES_D02B_NOT_ACCEPTED`.

## SWEEP-74 audit evidence

SWEEP-74 audits the combined PKG-13A/R2/fan-out train in the dedicated
`bean-maint-tech-debt-74` worktree. The recorded baseline is reachable count `4348`, whose exact
ancestor is `4666e31a119687153cec8e7c5d40310094736ccd`. At the last read-only history audit,
`a9688e8136e35611d70cdc394c4f5392e5ed003d` had reachable count `4412`: all 64 commits after the
baseline were classified, with no merge commits. The ordered hash/subject ledger SHA-256 was
`be48c319e1fd3222315923a961bfd104147236a6d65824cdaec086bfece91ce3`.

### Markers, large sources, and regression pairing

All five tracked Java marker hits were reviewed:

| Location | Disposition |
|---|---|
| `bean-index/.../BeanIndexMain.java:661` | Genuine deferred `TODO(#164)` for the live demo-wire follower path; retain as SWEEP73-F8 under Kalxas/Leios ownership after the split. |
| `cbor/.../CborDiagnostic.java:91` | False positive: Javadoc describes the `\uXXXX` escape spelling. |
| `consensus/.../LeiosCommittee.java:105` | Quoted upstream protocol TODO for `sigma_c < 1`; no local action until upstream semantics exist. |
| `crypto-ffi-sodium/.../BlsVote.java:214` | Quoted upstream `FIXME: REMOVE THIS` prototype warning; retain as provenance/security evidence. |
| `crypto-ffi-sodium/.../BlsVote.java:228` | The same upstream demo-hack warning in Javadoc; not local cleanup work. |

The marker output SHA-256 is
`4770af3d44bb4e946adfddf7ed0e3de1d2932abaad3d82492e3f48be80126ce0`. No
`FIXME CLAUDE:` marker exists.

Exactly 25 production Java files exceed 1,000 lines, with inventory SHA-256
`07fb72f8bdf1312d6538743d7ba5ea2eb25330b7f73f710dee9ab2007b7e6724`:

```text
4706 node-app/.../MultiPeerFollower.java
4044 node-app/.../FullNodeMain.java
3538 bean-index/.../BeanIndexMain.java
2364 bean-index/.../RocksDbIndex.java
2297 ledger-conway/.../Mempool.java
1966 ledger-conway/.../LedgerState.java
1692 node-app/.../ProducerWiring.java
1631 node-app/.../NodeFollower.java
1609 node-app/.../forge/ProducerService.java
1483 ledger-conway/.../LedgerValidator.java
1418 storage/.../ChainDb.java
1405 plutus-uplc/.../UplcParser.java
1388 ledger-conway/.../SnapshotLoader.java
1365 bean-index/.../LedgerAccountingProjection.java
1346 ledger-conway/.../ConwayTx.java
1310 consensus/.../ForgeLoop.java
1307 ledger-conway/.../HardForkApplyTxErrCodec.java
1290 node-app/.../leios/LeiosProducerService.java
1254 ledger-conway/.../ScriptContextBuilder.java
1243 node-app/.../sync/FromGenesisSync.java
1227 bean-index/.../http/OgmiosRpc.java
1128 node-app/.../localclient/SnapshotUtxoLsm.java
1113 bean-wallet/.../ui/UtxoGraphView.java
1072 node-app/.../replay/Phase2GenesisSoak.java
1055 plutus-uplc/.../BuiltinCbor.java
```

Membership is identical to the baseline; only `RocksDbIndex.java` changed, from 2,367 to 2,364
lines. These remain separately leased, owner-aligned follow-ups; none is safe opportunistic sweep
work.

Every bug-fix or hardening commit in the 64-commit range has a discriminating regression:

- `6df66d479` has preceding RED `71cc16049` for leaderboard supply-cache invalidation;
- `4683c369a` and `3959531d8` have preceding manifest-safety RED commits `79c001fa3` and
  `7dc64c6d2`;
- `b753d2761` carries the aliased-project parser fixture in the same commit;
- `381d1907e` carries the handshake, acquire-failure, socket-path, timeout, agency, and full-block
  N2C cases in the same hardening commit; and
- `005e94dbe` has preceding manifest-closure RED `6c0e639a3`.

Same-commit pairing for `b753d2761` and `381d1907e` is test-first process debt, but not a Rule 9
coverage gap. No bug fix lacks a regression.

### Dependencies and documentation

The external declaration inventory contains six product/runtime dependencies (Bouncy Castle;
RocksDB JNI; Helidon HTTP/1 and HTTP/2; Commons Compress; Zstd JNI), one benchmark-only JMH
dependency, three `testkit` JUnit/jqwik exports, and one separate `buildSrc` jqwik test injection.
The raw declaration SHA-256 is
`aac6ba30b096de2af46169a2e5c15cbe6d97559d8bbac3a0a16ed240517d0666`.
Dependency direction is green at 29 projects, 82 main edges, nine test/integration edges, and seven
live D-10 exceptions; `ledger-conway` remains native-free.

The structural documentation gate is green: links and anchors resolve, ADR numbering and OKF
frontmatter conform, and the global plus 70 per-directory indexes are fresh. No ADR changed after
the baseline; the seven `superseded|deprecated` mentions remain correctly contextualized. The
split ledger and reports match Git reality.

Content review found the previously recorded SWEEP73-F7 blocker: the chain-sync performance
research still asked whether synchronized mempool revalidation was material after the profiling
work had answered it. A recorded one-file scope transfer updated that item to **ANSWERED**, links
the measured profile and fix plan, and records the 100k incremental/full-revalidation allocation
and monitor-contention results. No other stale current `OPEN:` item was found.

### Lint, harnesses, and measurement boundary

The required `make lint` runs passed. The initial run reported 1,077 basename-based test-pairing
findings and the closing run reported 1,086, confirming this advisory count is nondeterministic;
both remain warning-only under SWEEP73-F4 and neither is a coverage claim. The deterministic
comparison harnesses passed all six `bench-compare` and all four `perf-diff` synthetic cases.
Forced `:benchmark:test --max-workers=1` completed 41 actionable tasks.

Current throughput, RSS, and heap are **NOT MEASURED**. The repository still has no committed
matching replay pair: `CORPUS` and `SNAPSHOT_DIR` default empty; the missing corpus must contain
`blocks.dat`, `blocks.idx`, and `manifest.json`; the matching snapshot must contain `state` and
`tables`, with its chain-point hash matching the corpus index. Existing unit fixtures are not that
pair. Replay JSON would measure throughput and heap, while RSS additionally requires sampling the
running replay process. No live/runtime measurement substitutes for those absent offline inputs.

No audit agent changed a tracked file. The backend-profile self-test's temporary output was gone
when the lint process completed. The only content correction is the recorded SWEEP73-F7 document
update; no product, build, checker, manifest, generated-index, live, deployment, remote, or
performance-measurement action occurred.

## Verification already run

At program opening:

    git status --short --branch
    git rev-parse HEAD
    git worktree list --porcelain
    git branch --format='%(refname:short)'
    make

Observed base: `1e24d1e5c903b655edc556e50e39206e7f14a6be`; clean `master`; one registered
worktree and branch before this coordinator worktree was created.

PKG-00 preparation verification:

    awk -F '\t' ... config/architecture/module-layers.tsv
    comm -3 <settings project set> <classified project set>
    bash scripts/lode-index.sh
    bash scripts/lode-index.sh --check
    git diff --check
    nix develop --accept-flake-config -c make docs-check

Observed: nine TSV columns on every row; exactly 29 unique projects; zero settings/classification
difference; generated index fresh; diff clean; links, anchors, ADR numbering, OKF frontmatter, and
documentation gate green.

PKG-00B returned and coordinator-reproduced evidence:

- 29 settings projects, 71 JVM production mains, 38 node mains, 15 index mains;
- relay package 53 production Java files/13,557 lines;
- the existing dependency checker exits green while omitting ten projects;
- coordinator Worker 30/30;
- API Worker 371 total, 347 passed and 24 explicit skips after `npm ci`, with zero failures;
- documentation content green; the expected stale-index result on the agent branch was resolved by
  the coordinator-owned generated-index refresh after return.

PKG-01 returned and coordinator-reproduced evidence:

- 29 settings projects, 83 direct production edges, 13 test/integration edges, and eight live
  declared exceptions are reported deterministically;
- malformed, missing, extra, duplicate, stale-exception, same/up-layer, and native-confinement
  fixture cases fail closed;
- the focused fixture suite, checker, `make dep-direction-check`, changed-script shellcheck, all
  governance gates after `tech-debt-check`, and `git diff --check` are green after rebase;
- `make verify-rules` reaches the repository-wide tech-debt ritual and stops because the sweep is
  995 commits overdue. Running that same ritual on untouched `master` produces the identical result,
  so it is recorded as a pre-existing program-level gate rather than a PKG-01 regression.

PKG-03 returned and coordinator-reproduced evidence:

- six provider and ten consumer tests freeze the first-release `/matches/{address}` and
  `/handle/{name}` contracts with byte-identical owner-local fixtures;
- current valid, empty, malformed, additive, missing/wrong-typed, duplicate, large/deep, non-200,
  timeout, URL-encoding, media-type, and fail-mapping behavior is executable without live services;
- fixture manifests share reviewed SHA-256
  `7a65e3bab08c0f15343b163673df8079e3a2ddd1ef927149196d90942dfa11b5`;
- focused forced-rerun tests and `:bean-wallet:check :bean-index:check --max-workers=1` are green
  before and after rebase. The permissive consumer behavior is characterized current state, not a
  decision to retain it in PKG-11.

PKG-04 returned and coordinator-reproduced evidence:

- deterministic JVM-only event v2, batch v1, and spool fixtures are separated from the actual
  Java/TypeScript shared Claim, Bloom v1, BodyKeys, transaction-ID, and block-ID vectors;
- current unknown event/batch schema values are accepted only with the current layout, Bloom v2 is
  rejected, and unversioned Claim/BodyKeys malformed inputs fail closed;
- forced `:sentry-event:check :sentry-spool:check :sentry-protocol:check` completed 34/34 tasks, and
  the dependency-free coordinator Worker suite passed 37/37 after rebase;
- shared fixture copies are byte-identical; the capture contract exercises the advertised
  best-seen ChainSync tip, empty-Leios serving, timeout, and disconnect-slot release without a live
  service.

SWEEP-73 returned and coordinator-reviewed evidence:

- all five Java marker hits and 25 production Java files over 1,000 lines are explicitly triaged;
- dependency direction, the lint constituents after formatting, docs content, benchmark tests, and
  offline comparison/performance-harness tests are green;
- actual footprint is honestly `NOT MEASURED` because the repository lacks a committed matching
  replay corpus/snapshot pair;
- `.tech-debt-baseline` remains `3320` only until SWEEP73-CLOSE records the audited parent count:
  F1 fixed pinned formatting, F2 added the historical-red SQL regression, and F3 aligned the stale
  launcher/topology tests and matching operational documentation; their combined lint gate is green.

PKG-02 returned and coordinator-reproduced evidence:

- workflow permissions are read-only, both Worker jobs run for every existing non-schedule push/PR
  event, and the existing Java matrix and scheduled Preview integration job are preserved;
- the coordinator job performs no installation; the API job uses `npm ci` with the committed
  lockfile; neither job contains deploy commands, secrets, production environments, or live data;
- YAML parsing and static policy checks are green; the coordinator suite passes 37/37 and the API
  suite passes 347 with 24 explicit skips and zero failures after rebase.

SWEEP73-F2 returned and coordinator-reproduced evidence:

- applying the new SQL-shape guard to `bad3db639^` fails exactly the regression method;
- current production must keep the network filter and grouping, filter the aggregate in `HAVING`,
  retain the later valid outer URL rename, and never restore `argMax(...) AS hash_verified` plus
  outer `WHERE hash_verified`;
- focused and complete anchor-package tests are green after rebase. The branch's full check hit the
  unrelated `ConcurrentReadBenchmark` timing threshold; a forced rerun of that exact benchmark on
  untouched current master passed, confirming it is not caused by the leased SQL test.

PKG-06 returned and coordinator-reproduced evidence:

- the provisional manifest classifies all 8,293 tracked paths exactly once at `cc2fcfb20`, including
  1,159 Kalxas-moved paths and 2,838 explicit conditionals; its resolved-set SHA-256 is
  `914c23d18838a63c5ce88d8207044d7a1b347d24e88448983ddaafc4767aada2`;
- its fixture suite covers deterministic repeats, overlap, unclassified and missing-required paths,
  deny rules, all seven dispositions, final-mode rejection, spaces, newline/percent encoding, and
  the ban on broad `scripts`/`lode` rules;
- the real-tree provisional check and ShellCheck pass; `--require-final` rejects all 2,838
  conditionals as intended, so this is preparation evidence rather than D-01B or cut authority.

LEAN-01A returned and coordinator-reproduced evidence:

- the report accounts for 53 relay and five follow production files plus all 18 imported
  node/follow/fork-oracle surfaces, with no duplicate within an inventory kind and exactly 12 table
  fields per row;
- active node state, fork choice, adoption, `ChainDb`, Mempool, `ForgeLoop`, `FullNodeMain`, and
  running adapters remain zw3rk; relay/swarm/auth/health/fleet and passive analysis move to
  Bitgongjakso only after a complete supported zw3rk follow/producer seam;
- the agent's focused relay/follow regressions, `installDist`, and five fixture-backed relay scripts
  are green; the coordinator independently reproduced counts and documentation/content gates.

PKG-06F1 returned and coordinator-reproduced evidence:

- final mode resolves `HEAD` once, inventories that literal commit, parses and hashes one manifest
  byte buffer, and rejects a worktree manifest that differs from the committed blob;
- extraction rejects exact and ASCII case-fold destination aliases, `.git` and NUL destinations,
  nested generated/state/secret material in either source or resolved destination, unsafe control
  diagnostics, and disposition/authority mismatches;
- the real provisional tree passes with 8,294 tracked paths, 1,159 Kalxas paths, and 2,839 explicit
  conditionals; the committed final gate rejects all 2,839 as intended.

LEAN-05A returned and coordinator-reproduced evidence:

- all 71 production mains are present exactly once: 16 `bean-index`, 38 `node-app`, four
  `benchmark`, and 13 others; all 64 JavaExec mappings and 11 application defaults are reconciled;
- the six-role enum and 14-column executable table are mechanically valid, the ten-file passive
  fork-oracle closure is exact, and root/script/Make/distribution surfaces are literal rather than
  broad directory claims;
- `FullNodeMain -> PoolToolReporter -> ForgeAdoptionOracle` is a recorded mandatory zw3rk event/sink
  seam before external adoption/reporting can move to Bitgongjakso.

PKG-06C returned and coordinator-reproduced evidence:

- one universal classifier and two independently explicit destination views cover 8,314 tracked
  paths exactly once: 1,159 Kalxas, 285 Bitgongjakso, 4,774 zw3rk, 1,974 conditional, 56 shared,
  49 excluded, and 17 repository-global replacements;
- the exact 14-file Bitgongjakso root template is policy-only: manual read-only CI, immutable
  checkout, no credentials or deployment behavior, and fail-closed build/check/publish/release/
  deploy/materialize targets;
- the fixture suites cover committed-snapshot binding, ownership inversions, stale/overlapping
  views, exact and case-fold destination collisions, unsafe nested artifacts, Git modes, control
  bytes, and exact template contents; and
- independent audit caught and closed nine blank-line-at-EOF defects before integration. After
  rebase, Bash, ShellCheck, lode content, diff, both real checks, and all fixtures are green;
  `--require-final` reaches and rejects the intended 1,974 unresolved paths. Every successful
  provisional run still emits `NOT_D01B_NOT_CUT_AUTHORITY`.

Historical PKG-07 decision-base evidence:

- the pinned production census has 1,625 exact consumer/type rows, 433 distinct provider symbols,
  and 538 owner/symbol pairs; test sources remain explicitly excluded rather than promoted into the
  supported surface;
- the D-02A proposal contains 61 exact API symbols, including 18 nested symbols, with 61 exact
  class files and 70 API edges; all 62 generated top/nested classes under proposed provider sources
  are classified, and no adapter, prohibited, hard-denied, or unclassified signature leaks remain;
- all raw N2C mux/handshake rows and all 22 non-demo Leios wire/client rows are adapter work;
  `node-app`, Mempool, ChainDb, ForgeLoop, and Leios demo/producer dependencies remain prohibited;
- native closure explicitly includes libsodium, blst, ed25519batch, and libsecp256k1; all 64
  configuration rows and both distribution rows point to the correct owner conversion package;
- 1,247 remediation/blocked/overapproximation rows remain, so `--require-remediated` fails with
  `NOT_D02B_NOT_PUBLICATION_AUTHORITY` exactly as intended; D-02B and publication remain blocked; and
- after the patch-identical rebase, Gradle classes, Bash, ShellCheck, fixtures, lode content, diff,
  the real checker, and its expected remediation failure are green. Both independent owner audits
  approved the final four-path package.

PKG-07B-R1 integration and frontier evidence:

- the refreshed map assigns all 1,247 remaining rows exactly once across 86 bounded cards; the
  independently reconstructed DAG is acyclic and no card has more than 14 current consumer paths;
- the final integration tip passed the supported-API fixtures, two byte-identical real censuses,
  expected 1,247-row remediation rejection, both extraction-manifest suites and real checks, lode,
  ShellCheck, diff, and full `make verify-rules`;
- master fast-forwarded from `2b7b5ca21df9d678547d83b2ab0958ef0f252fc4` to
  `9dda9aaf4a4844cc084370c68ea5e955b51267f5`; the refreshed and superseded worktrees were clean and
  are deleted; and
- three independent frontier probes found no safe parallel write train: all otherwise eligible
  roots require exclusive B-lane provider work. PKG-13A is the first shared seam because it unlocks
  both B01/PKG-13B and K01/PKG-13C without accepting D-02B; and
- the fail-closed supported-API checker rejects every census-relevant production drift from its
  pinned base. PKG-13A, its exact PKG-07R2 census, and the refreshed fan-out passed the complete
  train and fast-forwarded together at `89b73f91cde05926505b09ecab8aedfceef30fdc`. The checker was
  not weakened and no known governance failure was called success.

PKG-13B/PKG-13C and PKG-07 R3 train acceptance:

- the wallet and index consumers now use the shared `NodeToClientSession` facade introduced by
  PKG-13A; the exact supported-API census no longer contains B01's 43 or K01's 15 remediation rows;
- the R3 census contains 1,706 total rows, 1,602 consumer/type rows, 517 proposed rows, and 1,189
  remediation rows. Its table SHA-256 is
  `771a9db80f1b3ca7f88d07853c6bc4f395b6b4ef3152f3c213e2640d8755505f`, and its sorted
  remediation-ID SHA-256 is
  `2b51c2c162791a7c66f44d9b4ec9fbb20e605a39c805535c28c3f181855357cd`;
- the R3 fan-out assigns all 1,189 rows exactly once across 84 cards: 17 Bitgongjakso, 52 Kalxas,
  and 15 metadata cards. Its map SHA-256 is
  `59f76de2d52121c622bbf1ff01ad7c3b0a33cf9e91b020ab47319799e9c132fd`, and its Appendix B
  SHA-256 is `653eeed34ff0bf95b5e31fdd28e7c7aaeb5a1f99e6bad2b500e755d761a072f1`;
- the only R2-to-R3 DAG changes are B02 and B03 becoming roots, M05 dropping B01, and M08A
  dropping K01. No remaining row changed owner;
- the exact-three manifest fixture now binds the R3 census, R3 fan-out, and post-consumer checkpoint,
  including missing, extra, duplicate, mutated, historical, and line-ending adversarial cases. The
  real checker is
  green and still reports `PROPOSES_D02B_NOT_ACCEPTED`; this train does not accept D-02B or grant
  publication authority;
- the forced wallet/network checks are green. The broad index check retained the known
  `ConcurrentReadBenchmark` timing failure and once reached an unrelated SSH service through an
  ephemeral test port; the affected HTTP test class passed two isolated forced reruns. The exact
  consumer tests, full governance rules, manifests, supported-API checks, documentation gates, and
  diff checks are green.

## Blockers and pickup points

- D-01A path policy is reconciled; exact machine-resolved path tuples remain D-01B.
- D-08 defines the required matrix, but publication claims remain blocked until all cells execute.
- D-04B, D-06, D-07, D-12, and final D-01B/D-02B require later evidence or named owner decisions.
- LP-DEC and the PKG-08/PKG-15 design/owner gates remain unresolved.
- D-02A now has an exact proposed API census and the R3 PKG-07B report decomposes its 1,189
  remediation rows; every bounded child must still close before D-02B can be accepted.
- LEAN-01/05 implementation must remove the retained-node runtime edges recorded by their inventory
  reports before product sources move.
- Core structural work remains blocked until characterization is current and a quiet window is
  recorded.

## Next safe move

Run PKG-01B from the current accepted master. Then lease B02-FUZZER-N2C's exact ten R3 rows and
literal paths under B+F, first proving whether the landed facade is sufficient. Follow B02 with the
mandatory census/fan-out/manifest refresh. PKG-11 remains serial with B02 because both touch the F
lane, and B03 remains blocked by LP-DEC despite becoming a DAG root. These packages do not accept
D-02B.
