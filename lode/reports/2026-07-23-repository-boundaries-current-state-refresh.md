---
type: Report
title: "Repository-boundary split plan — current-state refresh"
date: 2026-07-23
---

# Repository-boundary split plan — current-state refresh

> **Owner boundary update (2026-07-23):** the code measurements and coupling findings below remain
> current, but the former two-repository ownership target is superseded by the
> [three-owner boundary](2026-07-23-three-owner-repository-boundary.md): zw3rk owns the Bean
> node, Bitgongjakso owns wallet/relay/control-plane/integration/node-operations products, and Kalxas
> owns sentry/index/data products. Read the updated execution plan before issuing work.

## 1. Outcome

The code-level Kalxas candidate remains valid, but the end state is now three repositories. zw3rk/IO
Labs retains the correctness core, node runtime, and block-production engine. Bitgongjakso owns the
wallet, relay swarm, control plane, cross-repository integration harnesses, node operations and
monitoring infrastructure, and forge/fork operational analysis. Kalxas owns bean-index, the complete
sentry family, coordinator/API Workers, ClickHouse product contracts, and Kalxas infrastructure. A
source cut is still unsafe until the published-core, ownership, reverse-dependency, repository-local
build, and three-repository compatibility gates in the execution plan are green.

The execution plan did need a material refresh. Since its historical review point, core/runtime work
has added a retained Cardano Bean client of Kalxas `GET /v1/chain`, made `bean-commons` load-bearing,
expanded wallet and node-tool surfaces, and changed correctness-sensitive replay, resume, fork,
Mithril, relay, Mempool, and follow paths. Those changes do not move the candidate source paths, but
they change the contract catalog, decision set, hot-lane stop conditions, compatibility matrix, and
several package test/allowlist assumptions.

## 2. Review basis and method

- Accepted post-recovery local-master basis: `2a62baab511fde52b3e46726b2703bdbd52fbc4d`.
- Historical execution-plan basis: `5125dc37b1b1904009671eeb511501b117078354`.
- Delta: 251 commits, 400 files, +66,900/-1,894 lines.
- Scope: tracked source/build/workflow/config/docs state only. No live service, remote repository,
  artifact publication, deployment, credential, or infrastructure action was used.
- Primary evidence: `settings.gradle.kts`, every project build file, direct production imports,
  dependency-direction enforcement, CI/release/package roots, application mains, recent path history,
  the affected node/index/sentry/wallet implementations and plans, the recovered exact-N Mempool
  profile, and the pre-split worktree audit.

Reproducible commands used for the refresh include:

    git diff --shortstat 5125dc37b1b1904009671eeb511501b117078354..2a62baab5
    git rev-list --count 5125dc37b1b1904009671eeb511501b117078354..2a62baab5
    rg --files -g 'build.gradle.kts' -g '!**/build/**'
    rg -n 'project\("|project\(' --glob 'build.gradle.kts' --glob '!**/build/**'
    rg -n '^import com\.zw3rk\.bean\.' <candidate Kalxas main-source roots>
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

## 3. Current measured state

| Measure | 2026-07-23 master basis |
|---|---:|
| Gradle subprojects | 29 |
| Projects classified by `check-dependency-direction.sh` | 19 |
| Unclassified projects | 10: `from-genesis-indexer` plus all nine sentry projects |
| Main Java files / lines | 1,238 / 271,758 |
| `src/test` Java files / lines | 1,466 / 289,177 |
| Main Java lines in node-app + bean-index | 151,983 (55.9%) |
| Production Java files at least 1,000 lines | 25 |
| node-app / bean-index production main classes | 38 / 15 |
| Makefile | 722 lines, 140 documented targets |
| Shell scripts under `scripts/` | 143 files, 33,521 lines |
| `lode/` / `presentation_expose/` working-tree size | 50,072 KiB / 4,176 KiB |

The largest mixed-responsibility production classes are now `MultiPeerFollower` (4,706 lines),
`FullNodeMain` (4,044), `BeanIndexMain` (3,538), `RocksDbIndex` (2,367), `Mempool` (2,297),
`LedgerState` (1,966), `ProducerWiring` (1,692), and `NodeFollower` (1,631). This strengthens the lean
composition-root recommendations, but also means structural work in the core lane must wait for a
declared freeze and broad characterization.

