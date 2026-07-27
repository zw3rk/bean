---
type: Handoff
title: "Three-owner full local repository split"
date: 2026-07-26
status: active
---

# Three-owner full local repository split

## Outcome

This is the authoritative coordination note for the owner-authorized local source split that starts
from `ad2714026a669a8ec8ead29f699968637db3f82d`.

The required terminal state is:

- `/Users/angerman/Projects/iohk/cardano-bean` — zw3rk Bean node source only;
- `/Users/angerman/Projects/bitgongjakso/cardano-bean` — wallet, relay/swarm, control plane,
  integration testing, setup/manage/monitoring, forge/fork utilities, and node-operations source; and
- `/Users/angerman/Projects/kalxas/cardano-bean` — sentry, ClickHouse, Bean Index, coordinator,
  public data/analytics, and Kalxas operations source.

Each repository must have one authoritative copy of its owned source, retained relevant history,
repository-local build and policy roots, a clean worktree, and independently reproducible local
build/test closure. No remote creation, push, durable artifact publication, deployment, credential
transfer, or live-infrastructure mutation is authorized by this local split.

## Read first

- [Repository boundaries and lean execution](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
- [Three-owner boundary decision](../decisions/0040-three-owner-repository-boundary.md)
- [Post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
- [Accepted placeholder retirement](../reports/2026-07-26-placeholder-retirement-9196949a6.md)
- [PKG-15 neutral Kalxas sentry domain](../reports/2026-07-26-pkg-15-sentry-domain-9196949a6.md)
- [PKG-14 wire-neutral transaction references](../reports/2026-07-26-pkg-14-txref-9196949a6.md)
- [R5 supported zw3rk API census](../reports/2026-07-26-pkg-07r5-supported-zw3rk-api-census-ee8ae316b.md)
- [R5 API-remediation fan-out](../reports/2026-07-26-pkg-07b-api-remediation-fanout-r5-ee8ae316b.md)
- [R7 supported zw3rk API census](../reports/2026-07-26-pkg-07r7-supported-zw3rk-api-census-5e2169f07.md)
- [R7 API-remediation fan-out](../reports/2026-07-26-pkg-07b-api-remediation-fanout-r7-5e2169f07.md)
- [R8 supported zw3rk API census](../reports/2026-07-26-pkg-07r8-supported-zw3rk-api-census-4a764d1f0.md)
- [R8 API-remediation fan-out](../reports/2026-07-26-pkg-07b-api-remediation-fanout-r8-4a764d1f0.md)
- [R9 supported zw3rk API census](../reports/2026-07-26-pkg-07r9-supported-zw3rk-api-census-5272650c8.md)
- [R9 API-remediation fan-out](../reports/2026-07-26-pkg-07b-api-remediation-fanout-r9-5272650c8.md)
- [R10 supported zw3rk API census](../reports/2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md)
- [R10 API-remediation fan-out](../reports/2026-07-26-pkg-07b-api-remediation-fanout-r10-046d173cf.md)
- [R12 supported zw3rk API census](../reports/2026-07-27-pkg-07r12-supported-zw3rk-api-census.md)
- [R12 API-remediation fan-out](../reports/2026-07-27-pkg-07b-api-remediation-fanout-r12.md)
- [Provisional LEAN-05 observability/performance split](../reports/2026-07-26-lean-05-observability-perf-ee8ae316b.md)
- [Provisional LEAN-05 forge/PoolTool continuation](../reports/2026-07-26-lean-05-forge-pooltool-e5ad10f9b.md)
- [CUT-04 pinned local node distribution](../reports/2026-07-26-cut04-node-distribution.md)
- [Transactional local split runner](../reports/2026-07-27-transactional-local-split-runner.md)
- [Transactional runner handoff](2026-07-27-transactional-local-split-runner.md)
- [Prior coordination ledger](2026-07-23-repository-boundary-coordination.md)
- `AGENTS.md` and `CLAUDE.md`

## Accepted state

- Starting source SHA: `ad2714026a669a8ec8ead29f699968637db3f82d`.
- Starting worktree state: clean `master`, no other worktrees, no split or backup branches.
- Starting remote: only `origin=https://github.com/angerman/cardano-bean.git`.
- Target-path collision audit: the two target repository paths do not exist. The existing
  `/Users/angerman/Projects/bitgongjakso/www` repository is out of scope and must remain untouched.
- Provisional manifest state:
  - 8,327 tracked paths;
  - 4,776 zw3rk-retained;
  - 1,160 Kalxas-moved;
  - 284 Bitgongjakso-moved;
  - 1,975 unresolved conditionals;
  - 66 generated/shared-contract;
  - 17 repository-global replacements; and
  - 49 excluded.
- Historical R4 remains immutable at `1df6d5fb0`. R5 is now measured at exact structural base
  `ee8ae316b44307e29931a23ec492e372970efc9a`: 1,684 table rows, including 1,559 production types
  split into 696 proposed, 786 adapter-needed, and 77 prohibited rows; 72 configuration rows; and
  2,470 production observation rows. Two complete refreshes produced byte-identical table and
  observation outputs.
  The earlier 2,480 forecast was incorrect historical arithmetic: the 15 retired
  `from-genesis-indexer` type keys represented 25 evidence rows—10 keys had both explicit-import
  and jdeps evidence, while five were jdeps-only. The exact observation derivation is therefore
  `2,495 - (10 × 2 + 5 × 1) = 2,470`. Extraction semantics were preserved.
- Remote-only gates D-06, D-07, D-12 protected-check administration, and deployment trains remain
  explicitly out of scope. Their local build/provenance equivalents are required.
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md) accepts the local repository
  identities, immutable local artifact scheme, projection/seam constraints, and final evidence
  threshold. It does not accept the final hashes before their tests pass.
- D-04B and the accepted `ledger-api` branch of LEAN-07 are implemented by rebased commit
  `03ae4c51a5f95d766f289818b482b9bd5af975c9` on R4 parent `653f6d4bd`: the optional
  from-genesis composition and the zero-consumer placeholder module are absent. Normal Bean Index
  backfill/live-follow remain supported; the retired source history remains navigable at
  `c6dda258c` and `f4699f321`.
- PKG-14 is rebased onto accepted PKG-15 tip `9206b8ba9e8ee7b6fb5e266d652c92682e9a82e8`.
  With CUT-04's generated `bean-platform`, the current combined graph has 32 projects, 88
  production edges, 17 test/integration edges, two live exceptions, 11 applications, 20
  unconditional libraries, and two conditional projects.
  `ledger-conway` owns the wire-neutral `TransactionRef`; its only direct edge to
  `network-protocols` is integration-test scope.
- The historical PKG-15 predecessor was 31 projects, 89 production edges, 16 test/integration
  edges, three live exceptions, 11 applications, 19 unconditional libraries, and two conditional
  projects.
  `sentry-domain` contains exactly four pure-JDK production types; enricher, forktracker, and
  validator consume it without validator application edges.
- A parallel, provisional LEAN-05 observability/performance package starts from exact historical
  base `ee8ae316b44307e29931a23ec492e372970efc9a`. Red-first commit `453fc40ca` and implementation
  commit `cc42599eb` introduce the pure-JDK zw3rk `node-observability-api` and the Bitgongjakso
  `node-ops-perf` project. Its branch-local graph is 33 projects, 90 production edges, 17
  test/integration edges, two exceptions, 11 applications, 22 unconditional libraries, and one
  conditional project. These are not integration-authoritative counts; the package must be rebased
  onto and reconciled with the accepted integration tip before merge.
- The bounded forge/PoolTool continuation starts from accepted checkpoint `e5ad10f9b`. Red-first
  `7ef51a451`, implementation `ec4731b07`, and manifest/graph `4afe8dd98` add the
  Bitgongjakso `node-ops-forge` distribution and the versioned zw3rk `TipEventV1` service seam.
  The branch-local graph is now 34 projects, 93 production edges, 17 test/integration edges, two
  exceptions, 12 applications, 22 unconditional libraries, and one conditional project.
  `node-app` has no declared edge to the moved application.
- On that provisional branch, the three-owner manifests classify 8,385 tracked paths:
  5,436 zw3rk-retained, 2,194 Kalxas-moved, 498 Bitgongjakso-moved, 88 repository-global
  replacements, 87 generated/shared contracts, 49 exclusions, and 33 remaining conditionals. The
  resolved row-set SHA-256 is
  `a471eba26d8da317bd9e918ca9fbca4ea23fea5cbd38e5218af7f6e2812ba27c`; the universal,
  Bitgongjakso, and zw3rk manifest SHA-256 values are respectively
  `928050adca3be15be51ef353658d09a2dd7403ef9d35cd4b5f521410dad18be0`,
  `30442d2cd21e520d28af445bd0d76a490043cf74ba0b70adb48b2f7e3bd17fdf`, and
  `5448a6f5b570afabf5367d2a88f8a27bb0db95e3ce2a62d9d52f39be8e7e3de0`.
- The provisional lode catalog resolves 1,836 exact paths with zero lode conditionals: 1,029
  Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk-retained paths, 71 repository-local replacements,
  and 22 shared contracts. Its canonical row-set SHA-256 is
  `e4c37ef1a30215c90e6a4ee931bd79c40b892c651b70477a5b0117dc947402db`; the complete
  `config/architecture/lode-ownership.tsv` SHA-256 is
  `0de60d4ea6c8561282db34ebf14fdd305c51ed327cd245b4833b097bd3f497e7`.
- The historical retirement-only predecessor was 30 projects, 88 production edges, 16 test edges,
  five exceptions, 11 applications, 18 unconditional libraries, and two conditional projects.
  Those values are not the current combined graph.
- CUT-02 plus the later D-02B, R4, retirement, PKG-15, PKG-14, R5, and CUT-04 reports now resolve
  1,838 exact
  lode assignments:
  - 1,029 Kalxas moves;
  - 64 Bitgongjakso moves;
  - 650 zw3rk-retained paths;
  - 71 repository-local generated-index replacements; and
  - 24 preserved cross-repository generated/shared contracts.
- The lode catalog has zero conditionals. Its canonical row-set SHA-256 is
  `7dcc9f5165ea8b115036f150f5c49a66591c4d0c602458d69903592c3a411262`; the complete
  `config/architecture/lode-ownership.tsv` file SHA-256 is
  `d7e0d652c63db365ad4a77d3b2c775a41ba87f6880584ce77760296c72b6ab77`.
- The resolved manifest SHA-256 values are
  `1bae07fafcf097580d9178e1b1615d24a628d65ae07eb4ca2afc9a3074ccd6e7` (universal),
  `69e02e95888b10e8f8e9f695aa4a717503353ce3810004d68dc341181bad1e6b`
  (Bitgongjakso), and
  `d90b745115899779e2e7e71c92847aab8487efe6aff3635df2f15d7ada723814` (zw3rk).
  CUT-06 adds 14 exact generated/shared-contract rows to R5's universal manifest. CUT-04 adds two
  shared evidence documents, 12 exact zw3rk-retained scripts, and the `architecture-tests` and
  `bean-platform` zw3rk-retained trees. The combined committed tree has 8,410 tracked paths: 5,459
  zw3rk-retained, 2,194 Kalxas-moved, 477 Bitgongjakso-moved, 104 generated/shared contracts, 89
  repository-root replacements, 49 exclusions, and 29 conditional manifest rows expanding to 38
  unresolved paths. The resolved-set SHA-256 is
  `2f713d26ef11963006fdd95682d206273dcf890b96452bded3a633da0ef2d150`.
- The CUT-06 materializer engine was fast-forward merged into local `master` at
  `7a97ec64156b6e474d41ea2e9f0ffbd076541fb6`. Its worktree, feature branch, and both backup refs were
  removed after integration. Nothing was pushed, and no final repository path or remote exists.
- Current checked history-map evidence is 1,274 Kalxas rows
  (`dfe3283acbd32fae8b62d778a50d18655bece08b6ebaf88f18283c497af24587`) and 335 Bitgongjakso rows
  (`c9c08651e24d774c56219416af429ca6c6ef9ecc52c8f32f74f4d20190c38a36`). The generated scope is
  deliberately the history of every currently selected owner path plus detected rename
  predecessors. A wholly deleted path with no current descendant has no current manifest ownership
  signal and is not inferred. If such tombstoned history must transfer, the final D-01B tuple must
  add an explicit tested historical-ownership record; CUT-06 must not guess.
- Snapshot and history outputs are built in separate staging directories and each destination is
  published by an atomic rename. The output/evidence pair is not transactionally atomic as a unit:
  an interruption between the two renames can leave evidence without its output. Callers must
  validate both paths and their tuple before acceptance or discard the incomplete pair.
- Owner resolution selects only owner-specific dispositions plus a root overlay; it does not
  automatically distribute `generated/shared-contract` paths. CUT-05 must deliberately place the
  latest API artifacts and every other required shared contract through tested root templates or the
  retained-zw3rk cut. Existing materializer fixtures prove mechanics, not that final shared-contract
  placement.
- The reconciled LEAN-05 structural base is
  `37f896dd3028466dca428a83cbb04fa2dab93c3b`: 35 projects, 93 direct production edges, and 17
  declared test/integration edges. It includes the neutral observability API, operational
  performance tools, forge/PoolTool application, pinned local-publication family, exact optional
  provider classpath, and atomic no-duplicate tip delivery.
- R6 is regenerated from that exact base: 1,693 table rows and 2,477 observation rows, with
  byte-identical SHA-256 values
  `37c309b1a65d983df0c02ce082132e56d358d629b8b1bd3563fdf684b14f56d4` and
  `342d936b3799fb0e92fb0b10f362a4aa3ae15436e826be99d7f36fd05ea4c3d0`.
  Its 1,563 production types contain 710 proposed-supported, 786 adapter-needed, and 67 prohibited
  rows. The proposal remains D-02A only; 947 non-`PROPOSED` rows keep D-02B blocked.
- The R6 evidence documents bring the lode catalog to 1,842 exact paths with zero lode
  conditionals: 1,029 Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk moves, 71 generated-index
  replacements, and 28 shared contracts. Its canonical row-set SHA-256 is
  `befb22cda53efee450a454a313dc5e7b080b43b9b0291d73395edf5a47beac98`; the complete catalog file
  SHA-256 is `52d7e98b57346d44e68cf358ca4a61a6ef5468bff147a8396ccbf69461aa900e`.
  The universal, Bitgongjakso, and zw3rk manifest SHA-256 values are
  `db2d06fd859a38df1f8bc6bb6fc5d3577f48238d793f8de089d7dc5229a00e88`,
  `08fe32c323ad4a5d6c035a8cd61602235156f747dc356e78c0c00e78744371f1`, and
  `17001f5634ff7290f512e1251c76104d40fb744dcda046493bab1708fc10bd63`.
  The provisional universal manifest now covers 8,438 tracked paths: 5,463 zw3rk-retained, 2,194
  Kalxas-moved, 499 Bitgongjakso-moved, 111 shared, 89 root replacements, 49 exclusions, and 33
  unresolved conditionals; resolved-set SHA-256
  `56b75547b5bc5de98b9e2b0d0ae17ab7bfc92ee21e7caa7984a27eb1045d28a7`.
- LEAN-07/FORK-COMMONS is structurally complete at committed base
  `5e2169f07e4e205d4d1c22e17b4725a725c8e32f`. The ten fork-oracle production types, four tests,
  `NetworkForkMain` and its test, and the chain-preview resource now belong to the existing
  Bitgongjakso `node-ops-forge` application. The legacy `networkFork` task and Make aliases are
  preserved; installed `forge-ops` dispatches `fork-scan`, `am-i-forked`, and `diverge`.
  `node-app` no longer consumes `bean-commons`; `node-ops-forge` does. The remaining 23
  conditional `node-app` paths stay explicit and the module is not prematurely marked retained.
- The standalone Bitgongjakso consumer compiles exact copied `bean-commons` owner source while
  resolving only 14 pinned zw3rk coordinates. The clean-cache proof at structural base version
  `0.1.0-cut.5e2169f07e4e` passed with ledger SHA-256
  `db6e85f037bf478f39a94b480b546fd599ff81630336cd621402cc62aafab078`; an injected
  `bean-commons` coordinate is rejected as unallowlisted.
- R7 is regenerated twice from that exact structural base. Its byte-identical 1,693-row table has
  SHA-256 `82fba148fff92865ea8bb2bdf141046cd952e14e4d468fab5715435f6a00ab1e`;
  its byte-identical 2,477-row observation stream has SHA-256
  `eddb9c2df717810a76fb2cb4e60e476f99a85346dbd2473541694fc1cbf28794`.
  Five `NetworkForkMain` keys move from `node-app` to `node-ops-forge`; all counts and
  classifications otherwise remain exact. The 947 non-`PROPOSED` rows still block D-02B.
- The combined N2C staking-query and PKG-08B pending-DEX structural base is
  `4a764d1f08d696e45c2b5d5a0fc63c17cfd8b396`. The graph is exactly 36 projects, 96 direct
  production edges, 17 declared test/integration edges, zero live exceptions, and 12 application
  distributions. The correct edge arithmetic is the 93-edge predecessor plus three DEX edges;
  replacing the sentry-ingest edge is net zero. The owner frontier remains exactly 23 paths.
- The N2C seam now lives in retained `network-protocols`; the Bitgongjakso fixture pins
  `StakingLsqQueries` and its exact query bytes. The Kalxas fixture compiles exact owner-local
  `dex-pending/src/main/java`, exercises `Dex`, resolves zw3rk dependencies only from the exact
  14-coordinate staged family, and rejects `dex-pending` as an zw3rk coordinate.
- R8 is regenerated twice from the exact combined structural base. Its byte-identical 1,710-row
  table has SHA-256 `7f07418c1d45f91edffb1cb6aa3b0b11fb951a82ff3c212ba051059049e4b37c`;
  its byte-identical 2,499-row observation stream has SHA-256
  `fc4bb9fd151921f135b6c2842819904e56b5a3c5cca882a58a69f92f3e9203b1`.
  The 1,576 production types contain 713 proposed-supported, 799 adapter-needed, and 64 prohibited
  rows. The 961 non-`PROPOSED` rows intentionally keep D-02B blocked.
- The R8 evidence documents bring the deterministic lode catalog to 1,848 exact paths with zero
  lode conditionals: 1,031 Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk moves, 71 generated-index
  replacements, and 32 shared contracts. Its canonical row-set SHA-256 is
  `e7cbae770996a1cef690bdf98fb3195655675233abed90a1344809fdd930fb8c`.
  The universal, Bitgongjakso, and zw3rk manifest rows/SHA-256 values are respectively
  `3102`/`6876b1164638c5a687f9f068c70847b0f2ff27611bdbbaae36bc9d2292429f18`,
  `234`/`d2ca67906130a0a355fbb58a84db15d2b747aaa4295c4cb886daf20781d45344`, and
  `1498`/`61120dc8439d4c3af46f5d5aa9960aefb7c7f010d72dbf96a84d6dc7a884b9d6`.
- The successor consensus/N2N structural base is
  `5272650c8433a536c292f121025d187036027769`. It publishes narrow retained
  `LeadershipScheduleProbe`, `PraosNonceCheckpoint`, `LeiosVotingKey`, `PParamsScalars`,
  N2N-follow, and peer-discovery seams; rejects corrupt or invalid checksummed checkpoint state;
  uses native blst BLS12-381 IETF BLS KeyGen; persists versioned, validated key bundles with atomic
  `CREATE_NEW`/POSIX `0600` secret-file creation or fail-closed behavior; and removes the legacy
  monolithic follower agency surface.
- The exact structural-base cold Bitgongjakso consumer passed at version
  `0.1.0-cut.5272650c8433`, with immutable artifact-ledger SHA-256
  `25d2968b44d1c09e6b9a5709cd2f889e5d320234a8459ad7e10c803917a08227`.
- R9 is regenerated twice from that exact structural base. Its byte-identical 1,716-row table has
  SHA-256 `2fad69e1ff4af236234f5cdff2113061059d70356f5ed63ca1af0024ee9b3371`;
  its byte-identical 2,511-row observation stream has SHA-256
  `e5b76fc219743d9e7391c2354db4e24695b44345d4f8a8d2fe7d95c4c57a10e5`.
  The 1,580 production types contain 732 proposed-supported, 798 adapter-needed, and 50
  prohibited rows. Exactly 946 non-`PROPOSED` rows intentionally keep D-02B blocked.
- The R9 evidence documents bring the deterministic lode catalog to 1,850 exact paths with zero
  lode conditionals: 1,031 Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk moves, 71 generated-index
  replacements, and 34 shared contracts. Its canonical row-set SHA-256 is
  `b8dfa5f4ad1846ea0892a6119f05e29327fd93f71509dbcabdfbbc71cb32d5a5`.
  The universal, Bitgongjakso, and zw3rk manifest rows/SHA-256 values are respectively
  `3100`/`397fc83bd822c62001edb6e4f52d11303803cf985af222cd67d077fb3d14d3f7`,
  `234`/`d2ca67906130a0a355fbb58a84db15d2b747aaa4295c4cb886daf20781d45344`, and
  `1493`/`3bf86cc78aa76b7e9268104a72c3cd6f98ba61b51b6e39bb329d33dc428d49ad`.
  The provisional universal manifest classifies 8,489 tracked paths and leaves exactly 23
  explicit `node-app`/policy conditionals; resolved-set SHA-256
  `70c2d056874edfdd9b0f4f3e3e96a575cb98a34c71b4b2e63308db93c3e0e770`.
- The successor node-diagnostics structural base is
  `046d173cf97b72c10dcc4f87fc44eef93a166cfc`. It adds the zw3rk-owned `node-diagnostics`
  project, moves reusable node runtime-state types into `consensus`, and leaves exactly 21
  unresolved conditional paths. The graph is exactly 37 projects, 105 direct production edges,
  19 declared test/integration edges, zero live exceptions, and 12 applications.
- R10 is regenerated twice from that exact structural base. Its byte-identical 1,713-row table has
  SHA-256 `19c60c50de347df81e71f141439027bf35fd4b282b9a2a06dc70ef3c92c686a2`;
  its byte-identical 2,508-row observation stream has SHA-256
  `d800ac87b9027cdbeb9a29d89c27d6c0d3832f51ed38274177093099b4eab2ec`.
  The 1,576 production types contain 736 proposed-supported, 812 adapter-needed, and 28 prohibited
  rows. Exactly 939 non-`PROPOSED` rows intentionally keep D-02B blocked. The global supported
  node-diagnostics family is mechanically the four direct facade types plus only their public
  nested declarations.
- The R10 evidence documents bring the deterministic lode catalog to 1,852 exact paths with zero
  lode conditionals: 1,031 Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk moves, 71 generated-index
  replacements, and 36 shared contracts. Its canonical row-set SHA-256 is
  `d5c27d66b0ae6145752d5938224513fd2b3cacee2033f0f90ecd5cf978e13123`;
  the complete catalog SHA-256 is
  `68af584582c4a9d20d65b76d2b8afbac9dccfa3a1c130dd28a1c602e6d10b83f`.
  The universal, Bitgongjakso, and zw3rk manifest rows/SHA-256 values are respectively
  `3031`/`b63100711c40d65b9f1fe6099a3e44933cea35067528dfdb1e852097ff9dd903`,
  `234`/`d2ca67906130a0a355fbb58a84db15d2b747aaa4295c4cb886daf20781d45344`, and
  `1421`/`2ce0b817d4fd77d2e68faefe9294ff32d37f7b456d086e93bfc4a2b777922cfd`.
- R12 is pinned to exact structural base
  `c7a7927b164d0a528a9dfe259f0b00406b9d8329`; the separate evidence commit is
  `f39e0ca108df11a0bb836c33c2310ff5401f3130`. Two complete production refreshes produced the same
  1,665-row table, SHA-256
  `3184e426efa4a6a6a237973c8f97ce52e4d1455a468998e80fd004e6dad45043`, and the same 2,406-row
  observation stream, SHA-256
  `f566fcac96b4fb16e57524f4e001cf3690e6c787007a08c08fd6a610e90489b3`. Its 1,520 production
  types contain 758 proposed-supported, 743 adapter-needed, and 19 prohibited rows. Exactly 860
  non-`PROPOSED` rows keep D-02B blocked.
- The exact R10-to-R12 production-key delta is 187 removed, 131 added, and 1,389 retained. The
  sorted streams hash respectively to
  `4b5a472e4a7b4a5440740f92fc4c3ae85d42b94f69edd1222eb08f56c5713495`,
  `5ac6031d02b642c22ec8ac30956bef4763c99699a895b923f117fb84dc8b4799`, and
  `fa1b2a60adcca373ee25bb616f72a629642897164c2db656c3aebc9bb7a8b2cf`. None of the retained keys
  changes classification. The exact owner totals are 423 Bitgongjakso and 1,097 Kalxas production
  types.
- R12 derives test-family evidence from the committed dependency graph.
  `CONFIG-TX.FUZZER-TEST-FAMILY` is exactly
  `external-verified-node-distribution:distributionTest;no-declared-cross-owner-test-edge` with
  remediation `PKG-16D`; `CLOSURE-CURRENT` is `PKG-16C,PKG-16D`. No R12 row carries the retired
  `PKG-07C2` remediation. The full fixture accepts the post-evidence iterative refresh and rejects
  a missing, mixed, or unrelated recorded previous-table base.
- The R12 evidence documents bring the deterministic lode catalog to 1,860 exact paths with zero
  lode conditionals: 1,031 Kalxas moves, 64 Bitgongjakso moves, 650 zw3rk moves, 71 generated-index
  replacements, and 44 shared contracts. Its canonical row-set SHA-256 is
  `ebde5be6b837444597f817e20953ece4a77837ec158b412f53431a46b829cb6b`; the complete catalog
  SHA-256 is `f494fc6960280aceedbd864520a894aa2b1b39006567e108a1ef4487ca7e1262`.
  The universal, Bitgongjakso, and zw3rk manifest rows/SHA-256 values are respectively
  `3041`/`62f490bbb036d9ae675379589a69fa6c2eb1e027974791eeecd7592c22964df6`,
  `237`/`3ee3ecb2ce465f10ee39afe4433ebc138884c496db230775514ca0e264380437`, and
  `1430`/`c7fe9798fc2d126bac9a202ae1be98e49745dd4b809ad4e9e5fc2ba2eb91df7c`.
- The committed zero-conditional manifests classify 8,599 tracked paths: 5,528 zw3rk-retained,
  2,220 Kalxas-moved, 540 Bitgongjakso-moved, 173 generated/shared contracts, 89 root
  replacements, and 49 exclusions. The resolved-set SHA-256 is
  `5fefbbc9dec26bfa3ff8d3387847b2a030504d17cdab9f9ed92c3e5af0dfbd3c`; all 14 root-template
  paths are present. The 173-row shared-placement catalog, SHA-256
  `42a575836ff6cb563dccc1402c9cb15b5cd5c95817401f7a6100b3e9dea5f590`, had two explicit authority
  blockers. **Owner-specific `NOTICE` wording was granted by the owner on 2026-07-27**: each root
  template now carries its own `NOTICE`, the placement row is
  `owner-specific-notice-granted`/`READY`, and `--require-cut-ready` rejects one blocker instead of
  two. The zw3rk overlay `NOTICE` is byte-identical to the repository-root `NOTICE`; the
  Bitgongjakso and Kalxas overlays reproduce the upstream zw3rk pte. ltd. attribution in full
  per Apache-2.0 section 4(d), and add
  `비공작소 (Bit Workshop co., ltd.), bitgongjakso.co.kr, a subsidiary of zw3rk pte. ltd.` with
  `moritz@bitgongjakso.co.kr`. **The durable split-coordinator archive path remains ungranted and
  is now the only blocked placement row.**
- The 48-row repository-boundary catalog is exact: 39 `SOURCE-READY`, three `SOURCE-BLOCKED`, and
  six `DEPLOY-BLOCKED`. The source blockers are `API-JAVA-BITGONG-V0`,
  `API-JAVA-KALXAS-V0`, and `ARTIFACT-BOM-V0`. Neither the R12 census nor the complete manifest
  mechanics accepts those contracts or D-02B.

## Execution invariants

1. `master` is never edited directly and advances only by verified fast-forward.
2. No provisional conditional is guessed during extraction. It is first converted to an explicit
   owner, generated root replacement, or exclusion with a tested reason.
3. Downstream repositories receive no duplicated zw3rk source. They consume pinned artifacts built
   from the accepted cut SHA.
4. Local artifact coordinates are immutable and content-addressed. A missing artifact fails closed;
   sibling checkout, composite build, Maven Local, dynamic version, and source-substitution fallbacks
   are forbidden.
5. Kalxas source is cut first, Bitgongjakso second, and zw3rk moved-source removal last.
6. No deploy or remote-mutating target is run. Secrets, state, build output, captures, snapshots, and
   raw operational evidence are excluded and scanned.
7. Every implementation package is committed on a feature branch/worktree, backed up before rebase,
   rebuilt after rebase, fast-forwarded, and cleaned after integration.

## Work packages

| Package | Scope | State | Acceptance |
|---|---|---|---|
| CUT-00 | Freeze this ledger and exact local authority boundary | COMPLETE | `ea3cf8063`; no external mutation |
| CUT-00B | Accept local contract, artifact, and repository decisions | COMPLETE | `a6a16b388`; ADR-0041; no remote/live authority |
| CUT-01 | Generate authoritative project/application inventory | COMPLETE | generated current 38-project/13-distribution truth; the historical 32-project/11-distribution checkpoint remains recorded below |
| CUT-02 | Collapse lode documentation ownership conditionals | COMPLETE | 1,860 current exact assignments; zero lode conditionals |
| LEAN-05-OBS-PERF | Split pure observability vocabulary and operational performance tools | IMPLEMENTED; FINAL PACKAGE GATES PENDING | rebased red `3ab3b111d`, implementation `3e60d3987`, evidence `0b26e1234`; integrated artifact and R6 evidence recorded below |
| LEAN-05-FORGE-POOLTOOL | Extract external forge adoption and PoolTool through a neutral tip seam | IMPLEMENTED; FINAL PACKAGE GATES PENDING | rebased red `d2fb13d4b`, implementation `0a3e89acf`; exact provider-JAR classpath and atomic tip-delivery follow-ups implemented |
| LEAN-07-FORK-COMMONS | Move passive fork analysis and CLI ownership out of the node application | COMPLETE | structural base `5e2169f07`; exact moved closure, aliases, installed CLI, owner-local `bean-commons` consumer, history map, manifests, and R7 census |
| CUT-03K | Resolve Kalxas module/API/build boundary | PENDING | zero Kalxas-to-zw3rk source project edges |
| CUT-03B | Resolve Bitgongjakso relay/tool/wallet/API/build boundary | PENDING | zero Bitgongjakso-to-zw3rk source project edges |
| CUT-04 | Build aligned immutable local zw3rk artifact family, BOM, and node distribution | IMPLEMENTED; POST-REBASE RUNTIME RERUN PENDING | producer ledger and cold owner consumers exist; the pinned zw3rk node archive plus separate Bitgong external-N2C consumer are rebased, with actual `installDist`/producer proofs still pending |
| CUT-05 | Final zero-conditional manifests and root templates | IMPLEMENTED; ONE AUTHORITY INPUT BLOCKS CUT-READY | `--require-final` passes at `f39e0ca10` with 8,599 exact paths, zero conditionals, and all 14 root-template paths; owner-specific `NOTICE` wording granted 2026-07-27 (15 root-template paths), durable coordinator archive path still ungranted |
| CUT-06 | Deterministic history materializers and transactional local runner | RUNNER IMPLEMENTED; NORMAL PREPARE BLOCKED BY FINAL CUT INPUTS | repeated fixture output/path/history hashes match; tested three-phase journal/rollback runner exists; final committed tuple, NOTICE files, archive path, and cold owner roots still required |
| CUT-07K | Create and validate final local Kalxas repository | PENDING | clean independent build/test/policy closure |
| CUT-07B | Create and validate final local Bitgongjakso repository | PENDING | clean independent build/test/policy closure |
| CUT-08 | Remove moved source from zw3rk repository and validate retained node | PENDING | no moved source; node-only build/test/policy closure |
| CUT-09 | Cross-repository matrix, provenance, secrets, ownership, and cleanup | PENDING | three clean repos, one source owner per path |

## Blockers and pickup points

The current hard local blocker is not repository naming, lode ownership, root-template mechanics,
or the transactional materializer. The three-owner checker passes `--require-final` with zero
conditional paths at the committed evidence SHA; the former 21-path count is a historical
checkpoint preserved below. The R12 API proposal still has exactly 860 non-`PROPOSED` rows, and
the boundary catalog still has the three source blockers `API-JAVA-BITGONG-V0`,
`API-JAVA-KALXAS-V0`, and `ARTIFACT-BOM-V0`. CUT-03K and CUT-03B must close that remaining
cross-owner source/API/artifact graph before D-02B can be sought.

CUT-05's exact row set and all 15 root-template paths are implemented. Owner-specific `NOTICE`
wording was granted on 2026-07-27 and is no longer a blocker. It cannot become cut-ready until the
remaining authority input is supplied: a durable split-coordinator archive path. That value must
not be inferred. A live CUT-06 materialization also still requires the final accepted cut tuple and
cold owner-root proofs.

The CUT-04 artifact family now includes the explicit `node-observability-api` local-publication
plugin and platform constraint. The Bitgongjakso external consumer compiles and tests the staged
immutable `TipEventV1`, while the provider-classpath smoke assembles the retained node distribution
plus exactly the optional current `node-ops-forge` provider JAR. `node-app` remains prohibited from
Maven publication. Final cold consumer and producer reruns at the eventual committed package tip
remain required before integration.

The final family table and static publication contract are captured by
[ARTIFACT-BOM-V0 accepted family readiness](2026-07-27-artifact-bom-v0-readiness.md). `accepted`
there is the inventory/configuration status only; this ledger continues to keep the boundary
contract `SOURCE-BLOCKED` until the final producer and cold-consumer tuple is reviewed.

If work pauses, resume from the first non-complete package above. Reproduce `git status`,
`git worktree list`, the three-owner checker, supported-API checker, and dependency graph before
accepting any returned branch.

## Verification record

| Time | Command/evidence | Result |
|---|---|---|
| 2026-07-26 | `make` | repository target inventory printed successfully |
| 2026-07-26 | `git status`, worktree/branch/remote audit | clean starting master; one worktree; one remote |
| 2026-07-26 | `scripts/check-three-owner-extraction-manifests.sh` | provisional PASS; 1,975 conditionals |
| 2026-07-26 | local sibling collision scan | target repository paths absent; existing website protected |
| 2026-07-26 | read-only materialization audit | local targets collision-free; filter-repo 2.47.0 available through Nix; no LFS/submodule/symlink inputs |
| 2026-07-26 | `scripts/test/project-inventory-test.sh` | CUT-01 PASS: deterministic positive plus stale handwritten, add, remove, reclassification, edge-kind, and missing-default-main negatives |
| 2026-07-26 | `scripts/test/check-dependency-direction-test.sh`; `scripts/check-dependency-direction.sh` | PASS: 29 projects, 82 direct production edges, 9 test/integration edges, 7 live exceptions |
| 2026-07-26 | `scripts/generate-project-inventory.sh --check` | PASS: generated report fresh with 11 application distributions and 4 conditional roots |
| 2026-07-26 | `scripts/test/classify-lode-ownership-test.sh`; `scripts/test/resolve-lode-ownership-test.sh` | PASS: deterministic catalog/resolution positives plus stale catalog, mixed subject, and silent shared-contract re-ownership negatives |
| 2026-07-26 | `scripts/architecture/classify-lode-ownership.sh --check`; `scripts/architecture/resolve-lode-ownership.sh --check` | PASS: 1,829 fresh exact assignments; zero lode conditionals |
| 2026-07-26 | `scripts/test/three-owner-extraction-manifests-test.sh`; `scripts/check-three-owner-extraction-manifests.sh` | PASS: all tracked paths classified; 162 remaining conditionals are non-lode |
| 2026-07-26 | ShellCheck, Bash syntax, license, trailer, native-access, Helidon, relay-proxy, NUL, and lode content/link gates | PASS |
| 2026-07-26 | `scripts/test/check-dependency-direction-test.sh`; generated inventory; focused Bean Index backfill/live-follow test | rebased D-04B/LEAN-07 retirement PASS: 30 projects, 88 production edges, 16 test edges, 5 exceptions, 11 applications, 18 unconditional libraries, 2 conditional projects; retired settings/D-10/source/entrypoint/conditional negatives green |
| 2026-07-26 | `scripts/check-three-owner-extraction-manifests.sh` after `03ae4c51a` | provisional PASS; retired trees absent; 29 conditional rows expand to 38 remaining non-lode paths |
| 2026-07-26 | lode ownership fixture/live generation and resolution; `lode-check.sh`; `lode-index.sh --check` | PASS: 1,832 exact paths, zero lode conditionals, 19 shared contracts; links, anchors, ADR numbering, OKF frontmatter, and 70 directory indexes fresh |
| 2026-07-26 | `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.ingest.ImmutableDbBackfillTest :node-app:compileJava :relay-app:check --max-workers=1 --console=plain` | PASS: focused backfill test, retained node compilation, and standalone relay application check |
| 2026-07-26 | unchanged R4 API checker/table audit | EXPECTED RED: fail-fast pinned drift names `module-layers.tsv`; refresh fixture names only the two deleted main-source paths; direct table/tree audit proves exactly 19 absent-consumer rows (15 type, 4 configuration), so no R5 was minted |
| 2026-07-26 | two complete exact-base R5 API refreshes plus byte comparison | PASS: table 1,684 rows, SHA-256 `98023a9f592ba482958b19b86addd19687c63d5acd9727de8298b0cea9ddaddd`; observations 2,470 rows, SHA-256 `3ce181fdb4501319c393f1e20ddee986d2e7a14eeee2244b39e775d171338588`; corrected 10 dual-evidence plus five jdeps-only retirement arithmetic |
| 2026-07-26 | API, graph, inventory, lode, and manifest fixture/live gates at R5 | PASS: 1,559 API types, 143 exact proposed API classes, 161 API edges, 952 remediation rows; graph `31/88/17/2`; 11 applications; 1,836 lode paths with 22 shared contracts; 8,363 tracked paths with 38 provisional conditionals |
| 2026-07-26 | `gradle :sentry-domain:check :sentry-enricher:check :sentry-forktracker:check :sentry-validator:check :ledger-conway:check :node-app:check :relay-app:check --max-workers=1` | PASS: 77 tasks in 1m51s |
| 2026-07-26 | final docs, native-access, dependency, Helidon, relay-proxy, NUL, ShellCheck, Bash syntax, Nix format, license, trailer, and diff gates | PASS; aggregate `make verify-rules` reaches only the repository-wide tech-debt cadence stop at 69/50, and every later policy prerequisite passes when run explicitly |
| 2026-07-26 | license, trailer, native-access, dependency, Helidon, relay-proxy, NUL, ShellCheck, and documentation policy gates | PASS; relay R4's two explicit native-access grants are now represented in the ADR-0008 allow-list |
| 2026-07-26 | aggregate `make verify-rules` | EXPECTED MAINTENANCE RED only: the repository-wide tech-debt ritual is due after crossing its 50-commit threshold; no baseline was advanced without performing that separate ritual |
| 2026-07-26 | CUT-06 `make cut-materializer-check`; direct snapshot/history fixtures | PASS: deterministic repeated trees, tuples, commit maps, ref maps, author/mode/symlink retention, secret scan, unsafe-path/fallback/conditional rejection, and both current history maps; combined map gate cannot mask a first-owner failure |
| 2026-07-26 | CUT-06 current-tip live materializer preflight | EXPECTED BLOCK: all owners fail closed before output because 29 conditional rows remain; Kalxas and zw3rk root templates are also pending CUT-05; no output/evidence or final repository path was created |
| 2026-07-26 | CUT-06 combined architecture gates | PASS: graph `31/88/17/2`; 11 applications; 1,836 exact lode assignments; 8,379 tracked paths with 38 provisional paths; R5 API census unchanged |
| 2026-07-26 | CUT-06 seven-module Gradle gate; all-project `classes --max-workers=1` | PASS: 77 tasks in 1m47s; all project classes in 12s |
| 2026-07-26 | CUT-06 R5 API fixture/live gate | PASS: exact CUT-06 non-census maps and 14 shared rows; R5 remains 1,559 types, 143 bytecode API types, 161 bytecode edges, and 952 remediation rows |
| 2026-07-26 | CUT-04 pre-rebase standalone Kalxas and Bitgongjakso runners | PASS at `b5adfaad89476c1b94edd6cc3e57fe30648182c0`: separate fresh artifact stages, empty Gradle caches, strict checksum verification, fail-closed negative corpus, compile/test/installDist, and deterministic application/native smoke |
| 2026-07-26 | CUT-04 R5/CUT-06 integration at `cf19270930233a8c6fc10295e60b9a2353d6c5d5` | PASS: all-project classes; R5 fixture/live census unchanged at 1,559 types, 143 bytecode API types, 161 bytecode edges, and 952 remediation rows; generated graph/inventory `32/88/17/2`, 11 applications |
| 2026-07-27 | CUT-04 node distribution rebased onto `b81528168` | PASS: trust-boundary fixtures, exact private five-file snapshot, dependency graph/inventory `38/113/18/0` with 13 applications, and zero-conditional three-owner manifests; actual Gradle/producer/native/N2C proofs pending |
| 2026-07-26 | `scripts/test/lean05-observability-perf-split-test.sh`; `:node-ops-perf:tasks --all` | provisional LEAN-05 boundary PASS; exact source sets, task relocation, Make/script entrypoints, node-app-edge negative, and native-access negative pinned |
| 2026-07-26 | `nix develop -c gradle :node-observability-api:test :node-ops-perf:test :benchmark:check --max-workers=1 --console=plain` | PASS: 51 tasks; neutral vocabulary, moved analysis behavior, and retained core/JMH/mempool benchmark compile/tests |
| 2026-07-26 | focused `:node-app:test` for `LiveMetricsTest`, `MetricsServerTest`, `JfrEventsTest`, `BlockLifecycleEventsTest`, and `PerfMeasurementGroundTruthTest`; max workers 1 | PASS: node observability consumers and event recordings use the neutral API |
| 2026-07-26 | dependency fixture/live checker; project-inventory fixture/live checker | PASS: provisional branch graph 33 projects, 90 production edges, 17 test/integration edges, two exceptions, 11 applications, 22 unconditional libraries, one conditional |
| 2026-07-26 | Kalxas/three-owner manifest fixtures and live checker | PASS: 8,366 tracked paths, 36 non-lode conditionals; benchmark core rows resolved to zw3rk and operational performance rows to Bitgongjakso |
| 2026-07-26 | lode classifier/resolver fixtures and live checks; `lode-check.sh`; `lode-index.sh --check` | PASS: 1,835 exact lode paths, zero lode conditionals, 21 shared contracts; links, anchors, ADR numbering, OKF frontmatter, and 70 directory indexes fresh |
| 2026-07-26 | license, trailer, native-access, Helidon, relay-proxy, NUL, and repository-wide ShellCheck policy gates | PASS; offline JFR analyzers need and receive no native-access grant |
| 2026-07-26 | changed-Java `google-java-format --dry-run --set-exit-if-changed`; `git diff --check` | PASS after formatting only the three reported changed files; no repository-wide format |
| 2026-07-26 | supported-API path diff against `ee8ae316b`; `make tech-debt-check` | API table/checker/refresh/tests/reports unchanged by scope; EXPECTED MAINTENANCE RED remains: 67 commits since the last sweep versus threshold 50, with no baseline advanced |
| 2026-07-26 | red `:node-observability-api:test`; red `scripts/test/lean05-forge-pooltool-split-test.sh` | EXPECTED RED: versioned tip API absent; node-app still owned forge-adoption tasks and PoolTool implementation |
| 2026-07-26 | `nix develop -c gradle :node-observability-api:test :node-ops-forge:test :node-app:test --max-workers=1 --console=plain` | PASS: 51 tasks; neutral seam, 20-source/16-test moved closure, retained node behavior, bounded Sentry consumer, and PoolTool provider discovery |
| 2026-07-26 | LEAN-05 forge/PoolTool and observability/performance structural contracts; dependency fixtures | PASS: task/script aliases preserved; moved roots absent from node-app; retained active forge roots present; no reverse node-app edge/import |
| 2026-07-26 | project inventory and provisional manifest checks at `4afe8dd98` | PASS: 34 projects, 93 production edges, 17 test edges, 12 applications; 8,384 tracked paths and 33 conditionals |
| 2026-07-26 | `:node-observability-api:check :node-ops-forge:check :node-app:check :node-ops-forge:installDist :node-ops-forge:run --args=--help`, one worker | PASS: 56 tasks; all checks, distribution assembly, and aggregate CLI help |
| 2026-07-26 | installed distribution, service descriptor, and `:node-ops-forge:tasks --all` | PASS: executable help works, `TipEventSinkProviderV1` descriptor is packaged, and all three legacy forge-adoption task aliases are present |
| 2026-07-26 | dependency/inventory fixtures and live checks; manifest fixtures and live checks; lode fixtures/live/docs/index checks | PASS: current graph remains 34/93/17/2/12; 8,385 tracked paths, 33 conditionals; 1,836 exact lode paths, zero lode conditionals, 70 indexes fresh |
| 2026-07-26 | changed-script ShellCheck/Bash syntax; license, trailer, native-access, Helidon, relay-proxy, NUL, test-pairing, and diff/import/root checks | PASS; test-pairing remains advisory at 1,038 warnings |
| 2026-07-26 | direct repository-wide ShellCheck | PRE-EXISTING BASELINE RED only: two SC2209 warnings in `resolve-lode-ownership.sh` and one SC2034 warning in `preview-pools/reregister-pool.sh`; none is in a changed package script |
| 2026-07-26 | supported-API checker; `make tech-debt-check` | EXPECTED RED only: unchanged earlier `benchmark/build.gradle.kts` D-02B census authority marker; tech-debt ritual due at 72 commits, baseline not advanced |
| 2026-07-26 | `scripts/test/lean05-fork-commons-split-test.sh`; installed `forge-ops` smoke | PASS: exact production/test/resource move, task and Make aliases, local exit/render behavior, six-command help, and fork command usage exits |
| 2026-07-26 | `:bean-commons:check :node-ops-forge:check :node-app:check --max-workers=1` | PASS: 53 tasks in 1m34s; moved behavior and retained node compile/tests green |
| 2026-07-26 | standalone Bitgongjakso clean-cache consumer at `5e2169f07` | PASS: exact owner-local `bean-commons`, 14 pinned staged zw3rk coordinates, compile/test/installDist/application/native smoke; ledger `db6e85f0…` |
| 2026-07-26 | two complete exact-base R7 API refreshes plus byte comparison | PASS: 1,693-row table `82fba148…`; 2,477-row observations `eddb9c2d…`; five removed, five added, and 1,558 retained production keys |
| 2026-07-26 | exact-base R9 cold Bitgongjakso consumer; two complete API refreshes plus byte comparison | PASS at `5272650c8`: version `0.1.0-cut.5272650c8433`; artifact ledger `25d2968b…`; 1,716-row table `2fad69e1…`; 2,511-row observations `e5b76fc2…` |
| 2026-07-26 | R9 API fixtures/live/default and expected-strict gates; graph/inventory; manifest and lode fixtures/live/docs/index | PASS: `1,580/441/532`, 946 remediation rows; strict mode EXPECTED RED at 946; graph `36/96/17/0`, 12 applications; 8,489 manifest paths with 23 conditionals; 1,850 exact lode paths and 70 indexes |
| 2026-07-26 | `:crypto-ffi-sodium:check :consensus:check :node-diffusion:check :node-app:check`, one worker; focused lock-free serve retry; full `:node-app:check` retry | crypto, consensus, and node-diffusion PASS; first 2,017-test node-app run hit one timing assertion in `MempoolTxProviderLockFreeServeTest`; focused retry PASS in 13s and full node-app retry PASS in 1m28s |
| 2026-07-26 | R9 independent-review Leios envelope fix; focused `LeiosVotingKeyTest`; `:consensus:check`; exact post-base API policy fixtures | PASS: bounded strict root-object/schema parsing rejects malformed wrappers, duplicate/unknown/missing/wrong-type fields, trailing content, malformed UTF-8/Unicode, and non-ASCII escape digits; 25 focused tests and full consensus green; no nested parser class added; exact file SHA-256 `40420319…` pinned while byte drift and an extra path remain red |
| 2026-07-26 | two complete exact-base R10 API refreshes plus byte comparison | PASS: 1,713-row table `19c60c50…`; 2,508-row observations `d800ac87…`; 34 removed, 30 added, and 1,546 retained production keys |
| 2026-07-26 | R10 API fixtures/live/default and expected-strict gates | PASS: 1,576 types, 445 distinct symbols, 533 owner/symbol pairs, 175 proposed API symbols, and 939 remediation rows; strict mode EXPECTED RED at 939 |
| 2026-07-27 | two complete exact-base R12 API refreshes plus byte comparison | PASS: 1,665-row table `3184e426…`; 2,406-row observations `f566fcac…`; 187 removed, 131 added, and 1,389 retained production keys with no retained-key reclassification |
| 2026-07-27 | full R12 supported-API fixture, including post-evidence iterative lifecycle | PASS: deterministic exact-root refresh; missing, mixed, and unrelated prior-table bases fail closed |
| 2026-07-27 | R12 default checker and `--require-remediated` | default PASS at exact structural base `c7a7927b1`; strict mode EXPECTED RED at exactly 860 remediation/blocked/overapproximation rows; no D-02B/publication authority |
| 2026-07-27 | lode classifier/resolver and documentation gates | PASS: 1,860 exact assignments, zero lode conditionals, canonical set `ebde5be6…`; links, anchors, ADR numbering, and OKF frontmatter green |
| 2026-07-27 | three-owner `--require-final`; shared-placement checker | manifest PASS: 8,599 tracked paths, zero conditionals, 14 root-template paths; placement PASS as an explicit inventory with only `NOTICE` wording and durable coordinator archive authority blocked |
| 2026-07-27 | owner `NOTICE` grant: `scripts/test/owner-root-templates-test.sh`; `scripts/test/shared-path-placement-test.sh`; both checkers; `nix develop -c shellcheck` on the four changed scripts | PASS: 15 root-template paths per owner, `LEGAL readiness=READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`, `--require-cut-ready` rejects 1 blocker (was 2); new negatives cover dropped upstream attribution, missing owner attribution, absent/diverged/bare-copy NOTICE, and legal-marker regression |
| 2026-07-27 | `scripts/check-three-owner-extraction-manifests.sh` | PRE-EXISTING RED, not from the NOTICE grant: `lode/reports/2026-07-27-p3-ledger-accounting-provider-r12-frontier.md` (added by `be8756523`) is an unclassified tracked path; reproduced on unmodified `master` |
| 2026-07-27 | boundary-contract, dependency-direction, and generated-inventory gates | PASS: contracts `39 SOURCE-READY / 3 SOURCE-BLOCKED / 6 DEPLOY-BLOCKED`; graph `38 projects / 113 main / 18 test / 0 exceptions`; 13 application distributions |
| 2026-07-27 | proof-bound R12 acceptance and runner fixtures | PASS: two independent no-local artifact source trees, exact Gradle 9.4.1/tool/cache binding, immutable C-to-T acceptance replay, 88 exact machine-proof rows (7 artifact, 80 configuration, 1 global closure), pristine 22-project compile before the normal checker, captured-bundle plan binding, and acceptance inode-swap rejection |

## Next safe move

Close the remaining R12 remediation domain before any source cut. The proof-bound bridge can
exclude only 88 exactly enumerated rows from strict failure; type/API rows, adapter artifacts,
`node-app`, native rows, and both distribution rows stay fatal. Integrate native/distribution
evidence only after its separate proof passes independent review. Accept replacements for the
source-blocked boundary contracts and seek D-02B only from regenerated, strict-green evidence.
Separately obtain the owner-specific durable coordinator archive path (owner-specific `NOTICE`
wording was granted 2026-07-27), then pin the final cut tuple and rerun the immutable producer plus
both cold owner consumers.

Do not create or materialize either final repository yet. The transactional runner may be used
only after those authority inputs and exact source/artifact gates are accepted.
