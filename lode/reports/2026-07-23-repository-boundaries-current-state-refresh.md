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
> owns sentry/index/data products. Preparation was subsequently instantiated at
> `1e24d1e5c903b655edc556e50e39206e7f14a6be`; read the
> [scoped execution dossier](2026-07-23-three-owner-split-scope-and-execution.md) and updated execution
> plan before issuing work. The later
> [post-consumer R3 checkpoint](2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
> supersedes this report's measurements, defect list, and next-action advice at merged implementation
> base `a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`.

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

- Current accepted implementation basis:
  `a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`.
- Original post-recovery review basis: `2a62baab511fde52b3e46726b2703bdbd52fbc4d`.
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
| Projects classified by `check-dependency-direction.sh` | 29 / 29 |
| Unclassified projects | 0 |
| Main Java files / lines | 1,238 / 272,189 |
| `src/test` Java files / lines | 1,477 / 293,326 |
| Main Java lines in node-app + bean-index | 152,289 (55.9%) |
| Production Java files at least 1,000 lines | 25 |
| node-app / bean-index / bean-wallet production main classes | 38 / 16 / 4 |
| Makefile | 722 lines, 140 documented targets |
| Tracked shell scripts under `scripts/` | 150 files, 37,775 lines |
| Tracked `lode` Markdown | 642 files, 127,117 lines, 8,119,142 bytes |

The largest mixed-responsibility production classes are now `MultiPeerFollower` (4,706 lines),
`FullNodeMain` (4,044), `BeanIndexMain` (3,538), `RocksDbIndex` (2,364), `Mempool` (2,297),
`LedgerState` (1,966), `ProducerWiring` (1,692), and `NodeFollower` (1,631). This strengthens the lean
composition-root recommendations, but also means structural work in the core lane must wait for a
declared freeze and broad characterization.

## 4. Boundary and dependency findings

### 4.1 What did not change

- The authoritative settings set is still 29 projects.
- The candidate Kalxas path family did not gain or lose a Gradle project.
- `sentry-ingest -> bean-index`, `from-genesis-indexer -> node-app + bean-index`,
  `sentry-validator -> sentry-enricher + sentry-forktracker`, `ledger-conway ->
  network-protocols`, and `node-app -> bean-commons` remain as the seven declared exceptions.
  `from-genesis-indexer -> storage` remains in the bridge closure as a permitted downward edge.
- Cardano Bean still publishes no supported aligned core artifacts/BOM; root version remains
  `0.0.1-SNAPSHOT`.
- `ledger-api` still has no production consumer.
- Wallet remains a retained runtime consumer of bean-index `/matches/{address}` and `/handle/{name}`.

PKG-09 removed the historical `benchmark -> bean-index` edge, and PKG-07C removed the accidental
Kalxas-side `testkit` edges. The exact R3 production-type census now has 1,107 Kalxas consumer rows
across 343 distinct provider symbols and 495 Bitgongjakso rows across 203 symbols. These are
reproducible proposal-census counts, not an accepted API allowlist.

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
| N2C consumers | PKG-13A/B/C landed the shared `NodeToClientSession` facade and migrated wallet and Bean Index | Raw consumer lifecycle duplication is closed; the 58 remediated rows are absent from R3, while D-02B remains unaccepted |
| Sentry | Best-seen ChainSync tip and Leios empty-layer serving landed | PKG-04 fixtures must include tip and Leios serving semantics; cross-language/source contracts remain in Kalxas |
| Fork/adoption | Active N2N fork tools plus passive `/v1/chain` client landed | Keep running-node fork choice in zw3rk; move passive analysis/oracle clients to Bitgongjakso behind the Kalxas contract |
| Core performance | Exact-N Mempool fixtures, 10k–250k scaling evidence, GC/JFR profiling, and a staged scalability fix plan were recovered | Keep the reusable Mempool benchmark harness with zw3rk; its result reinforces the Mempool quiet-window gate rather than authorizing an opportunistic refactor |
| Relay operations | Heartbeat-derived wavefront convergence, all-region Panel B reporting, and ideal-frontier plotting were recovered | Move the heartbeat/wavefront model, scraper, plots, fixtures, and operator tests with the Bitgongjakso relay/monitoring product |
| Tool sprawl | node-app production mains grew 31 -> 38 | LEAN-05 becomes a source-ownership prerequisite: operational mains move to Bitgongjakso while node correctness entrypoints remain zw3rk |
| Architecture controls | PKG-01 derives and classifies all 29 projects; CLAUDE's inventory remains hand-written | PKG-01 is complete; PKG-01B is the next architecture-control package |
| Text integrity | The root NUL was removed and the RELAY-11 guard was extended to build/workflow text | Remove the stale “repair NUL” task; preserve and test the completed guard |

## 6. Updated safe execution order

The plan remains proposed and decision-gated. Do not dispatch the full package list merely because the
historical plan is now on master.

PKG-00/00B, PKG-01, PKG-02, PKG-03/03B, PKG-04, PKG-06/06C, PKG-07/07C, PKG-09, and
PKG-13A/B/C plus their mandatory census/fan-out closures are complete.

1. Run PKG-01B from a fresh literal base.
2. Lease B02-FUZZER-N2C's exact ten R3 rows under B+F and first prove whether the landed facade is
   sufficient.
3. Perform the mandatory supported-API census/fan-out/manifest refresh after B02.
4. Run PKG-11 separately because it also holds F; refresh the census again on production drift.
5. Keep B03-WALLET-LEDGER blocked on LP-DEC, and retain all D-04B/D-06/D-12/owner gates.
6. Before source removal, final PKG-06/06B/06C/07 and compatibility matrices must have zero
   unresolved conditionals and accepted D-01B/D-02B evidence.

## 7. Verification baseline

The three historical documentation failures are fixed. The later consumer/R3 train also corrected a
frontmatter-tooling abort on valid documents with no H1. `make docs`, `make docs-check`, and the full
governance gate are green at the implementation base; package baselines must reproduce that state.

## 8. Recommendation

Continue with the three-owner target and two rehearsed downstream source cuts after common contract
preparation: Kalxas first because its boundary is more module-aligned, then Bitgongjakso after
relay/tools have clean supported seams. Generate the remaining architecture inventory, then work the
exact 1,189-row R3 fan-out rather than historical coarse defect lists. Treat `/v1/chain` as a
Kalxas-to-Bitgongjakso compatibility contract; move `bean-commons` with its passive-tool consumers
unless zw3rk gains a real consumer; keep `ledger-api` under a complete-or-remove decision; and retain
the correctness-lane quiet-window rule.