## 4. Boundary and dependency findings

### 4.1 What did not change

- The authoritative settings set is still 29 projects.
- The candidate Kalxas path family did not gain or lose a Gradle project.
- `sentry-ingest -> bean-index`, `from-genesis-indexer -> node-app + bean-index + storage`,
  `benchmark -> bean-index`, `sentry-validator -> sentry-enricher + sentry-forktracker`, and
  `ledger-conway -> network-protocols` remain.
- Cardano Bean still publishes no supported aligned core artifacts/BOM; root version remains
  `0.0.1-SNAPSHOT`.
- `bean-index`, `sentry-protocol`, and conditional `from-genesis-indexer` still declare retained
  `testkit` test dependencies requiring proof/removal or an explicit fixture decision.
- `ledger-api` still has no production consumer.
- Wallet remains a retained runtime consumer of bean-index `/matches/{address}` and `/handle/{name}`.

The current Kalxas JVM production surface imports 142 distinct retained core types: 69 ledger, 56
network, 10 storage, 3 consensus, 2 crypto, and 2 CBOR; bean-index alone imports 120. These are
reproducible current counts, not an API allowlist.

### 4.2 New retained core-to-Kalxas runtime contract

`node-app` now contains `SentryChainClient`, `ChainDag`, `NetworkForkMain`'s passive `diverge` path,
and `SentryAdoptionOracle`. The client calls
`https://sentry-api.kalxas.com/v1/chain?network=<net>&minutes=<1..360>` and parses the public Worker
response using `bean-commons` `BoundedJson`. These paths are diagnostics/adoption evidence, not the
producer's consensus source; the N2N oracle has since become the forge-report primary with external
indexers as fallback, while the sentry oracle stays shadow/fail-soft.

This is nevertheless a real runtime dependency. The three-owner direction resolves its broad
placement: the passive client, DAG, divergence, and adoption-analysis tools move to Bitgongjakso;
Kalxas retains the provider, while zw3rk retains active fork choice and adoption correctness used by the
running node. The provider/consumer fixture and mixed-version cells remain a hard source-cut gate,
unlike unrelated public API routes whose hardening may remain deployment-readiness work.

### 4.3 `bean-commons` is no longer a placeholder

`node-app -> bean-commons` is the only new direct project edge in the reviewed delta.
`SentryChainClient` uses `BoundedJson` at an untrusted HTTP boundary. `bean-commons` therefore has a
real production consumer today and must not be deleted before that closure moves. Under the three-owner
target both current production consumers are Bitgongjakso-bound passive fork tooling, so the default
disposition is to move the small pure-JDK utility module with Bitgongjakso unless a fresh census finds a
real zw3rk node consumer. It does not become an exported Kalxas or zw3rk API by accident.

### 4.4 Recent coupling evidence

Six commits in the reviewed delta touched candidate Kalxas code; three also touched retained core:

- Leios empty-layer serving tests and wiring changed relay/forge and sentry together;
- Dijkstra non-segregated body-hash verification changed node, index, and sentry together;
- sentry best-seen-tip serving changed the passive observation boundary;
- bean-index independently fixed monitor-wait carrier pinning.

This is direct recent evidence for a released compatibility relationship rather than a directory-only
move. It does not argue for keeping all source together indefinitely; it argues for making the
cross-repository wire/runtime matrix executable before removing monorepo atomicity.

## 5. Current-state changes that affect execution

| Area | Current development | Split-plan consequence |
|---|---|---|
| Core hot lane | 177 reviewed-delta commits touched retained core; fast restart, volatile-window resume, turbo residue, ledger checkpoints, Mithril signer, deep reanchor, fork veto, follow watchdogs, Mempool and egress changed | PKG-10, PKG-13A, PKG-14, LEAN-01, and LEAN-04 remain blocked until an explicit quiet window and fresh base |
| Mainnet/producer | Bean is now the ZW3RK mainnet block producer; deployment and recovery paths expanded | Producer/relay/ops remain Cardano Bean; no structural split work may piggyback on operator fixes |
| Wallet | Balance, rewards, exact auto-fee, and sustained-load `flood` modes landed | Wallet and `flood` move to Bitgongjakso; its exact release/security ownership remains a hard cut gate |
| Sentry | Best-seen ChainSync tip and Leios empty-layer serving landed | PKG-04 fixtures must include tip and Leios serving semantics; cross-language/source contracts remain in Kalxas |
| Fork/adoption | Active N2N fork tools plus passive `/v1/chain` client landed | Keep running-node fork choice in zw3rk; move passive analysis/oracle clients to Bitgongjakso behind the Kalxas contract |
| Core performance | Exact-N Mempool fixtures, 10k–250k scaling evidence, GC/JFR profiling, and a staged scalability fix plan were recovered | Keep the reusable Mempool benchmark harness with zw3rk; its result reinforces the Mempool quiet-window gate rather than authorizing an opportunistic refactor |
| Relay operations | Heartbeat-derived wavefront convergence, all-region Panel B reporting, and ideal-frontier plotting were recovered | Move the heartbeat/wavefront model, scraper, plots, fixtures, and operator tests with the Bitgongjakso relay/monitoring product |
| Tool sprawl | node-app production mains grew 31 -> 38 | LEAN-05 becomes a source-ownership prerequisite: operational mains move to Bitgongjakso while node correctness entrypoints remain zw3rk |
| Architecture controls | `bean-commons` was added to the rank table, but 10 projects remain invisible; CLAUDE still lists 14 as current | PKG-01/01B remain the first architecture-control work; no success claim may say all 29 are checked |
| Text integrity | The root NUL was removed and the RELAY-11 guard was extended to build/workflow text | Remove the stale “repair NUL” task; preserve and test the completed guard |

## 6. Updated safe execution order

The plan remains proposed and decision-gated. Do not dispatch the full package list merely because the
historical plan is now on master.

1. Appoint the coordinator, create the lease/decision ledger, and record a fresh literal `BASE_SHA`.
2. Run PKG-00B at that base; the measurements above are audit evidence, not a substitute for the
   execution-time dossier.
3. Accept D-10 before PKG-01 and D-08 before compatibility characterization; record D-09/D-11 as
   directionally resolved by the three-owner boundary and name the remaining release/security owners.
4. The first bounded train remains PKG-01, PKG-03, and PKG-04 when their decisions and lanes are
   available. PKG-03B (`/v1/chain`) follows in a free slot; PKG-02 may run beside it if root/API lanes
   do not conflict.
5. Do not issue correctness-lane structural packages from the old base. Recompute their closure after
   the live replay/resume/follow/Mempool lane is declared quiet.
6. Before source removal, final PKG-06/06B/07 and compatibility matrices must include the D-11
   disposition and exact `/v1/chain` provider/consumer contract if retained.

## 7. Verification baseline

The current documentation gate still has exactly the historical unrelated baseline failures:

- missing `lode/handoff/2026-07-15-remediation-implementation-handoff.md`;
- missing `lode/reports/2026-07-15-code-security-review.md`;
- missing OKF frontmatter in `lode/research/consensus/follow-stall-all-peers-wedge.md`.

The refresh must not hide or reclassify these failures. `bash scripts/lode-index.sh --check` is the
required green generated-index predicate; the full docs gate remains explicitly baseline-red until a
separate repair package lands.

## 8. Recommendation

Adopt the three-owner target and use two rehearsed downstream source cuts after a common contract-
preparation wave: Kalxas first because its boundary is more module-aligned, then Bitgongjakso after
relay/tools have clean supported seams. Start with truthful architecture controls and characterization,
not a structural core refactor. Treat `/v1/chain` as a Kalxas-to-Bitgongjakso compatibility contract;
move `bean-commons` with its passive-tool consumers unless zw3rk gains a real consumer; keep
`ledger-api` under a complete-or-remove decision; and freeze core structural work until the current
correctness and operator lane is genuinely quiet.
