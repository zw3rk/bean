---
type: Plan
title: "Repository boundaries and lean architecture — multi-agent execution plan"
date: 2026-07-23
status: in_progress
---

# Repository boundaries and lean architecture — multi-agent execution plan

## 0. Purpose and authority

This document turns the
[repository-boundary review](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
into work that can be handed to multiple Codex Spark agents without requiring them to infer scope,
ownership, order, or acceptance criteria.

The governing target is the later
[three-owner boundary](../reports/2026-07-23-three-owner-repository-boundary.md): zw3rk owns the
Bean node, Bitgongjakso owns node operations/wallet/relay/control-plane/integration products, and
Kalxas owns observation/index/data products.

The execution program was instantiated on 2026-07-23 at
`1e24d1e5c903b655edc556e50e39206e7f14a6be`. Read
[ADR-0040](../decisions/0040-three-owner-repository-boundary.md), the
[scoped execution dossier](../reports/2026-07-23-three-owner-split-scope-and-execution.md), and the
[canonical coordination ledger](../handoff/2026-07-23-repository-boundary-coordination.md) for the
accepted preparation decisions, exact current package state, and lane leases. This document remains
the package-card and acceptance authority.

This is an implementation plan, not permission to perform either downstream source cut, publish
artifacts, create a remote repository, deploy services, rotate credentials, or modify live
infrastructure. Those actions require an explicit owner decision at the gates named below.

The original plan was reconciled against local master
`5125dc37b1b1904009671eeb511501b117078354` on 2026-07-18. It was re-audited on 2026-07-23 at accepted
local master `f1c8a654ed6c90f700f51cbd8fd29efe382b7ec7`, then checked again after recovered profiling and
relay work at `2a62baab511fde52b3e46726b2703bdbd52fbc4d`; the evidence and changed conclusions are recorded in
the [current-state refresh](../reports/2026-07-23-repository-boundaries-current-state-refresh.md).
Three owner-specific read-only inventories rechecked the physical boundary at the instantiated base
`1e24d1e5c903b655edc556e50e39206e7f14a6be`; their reconciled measurements and dispositions are in
the scoped execution dossier. The
[post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
records the later merged implementation base
`a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`, current counts, completed packages, and exact next
frontier.
Before starting a package, the coordinator must replace `BASE_SHA` in the assignment with the
then-current accepted local-master SHA. None of these historical SHAs is an execution default, and an
agent must never silently substitute a different base.

### 0.1 Intended end state

- zw3rk retains only the Bean node product: protocol/ledger/consensus/storage/crypto, the node
  runtime and production block-forging engine, and source-owned correctness/conformance tests.
- Bitgongjakso owns `bean-wallet`, the relay swarm, operational control plane, node/producer setup and
  supervision, forge monitoring/adoption reporting, fork analysis/utilities, cross-repository
  integration tests, and node operations infrastructure.
- Kalxas owns bean-index, `from-genesis-indexer`, all nine sentry modules, coordinator/public API
  Workers, ClickHouse and analytics contracts, Kalxas deployment definitions, and product docs.
- zw3rk publishes a deliberately supported, version-aligned Bean Java boundary consumed independently
  by Bitgongjakso and Kalxas. zw3rk never requires either downstream source checkout to build or ship.
- Kalxas has no Bitgongjakso source dependency. Bitgongjakso consumes versioned Kalxas HTTP/wire
  contracts for wallet and fork-analysis functions and owns the three-repository end-to-end matrix.
- Repository-local component tests remain with their source owners; integration ownership does not
  move zw3rk/Kalxas unit, property, conformance, or release gates into Bitgongjakso.
- Kalxas and Bitgongjakso source ownership move in separate rehearsed cuts after common contract
  preparation. Deployment authority moves separately and gradually.

### 0.2 What current master changed

The 2026-07-23 refresh covers 243 commits after the original execution-plan basis (367 files,
+63,338/-1,811). The proposed Kalxas project/path family and the principal reverse project edges are
unchanged. The later owner direction changes the end state from two repositories to three and resolves
the broad placement of wallet, relay, operations, integration, and fork tooling:

- `node-app` now depends on `bean-commons`; both current production uses are in the passive fork-oracle
  closure, so the default is to move `bean-commons` with Bitgongjakso unless a fresh census finds an
  zw3rk node consumer;
- Kalxas `GET /v1/chain`, the passive DAG/divergence client, and adoption analysis become a hard
  Kalxas-provider/Bitgongjakso-consumer contract under the directionally resolved D-11;
- core follow/replay/resume/Mithril/fork/Mempool/relay paths are substantially hotter than at the old
  base, so every B-lane structural package requires a new closure and explicit quiet-window decision;
- wallet gained balance, rewards, exact auto-fee, and sustained-load flood modes, while node-app grew
  from 31 to 38 production mains. Wallet moves as a Bitgongjakso product, while node-app must be split
  by responsibility before its relay and operational tools can move;
- the recovered exact-N Mempool/JFR profiling harness is an zw3rk core-performance asset, while the
  recovered heartbeat-wavefront scraper/model/plots/tests are Bitgongjakso relay-monitoring assets.
  Their ownership is explicit and does not add a fourth boundary.

Other accepted conclusions remain: the candidate broad Kalxas boundary stays intact; immutable core
publication and cross-repository compatibility are hard gates; and no source move, remote creation,
publication, or deployment is authorized by this plan. Relay remaining inside zw3rk is no longer an
accepted end state.

### 0.3 Current readiness verdict

This document governs preparation, but it is not a queue to dispatch blindly. ADR-0040 accepts D-01A,
D-02A, D-03's ownership direction, D-04A, D-05, D-08's required local-preparation matrix, and D-10.
D-09 and D-11 retain their accepted directions. D-01B, D-02B, D-04B, D-06, D-07, and D-12 remain
blocked on later evidence or named owners.

PKG-00/00B, PKG-01, PKG-02, PKG-03/03B, PKG-04, PKG-06/06C, PKG-07/07C,
PKG-09, and PKG-13A/B/C plus the mandatory R1/R2/R3 supported-API refreshes are merged. The
dependency checker now covers all 29 projects; PKG-09 removed `benchmark -> bean-index`; PKG-07C
removed the accidental retained `testkit` edges; and wallet/index now use
`NodeToClientSession`. PKG-01B remains the architecture-control frontier because the human-facing
module/application inventory is not yet generated from the checked graph.

The exact R3 proposal has 1,706 rows, 1,602 production type rows, and 1,189 non-`PROPOSED` rows
assigned once across 84 cards. Start with PKG-01B, then B02-FUZZER-N2C's exact ten rows and the
mandatory census/fan-out/manifest refresh. PKG-11 is serial with B02 because both require F.
B03-WALLET-LEDGER remains blocked on LP-DEC. Do not issue PKG-10B, PKG-14, LEAN-01 implementation
stages, LEAN-04, publication, or cut packages until their evidence, decisions, and quiet windows
exist.

## 1. Decision boundary: what agents may not decide

The named owner or architecture lead must record each decision in the boundary ADR before dependent
packages start. Spark agents may inventory facts, write characterization tests, and present bounded
options. They must stop when a choice below is required; they must not encode a decision by moving a
file, publishing a package, or changing a default.

| Decision ID | Non-delegable decision | Required before | Evidence the owner must record |
|---|---|---|---|
| D-01A | Three-owner path rules, path categories, conditional-path dispositions, and classification policy | PKG-06/PKG-06C | Reviewed rules; separate zw3rk-retained, Bitgongjakso-moved, and Kalxas-moved sets; explicit `node-app`, root-tooling, `from-genesis-indexer`, benchmark, test, and documentation policies |
| D-01B | Accept the final Kalxas and Bitgongjakso extraction tuples after the corresponding workflow rehearsal and final manifest/catalog rerun | each PKG-20/actual cut | For each cut: literal source `BASE_SHA`, manifest hash, resolved-path-set hash, root-template hash, contract-catalog hash, zero unresolved conditionals, approver |
| D-02A | Supported core policy: lockstep documented-unstable API or smaller stable SPI | PKG-07 | Version/support and compatibility policy; PKG-07 produces, but does not approve, the exact allowlist |
| D-02B | Accept the exact supported core package/type allowlist and dependency budget produced by PKG-07 | PKG-16 | Reviewed inventory, approved/prohibited types, budget, exceptions, approver |
| D-03 | Ownership of BeanIndex transaction submission and RocksDB checkpoint admin | API/security packages and cut | Read-only exception decision, bind/auth model, threat owner |
| D-04A | Preliminary disposition: Leios profile destination and permitted from-genesis design options | PKG-09, PKG-10A | Profile owner/destination; allowed bridge options and accountable design owner |
| D-04B | Accept the from-genesis bridge design after PKG-10A characterization | PKG-10B, final manifest | Chosen design, exact closure/seam, lifecycle/rollback owner, acceptance evidence |
| D-05 | Java sentry coordinator: supported release application or reference-only tool | PKG-05, PKG-18 | Inclusion/exclusion in Make, Nix, tarball, image, support policy |
| D-06 | Artifact repository, coordinates, signing/checksum/SBOM owner, retention | PKG-16 and PKG-16B onward | Repository URL/class, keyless/key owner, provenance and retention policy |
| D-07 | Kalxas repository owner, release duty, escalation path, and remote name | remote creation/cut | Account/team ownership, CODEOWNERS, on-call/release responsibility |
| D-08 | Supported OS/architecture matrix, compatibility baseline, and window | PKG-03, PKG-04, PKG-16 through cut | Exact runners/architectures; exact `BASE_COMPAT_SHA`/locally built immutable coordinates and fixtures, or an explicit first-release bootstrap rule; retention-derived window |
| D-09 | Wallet product placement | Bitgongjakso manifest and cut | **Direction accepted 2026-07-23:** wallet and `flood` move to Bitgongjakso; D-12 must still name release/update/security owners and remote |
| D-10 | Approved `config/architecture/module-layers.tsv` and documented exceptional edges | PKG-01 green acceptance and every new-module package | All 29 baseline projects plus each approved future module classified by an architecture lead; each exception has owner/reason/removal package |
| D-11 | Ownership of passive `/v1/chain`, DAG, divergence, and adoption-analysis tooling | PKG-03B, final manifests/catalog, relevant cuts | **Direction accepted 2026-07-23:** provider stays Kalxas; passive clients/analysis move to Bitgongjakso; active running-node fork choice/adoption correctness stays zw3rk; package must record exact closure |
| D-12 | Bitgongjakso repository, wallet/relay/ops release and security duty, integration-control-plane owner, escalation path, and remote name | Bitgongjakso remote creation/cut | Account/team ownership, CODEOWNERS, on-call/release/security responsibility, protected checks, remote name, artifact and deployment boundaries |

PKG-00 is a rolling decision ledger: D-01B and D-02B deliberately cannot be accepted until later
packages produce their evidence. If an assignment reaches a required decision without a recorded
answer, its correct result is a clean branch containing only evidence and a returned response marked
**decision required**.

## 2. Roles and capacity

Use at most four simultaneous agents for this program: one coordinator/integrator and at most three
implementation agents. Reducing the number is safe; exceeding it increases merge and evidence risk.

| Role | Authority | Prohibited |
|---|---|---|
| Owner | Accepts D-01A/B, D-02A/B, D-03..D-08, D-10, and D-12; records the exact D-09/D-11 closures; authorizes remote publication/source cuts/deploy cuts | Delegating irreversible decisions to an implementation agent |
| Coordinator/integrator | Assigns bases and leases, resolves DAG readiness, reviews evidence, performs ff-only merges, refreshes shared docs | Concurrent implementation in a path leased to an agent; live deploy without owner authorization |
| Architecture lead | Handles cross-module API/publication/history packages marked LEAD | Treating a structural design choice as a mechanical Spark task |
| Spark agent | Implements exactly one bounded SPARK package with an allowlist and executable acceptance tests | Editing outside allowlist; deciding ownership/API policy; publishing/deploying; opportunistic cleanup |
| Reviewer | Reproduces package evidence and checks negative tests/contract scope | Adding unrelated fixes during review |

The coordinator is the only actor allowed to update assembled architecture summaries, shared lode
indices, CLAUDE module inventory, the canonical coordination ledger, or master. Package agents return
section 12 as their response; they write a repository handoff only when their package explicitly names
one unique allowlisted path.

Before issuing any package, the coordinator creates
`lode/handoff/YYYY-MM-DD-repository-boundary-coordination.md` and records it as the one canonical lease
ledger, using the CLAUDE handoff format and OKF frontmatter `type: Report`. It must have one row per
package with: package ID; state; branch; worktree; base SHA; exact write
paths; all lanes; agent; start time; satisfied decision/dependency IDs; returned tip; review result;
merge SHA; and lease-release time. Allowed states are `BLOCKED`, `READY`, `LEASED`, `RETURNED`,
`REVIEWED`, `MERGED`, and `REJECTED`. Issuing a prompt and changing `READY` to `LEASED` are one
coordinator action; no agent starts from an unrecorded lease.

### 2.1 Platform-matrix evidence

D-08 names one supported runner/architecture for every required cell. A single implementation agent
must not claim platforms it did not execute. For PKG-16, PKG-16B, PKG-17A/B, PKG-18, and PKG-19, the
coordinator dispatches the same immutable tip/artifact coordinates and exact read-only verification
commands to platform-specific agents or owner-controlled runners, then records each result and an
aggregate decision in the ledger. A package remains `RETURNED/BLOCKED` until every required cell is
green. Any CI push/remote runner invocation needs narrow owner authorization, has no deploy permission,
and must test the same SHA with isolated clean caches.

## 3. Mandatory instructions copied into every agent prompt

The coordinator must paste this entire section into every assignment, followed by one package card.
Do not shorten it to “follow the plan.”

1. Your immutable starting point is `BASE_SHA`. In the original repository, perform only read-only
   validation: `git cat-file -e BASE_SHA^{commit}` and record the coordinator-supplied current-master
   SHA separately. Do not run builds and do not edit the integration tree.
2. Create exactly one isolated worktree and branch using the coordinator-supplied literal values:

       git worktree add WORKTREE_PATH -b BRANCH_NAME BASE_SHA

   The coordinator must supply a unique path and branch; do not replace placeholders yourself. Never
   edit `master` or use an automatically managed `.claude/worktrees` directory. If either name already
   exists, stop and report it; do not delete or reuse it.
3. Enter `WORKTREE_PATH`; assert `git rev-parse HEAD` equals `BASE_SHA` and
   `git status --short` is empty. Then run `make`, read `CLAUDE.md` completely, read `AGENTS.md`, and
   read the package's listed read-first files in that worktree. Record the assertions and preflight.
4. Modify only the package allowlist. Read-only inspection outside it is allowed. If implementation
   requires any write outside the allowlist, stop, name the exact path and reason, and request a scope
   transfer. Do not perform opportunistic formatting, renaming, dependency upgrades, or cleanup.
5. Do not push, tag, publish, release, deploy, rotate/read live secrets, touch live services, create the
   external repository, delete source, or modify external infrastructure. Only explicitly named local
   disposable Maven repositories and disposable extraction directories are allowed. The coordinator
   replaces this prohibition with a narrowly scoped endpoint/action authorization only for an
   OWNER-authorized card such as PKG-16B, PKG-21, or a DEP package; never for a Spark package.
6. Use test-driven changes for behavior: first demonstrate a relevant failing test or checker, record
   the exact command and failure, then implement and record the passing command. Include both positive
   and negative cases. Characterization packages must preserve current behavior; if environments or
   implementations disagree, leave a focused failing characterization and stop instead of choosing a
   winner.
7. Make small, single-purpose commits using the repository's commit style. Do not add trailers. Do not
   combine generated evidence, production behavior, and unrelated documentation in one commit.
8. Before handoff, fetch no remote state unless the coordinator expressly requests it. Compare with
   the coordinator-supplied current master. Rebase only if the coordinator asks and the leased paths
   are unchanged. Any semantic conflict, changed leased path, or changed baseline behavior is a stop
   condition. After an authorized rebase, rerun every acceptance command.
9. Return all evidence required by section 12: base and tip SHAs, commits, exact changed paths, diff
   stat, requirement-to-evidence mapping, exact commands and results, the red/green pair, dependency/
   API/artifact evidence, gaps/decisions, and final clean status. Never say a test passed unless the
   exact command and output were observed. Never omit a test by saying only “not run”; explain why and
   whether that blocks acceptance.

## 4. Exclusive ownership lanes

Every path-writing package must hold all lanes covering its exact write allowlist. Multi-lane leases are
permitted only when a card explicitly requires them; every other writer in every affected lane stops.
The coordination ledger's exact-path allowlist is authoritative. A lane name never grants permission
to edit an unlisted path.

| Lane | Exclusive paths | Concurrency rule |
|---|---|---|
| A — root control plane | `settings.gradle.kts`, root `build.gradle.kts`, `buildSrc/**`, `gradle.properties`, root `Makefile`, `flake.nix`, `flake.lock`, `.github/**` | One writer at a time. Workflow-only PKG-02 still owns the whole `.github` write lease. |
| B — correctness/core hot lane | `node-app/**`, `network-protocols/**`, ledger/consensus/storage modules | One writer. Frozen for structural packages while replay/resume/checkpoint/Mithril/fork/follow/Mempool/relay/Leios work is active. Moving an operational class out of `node-app` still requires this lane plus F. Tests-only characterization requires an exact non-overlap check. |
| C — index structural lane | `bean-index/**`, `from-genesis-indexer/**`, index-specific benchmark/Leios profile, new index modules, and sentry-ingest DEX adapters/build files | Exactly one structural writer; tests-only characterization may run only when no structural writer is active. |
| D — sentry contract lane | all sentry module wire/domain/transport/spool paths, including sentry-ingest compatibility paths, coordinator contract fixtures, and `cloud/sentry-fly/**` | One writer whenever a wire/domain/deployment contract or shared fixture is touched. A sentry-ingest path ambiguous between C and D requires both leases. |
| E — public data/API lane | ClickHouse migrations/schema, API Worker, API contract scripts/fixtures, including `/v1/chain` provider fixtures | May run beside lane D only if neither assignment changes a shared fixture/script/schema. |
| F — Bitgongjakso operational lane | `bean-wallet/**`, `cloud/relay-fly/**`, `ops/darwin-2/**`, Bitgongjakso-bound relay/fork/forge/tool/integration paths, and future Bitgongjakso root templates | One writer. A source carve-out from `node-app` also holds B; a root/script change also holds A/H. Wallet HTTP characterization may run beside unrelated paths. |
| G — docs/index lane | `lode/**`, generated lode indexes, shared architecture docs | Package docs use unique filenames; coordinator alone refreshes indexes and consolidated reports. |
| H — architecture/tooling scripts | `scripts/**`, `config/architecture/**`, and `architecture-tests/**` | One writer. A package also editing Make/CI/flake holds A+H. Product deploy scripts additionally require their product lane. |

Lease acquisition is explicit: the coordinator records package ID, branch, base SHA, paths, and start
time in the active coordination handoff. A lease ends only after merge/rejection and clean worktree
verification. An idle agent does not release a lease automatically.

## 5. Merge DAG and stage gates

### 5.1 Required dependency order

D-01A/B, D-02A/B, D-03..D-08, D-10, and D-12 do not all need answers on day one; D-09/D-11 have
accepted directions but still require exact closure evidence. Each dependent edge below is
absolute:

1. D-10 gates PKG-01. D-08 gates PKG-03 and PKG-04. Once those inputs are accepted, the three packages
   may start in parallel as the three implementation agents. The accepted direction of D-11 gates
   PKG-03B's exact Bitgongjakso/Kalxas closure; run it in the next free implementation slot. PKG-02
   Worker CI may share that row only when its A/E paths and PKG-03B's tests/fixtures are disjoint.
2. Owner acceptance of D-01A precedes PKG-06 and PKG-06C. PKG-06 generates/tests the Kalxas manifest;
   PKG-06C does the same for Bitgongjakso and proves the zw3rk complement. Early outputs are
   provisional. After path-writing work and each repository's PKG-19B equivalent, rerun PKG-06/06B/
   06C and accept that cut's D-01B hash tuple before its PKG-20/PKG-21 action.
3. Characterization precedes compatibility implementation: PKG-03 -> PKG-11, PKG-03B -> the accepted
   D-11 disposition and `/v1/chain` compatibility policy, and PKG-04 -> PKG-12.
4. PKG-08A precedes PKG-08B, which precedes broad index structural work. PKG-09 and the accepted
   PKG-10A/10B outcome remove/assign reverse consumers before final extraction.
5. D-02A precedes PKG-07 API census. Re-run PKG-07's checker after accepted PKG-13A/B/C, PKG-14, or other API-
   affecting boundary repairs. D-02B is the owner's acceptance of that final exact allowlist and
   precedes PKG-16 artifact metadata/publication/BOM.
6. PKG-16 local publication precedes PKG-17A local external-consumer proof; PKG-17A precedes owner-
   authorized PKG-16B durable publication; PKG-16B precedes PKG-16C/16D coordinate conversion, and
   both conversions precede PKG-17B durable-coordinate verification.
7. Provisional PKG-06/06B/06C, PKG-07C, PKG-09, the accepted PKG-10A/10B/10C outcome, PKG-16C/16D,
   accepted LEAN-01/LEAN-05 separation, and PKG-17B precede PKG-18 disposable dry trees.
8. PKG-18 first creates disposable zw3rk+Kalxas trees; its Bitgongjakso extension creates the third
   disposable tree after relay/tools separation. Both are inputs to PKG-19 cross-repository simulation.
9. PKG-19 precedes three-repository PKG-19B workflow definitions. Each downstream repository then gets
   its own PKG-20 filtered-history rehearsal and literal D-01B tuple.
10. Only an owner-authorized PKG-21K or PKG-21B may perform a real source cut. Rehearse/cut Kalxas
    first; cut Bitgongjakso only after its node-app/root-tooling closure is clean. Deployment begins later.

The apparent circularity between dry extracted trees and cross-repository CI is resolved deliberately:
PKG-18 creates disposable unfiltered or provisionally filtered trees first; PKG-19 proves the
three-repository matrix; the two PKG-20 rehearsals then prove final history-preserving filters against
the now-proven build/CI boundary.

### 5.2 Source-cut gate versus deployment-authority gate

Do not conflate these gates.

**A source cut must stop** if any of the following is false:

- the relevant D-01B accepted source/manifest/resolved-set/root-template/catalog hash tuple, zero
  unresolved conditionals, and repository owner assignment;
- no dependency on retained source checkout in any moved-project compile, runtime, test, annotation-
  processor, service-loader, native, or distribution configuration;
- explicit supported core package/type allowlist and immutable aligned artifacts durably retrievable
  from the D-06 repository with non-overwrite, verification, provenance, and retention;
- external consumer compiles, packages, resolves native/runtime dependencies, and launch-smokes without
  sibling checkout or composite substitution;
- wallet matches/handle and Kalxas `/v1/chain` provider/Bitgongjakso consumer old/new compatibility
  cells pass offline; active zw3rk node correctness has no Kalxas runtime dependency;
- durable workflow definitions exist in all three future trees, and each PKG-21 must run the protected
  new-repository checks green before removing its old source;
- all three trees build repository-locally, the applicable dry extraction is complete/clean, and the
  source cut itself has no deployment side effect;
- after both cuts, the zw3rk tree contains no wallet, relay-swarm, passive fork-analysis, Kalxas product,
  node-operations infrastructure, or cross-repository control-plane source.

**A deployment-authority transfer must stop** if its component lacks any applicable item below:

- sentry unknown/mixed-version/spool/R2 compatibility;
- ordered ClickHouse schema compatibility and rollback/backfill policy;
- executable REST/stream/MCP/wallet route contract;
- coherent sentry application list and one release identity across tar/Nix/image/Fly;
- credential owner, artifact provenance, rollback procedure, observation window, and live operator.

R1.8-R1.10 and R1.13 from the review are deployment-readiness gates. They are important independent
work, but do not turn a source-only ownership cut into an indefinite internal rewrite. R1.12 cross-repository
compatibility is a hard source-cut gate.

## 6. Wave 0 — decisions and baseline capture

### PKG-00 — boundary ADR and owner decisions

- **Class:** OWNER/LEAD; never assign final acceptance to Spark.
- **Lane:** G+H; read-only inspection everywhere.
- **Depends on:** current report and this plan.
- **Write allowlist:** `lode/decisions/0040-three-owner-repository-boundary.md` and
  `lode/handoff/YYYY-MM-DD-three-owner-boundary-decisions.md`, plus
  `config/architecture/module-layers.tsv` for D-10. The coordinator alone updates this plan/status
  indexes.
- **Instructions:** enumerate zw3rk-retained, Bitgongjakso-moved, Kalxas-moved, generated/replaced, and
  conditional sets; answer every decision whose
  evidence exists now; record D-01B/D-02B and other future decisions as `BLOCKED` with their producing
  package rather than guessing them;
  name accountable people/teams rather than roles such as “platform”; state the stable-SPI versus
  lockstep policy; decide the Java coordinator, submit/checkpoint-admin, from-genesis, and Leios
  ownership; record D-09 and D-11's accepted directions and produce their exact closure; distinguish
  core forging/fork choice from Bitgongjakso forge operations/fork analysis; define supported
  platforms/window and all three artifact/repository owners.
- **Forbidden:** moving source, creating a remote, changing Gradle, declaring an API based only on
  current `public` modifiers.
- **Verification:** every decision required by the next issued package has one unambiguous answer,
  approver, date, and revisit trigger; future decisions name their producer and remain visibly blocked;
  proposed path categories are mutually exclusive; conditional paths have owner/predicate/deadline.
- **Done evidence:** accepted rolling ADR link and signed-off decision rows for the next wave.
- **Stop:** any accountable owner is absent or a decision required by the next package is unresolved.
  Later evidence-dependent decisions remain blocked rather than preventing all preparatory work.

### PKG-00B — reproducible baseline dossier

- **Class:** SPARK, read-only plus unique evidence document.
- **Status:** completed and merged; retain this card for later full-baseline refreshes.
- **Lane:** G.
- **Write allowlist:** one coordinator-supplied unique path matching
  `lode/reports/YYYY-MM-DD-repository-boundary-baseline-<SHORT_BASE_SHA>.md`, with required OKF
  frontmatter (`type: Report`, title, date). The coordinator regenerates lode indices before merge.
- **Instructions:** record all 29 settings projects; current project edges; Kalxas and proposed
  Bitgongjakso imports of zw3rk core types; current distributions/mains; package sizes; Worker test
  commands; current docs-check failures; and current clean master SHA. Include the rank-table omissions,
  runtime HTTP consumers, root scripts/workflows/infrastructure, and every tool/application root. The
  The decision-base audit measured 19 classified projects, 142 distinct Kalxas-to-core production
  imports, 38 node-app mains, 15 bean-index mains, and 53 relay classes/13,557 lines. The
  post-consumer R3 checkpoint instead measures 29 classified projects, 16 bean-index mains, and an
  exact owner-aware API proposal census. The prior three
  documentation failures have since been repaired and `make docs-check` is green; reproduce the
  current result and explain every other difference rather than copying historical numbers. Do not
  normalize or interpret mismatches.
- **Required commands:** `make`; Gradle project/dependency inspection under the Nix shell; the existing
  dependency checker; `git ls-files`; Java/source-size inventories; `git diff --check`.
- **Done evidence:** commands are copy-pasteable, counts reconcile to the report, and all baseline
  failures are distinguished from package regressions.
- **Stop:** dirty master, missing base commit, or a measurement that cannot be reproduced. Report the
  mismatch before implementation begins.

## 7. Wave 1 — bounded Spark train

This historical first train is complete: the coordinator ran PKG-01, PKG-03, and PKG-04 as the
first concurrent agents, then integrated PKG-02 in a later free slot. The cards remain as acceptance
and rerun references, not current dispatch advice.

### PKG-01 — make dependency-direction enforcement truthful

- **Class:** SPARK implementation against a lead-approved classification table.
- **Status:** completed and merged; all 29 current projects are derived and classified.
- **Lane:** H.
- **Depends on:** PKG-00B baseline and D-10. If D-10 is not ready, the Spark agent may implement
  discovery and negative tests, but the branch must remain `RETURNED/BLOCKED` on its deterministic
  unclassified-project report rather than inventing classifications.
- **Read first:** `settings.gradle.kts`, every `build.gradle.kts`,
  `scripts/check-dependency-direction.sh`, CI call sites, the report section 6.1.
- **Historical defect reproduced and closed:** the rank table included load-bearing `bean-commons`,
  but the old checker iterated over only 19 projects and silently omitted `from-genesis-indexer` plus
  all nine sentry projects while printing an all-runtime-edges success message.
- **Write allowlist:** `scripts/check-dependency-direction.sh`; one new checker test/fixture script under
  `scripts/test/`; one generated dependency inventory artifact if the current documentation mechanism
  requires it. `settings.gradle.kts` is read-only in this package.
- **Forbidden:** changing dependencies, project inclusion, Gradle configuration, CLAUDE.md, CI, or
  production code; manually maintaining a second project list that can drift from settings.
- **Implementation steps:** (1) write a failing test showing an omitted current project is not checked;
  (2) make project discovery derive from the authoritative settings/Gradle graph; (3) require every
  discovered project to match the D-10 classification table; (4) inspect direct main `api`,
  `implementation`, `compileOnly`, and `runtimeOnly` project edges and report resolved transitive and
  test edges separately; (5) encode only explicitly approved D-10 exception edges, each with owner,
  removal package, and expiry/removal predicate, and fail when an exception is unused or expired; (6)
  emit a deterministic sorted inventory suitable for review; (7)
  add negative fixtures for unknown project and forbidden edge.
- **Required tests:** current 29-project tree passes; adding an unknown fixture project fails; adding a
  forbidden fixture edge fails; a permitted composition-root edge passes; output order is stable; the
  existing architecture command still invokes the checker.
- **Acceptance:** the checker discovers exactly the authoritative current project set; zero projects
  are silently skipped; success output states what was inspected; negative tests fail for the intended
  reason rather than shell syntax/environment. Initial temporary exceptions name PKG-08B for
  sentry-ingest->bean-index, the accepted PKG-10B outcome for the from-genesis->node/index
  exceptions and its permitted storage closure,
  PKG-14 for ledger-conway->network-protocols, LEAN-01/05 for node-app->bean-commons, and PKG-15 for
  validator->sentry applications. PKG-09 has already removed `benchmark->bean-index`.
- **Parallel with:** PKG-03 and PKG-04. Not PKG-06, PKG-05, or another H-lane writer.
- **Stop:** authoritative Gradle graph cannot be obtained without writing settings/build logic, D-10
  does not classify a current project/edge, or a real edge contradicts D-10. Return evidence and the
  exact project/edge; do not make policy.

### PKG-02 — require Cloudflare Worker contract tests in CI

- **Class:** SPARK.
- **Lane:** A, plus E only if the approved API Worker package metadata must change. Coordinator Worker
  source/metadata remains read-only because its current test command needs no install.
- **Depends on:** baseline Worker commands. May precede PKG-04 if it invokes only existing tests.
- **Read first:** `.github/workflows/ci.yml`, both Worker package manifests/configs, existing Worker
  tests and contributor commands.
- **Write allowlist:** `.github/workflows/ci.yml`; `cloud/sentry-api-cf/package.json` and its existing
  `package-lock.json` only if required to expose the existing deterministic test command. Coordinator
  Worker package metadata, production Worker source, root Makefile, and deployment workflows are
  forbidden.
- **Implementation steps:** add coordinator Worker and API Worker test jobs/steps using pinned tool
  setup; use `npm ci` and the committed lockfile for the API Worker, but run the coordinator's existing
  direct Node test command without inventing a lockfile or install; ensure fixture/shared-contract
  changes select the jobs; use least
  permissions and no deploy token, Wrangler publish, or production environment; preserve main Java CI.
- **Required tests:** run both Worker suites locally under the repository Nix environment; validate
  workflow syntax; demonstrate by path/condition review that changes to shared fixtures cannot skip the
  corresponding job; inspect permissions and commands for absence of deployment authority.
- **Acceptance:** both jobs execute and fail the workflow on every relevant PR; the API lockfile is
  honored; coordinator tests remain dependency-free; no secret or deploy capability is introduced.
  Making the job names required in GitHub branch protection is a separate D-07 owner action and must be
  recorded in the coordination ledger, not claimed by this code package.
- **Parallel with:** PKG-03/PKG-04 if lane A is otherwise free.
- **Stop:** a test requires network/live Cloudflare state, a secret, mutable remote data, or production
  code change. Isolate the missing testability seam for a lead package.

### PKG-01B — generate and verify the architecture/module inventory

- **Class:** SPARK generator with coordinator-owned shared-doc integration.
- **Lane:** G+H.
- **Depends on:** PKG-01 and D-10.
- **Write allowlist:** one generator/checker under `scripts/`; its tests under `scripts/test/`; one
  generated report under a coordinator-supplied path in `lode/reports/`. The package returns the exact
  proposed CLAUDE inventory replacement, but the coordinator applies it after review.
- **Instructions:** generate the authoritative project list, classifications, direct production project
  edges, application/distribution roots, and diagram data from the same graph PKG-01 checks; include an
  explicit generated-file marker and deterministic ordering; make a stale hand-written inventory fail.
  The current regression target is CLAUDE's 14-module list claiming to match the 29-project settings
  set; the generated replacement must also distinguish application modules, libraries, and conditional
  bridge/tool roots.
- **Required tests:** the baseline run has exactly 29 projects and every later run equals the then-
  current settings set including approved new modules; classifications equal D-10; adding/removing a
  fixture project changes output and makes stale verification fail; direct versus test/transitive edges
  are distinguishable; two clean runs are byte-identical; lode index refresh is coordinator-owned.
- **Acceptance:** R0.4 has one source of truth; CLAUDE/architecture inventory cannot claim it matches
  settings while omitting projects; no second manually maintained module list is introduced.
- **Stop:** the generated view contradicts D-10 or requires Gradle/build changes outside the lease.

### PKG-02B — component and dependency-closure CI lanes

- **Class:** LEAD/integrator, not a standalone workflow-only Spark task.
- **Lane:** A+H.
- **Depends on:** PKG-01 graph/checker, PKG-02 Worker jobs, and provisional PKG-06B contract catalog.
- **Write allowlist:** `.github/workflows/ci.yml`; one dependency-closure/path-selection script and
  tests under `scripts/`; exact test metadata needed to expose existing deterministic component
  commands. Product behavior/deploy workflows are read-only.
- **Instructions:** define core Java, index Java/distribution, sentry Java plus cross-language fixture,
  Worker/SPA, and cross-contract lanes; compute affected downstream closure from the authoritative
  project/contract graph so a core change cannot skip Kalxas consumers; keep a scheduled/full
  integration lane; make each selected/omitted reason visible in CI output.
- **Required tests:** changed-core fixture selects core plus downstream index/sentry/compatibility;
  index-only selects index plus its contracts; sentry fixture selects Java+TypeScript contract jobs;
  Worker-only selects the correct Worker; unknown/shared root changes select the full safe set; nightly
  full lane remains; workflow syntax and least permissions pass.
- **Acceptance:** R0.5 is executable and no path filter can turn a dependency-affecting change into a
  false green. Branch-protection required-job settings remain an explicit D-07 owner action.
- **Stop:** closure depends on a hand-maintained project list, a required lane needs live state/secrets,
  or a component has no deterministic command. Return the missing seam as a separate package.

### PKG-03 — characterize Bitgongjakso-wallet/Kalxas-index HTTP contracts

- **Class:** SPARK characterization only.
- **Lane:** F, with a tests-only sublease in C approved by the coordinator.
- **Depends on:** current wallet/index implementations and D-08's exact compatibility baseline or
  first-release bootstrap rule.
- **Read first:** wallet `IndexBackfillClient` and `HandleClient`; index handlers for
  `/matches/{address}` and `/handle/{name}`; existing HTTP/JSON tests and fixtures.
- **Current context:** balance, rewards, protocol-parameter parsing, exact auto-fee, and `flood` have
  landed since the old base, but they use N2C and do not widen this Kalxas HTTP characterization.
  Keep the package on the two actual retained wallet/index routes.
- **Write allowlist:** test source and fixtures under `bean-wallet/**` and `bean-index/**`. Production
  Java, Gradle, server routes, and other endpoints are read-only.
- **Implementation steps:** pin exact status codes, content type, JSON field names/types, optional/null
  handling, empty/not-found behavior, malformed address/handle behavior, URL encoding, duplicate/multi-
  match behavior, and client failure mapping; build the exact D-08 matrix representing current wallet
  against the named baseline/current index shapes and current index against the named baseline/current
  wallet expectations. Under a first-release bootstrap rule, freeze the accepted `BASE_COMPAT_SHA`
  fixture now and label the unavailable historical cells `NOT_APPLICABLE — first release`; keep
  fixtures minimal and deterministic.
- **Required tests:** positive match, empty match, malformed address, positive handle, absent handle,
  malformed/encoded handle, unknown JSON fields, missing required fields, wrong field type, and HTTP
  failure. Each test names whether it protects provider or consumer compatibility.
- **Acceptance:** the two retained wire contracts are executable without a live service; fixtures state
  their producer version/source; current provider and consumer agree; differences are visible rather
  than normalized away.
- **Parallel with:** PKG-01 and PKG-04; not an index structural writer.
- **Stop:** wallet and index current behavior disagree, a fixture requires guessing production truth,
  or tests cannot run without live state. Commit only focused failing characterization/evidence and
  return the discrepancy; do not change production behavior.

### PKG-03B — characterize the Kalxas `/v1/chain` to Bitgongjakso-tools contract

- **Class:** LEAD-scoped characterization; bounded fixture/test work may be Spark.
- **Lane:** B+E tests-only, with exact path leases and no production behavior changes.
- **Depends on:** D-08's compatibility baseline/bootstrap rule and D-11's accepted direction. The
  package must characterize both the current in-tree provider/consumer behavior and the exact passive
  closure that will move to Bitgongjakso; active zw3rk fork choice is explicitly outside the moved set.
- **Read first:** `SentryChainClient`, `ChainSnapshot`/`ChainBlock`/`ChainDag`, `NetworkForkMain`,
  `SentryAdoptionOracle`, API Worker `/v1/chain` route and SQL, and their existing tests.
- **Write allowlist:** focused tests/fixtures under `node-app/**/forkoracle`,
  `node-app/**/forge/SentryAdoption*`, and API Worker contract tests/fixtures. Production Java,
  TypeScript handlers/SQL, Gradle, scripts, and live credentials are read-only.
- **Instructions:** pin the exact route/query range, status/content type, top-level fields, block field
  names and JSON types (including the current string-encoded slot/block/time values), optional versus
  required fields, ordering/duplicate behavior, empty/forked windows, malformed/oversized/deep JSON,
  auth-header selection, provider errors, and fail-soft consumer mapping. Use an offline provider
  fixture and consumer parser; never call the live beta endpoint as acceptance evidence.
- **Required tests:** current valid linear and forked windows; empty window; minimum/maximum/clamped
  minutes; unknown additive field; missing/wrong-typed required field; duplicate/conflicting block;
  malformed/oversized/deep JSON; non-200/timeout; absent-from-window -> `UNKNOWN` rather than false
  orphaned; deterministic provider/consumer fixture drift check; D-08 old/new cells.
- **Acceptance:** `/v1/chain` is an executable hard source-cut contract with Kalxas provider and
  Bitgongjakso consumer baselines; the exact passive closure and retained zw3rk active-N2N boundary are
  characterized for the later move package.
- **Parallel with:** PKG-02 only when A/E paths are disjoint; not a B-lane implementation package or
  PKG-12C provider behavior change.
- **Stop:** the exact D-11 closure is unresolved, live API behavior disagrees with tracked provider code/fixtures,
  provider and consumer schemas disagree, or a production change is needed. Return the mismatch.

### PKG-04 — characterize sentry Java/TypeScript wire contracts

- **Class:** SPARK characterization only.
- **Lane:** D.
- **Depends on:** existing Java-generated Bloom/Claim fixture baseline and D-08's exact compatibility
  baseline/bootstrap rule.
- **Read first:** sentry event/batch/body-key/claim/bloom codecs; coordinator Worker `wire.test.ts` and
  fixture generation sources; spool replay tests; `BestSeenTipReader`, `CaptureState`,
  `CaptureFollow`, `SentryInbound` and their Leios-serving tests; the CNT/DEX sentry handoff/runbook
  named in AGENTS.
- **Write allowlist:** sentry test sources/fixtures and coordinator Worker contract tests/fixtures.
  Production Java/TypeScript codecs and protocol versions are read-only.
- **Implementation steps:** produce JVM-only deterministic fixtures for `SentryEvent`, `IngestBatch`,
  and event spool/replay; produce cross-language Java/TypeScript fixtures only for the contracts both
  sides implement today: Claim, Bloom, `BodyKeys`/R2 strings, and body identity/hash vectors; record
  unknown-version behavior only where a version exists; characterize current batch/spool replay and
  duplicate/idempotency behavior; label producer version and generation command.
- **Required tests:** JVM event/batch round-trip, known and unknown event/batch versions, malformed
  envelope, spool replay, and duplicate batch; Java-to-TypeScript stable Claim/Bloom/body-key/body-hash
  vectors; known and unknown Bloom versions; best-seen-tip selection and advertised ChainSync tip;
  empty Leios layer serving/teardown semantics; fixture-regeneration drift check. Claim is fixed-arity CBOR
  without a version byte and BodyKeys is an unversioned path convention: test malformed/invalid values,
  but do not invent unknown-version cases for them.
- **Acceptance:** one command regenerates fixtures deterministically and another fails on unreviewed
  drift; Java and TypeScript agree exactly on their actual shared contracts; JVM-only formats remain
  explicitly JVM-only; version behavior is evidence-based.
- **Parallel with:** PKG-01 and PKG-03. Not PKG-12 or another wire writer.
- **Stop:** Java and TypeScript disagree, current unknown versions are unsafe/undefined, or a test needs
  live R2/ClickHouse. Do not claim mixed-version support and do not change a wire format in this package.

### PKG-05 — normalize sentry release identity without releasing

- **Class:** LEAD/integrator series only after D-05, D-06, and D-08 are recorded. Do not issue the
  whole card to one Spark agent.
- **Lane:** A+D+H; no other root, sentry, sentry-Fly, or scripts writer may run.
- **Depends on:** PKG-02 and owner decisions for application list/artifact identity.
- **Read first:** Make sentry targets; `flake.nix`; `nix/bean-sentry.nix`;
  `nix/bean-sentry-image.nix`; `nix/bean-sentry-module.nix`; bean-sentry release workflow;
  `cloud/sentry-fly/README.md`; the two named package/module tests; Java coordinator packaging.
- **Write allowlist:** root `Makefile` sentry targets; `flake.nix` sentry package/version stanza;
  `nix/bean-sentry.nix`; `nix/bean-sentry-image.nix`; `nix/bean-sentry-module.nix`;
  `.github/workflows/bean-sentry-release.yml`; `cloud/sentry-fly/README.md`; and
  `scripts/test/bean-sentry-package-test.sh`, `scripts/test/bean-sentry-module-test.sh`, plus one new
  explicitly named release-identity test supplied by the coordinator. Any required
  `cloud/sentry-fly/Dockerfile`, entrypoint, or Fly config change requires a separately expanded exact
  lease; “wrapper/tests” is not an allowlist.
- **Forbidden:** source modules, generic Fly helpers, live config, secrets, tags, registry/repository
  publication, deployment.
- **Implementation stages:** PKG-05A records the accepted application/version matrix and adds its tests;
  PKG-05B aligns the three Nix/package/image definitions with that matrix and one supplied version;
  PKG-05C integrates the release workflow and a non-mutating Fly command that names the exact released
  image digest/tag rather than rebuilding an unrelated local bundle. Each stage has its own branch,
  exact subset of the allowlist, and green package tests before the next stage.
- **Required tests:** each artifact contains exactly the D-05-approved applications (the edge-agent
  image is intentionally agent-only unless D-05 changes it); one version maps consistently through
  tarball/Nix/image/dry-run; mismatched/empty version fails; local packages build; Fly command is
  inspected/dry-run only and performs no API mutation.
- **Acceptance:** an operator can map one version to the exact application set and future deploy image;
  no release or deploy occurred.
- **Parallel with:** non-A packages after decisions.
- **Stop:** current application list contradicts D-05; version requires mutable Git state; command can
  contact Fly/registry despite dry-run; native package cannot launch on D-08 platforms.

### PKG-06 — checked Kalxas extraction path manifest and negative tests

- **Class:** SPARK after D-01A; no source moves.
- **Lane:** A+H if CI is included; H alone if the coordinator defers CI wiring to a later A-lane
  integration package. The assignment must choose one exact variant before lease issuance.
- **Depends on:** accepted D-01A and PKG-01 deterministic inventory.
- **Write allowlist:** `config/architecture/kalxas-extraction.paths`;
  `scripts/check-kalxas-extraction-manifest.sh`;
  `scripts/test/kalxas-extraction-manifest-test.sh`; and `.github/workflows/ci.yml` only in the
  explicitly selected A+H variant. No moved candidate source path may be edited.
- **Implementation steps:** classify every tracked path as Kalxas-moved, zw3rk-retained,
  Bitgongjakso-moved, generated/shared-contract,
  conditional, or repository-global replacement; make patterns explicit enough that new unclassified
  paths fail; require critical Kalxas root/build/convention/config/script/doc inputs; explicitly keep
  wallet, relay-Fly, node-operations, passive fork/adoption clients, and `ops/darwin-2/**` out of the
  Kalxas moved set; move `from-genesis-indexer`, the index Leios profile, Cloudflare Kalxas zone
  infrastructure, and subject-owned scripts/docs according to D-01A; reject credentials, raw evidence,
  build output, `.git`, zw3rk core, and Bitgongjakso paths.
- **Required tests:** current tree classifies cleanly; an unclassified future path fails; a missing
  required approved path fails; unintended `node-app`, wallet, relay-Fly, Bitgongjakso tools, or core
  Leios inclusion fails;
  manifest order/output is deterministic; paths with spaces/special characters are handled safely.
- **Acceptance:** the checked manifest can drive a disposable copy/filter without prose interpretation.
  Record its hash and resolved/unresolved set for owner acceptance as D-01B; it moves nothing.
- **Invalidation rule:** any tracked-path, manifest, root-template, or workflow-template change
  invalidates the prior resolved-set evidence. The final D-01B is accepted only after PKG-19B and a
  fresh PKG-06/06B run at the literal cut-freeze SHA.
- **Parallel with:** non-A/H packages after D-01A.
- **Stop:** a conditional path lacks an owner, explicit resolution predicate, or deadline; root
  replacement cannot be stated; or broad wildcard patterns admit unintended core/secret/evidence
  paths. Conditional entries are permitted during preparation, but PKG-20 and PKG-21 must fail unless
  every conditional has resolved to moved or retained.

### PKG-06C — checked Bitgongjakso extraction and zw3rk-complement manifests

- **Class:** LEAD inventory followed by bounded checker implementation; no source moves.
- **Lane:** A+F+G+H for the integrated package; exact subpackages may narrow lanes.
- **Depends on:** accepted D-01A, D-09/D-11 directions, PKG-01 deterministic inventory, and read-only
  LEAN-01/LEAN-05 closure reports.
- **Write allowlist:** `config/architecture/bitgongjakso-extraction.paths`,
  `config/architecture/zw3rk-bean-retained.paths`, their checker/tests,
  `config/architecture/bitgongjakso-root-template/**`, and one coordinator-supplied report. Product
  source is read-only.
- **Instructions:** classify wallet; every node-app main/package; relay runtime; core forge engine versus
  forge operations; active fork choice versus fork analysis; benchmark/test/integration roots;
  `bean-commons`; `cloud/relay-fly`; `ops/darwin-2`; root Make/Nix/CI/scripts/config/lode material; and
  generated/local/evidence paths. A path may be conditional only with owner, predicate, producing
  package, and deadline. The zw3rk complement must describe a buildable Bean node product, not “whatever
  the other manifests did not match.”
- **Required tests:** current tracked tree classifies exactly once across Kalxas-moved,
  Bitgongjakso-moved, zw3rk-retained, generated/replaced, or explicitly conditional sets; new path and
  overlap negatives fail; whole `node-app/**`, `scripts/**`, `lode/**`, or `cloud/**` wildcards fail;
  credentials/databases/raw captures/build output fail; output is deterministic and preserves
  executable bits intentionally.
- **Acceptance:** checked manifests can materialize a disposable Bitgongjakso tree and a minimal zw3rk
  complement without prose interpretation. The result is provisional until node-app/root-tooling
  separation, PKG-19B, and a final freeze rerun.
- **Stop:** core producer/fork-choice code enters the Bitgongjakso set, relay/operator code remains in
  the final zw3rk set, an application root is ambiguous, or any conditional lacks a closure package.

### PKG-06B — machine-readable three-owner boundary-contract catalog

- **Class:** LEAD inventory with bounded Spark collection tasks.
- **Lane:** G+H; all product paths are read-only.
- **Depends on:** D-01A, D-03 through D-08, D-09/D-11 direction, D-12, and PKG-03/PKG-03B/PKG-04
  characterization where available.
- **Write allowlist:** `config/architecture/repository-boundary-contracts.tsv`; one checker/test under
  `scripts/`; one coordinator-supplied report under `lode/reports/`.
- **Required columns:** stable contract ID; category; provider owner/path; consumer owner/path; current
  version/schema/coordinate; compatibility window; baseline fixture/artifact; generator; positive and
  negative test commands; migration/rollback rule; source-cut or deployment gate; decision ID; status.
- **Inventory scope:** supported Java packages/types and native/resource closure; N2N/N2C and ledger
  wire; SentryEvent/IngestBatch; Claim/Bloom/BodyKeys and R2 keys; ClickHouse tables/views/writers/
  readers; Kalxas-to-Bitgongjakso wallet `/matches` and `/handle` plus `/v1/chain`; zw3rk-to-
  Bitgongjakso N2C, relay/follow, node distribution/config/metrics/health/log contracts; public
  REST/SSE/MCP; environment variables and config examples; artifact names/coordinates; Nix/tar/image
  identity; deploy and external-infra pins.
- **Required tests:** duplicate/missing ID fails; missing provider/consumer/owner/window/test fails;
  every hard-source or `READY` row's tracked fixture/script path must exist; an unresolved hard source-
  cut row fails source readiness; a deployment-only row may be `BLOCKED` only when it names its
  producing package (for example PKG-12B/12C), owner, and completion predicate; output is deterministic.
- **Acceptance:** R0.6 is complete enough that PKG-13A/B/C, PKG-15, PKG-16, and deployment packages can
  cite contract IDs instead of rediscovering interfaces. Every row has one accountable owner.
- **Finalization:** rerun after D-02B and every boundary/workflow contract change. The final catalog hash
  is part of D-01B; any later catalog/fixture/test-path change invalidates that acceptance.
- **Stop:** a hard-source owner/policy is unresolved, a row cannot be classified as source versus deploy
  readiness, or a blocked deployment row lacks owner/producer/predicate. Intentionally blocked deploy-
  only rows do not prevent the initial catalog package or source readiness.

## 8. Wave 2 — contract and dependency repairs

These packages are small enough to review independently, but several touch correctness-sensitive or
structural lanes. “LEAD” is intentional: do not downgrade those cards to Spark merely to increase
parallelism.

### PKG-07 — census and policy for the supported core surface

- **Class:** LEAD analysis/API design; implementation of the accepted allowlist may be split later.
- **Status:** initial census and R1/R2/R3 refreshes are merged; R3 has 1,706 rows and leaves 1,189
  non-`PROPOSED` rows. D-02B remains blocked.
- **Lane:** G+H; product source remains read-only.
- **Depends on:** D-02A, PKG-01, current path manifest draft. The package proposes the exact allowlist;
  owner acceptance is D-02B and occurs after review of its output.
- **Write allowlist:** `config/architecture/bean-supported-api.tsv`;
  `scripts/check-bean-supported-api.sh`; `scripts/test/bean-supported-api-test.sh`; and one
  coordinator-supplied unique API report under `lode/reports/`. Production types/build files remain
  read-only.
- **Instructions:** recompute every production import from the proposed Kalxas and Bitgongjakso JVM
  paths into zw3rk projects; inspect direct declared and resolved transitive compile, compileOnly, runtime, test,
  annotation-processor, reflective/service-loader, native, and distribution
  use; classify every imported type as supported, adapter-needed, or prohibited internal; record the
  transitive dependency and native closure; explicitly prevent Leios demo/producer implementation
  classes from becoming supported only because they share `network-protocols`; classify N2C and
  relay/follow seams for Bitgongjakso separately from ledger/network/storage surfaces needed by Kalxas;
  do not export `bean-commons` merely because its current passive-tool consumers still live under
  node-app; state the dependency and binary/source compatibility budget under D-02A.
- **Required tests/checks:** inventory is deterministic; every current imported type is classified;
  an unclassified new external import fails; prohibited package import fails; test-only imports do not
  inflate production API; the 2026-07-23 audit's 142-type count (120 from bean-index) is replaced by
  an exact reproducible count at the package base.
- **Acceptance:** the package produces the exact input for PKG-07B and eventual D-02B review; PKG-16 can
  select artifacts/metadata without reading application source to infer public API; the proposed
  allowlist is smaller than “all public classes” or records an explicit reviewed reason when it cannot
  yet be narrowed.
- **Stop:** any classification requires revising D-02A, D-02B is prematurely treated as accepted, or a
  supposedly supported type exposes an internal/prohibited type in its signature. Return the exact
  closure; do not paper over it with publication exclusions.

### PKG-07B — close every API census remediation item

- **Class:** LEAD fan-out gate; not one broad implementation branch.
- **Status:** the current R3 fan-out assigns all 1,189 rows once across 84 cards; individual cards
  remain future work.
- **Lane:** read-only coordination in G; each remediation child receives its own exact product lanes.
- **Depends on:** PKG-07 inventory.
- **Write allowlist:** one coordinator-supplied remediation ledger/report under `lode/reports/`; each
  child card/branch lists one bounded adapter/type family and its actual code/build/test paths.
- **Instructions:** create one child work package for every PKG-07 row classified `adapter-needed` and
  every signature that leaks a prohibited internal type; give it owner, design, exact tests, lanes, and
  dependency order; after each merge rerun PKG-07; never solve the list by exporting all current public
  types or suppressing metadata.
- **Acceptance:** final PKG-07 output has zero unresolved/unclassified/adapter-needed rows; every
  prohibited import is removed or has an explicit owner-approved exception; only then may D-02B be
  accepted.
- **Stop:** a child requires changing D-02A, crosses an active correctness hot lane, or cannot define a
  stable/lockstep-supported seam. Keep publication blocked.

### PKG-07C — eliminate accidental/test-fixture retained project dependencies

- **Class:** SPARK for demonstrably unused edges; LEAD if fixtures must be published or relocated.
- **Status:** completed and merged; all four non-zw3rk retained `testkit` edges are absent. The
  separate `tx-fuzzer` integration-test edge to `node-app` remains under PKG-07C2.
- **Lane:** C+D+H, plus A only if `settings.gradle.kts` changes; exact affected paths remain mandatory.
- **Depends on:** PKG-01, PKG-07's all-configuration inventory, and D-01A.
- **Historical edges proved and removed:** `bean-index`, `sentry-protocol`,
  `from-genesis-indexer`, and `tx-fuzzer` declared retained `:testkit` dependencies. Tests proved
  them unused before removal.
- **Write allowlist:** the three named module build files and their directly affected tests/fixtures;
  `settings.gradle.kts` and a pre-approved D-10 row only if D-01A deliberately relocates a fixture
  module; one all-configuration dependency assertion under `scripts/test/`.
- **Instructions:** remove unused testkit edges one at a time with red/green dependency and module-check
  evidence; if any real fixture import appears, stop for a lead decision to publish a supported test
  fixture artifact or move the fixture with Kalxas; inspect compile, runtime, test, annotation processor,
  service-loader, native, and distribution closure for every moved project. Legitimate Kalxas->core
  project edges remain temporarily only when PKG-07 classifies their target artifact as supported and
  PKG-16C names their coordinate conversion.
- **Required tests:** `:bean-index:check`, `:sentry-protocol:check`, conditional
  `:from-genesis-indexer:check`; clean dependency resolution; negative assertion that no moved project
  resolves `testkit`, node-app, or another unpublishable retained project; inventory proving every
  remaining retained project edge is in the exact PKG-16C conversion set.
- **Acceptance:** accidental/test-fixture/application edges are gone; only deliberately supported core
  edges awaiting PKG-16C remain.
- **Stop:** a fixture is actually used, a test silently loses coverage, or an unpublished retained
  project remains in any resolved configuration.

### PKG-08A — separate pending-order capability in place

- **Class:** LEAD design plus bounded Spark implementation after the exact type set is approved.
- **Lane:** C.
- **Depends on:** accepted owner for the Kalxas DEX contract. No source-cut dependency.
- **Read first:** sentry-ingest imports from bean-index; `DexRegistry`, pool/resolver types,
  `PendingDexOrder`, `PendingOrderDetector`, `PendingOrders`, `JsonParser`; all DEX vectors.
- **Write allowlist:** the exact bean-index pending-order/pool capability types and focused tests named
  by the coordinator. No physical module move, settings, sentry-ingest, or build file in this package.
- **Forbidden:** moving all of `dex/**`; server/audit/backfill tools; RocksDB/Helidon code; changing
  detection semantics; generic “common” dumping ground.
- **Instructions:** separate order-detection capability from pool/index capability without changing
  packages/modules yet; pin Minswap v1/v2, Sundae, Wing, malformed datum, and unknown protocol vectors;
  define the minimal neutral contract with no root `Match`, server, backend, or HTTP dependency.
- **Required tests:** all current pending-order/registry and named protocol vectors; bean-index check;
  dependency/import assertion for the proposed neutral closure.
- **Acceptance:** capability ownership and minimal transitive closure are explicit and behavior is
  unchanged; PKG-08B can move it mechanically.
- **Stop:** the closure still requires index backend/server state, JSON behavior is ambiguous, or a
  protocol vector changes.

### PKG-08B — extract the pending-DEX artifact and migrate sentry-ingest

- **Class:** LEAD/integrator for the atomic module change; bounded moves may be Spark-assisted.
- **Lane:** A+C+D+H; all four lanes are frozen; H carries the pre-approved D-10 module row.
- **Depends on:** green PKG-08A and an accepted module name/owner.
- **Write allowlist:** the PKG-08A-approved type closure; one new narrow module and its tests; affected
  bean-index/sentry-ingest adapters and build files; `settings.gradle.kts`; the pre-approved D-10 row in
  `config/architecture/module-layers.tsv`, including retirement of the PKG-08B temporary exception;
  one dependency-edge test.
- **Instructions:** move only the accepted closure; replace the `bean-index/http/JsonParser` leak with
  a Kalxas-local bounded adapter. `bean-commons/BoundedJson` currently has a passive-tool consumer that
  is planned for Bitgongjakso; that does not make it an zw3rk-exported or Kalxas API. Keep the
  Kalxas-local adapter and do not create a three-repository utility dependency. Make sentry-ingest
  depend only on the narrow artifact;
  remove the whole bean-index edge and manual Helidon exclusion.
- **Required tests:** new artifact checks and all PKG-08A vectors; sentry-ingest and bean-index checks;
  runtime dependency assertion excluding bean-index, Helidon, RocksDB, and index server; negative edge
  test preventing reintroduction.
- **Acceptance:** one independently buildable branch removes sentry-ingest's application dependency;
  the artifact contains no unrelated index runtime type.
- **Stop:** physical closure exceeds PKG-08A, a new core dependency would be required, or the branch
  cannot compile/test atomically.

### PKG-09 — relocate the index-specific Leios profile out of core benchmark

- **Class:** SPARK only after D-04A states its destination.
- **Lane:** C+G+H, plus A if the accepted destination is a newly registered module.
- **Depends on:** D-04A; destination may be existing bean-index tools or a later index-tools module.
- **Write allowlist:** `benchmark/.../LeiosIndexProfileMain.java`, affected module build files,
  `scripts/bean-index-leios-profile.sh`, its focused plan/runbook, destination source/tests, and
  `settings.gradle.kts` plus the pre-approved D-10 table row only when a new destination module is
  approved; the table change also retires the PKG-09 temporary exception. The assignment must hold H
  for the script/table and G for the plan/runbook; the branch
  must compile independently.
- **Instructions:** preserve the documented task/script interface; move the profile and only the
  minimal index-specific helpers to the accepted Kalxas-owned destination; remove benchmark's
  production dependency on bean-index; leave core/Leios benchmarks that use no index types in core.
- **Required tests:** `:benchmark:check`; destination-module check; documented profile smoke with a
  deterministic/minimal fixture and temporary output directory;
  `scripts/test/bean-index-leios-profile-test.sh`; dependency assertion that benchmark no longer
  references bean-index.
- **Acceptance:** the reverse compile edge is absent and operators retain one documented invocation.
- **Stop:** destination is undecided, the profile relies on unbounded live infrastructure, or moving it
  requires changing benchmark semantics. Do not invent a third home.

### PKG-10A — decide and characterize the from-genesis bridge

- **Class:** LEAD; never an autonomous “move this main” Spark task.
- **Lane:** B+C+G, exclusively and only after the core hot lane is declared quiescent.
- **Depends on:** D-04A. Characterization produces the evidence needed for D-04B; it precedes any
  implementation.
- **Current closure to account for:** `NativeCrypto`, replay batch verification and multi-era replay,
  `ChainStore`, `FromGenesisSync`, peer discovery, bean-index backfill/decoder/off-heap types, storage,
  and the main's lifecycle/configuration. Recompute the closure against the now-landed parallel
  settled replay, turbo residue/span/store/checkpoint paths, persisted volatile-window resume,
  ledger-checkpoint resume/verify, deep-reanchor recovery, and Mithril bootstrap/signer additions;
  their presence does not imply they belong in the bridge.
- **Allowed designs:** (a) publish a supported core `sync-runtime` closure and move the bridge with
  Kalxas; (b) retain core composition behind a narrow plugin or wire index seam; (c) explicitly retire
  the bridge. The owner chooses; the agent supplies evidence.
- **Write allowlist for characterization:** from-genesis tests/fixtures, focused node sync/replay tests,
  bean-index immutable-db/backfill integration tests, and a unique closure report. Production
  edits require a second, explicitly approved assignment after design acceptance.
- **Required tests before any move:** bounded end-to-end fold; disconnect/reconnect; rollback/reorg
  at the sync/index seam; existing `FromGenesisSync*` and replay regressions; immutable DB live-follow/
  backfill integration; complete dependency-closure report. `FromGenesisLiveMain` does not reference
  `FromGenesisEpochNonce`; run #198/eta tests only if the accepted implementation later touches those
  files or a shared dependency.
- **Acceptance:** the closure, option tradeoffs, lifecycle/rollback responsibilities, and tests are
  complete enough for the owner to accept D-04B. No production seam is claimed implemented here.
- **Stop:** active changes in replay/resume/checkpoint/Mithril/MultiPeer/follow paths, any unclear
  rollback authority, native resolution failure, or an owner choice outside the three accepted designs.
  Eta/#198 activity blocks
  only if PKG-10A/10B actually touches a shared dependency or eta path.

### PKG-10B — implement the accepted from-genesis disposition

- **Class:** LEAD; no Spark agent chooses the design.
- **Lane:** A+B+C+H as required by the accepted design; exclusive hot-lane window whenever a new module
  or D-10 row is introduced.
- **Depends on:** green PKG-10A and accepted D-04B choice: publish `sync-runtime`, retain behind a
  narrow plugin/wire seam, or retire the bridge.
- **Write allowlist:** coordinator enumerates the exact closure from PKG-10A, every affected build file,
  `settings.gradle.kts` and its pre-approved D-10 table row if needed, retirement of the PKG-10B
  temporary exception in that table, and focused tests. No path outside that accepted closure.
- **Instructions:** implement only the chosen design; preserve sync lifecycle, replay, reconnect,
  rollback, native verification, and index backfill semantics; land all compile-required metadata on
  the same buildable branch. “Retire” must remove documented entrypoints cleanly and leave navigation.
- **Required tests:** all PKG-10A characterization; repository-local checks for both retained and moved
  sides; all-configuration dependency assertion; package/launch smoke where the bridge remains; #198/
  eta tests only if the implementation actually touches their path/shared dependency.
- **Acceptance:** the D-04B disposition is implemented; retained zw3rk bean has no source dependency
  on moved Kalxas code; lifecycle/rollback owner is explicit; source-cut manifest category is resolvable.
- **Stop:** implementation exceeds the accepted closure, active core work overlaps, native resolution
  differs, or a characterization changes.

### PKG-10C — implement D-03 submit/admin ownership and security boundary

- **Class:** LEAD/security owner; conditional but hard before source cut whenever D-03 requires code.
- **Lane:** C, plus B/A only if the accepted gateway moves into retained core or adds a module.
- **Depends on:** accepted D-03 disposition for BeanIndex/Ogmios transaction submission and
  `RocksDbCheckpointAdmin`.
- **Write allowlist:** exact `BeanIndexMain`/`OgmiosRpc` submit wiring or retained gateway selected by
  D-03; `RocksDbCheckpointAdmin`; affected bind/auth/config/build paths; named focused tests only.
- **Instructions:** either move submission to the accepted core-owned plane or make it a separately
  bound/authenticated Kalxas write plane; keep checkpoint admin loopback/off by default unless D-03
  explicitly says otherwise. If D-03 retains an HTTP write plane, add payload bounds, unauthorized-
  request, bind/auth, and mixed-version tests; if D-03 moves to a core-only/local N2C plane, prove the
  HTTP write surface is absent instead of inventing authentication. Preserve public read-only routes.
- **Required tests:** `IndexBindDefaultTest`, `BeanIndexRunnerTest`, `OgmiosSubmitTest`,
  `OgmiosSubmitLockTest`, `OgmiosConformanceTest`, `RocksDbCheckpointTriggerTest`; explicit default-off/
  loopback bind and oversized/malformed cases; unauthorized/authenticated cases only for the D-03 HTTP
  design, or explicit HTTP-route absence for the core-only/local design.
- **Acceptance:** final ownership and threat boundary are executable, default exposure is no broader,
  and the path manifest no longer relies on an implicit write-plane exception.
- **Stop:** D-03 is unresolved, authentication/secret ownership is absent, public bind would broaden,
  or a destructive checkpoint/submit behavior lacks rollback.

### PKG-11 — implement wallet/index HTTP compatibility policy

- **Class:** SPARK only after PKG-03 characterization and owner acceptance of intended behavior.
- **Lane:** F with a scoped C tests/client lease.
- **Depends on:** PKG-03, D-08's accepted baseline/window, PKG-13B, and PKG-13C where their exact client
  paths overlap.
- **Write allowlist:** the two wallet HTTP clients/DTOs, the two index provider routes/DTOs, their tests
  and golden fixtures. No other index endpoint or server refactor.
- **Instructions:** encode the accepted request/response schema and compatibility rules; tolerate only
  approved additive fields; make required-field/type/version failures explicit; retain security/size/
  timeout bounds; implement every current/baseline cell required by D-08, including its explicitly
  labeled first-release `NOT_APPLICABLE` cells when that bootstrap rule was chosen.
- **Required tests:** the full PKG-03 matrix plus provider/consumer mixed versions; endpoint path and URL
  encoding; payload bound; timeout/error mapping; unknown optional versus missing required fields.
- **Acceptance:** wallet compatibility is an executable cross-repository CI input, not a prose promise;
  current consumers no longer depend on incidental serializer shape.
- **Stop:** D-08 supplies neither a usable baseline nor an accepted first-release bootstrap rule, a
  breaking change requires migration policy, or provider and consumer owners disagree. Do not silently
  broaden tolerance.

### PKG-12 — implement sentry compatibility and retention-window behavior

- **Class:** LEAD for protocol behavior; bounded fixture/test additions may be Spark. This is a
  deployment-readiness package, not a hard source-cut dependency.
- **Lane:** D; E only if existing R2-key reader tests require it.
- **Depends on:** PKG-04 findings, D-08 compatibility window, and explicit protocol owner approval.
- **Write allowlist:** sentry protocol/agent/ingest/coordinator compatibility logic, spool replay and
  R2-key tests, Java/TS fixtures. ClickHouse/public API are separate packages.
- **Instructions:** implement the approved unknown-version behavior and metric; run current/previous in
  both agent-ingest and agent-coordinator directions; prove persisted spool created by old/new versions
  replays across upgrade and rollback; derive the process/wire window from maximum offline spool age
  plus rollout and rollback duration; separately prove keys already present under
  `raw/<network>/<kind>/<idhex>` remain readable for the R2 object-retention/migration policy, which may
  require indefinite key compatibility.
- **Required tests:** PKG-04 goldens; known/unknown/malformed versions; old->new and new->old processes;
  crash/restart spool replay; duplicate/idempotency; old R2-key lookup; explicit rejection/metric beyond
  the window. Use local fakes/emulators, never live fleet/R2.
- **Acceptance:** spool/process support window and R2-key readability policy are separate executable
  predicates with observable failure behavior; both language implementations consume the same reviewed
  shared fixtures; no mixed-version or retention claim exceeds test evidence.
- **Stop:** a format change is required without a migration/version bump; live evidence is required;
  data would be silently discarded; support window has no owner/retention basis.

### PKG-12B — ordered ClickHouse migrations and reader/writer windows

- **Class:** LEAD/data owner; deployment-readiness, not a blanket source-cut gate.
- **Lane:** A+E+G+H because the repository currently lacks a hermetic ClickHouse test runtime and the
  package writes a migration runbook.
- **Depends on:** PKG-06B contract catalog and accepted ClickHouse schema owner/window.
- **Write allowlist:** `config/sentry-clickhouse/schema.sql` transition plan;
  `config/sentry-clickhouse/migrations/**`; ClickHouse migration/check scripts and focused tests under
  `scripts/`; the exact `flake.nix`/Nix test-harness stanza needed to pin a disposable ClickHouse;
  one migration runbook. API/ingest product behavior changes require separate exact leases.
- **Instructions:** first add a pinned, hermetic disposable ClickHouse runner to the Nix test harness;
  never fall back to live production or an unpinned host install. Capture current schema as a versioned
  baseline; create ordered, idempotent forward
  migrations; define minimum reader/writer schema, additive/dual-read-write window, rollback limits,
  backfill ownership and failure recovery; never rewrite an already released migration.
- **Required tests:** empty database to current; current production-equivalent fixture to next; repeated
  apply is no-op; old writer/new reader and new writer/old reader for the accepted window; rejected
  outside-window versions; rollback where reversible and documented restore/backfill where not;
  representative views/queries/writes under a disposable local ClickHouse.
- **Acceptance:** R1.9 is executable and every schema change has version, owner, compatibility window,
  forward/rollback/backfill evidence. DEP-01/04/05 cite exact tested migrations.
- **Stop:** destructive change lacks backup/backfill, old/new window is undefined, migration needs live
  production access, or writer/reader disagreement would silently corrupt/drop data.

### PKG-12C — executable public REST/SSE/MCP contracts

- **Class:** LEAD/API owner with bounded Spark fixture/test work; deployment-readiness.
- **Lane:** E.
- **Depends on:** PKG-06B catalog and accepted public compatibility/versioning policy; PKG-03B for the
  mandatory Kalxas-provider/Bitgongjakso-consumer `/v1/chain` contract.
- **Write allowlist:** executable contracts/fixtures under `cloud/sentry-api-cf/contracts/**`; existing
  API Worker route/limit/error tests; production handlers only in a separately reviewed behavior commit.
- **Instructions:** inventory every REST, chain-stream/SSE, and MCP route/tool; define request/response/
  event shapes, status/error taxonomy, pagination/cursors, bounds/rate behavior, content types, additive/
  breaking change rules and compatibility version; bind executable fixtures to current handler tests.
  Wallet `/matches` and `/handle` remain bean-index contracts under PKG-03/11, not API Worker routes.
  `/v1/chain` is special: preserve PKG-03B's hard Kalxas-provider/Bitgongjakso-consumer fixture and
  source-cut window while treating other route hardening as deployment readiness.
- **Required tests:** existing `mcp.test.ts`, `chain-stream.test.ts`,
  `worker-body-routes.test.ts`, route limit/error tests; valid/invalid executable contract fixtures;
  unknown fields/version; malformed/boundary sizes; stream reconnect/cursor behavior; deterministic
  contract drift check; PKG-03B `/v1/chain` provider fixtures and old/new cells when applicable.
- **Acceptance:** R1.10's public edge is executable and DEP-01 can verify old/new behavior without live
  Cloudflare state; all routes/tools have owner and compatibility rule.
- **Stop:** undocumented route exists, current handlers disagree, contract requires guessing, or test
  needs live Cloudflare/ClickHouse. Return the mismatch before changing behavior.

### PKG-13A — shared N2C session facade in core

- **Class:** LEAD because this defines a supported cross-repository surface.
- **Status:** completed and merged as `NodeToClientSession`.
- **Lane:** B, plus A+H only if an approved `n2c-client` module and D-10 row are registered; core hot
  lane frozen.
- **Depends on:** D-02A and PKG-07 census.
- **Write allowlist:** the narrow facade in `network-protocols` or an approved new module; its focused
  tests/build files; `settings.gradle.kts` and the pre-approved D-10 module row only for a new module.
  Wallet/index are read-only.
- **Instructions:** own Unix-domain-socket opening, mux/handshake, channel lifecycle, raw local-state-
  query and transaction-submission session behavior; expose no application state, wallet/index domain
  query, or Leios demo type.
- **Required tests:** `NodeToClientLoopbackTest`; local-state-query success/failure loopbacks; new UDS
  lifecycle/cancellation/cleanup test; accepted and rejected raw submission; era wrapping; package/API
  allowlist check.
- **Acceptance:** one independently testable core facade satisfies D-02A/PKG-07 and can be consumed
  without node-app. No consumer migration is hidden in this branch.
- **Stop:** hot lane is active, facade requires application state, platform/native behavior differs, or
  exported signatures leak a prohibited type.

### PKG-13B — migrate wallet to the shared N2C facade

- **Class:** bounded SPARK after PKG-13A.
- **Status:** completed and merged; B01's 43 remediation rows are absent from R3.
- **Lane:** F.
- **Depends on:** green PKG-13A.
- **Write allowlist:** wallet `BeanConnection`, `LocalStateQueryClient`, `WalletSubmitter`,
  `BeanNodeSession`, `NodeSession`, directly affected wallet build file, and focused wallet tests.
  `ProtocolParamsParser`, `StakeInfoParser`, `PaymentTxBuilder`, `WalletCliMain`, and `FloodRunner`
  remain read-only unless the coordinator first demonstrates that the facade migration cannot preserve
  their current session contract without an exact expanded lease.
- **Instructions:** adapt wallet UTxO/query/submission and CLI lifecycle to PKG-13A; keep wallet query/
  transaction domain mapping local; preserve wrappers temporarily only when they no longer duplicate
  socket/mux/handshake lifecycle.
- **Required tests:** the replacement `WalletNodeToClientSessionTest`; wallet CLI/session lifecycle
  and cleanup; UTxO query;
  protocol-parameter and stake-info queries; accepted/rejected submit; era wrapping; balance/rewards,
  exact auto-fee, and flood session regressions; source assertion against duplicate raw setup.
- **Acceptance:** wallet uses the released zw3rk facade with unchanged CLI/GUI semantics and no
  node-app source dependency; the adapter is ready for the Bitgongjakso manifest.
- **Stop:** wallet behavior changes, key/security code enters scope, or facade lacks a needed raw seam.

### PKG-13C — migrate bean-index to the shared N2C facade

- **Class:** bounded implementation with lead review after PKG-13A.
- **Status:** completed and merged; K01's 15 remediation rows are absent from R3.
- **Lane:** C.
- **Depends on:** green PKG-13A.
- **Write allowlist:** index N2C client/LSQ/submit adapters, directly affected build file, and focused
  lifecycle/Ogmios tests. D-03 ownership behavior is read-only here.
- **Instructions:** replace duplicate socket/mux/handshake lifecycle while keeping index query/decoding
  and D-03 submit policy local; do not change routes, binds, auth, or checkpoint admin.
- **Required tests:** new index N2C lifecycle/cleanup tests; existing Ogmios submission/conformance
  tests; accepted/rejected submit; LSQ failure; source assertion against duplicate raw setup.
- **Acceptance:** index consumes PKG-13A without node-app or wallet dependency and preserves D-03
  behavior. The required post-consumer rerun landed as R3; every later production drift still
  requires another refresh before D-02B.
- **Stop:** D-03 behavior would change, index lifecycle needs application internals, or facade is
  insufficient; return to PKG-13A lead rather than broadening locally.

### PKG-14 — neutral transaction reference below ledger and Leios wire

- **Class:** LEAD only after explicit neutral-domain ownership decision; never Spark while Mempool/
  Leios paths are active.
- **Lane:** B+H; serial after current Leios work settles.
- **Depends on:** D-02A boundary policy.
- **Current context:** Mempool recently gained lock-free snapshots, batched `pruneConfirmed`, N2N
  snapshot serving, byte/count caps, and sustained-load fixes; its production file is now 2,297 lines.
  These changes strengthen the neutral-reference goal but make the package explicitly unsafe until
  that behavior is stable and included in characterization.
- **Write allowlist:** `ledger-conway` Mempool reference return path/test; one approved neutral value
  type; node Leios adapter/notifier and focused tests; affected module build files; and retirement of
  the PKG-14 temporary exception in `config/architecture/module-layers.tsv`. The dependency removal and
  build metadata land atomically.
- **Instructions:** make Mempool return a ledger-neutral transaction reference, and make node/Leios
  assembly construct `EndorserBlock.TxRef`; do not edit wire encoding; avoid broad edits to the recently
  changed producer/vote services.
- **Required tests:** `MempoolEbTxRefsTest`, `LeiosProducerNotifierTest`, `LeiosCodecTest`,
  `LeiosMiniProtocolCodecTest`, and `:ledger-conway:check`; dependency/import assertion that
  ledger-conway no longer depends on network-protocols; golden wire output unchanged. Do not broaden
  into `LeiosProducerService` unless the accepted adapter actually changes that path.
- **Acceptance:** the backwards project edge disappears without a wire or mempool behavior change.
- **Stop:** no accepted neutral owner, public signature change escapes beyond known adapters, active
  Mempool/adoption/load/Leios changes overlap, or wire bytes change.

### PKG-15 — remove sentry application-to-application dependencies

- **Class:** LEAD for ownership; mechanical moves may be Spark after module design.
- **Lane:** D+H, plus A when a new contract module/D-10 row is created.
- **Depends on:** accepted small sentry domain/contract owner; must not overlap PKG-04/PKG-12.
- **Write allowlist:** `BodyFetcher` ownership and HTTP adapter; pure `BlockDag`/`ForkEvent` domain;
  sentry enricher/forktracker/validator uses and focused tests; approved small library module; all
  affected module build files; and `settings.gradle.kts` plus the pre-approved D-10 table row when
  registering a new module; always retire the PKG-15 temporary exception in the table. The branch must
  compile and test before return.
- **Instructions:** move `CoordinatorEnricher.BodyFetcher` to a neutral contract while keeping its HTTP
  implementation separate; move pure DAG/fork domain below the forktracker application; remove
  validator's production dependencies on application modules; do not merge this with wire-version work.
- **Required tests:** enricher, forktracker, validator module checks; existing feed/fork vectors;
  dependency assertion against application-module edges; negative reintroduction test.
- **Acceptance:** applications depend on a small domain/contract artifact, not each other, with no feed
  or fork behavior change.
- **Stop:** moved type depends on application lifecycle/configuration, a fork semantic changes, or a new
  module becomes a broad sentry commons bucket.

## 9. Wave 3 — publication and three-repository rehearsal

### PKG-16 — construct and verify local-test artifacts and aligned platform/BOM

- **Class:** LEAD/integrator; not Spark.
- **Lane:** A+B. Entire program pauses conflicting root/core build work.
- **Depends on:** D-02B, D-06, D-08; final PKG-07/PKG-07B/PKG-07C state; accepted boundary fixes that affect
  exported APIs.
- **Write allowlist:** publication convention in `buildSrc`; approved core module build files; new Java
  platform/BOM; API allowlist/baseline; release metadata/provenance tests. PKG-17A owns the persistent
  external consumer.
- **Important current fact:** `java-library` is already applied by convention. The work is correct
  `api` versus `implementation`, supported package/type policy, publication metadata, and consumer
  proof—not merely adding the plugin.
- **Implementation steps:** set non-snapshot test version supplied by coordinator; publish only accepted
  modules to an explicit disposable local Maven directory; generate aligned platform constraints;
  repair Gradle/POM metadata; enforce exported allowlist; supply checksums/signature mechanism,
  dependency verification, SBOM, and provenance metadata according to D-06.
- **Required tests:** module checks; local publish; POM and Gradle module metadata comparison; dependency
  verification; API allowlist/baseline; exact all-configuration PKG-16C/16D conversion inventories; no
  composite/included build or source substitution; supported Linux/macOS native/runtime resolution
  according to D-08.
- **Acceptance:** the disposable local repository contains internally consistent immutable coordinates,
  BOM, POM/Gradle metadata, checksums/provenance inputs, and only the accepted surface. PKG-17A—not this
  package—proves standalone external compile/package/launch.
- **Stop:** accidental surface exceeds allowlist, a retained project edge falls outside the accepted
  PKG-16C/16D coordinate-conversion inventory, POM and Gradle metadata differ, native resolution fails,
  signing/provenance owner is absent, or version is mutable.

### PKG-16B — publish immutable artifacts to the approved durable repository

- **Class:** OWNER-authorized release lead; never Spark. This is the only pre-cut card authorized to
  publish, and its prompt replaces section 3 item 5 with the exact D-06 endpoint, coordinates, credentials
  mechanism, version, and maximum actions.
- **Lane:** A+B+G; release freeze for affected core modules and exclusive release-evidence report.
- **Depends on:** green PKG-16 and PKG-17A local external-consumer proof, D-06 repository/signing/
  retention owner, D-08 platform matrix, accepted release candidate SHA and version.
- **Write allowlist:** `.github/workflows/cardano-bean-core-release.yml`; the exact publication/
  provenance test paths established by PKG-16 and copied literally into the coordination ledger; one
  coordinator-supplied release-evidence report under `lode/reports/`; no product behavior change.
  External write authority is limited to the named artifact repository and immutable coordinates.
- **Instructions:** publish the accepted BOM/modules once; prove repository denies overwrite; verify
  remote POM/Gradle metadata, checksums/signatures, SBOM and provenance against local outputs; test
  least-privilege credentials and retention; retrieve from clean machines/runners on every D-08 platform;
  record coordinate/digest/SHA mapping. Do not tag or deploy an application unless separately authorized.
- **Required tests:** clean-cache remote retrieval and dependency verification; non-overwrite negative;
  unauthorized-write negative; artifact byte/digest mapping; retention/availability evidence; remote
  consumer compile/package/launch command on each supported platform.
- **Acceptance:** the exact core version needed after source removal is durably retrievable from D-06
  without a Cardano Bean checkout or machine-local repository.
- **Stop:** overwrite is possible, any artifact differs, provenance/signature/retention is missing,
  permission is broader than D-06, or clean retrieval/launch fails. Do not proceed to extraction.

### PKG-16C — replace Kalxas-to-core project edges with D-06 coordinates

- **Class:** LEAD/integrator; this makes the cross-repository build boundary real.
- **Lane:** A+C+D; every moved-module build file is exclusively leased.
- **Depends on:** PKG-07C exact conversion inventory, PKG-16B durable coordinates/BOM, D-01A.
- **Write allowlist:** `bean-index/build.gradle.kts`; every `sentry-*/build.gradle.kts` in the D-01A
  moved set; conditional `from-genesis-indexer/build.gradle.kts` only under its accepted PKG-10A/10B
  disposition; exact root repository/dependency-verification files required to resolve D-06. Internal
  moved-to-moved project dependencies remain project edges until extraction; only retained-core targets
  change.
- **Instructions:** import the D-06 BOM; replace each accepted Kalxas->core `project(...)` dependency
  with its immutable module coordinate and correct `api`/`implementation` scope; preserve internal
  Kalxas project edges; remove all source/composite substitution fallback; lock/verify artifacts; test
  from isolated clean caches. Do not change production behavior.
- **Required tests:** clean-cache check for bean-index and every sentry module; conditional from-genesis
  check; all distributions/package and deterministic local launch smokes; dependency graph proves zero
  moved->retained project edge in compile/runtime/test/processor/service/native/distribution closure;
  missing D-06 artifact fails rather than falling back to source.
- **Acceptance:** the monorepo itself exercises the future artifact boundary before extraction, and
  every moved module builds only from durable core coordinates plus moved peer projects.
- **Stop:** an accepted core coordinate is absent, metadata/native/resource closure differs, any
  source/composite fallback remains, or package/launch behavior changes.

### PKG-16D — replace Bitgongjakso-to-zw3rk project edges with D-06 coordinates

- **Class:** LEAD/integrator after the Bitgongjakso modules/paths are structurally separable.
- **Lane:** A+B+F; exact core-adapter and moved-module build files are exclusively leased.
- **Depends on:** PKG-06C, final PKG-07 conversion inventory, green PKG-13A/B, accepted LEAN-01 and
  LEAN-05 separation, PKG-16B durable coordinates/BOM, D-01A, and D-12.
- **Write allowlist:** `bean-wallet/build.gradle.kts`; new/accepted Bitgongjakso relay, node-ops/tools,
  integration and benchmark module build files; exact zw3rk adapter build files; root repository/
  dependency-verification files required to resolve D-06. Production behavior is read-only.
- **Instructions:** import the D-06 BOM; replace every Bitgongjakso-bound `project(...)` edge to zw3rk
  with an immutable accepted coordinate and correct scope; preserve Bitgongjakso-internal project edges;
  remove node-app/sibling/composite/local-jar fallbacks; lock and verify artifacts from clean caches.
- **Required tests:** wallet, relay, tools, fuzzer, and integration distributions/checks; deterministic
  local launch/help/fixture smokes; graph assertion of zero Bitgongjakso->zw3rk source-project edge in
  every configuration; missing artifact fails rather than falling back; zw3rk node build remains green
  with Bitgongjakso source excluded.
- **Acceptance:** the monorepo exercises the future zw3rk-to-Bitgongjakso artifact boundary before the
  cut, and the Bitgongjakso moved set builds without zw3rk source.
- **Stop:** the supported API lacks a relay/N2C/tool seam, a moved application still imports node-app
  internals, metadata/native/resource closure differs, or behavior changes.

### PKG-17A / PKG-17B — standalone external-consumer packaging and launch matrix

- **Class:** two SPARK verification passes with coordinator platform aggregation.
- **Lane:** G+H; published local-test repository read-only.
- **Depends on:** PKG-17A depends on PKG-16; PKG-17B depends on PKG-16C and PKG-16D and reuses both
  accepted fixtures.
- **PKG-17A write allowlist:** one new standalone fixture under
  `architecture-tests/external-consumer/**` with its own settings/build files; one exact runner under
  `scripts/test/kalxas-external-consumer-test.sh`; a Bitgongjakso-shaped companion fixture under
  `architecture-tests/external-consumer-bitgongjakso/**` and runner
  `scripts/test/bitgongjakso-external-consumer-test.sh`; and one coordinator-supplied unique report under
  `lode/reports/`. The fixture is tracked in Cardano Bean but is not included by the root
  `settings.gradle.kts` and cannot use its build logic. No source/build changes in producer modules.
- **PKG-17B write allowlist:** the accepted fixture/runner are read-only; write one separate D-06
  verification report under the coordinator-supplied `lode/reports/` path. A fixture defect stops and
  returns to a new PKG-17A branch.
- **Instructions:** PKG-17A creates a fresh temporary local Maven repository by invoking PKG-16 from a
  clean source checkout, never reusing its build output. PKG-17B retrieves the exact PKG-16B coordinates
  from D-06 with no local repository. Both use isolated task-specific `GRADLE_USER_HOME` values and the
  same Kalxas- and Bitgongjakso-shaped fixtures, compile representative sentry/index and wallet/relay/
  tool adapters, create distributions,
  resolve resources/native libraries, and launch-smoke every D-08 platform. Assert no sibling checkout,
  composite build, absolute path, unpublished jar, or fallback repository.
- **Required tests:** clean dependency cache where practical; compile/test/installDist; launch with
  `--help` or deterministic local fixture; dependency graph/size capture; Linux/macOS matrix per D-08;
  negative missing-version/checksum test.
- **Acceptance:** PKG-17A proves the release candidate before immutable publication; PKG-17B proves the
  exact durable coordinates afterward. Exact commands can move into cross-repository CI; distribution/runtime
  failures cannot hide behind compile success.
- **Stop:** any source substitution, machine-local path, undeclared native, snapshot/dynamic version,
  or unsupported platform ambiguity.

### PKG-18 — package and launch disposable Kalxas and Bitgongjakso trees

- **Class:** LEAD/integrator.
- **Lane:** G+H plus an explicit disposable directory; all structural packages pause for the rehearsal
  even though their source remains read-only.
- **Depends on:** green provisional PKG-06, PKG-06B, and PKG-06C; PKG-07C; PKG-09; the accepted
  PKG-10A/10B outcome; PKG-10C when D-03 requires code; PKG-16C/16D; PKG-17B; LEAN-01/LEAN-05 accepted
  separation for the Bitgongjakso leg; and the relevant decisions. Final D-01B acceptance occurs only
  after PKG-19B and each final manifest/catalog refresh.
- **Write allowlist:** `scripts/architecture/materialize-kalxas-rehearsal.sh`,
  `scripts/architecture/materialize-bitgongjakso-rehearsal.sh`;
  `config/architecture/kalxas-root-template/**`,
  `config/architecture/bitgongjakso-root-template/**`; one materializer test under `scripts/test/`;
  `mktemp -d` disposable trees or explicitly named throwaway repositories; and one coordinator-
  supplied report under `lode/reports/`. Existing product source/build files are read-only; any
  required fix stops this package and is reassigned. No source deletion and no remote creation.
- **Instructions:** materialize exactly the checked provisional Kalxas and Bitgongjakso manifests plus
  the zw3rk complement and repository-local root/build/Nix/workflow/config replacements. Both downstream
  trees consume pinned zw3rk artifacts; Bitgongjakso consumes offline Kalxas fixtures/contracts rather
  than source. Bring each owner's locks, schemas, fixtures, scripts, infra, and docs; scrub/check
  credentials, raw evidence, build output, absolute paths, sibling checkouts, and wrong-owner source;
  preserve executable bits and symlinks intentionally.
- **Required tests:** each manifest's missing/unintended/overlap negatives; clean Gradle/Worker builds; every accepted
  distribution package and local launch smoke; repository-local docs/contracts; `git status`/tracked
  path audit; secret scanner; source import/reverse-edge assertion; no deploy command executed.
- **Acceptance:** a disposable three-tree state exists that is sufficient for PKG-19; missing root
  conventions/config/scripts are enumerated by failing checks, not discovered during either real cut.
  The tracked materializer reproduces it from the accepted SHA/manifests; record all disposable commit/
  hash identities and retain the directories until both PKG-20 rehearsals complete or a fresh
  reproduction is verified.
- **Stop:** credentials/raw evidence/build output included, approved path omitted, unintended core path
  included, package/launch/native failure, or any command would mutate live/remote state.

### PKG-19 — simulate the three-repository compatibility matrix

- **Class:** SPARK for matrix mechanics with lead review.
- **Lane:** G plus disposable trees; production source/build files are read-only.
- **Depends on:** PKG-11, PKG-03B, PKG-04 deterministic
  current-format fixtures, PKG-18 disposable tree, and PKG-17B commands. PKG-12 mixed-version/
  retention behavior is deliberately not a source-cut dependency; it gates DEP-02, DEP-03, and
  DEP-04.
- **Write allowlist:** disposable-tree CI files and one coordinator-supplied unique matrix report under
  `lode/reports/`. Any durable CI/workflow change is a later exact A-lane package after the simulation.
- **Instructions:** run both downstream consumers against supported zw3rk current/previous artifacts;
  run zw3rk boundary changes against supported Kalxas and Bitgongjakso downstream suites; run
  Bitgongjakso wallet matches/handle and fork-tool `/v1/chain` clients against supported Kalxas current/
  previous providers; include Java/TS fixtures; use the exact PKG-16B D-06 coordinates with isolated
  clean caches for every positive matrix cell; allow a disposable local repository only for intentional
  negative/unit fixtures; prove dependency-closure path selection runs downstream on core contract
  changes.
- **Required tests:** all matrix cells required by D-08; intentional incompatible fixture fails the
  expected cell; missing artifact fails rather than falling back to source; clean cache/repository run;
  commands are portable to CI without secrets/live systems.
- **Acceptance:** all three future repositories know when an incompatible change is proposed; zw3rk is
  independently buildable; Kalxas has no Bitgongjakso source dependency; R1.12 has an executable local
  rehearsal and exact CI design owned end-to-end by Bitgongjakso.
- **Stop:** matrix relies on composite/sibling source, mutable version, live service, unsupported
  unowned compatibility cell, or cannot distinguish provider from consumer failure.

### PKG-19B — land durable three-repository workflow definitions

- **Class:** LEAD/integrator plus D-07 and D-12 owners for protected-check policy; not Spark.
- **Lane:** A+G+H; disposable/extracted tree templates are also leased exclusively.
- **Depends on:** green PKG-19, PKG-02B component closure, PKG-16B durable artifacts, D-07 and D-12
  ownership.
- **Write allowlist:** Cardano Bean downstream-compatibility workflow under `.github/workflows/`;
  Kalxas and Bitgongjakso workflow templates under
  `config/architecture/{kalxas,bitgongjakso}-root-template/.github/workflows/`;
  exact closure-selection/tests under `scripts/`; one workflow policy/runbook under `lode/runbooks/`.
- **Instructions:** convert the proven PKG-19 commands into durable workflows; make core boundary changes
  select the declared Kalxas and Bitgongjakso windows; make both downstream trees select immutable zw3rk
  coordinates; make Bitgongjakso select versioned Kalxas HTTP fixtures/providers; include Worker, JVM,
  wallet HTTP, `/v1/chain`, relay/N2C, and current-format fixture gates applicable to source ownership;
  use least permissions and explicit artifact inputs; name the checks D-07/D-12 will protect after
  remote creation.
- **Required tests:** workflow syntax; negative path selection; missing/mutable artifact failure;
  dependency-closure selection; local workflow-command reproduction; permissions/secret review; clean
  regenerated zw3rk, Kalxas, and Bitgongjakso trees contain their exact workflow files.
- **Acceptance:** workflow definitions are versioned in all three future trees before either cut.
  During each PKG-21 phase 1, its repository owner protects the named checks and observes them green
  before the old monorepo source is removed.
- **Stop:** workflow needs source substitution, broad write/deploy permission, live product secrets, or
  cannot be made required/protected by D-07/D-12.

### PKG-20 — final history-preserving rehearsals for both downstream repositories

- **Class:** LEAD/operator, local disposable repositories only.
- **Lane:** G plus exclusive program-wide disposable-repository rehearsal window.
- **Write allowlist:** fresh disposable repositories only; all tracked Cardano Bean files are read-only
  after D-01B. Return the runbook/evidence in the mandatory response/coordination ledger; persist a
  lode document only after the cut decision or by creating its path before the final D-01B freeze.
- **Depends on:** green PKG-18, PKG-19, and PKG-19B; an accepted repository-specific D-01B extraction
  tuple and its remote naming decision (no remote is created here).
- **Instructions:** choose and document the history-filter method/version; create fresh disposable
  clones/worktrees from the exact D-01B `BASE_SHA`; rehearse Kalxas first and Bitgongjakso separately;
  verify each manifest, resolved-set, root-template, and contract-catalog hash matches its accepted
  tuple; filter exact paths; add repository-local root replacements in separate commits; record old
  commit/tag -> filtered commit mappings; verify authors,
  executable bits, LFS/submodule status, file completeness, blob/secret exclusions, and the full
  three-repository build/CI matrix; rehearse each monorepo removal in a separate disposable branch
  without merging it.
- **Required tests:** PKG-18, PKG-19, and PKG-19B workflow materialization in fresh outputs; manifest
  counts; history sample/path audit; secret/raw-evidence/build-output scan; no cross-source project edge
  in any configuration; no production deployment diff; deterministic repeat or documented stable
  mapping.
- **Acceptance:** separate runbooks can reproduce the final local Kalxas and Bitgongjakso results from
  their accepted SHAs, with rollback and provenance mappings. Disposable repositories are clearly
  labeled and not pushed.
- **Stop:** history/path loss, unexpected credentials/evidence, non-reproducible mapping, build/CI
  failure, or source-removal branch changes deployment behavior.

### PKG-21K / PKG-21B — real Kalxas and Bitgongjakso source-ownership cuts

- **Class:** OWNER-authorized operator action; never autonomous Spark work.
- **Lane:** owner-declared freeze across the relevant D-01B moved/retained paths, root/workflow lanes,
  original plus destination repository, and remote branch administration; no other writer runs between
  that cut's phases.
- **Depends on:** all hard source-cut gates green, PKG-19B and the repository's PKG-20 accepted, its
  D-07 or D-12 owner/remote, scheduled freeze, rollback and communication plan. PKG-21K runs first;
  PKG-21B runs only after Kalxas is authoritative and the three-repository matrix is green.
- **Write allowlist:** in the new repository, exactly the D-01B moved-path set, accepted root template,
  durable workflows, ownership metadata, and navigation docs; in Cardano Bean, exactly the matching
  source deletions plus accepted navigation/contract pointers and retained workflow updates. The
  coordinator records the literal path lists and both repository SHAs before authorization.
- **Instructions:** owner supplies the exact remote/organization and authorization. Phase 1 creates/
  imports the accepted Kalxas or Bitgongjakso tree from one literal `CUT_SHA` equal to that D-01B/
  PKG-20 source SHA, protects branches/checks named by PKG-19B, and runs them against immutable zw3rk
  artifacts plus applicable Kalxas contracts; monorepo source remains present but frozen. The phase-1
  import is staging/non-authoritative: no moved-path source change may
  land in either repository between phases. Only after phase 1 is green does phase 2 remove the
  approved paths from the monorepo, land navigation/contract pointers, and run protected downstream
  checks. Record exact old/new commits and artifact state; prove no deploy; rollback on any gate failure.
- **Acceptance:** one authoritative location for every moved path, protected ownership, all three
  builds green from pinned artifacts/contracts, no split-brain duplicate writable source, and no live
  artifact/config change.
- **Stop:** any changed leased path after freeze, any gate regression, missing reviewer/owner, remote
  permission ambiguity, or deployment side effect. If phase 2 cannot proceed, abandon/archive the
  staging import as non-authoritative and keep the monorepo authoritative; do not allow two writable
  histories. Retain the monorepo if release ownership cannot be staffed.

## 10. Deployment-authority train — separate owner program

Do not start either deployment train merely because its PKG-21 cut completes. Each step requires an operator, rollback,
credential transfer, immutable artifact provenance, and an observation window. Move in this order:

| Package | Component | Prerequisites and unmistakable done condition |
|---|---|---|
| DEP-01 | Public API Worker | PKG-12B reader window and PKG-12C executable REST/stream/MCP contracts, old/new artifact mapping, credential owner, rollback; first new-repo deploy passes smoke/observability and old public route behavior |
| DEP-02 | Coordinator Worker | PKG-12 Java/TS fixture and R2-key compatibility, spool/claim window, credential owner, rollback; old agents work with new coordinator and supported reverse cell |
| DEP-03 | Sentry fleet | PKG-05 identity and PKG-12 compatibility, exact released image, regional canary, spool preservation, rollback; coverage/body-capture metrics stable through accepted window |
| DEP-04 | Ingest/enrichment/fork/validation | PKG-12 durable replay/mixed-version evidence, PKG-12B ClickHouse writer window, validators, rollback; supported old/new event batches replay without loss/duplication |
| DEP-05 | bean-index services | PKG-12B schema window, checkpoint/network-by-network validation and service rollback; index moves last; retained wallet `/matches` and `/handle` compatibility matrix stays green |

The Bitgongjakso deployment-authority train is separate and follows its own source cut:

| Package | Component | Prerequisites and unmistakable done condition |
|---|---|---|
| BDEP-01 | Wallet release | Named release/security owner, immutable zw3rk coordinates, Kalxas HTTP matrix, key/vault review, rollback/update channel; no node or Kalxas deployment changes |
| BDEP-02 | Relay swarm | Released zw3rk relay/follow artifacts, exact image, Fly credential owner, regional canary, network-follow/freshness/rollback gates; zw3rk node remains independently operable |
| BDEP-03 | Node/producer control plane | Versioned zw3rk node distribution/config/metrics contracts, host/credential owner, dry-run and rollback, supervised canary and observation window; no source cut changes the live producer |

Kalxas DEP-01..05 and Bitgongjakso BDEP-01..03 may advance only by their declared compatibility and
rollback dependencies, never merely because source moved. No Spark agent may execute a live DEP/BDEP
package.

## 11. Lean architecture train — independent value, not blanket source-cut gates

These packages should be scheduled after the boundary lanes they touch are stable. They may happen
before or after the source cut according to ownership, except where a hard gate above requires a seam.
LEAN cards are architecture themes/series, not copy-ready Spark assignments. Before issuing work, the
coordinator must decompose the selected stage into a suffixed implementation card with one exact
allowlist, commands, lane set, dependency row, and acceptance evidence. Never assign an entire LEAN
card to one agent.

### LEAN-01 — lean relay runtime and distribution, in serial stages

- **Class/lane:** LEAD, B+F plus A packaging lease; wait for relay/follow/fork/adoption hot-lane freeze.
- **Stage 1:** read-only closure/ownership map and characterization. Include
  `FollowPolicy.networkFollow`, `FollowDial`, `FollowSession`, `N2nFollowEngine`, shared window,
  reanchor/rollback, producer block-push coexistence, Fly `NETWORK_FOLLOW`, current bundle dependencies
  and size.
- **Stage 2:** extract the complete neutral node-side follow/relay SPI to an zw3rk-owned
  `node-follow-runtime` or other accepted supported Bean artifact; do not leave half of lifecycle/
  cancellation behind an application-internal type.
- **Stage 3:** extract neutral runtime values (`ConsumerRegistry`, diffusion/metrics/network/process
  descriptors as proven by the map), then create Bitgongjakso-owned `relay-runtime`/`relay-app`
  modules consuming only released zw3rk artifacts.
- **Keep in zw3rk:** node Mempool/ForgeLoop implementation and any adapter used by the running full node.
  Relay-specific consumers/providers, duplex/responders, upstream client, block-push client/feed, swarm,
  health, auth, and fleet tooling move only after their signatures no longer expose zw3rk internals.
- **Tests:** `RelayNetworkFollowTest`, `RelayFollowerTest`, `RelayServiceTest`, `RelaySwarmTest`;
  regressions 32, 33, all relay cases under 58, 87, relay cases under 101, 146, 172, 176, and 194;
  `cloud/relay-fly` `NETWORK_FOLLOW` entrypoint/environment parity; installDist launch; dependency
  allowlist and size ceiling.
- **Budget:** final relay distribution must exclude unrelated ledger-conway, Plutus, consensus,
  crypto-FFI, snapshot, zstd, node diagnostics, and producer tooling. Authentication crypto explicitly
  justified by the closure may remain.
- **Acceptance:** the relay source, distribution, Fly infrastructure, and relay runbooks are ready for
  the Bitgongjakso manifest; the zw3rk node has no compile/runtime dependency on them; both sides pass
  clean-checkout tests through immutable artifacts.
- **Stop:** network-follow/fork/freshness behavior changes, producer adapter leaks remain, dependency/
  size budget is not agreed before moves, current follow work is active, or a sibling source checkout
  is needed. Relay staying in the final zw3rk tree is not an accepted end state.

### LEAN-02 — split bean-index by responsibility

- **Class/lane:** LEAD, C, one structural agent for the series.
- **Depends on:** PKG-08B contract extraction. Coordinate with source-cut ownership so modules land on the side that
  will own them.
- **Series:** index-core contracts/domain; index-storage implementations/schema; projections/analytics;
  servers/transports; app composition; tools. Do not create a module per package.
- **Tests/budgets:** every stage preserves bean-index checks and distribution launch; dependency tests
  prohibit storage/server/app in contracts; sentry/benchmark consumers select only narrow artifacts;
  each stage is independently mergeable and revertible.
- **Stop:** a stage only moves packages without reducing dependencies/ownership ambiguity, two
  structural branches overlap, or source-cut work leases the same paths.

### LEAN-03 — decompose BeanIndexMain and RocksDbIndex

- **Class/lane:** two LEAD packages may be sequential or file-disjoint after LEAN-02 stabilizes; lane C
  still permits one structural merge at a time.
- **BeanIndexMain seams:** typed configuration; index runtime; projection assembly; server assembly;
  operational jobs. Preserve CLI/env precedence, startup order, failure propagation, and shutdown.
- **RocksDbIndex seams:** schema/metadata; read DAO; mutation/undo journal; analytics/cache;
  checkpoint/lifecycle. Characterize reopen, rollback, schema migration, checkpoint/admin, and crash
  recovery before moving logic.
- **Acceptance:** small declarative entrypoints/facades; behavior pinned by assembly/lifecycle and
  reopen/rollback equivalence tests; no simultaneous feature change.
- **Stop:** missing characterization, schema/rollback semantic change, or decomposition merely adds
  forwarding classes without ownership/dependency improvement.

### LEAN-04 — decompose FullNodeMain, then MultiPeerFollower

- **Class/lane:** separate LEAD packages, B; strictly serial with relay/follow/from-genesis work.
- **FullNodeMain first:** extract bootstrap/storage, validation, diffusion, follow/governor, and
  producer/Leios/Mithril/checkpoint lifecycle assemblies behind current typed configuration. Preserve
  startup/shutdown, option/env precedence, failure ownership, and metrics. Recompute seams from the
  current 4,044-line class rather than the historical 3,453-line snapshot.
- **MultiPeerFollower later:** only after direct tests cover session cancellation, fork choice,
  reconciliation, deep rollback/reanchor, stale-own-fork recovery, delivery/adopt-stuck/partition
  watchdogs, liveness shedding, and all-peers-stalled behavior. Extract session/factory,
  governor/stall state, reconciliation, and adoption/reanchor in small commits from the current
  4,706-line implementation.
- **Acceptance:** composition roots become declarative; concurrency/fork behavior unchanged; relevant
  regressions and integration smokes pass after each commit.
- **Stop:** active follow/watchdog/Leios RCA, flaky/missing characterization, changed thread/cancellation
  ownership, or concurrent edit to the same lifecycle wiring.

### LEAN-05 — supported tools distributions and execution contracts

- **Class/lane:** LEAD/integrator; B+C+F depending on one side at a time, plus A packaging lease.
- **Instructions:** inventory all 38 node and 15 index production mains as runtime root, supported
  operator tool, diagnostic/RCA, benchmark, or obsolete; assign a documented execution contract;
  create a small number of `node-tools`/`index-tools` source sets or distributions; include current
  `EtaRefoldMain`, `VoteMissReport`, `RelayFreshnessSpikeMain`, `LedgerCheckpointRealDbSoak`,
  `BlockCaptureMain`, `NetworkForkMain`, `SentryAdoptionMain`, and `N2NAdoptionMain`; classify the
  passive sentry tools and operator-facing active N2N analysis in the Bitgongjakso set, while keeping
  only running-node fork choice/adoption correctness in zw3rk; put index-only tools in Kalxas; retain
  node-algorithm microbenchmarks with zw3rk and move cluster/integration performance harnesses to
  Bitgongjakso; preserve public task/script aliases.
- **Tests:** every supported tool help/local-fixture smoke; distribution contents/dependencies;
  production images exclude tool entrypoints; runbook commands stay valid.
- **Stop:** overlapping relay/FullNode/Leios/from-genesis/profile work, operator tool would become
  unavailable, or package-per-command proliferation.

### LEAN-06 — QueryIndex capabilities and backend contracts

- **Class/lane:** LEAD, C after index structural work.
- **Instructions:** build one contract suite across all four real backends; make unsupported operations
  explicit; then either remove empty/no-op defaults or split UTxO/history/metadata/assets/account/
  protocol capabilities. Extend `BackendCapabilities` only when it reflects executable behavior.
- **Acceptance:** every real backend passes the same required capability contract; a future backend
  cannot silently inherit an empty result for a required operation; consumers request only capabilities
  they need.
- **Stop:** tests expose real backend disagreement; resolve as a product correctness decision before
  interface refactoring.

### LEAN-07 — complete or retire placeholder modules

- **Class:** OWNER/LEAD decision first; only the accepted single-consumer implementation may become a
  bounded Spark package.
- **bean-commons:** it is currently load-bearing only through the passive fork-oracle closure.
  Characterize both uses, then move the module with Bitgongjakso unless a fresh census finds an zw3rk
  node consumer. Keep it pure JDK and narrow; never publish it as an zw3rk/Kalxas shared utility merely
  to avoid giving the current consumers an owner.
- **ledger-api:** either obtain real consumers for a supported era/ledger seam or move `BootstrapMode`
  to node configuration and remove the one-enum module. This is an owner/API decision, not a module-
  count exercise.
- **Acceptance:** production consumer plus focused security/failure tests, or clean graph removal with
  all callers/tests green.

### LEAN-08 — make test, script, and evidence contracts leaner

- **Class/lane:** separate bounded packages; A for shared build/Make/CI, otherwise script ownership.
- **Baseline first:** repair the existing docs/link/frontmatter failures independently; perform the
  overdue tech-debt sweep before advancing `.tech-debt-baseline`—never merely change the baseline SHA.
- **Tests:** unit lane is deterministic and never silently skips for missing operator state; integration,
  diagnostics, soak, and JMH are explicitly invoked and visible.
- **Scripts:** classify before consolidating: zw3rk node build/conformance/release; Bitgongjakso node,
  wallet, relay, forge, fork, integration and operations; Kalxas index/sentry/ClickHouse/API. Consolidate
  only within the owning product behind regressions; do not create a cross-repository generic shell
  helper library for trivial `usage`/`die`.
- **Make/artifacts:** retain Make as a thin discoverable dispatcher; preserve the completed NUL removal
  and expanded build/workflow text-integrity guard; remove only separately reproduced duplicate lint
  work; use content-addressed external storage plus hashes/manifests for future large raw captures/
  generated presentations while retaining small authoritative fixtures in Git.
- **Stop:** cleanup mixes with source-cut critical paths, deletes authoritative evidence without
  reproducible provenance, or hides a previously visible long-running test.

## 12. Evidence-return template for every package

Every agent's returned response must contain the headings below, in this order. This response is the
default “agent handoff”; it does not imply permission to create a repository file. A high-context or
blocked package creates/updates a lode handoff only when its card and coordination-ledger allowlist name
one unique path explicitly. The coordinator rejects responses that replace evidence with narrative
confidence.

1. **Assignment:** package ID/title, coordinator, lane lease, allowlist, forbidden paths.
2. **Repository state:** original `BASE_SHA`, branch, worktree, final tip SHA, final
   `git status --short --branch`.
3. **Commits and paths:** ordered commits with subjects, exact changed paths, `git diff --stat
   BASE_SHA..TIP`, and confirmation that every path is allowlisted.
4. **Requirement mapping:** one row per package acceptance statement with command/artifact/result.
5. **Red/green evidence:** exact failing command/output reason before implementation and exact passing
   command/output after it. For characterization-only work, use “current behavior captured” and show
   the negative/malformed cases instead of inventing a code failure.
6. **Verification log:** every exact command, exit status, meaningful counts, platform/environment;
   distinguish targeted pass, integrated gate not run, and known baseline failure.
7. **Dependency/API/artifact evidence:** before/after project/import graph, exported surface changes,
   distribution contents/size, fixture hashes, or local artifact coordinates as applicable.
8. **Behavior and compatibility:** what is intentionally unchanged; matrix cells exercised; any
   production/runtime/deployment action explicitly state **none** unless owner-authorized.
9. **Gaps and decisions:** unresolved decision ID, changed leased path, skipped test with reason and
   acceptance impact, follow-up package; no vague “future work.”
10. **Integrator instructions:** owner/external configuration still required, safe merge order,
    post-merge commands, and worktree cleanup. A package may not return a knowingly unbuildable branch
    or defer compile-required settings/module metadata to a follow-up “integration delta.”

## 13. Coordinator merge protocol

For each returned package, the coordinator must perform these steps in order:

1. Confirm package base, lane, allowlist, clean status, and that no destructive/live action occurred.
2. Reproduce the focused negative and positive evidence in the agent worktree.
3. Compare every changed path with master since `BASE_SHA`. If a leased path changed, require an
   authorized rebase and full rerun. A semantic conflict rejects the package for redesign.
4. Review diff and commit boundaries. Reject opportunistic changes, hand-edited generated output, broad
   wildcard ownership, or weakened tests.
5. Before any authorized rebase, create the transient backup branch required by CLAUDE.md using the
   coordinator-supplied unique `backup/<slug>` name and record its SHA in the ledger. In the agent
   worktree, rebase on current local master only when safe and requested. Confirm clean status and rerun
   all package acceptance commands plus the complete integrated gate that would run after landing. Do
   not fast-forward a branch whose integrated gate is red.
6. In the primary worktree, require no overlapping staged/unstaged/untracked change and verify any
   unrelated dirty state is preserved; the coordinator may impose a stricter clean-tree policy for this
   program. Merge with
   `git -C /Users/angerman/Projects/iohk/cardano-bean merge --ff-only <branch>`. The coordinator—not the
   agent—performs this merge.
7. Run master-only postchecks: package smoke, relevant lane/component check, `git diff --check`, lode/
   index checks if docs changed, then the integrated dependency-closure check. If any post-ff check fails,
   block all further merges. Never reset master. Create an owner-reviewed dedicated `revert/<slug>`
   branch, revert the exact landed commits in reverse order, run the full gate, ff-merge the recovery,
   and record failed/recovery SHAs and evidence in the ledger.
8. Record merged SHA/evidence in the coordination handoff. After the integrated gates are green, remove
   the merged worktree, delete the merged feature branch and its transient backup branch, verify they
   are gone, record cleanup, then release every lane. If integration fails, retain the backup/worktree
   for diagnosis and keep the lease active.

Never merge concurrent sibling branches based before the first shared-integration-file change when both
edit that file. Reassign those deltas to one integrator branch. A later serial package may edit the same
file only after rebasing onto the prior merged change and rerunning the combined gate. Never resolve a
semantic conflict by taking “ours” or “theirs” wholesale.

## 14. Program-level stop conditions

Stop the affected package or stage immediately when any condition below holds:

- baseline target fails unexpectedly; preserve and report the exact baseline instead of fixing outside
  scope;
- master changed a leased path; rebase/retest only with coordinator approval, otherwise stop;
- a required D-01A/D-01B, D-02A/D-02B, D-03..D-08, D-10, or D-12 decision is unresolved, or the
  exact D-09/D-11 closure contradicts the accepted three-owner direction;
- an exported artifact exposes types outside the accepted allowlist;
- at or after PKG-16C/the source-cut gate, any moved/retained source-project edge survives in compile/
  runtime/test/processor/service/native/distribution closure; at any stage a sibling checkout, Gradle
  composite substitution, absolute path, or dynamic/snapshot version is required;
- installDist, launch, native/runtime resolution, fixture compatibility, or a required supported matrix
  cell fails;
- version, retention window, security owner, credential owner, signing/provenance, or rollback is
  undefined;
- a migration is destructive or lacks read/write compatibility and recovery evidence;
- a dry extraction includes credentials, raw operational evidence, build output, unintended core, or
  omits an approved path;
- an action would tag, push, publish, create a remote, deploy, access live secrets/infrastructure, or
  modify active RCA/producer/fleet work without explicit owner authority;
- source-cut gate fails: retain the monorepo and continue useful internal boundary work;
- deployment gate fails: retain deployment authority in the existing repository while source ownership
  and contract work remain intact.

## 15. Suggested coordinator schedule

With one coordinator plus three implementation slots:

Rows 0A through 2G below preserve the original dependency sequence and are complete; do not reissue
them. The immediate post-consumer R3 schedule is:

| Current step | Slot 1 | Slot 2 | Slot 3 | Coordinator / gate |
|---|---|---|---|---|
| R3-NEXT-1 | PKG-01B | read-only reviewer | IDLE — G/H conflict | merge only after stale-inventory negative proof |
| R3-NEXT-2 | B02-FUZZER-N2C | read-only reviewer | IDLE — B/F conflict | lease exact ten rows and literal paths; prove facade sufficiency first |
| R3-NEXT-3 | mandatory census refresh | fan-out reviewer | manifest-closure reviewer | serialize G/H integration; preserve closed authority |
| R3-NEXT-4 | PKG-11 | public-contract reviewer | IDLE — F conflict | refresh the census again only if production paths drift |

B03 remains blocked on LP-DEC. PKG-11 and B02 never run concurrently because both hold F.

| Step | Slot 1 | Slot 2 | Slot 3 | Coordinator / gate |
|---|---|---|---|---|
| 0A | IDLE — coordinator setup | IDLE — coordinator setup | IDLE — coordinator setup | create ledger and land currently decidable PKG-00/D rows; release G/H |
| 0B | PKG-00B baseline | IDLE — G conflict | REVIEWER | starts only after 0A releases G |
| 1A | PKG-01 dependency truth | PKG-03 wallet HTTP | PKG-04 sentry wire | requires D-10 and D-08; reproduce/merge |
| 1B | PKG-01B generated inventory | PKG-02 Worker CI | PKG-03B `/v1/chain` characterization or IDLE | Only run all three when PKG-02 and PKG-03B have exact disjoint E paths; coordinator reviews/merges serially |
| 1C | PKG-06 Kalxas manifest | IDLE — A/H conflict | REVIEWER | requires D-01A; result remains provisional |
| 1D | PKG-06C Bitgongjakso/zw3rk manifests | IDLE — A/F/G/H conflict | REVIEWER | consumes relay/tool closure evidence; result remains provisional |
| 1E | PKG-06B three-owner contract catalog | IDLE — G/H conflict | REVIEWER | deploy rows may name future producing packages |
| 1F | PKG-02B component CI | IDLE — A/H conflict | REVIEWER | consumes PKG-06B; closure lanes become authoritative |
| 1G | PKG-07 API census | IDLE — G/H conflict | REVIEWER | covers both downstream consumers; requires D-02A; D-02B remains blocked |
| 1H | PKG-07C accidental/test closure | IDLE — C/D/H conflict | REVIEWER | remove `testkit`/unpublishable edges; inventory supported core conversions |
| 2A | PKG-08A DEX capability | PKG-05A release matrix | REVIEWER | C and A/D/H disjoint only if exact leases do not overlap |
| 2B | PKG-08B DEX artifact | IDLE — A/C/D/H conflict | REVIEWER | atomic structural branch |
| 2C | PKG-15 sentry app contracts | IDLE — A/D/H conflict | REVIEWER | atomic branch when new module |
| 2D | PKG-09 Leios profile | IDLE — C/G/H conflict | REVIEWER | destination fixed by D-04A |
| 2E | PKG-14 neutral TxRef | PKG-12 sentry compatibility | REVIEWER | B and D disjoint; PKG-12 may defer to deploy train |
| 2F | PKG-13A N2C core facade | IDLE — B conflict | REVIEWER | core hot-lane freeze |
| 2G | PKG-13B wallet adapter | PKG-13C index adapter | REVIEWER | F and C disjoint; both depend on 13A |
| 2H | PKG-11 HTTP policy | PKG-12C public API contracts | REVIEWER | F/C and E disjoint; PKG-11 after 13B/C |
| 2I | PKG-10A from-genesis characterization | PKG-12B ClickHouse migrations | REVIEWER | B/C and E/H disjoint |
| 2J | PKG-10B if code required | IDLE — A/B/C/H conflict | REVIEWER | exact accepted D-04B design only |
| 2K | PKG-10C if D-03 requires code | IDLE — C/(A/B) conflict | REVIEWER | security owner review |
| 2L | Serial PKG-01/01B/06/06B/06C/07 refresh | OWNER D-02B review | REVIEWER | classify new modules/paths; both D-01B tuples remain provisional until after PKG-19B |
| D1 | PKG-05B Nix/package | IDLE — A/D/H conflict | REVIEWER | deploy-readiness train; may be deferred |
| D2 | PKG-05C release/Fly dry-run | IDLE — A/D/H conflict | REVIEWER | no release/deploy occurs |
| 3A | PKG-16 local publication | IDLE — A/B conflict | platform reviewers | freeze root/core build lanes |
| 3B | PKG-17A local external consumer | REVIEWER | platform reviewers | must pass before immutable publication |
| 3C | PKG-16B durable publication | IDLE — owner action | platform reviewers | exact D-06 authority; remote immutable retrieval |
| 3D | PKG-16C Kalxas coordinate conversion | IDLE — A/C/D conflict | REVIEWER | Kalxas moved modules consume D-06 coordinates |
| 3D2 | PKG-16D Bitgongjakso coordinate conversion | IDLE — A/B/F conflict | REVIEWER | runs after relay/tools separation; Bitgongjakso consumes D-06 coordinates |
| 3E | PKG-17B durable consumer | REVIEWER | platform reviewers | same fixture against exact D-06 coordinates |
| 3F | PKG-18 materialized disposable three-tree state | REVIEWER | platform reviewers | provisional manifests/catalog; stop on missing input |
| 3G | PKG-19 three-repository matrix | REVIEWER | platform reviewers | must complete before PKG-19B |
| 3H | PKG-19B durable workflows | IDLE — A/G/H conflict | REVIEWER | definitions land in all three templates before final freeze |
| 3I | Final PKG-01/01B/06/06B/06C rerun | OWNER D-01B reviews | REVIEWER | freeze separate Kalxas and Bitgongjakso tuples |
| 3J | PKG-20K Kalxas history rehearsal | REVIEWER | IDLE — program freeze | consumes exact Kalxas tuple; prepares PKG-21K |
| 3K | PKG-20B Bitgongjakso history rehearsal | REVIEWER | IDLE — program freeze | consumes exact Bitgongjakso tuple; prepares PKG-21B after 21K |

Rows are serial. Agents in the same row may run concurrently only where shown; `IDLE — <reason>` is an
intentional safety state, not unused capacity to fill with overlapping work.

## 16. Final acceptance checklist

Before recommending the owner authorize PKG-21K or PKG-21B, the coordinator must answer **yes** and
link evidence
for every item:

- [ ] D-01A/B, D-02A/B, D-03..D-08, D-10, and D-12 are accepted with named owners; D-09/D-11 exact
      closures match the accepted direction; no relevant TBD remains.
- [ ] Every current Gradle project (29 at the review baseline plus any approved new module) and every
      direct/resolved compile/runtime/test/processor/service/native/distribution project edge is
      discovered and classified.
- [ ] Checked Kalxas, Bitgongjakso, and zw3rk-retained manifests fail on missing, overlapping,
      unclassified, and unintended paths; each D-01B tuple records exact hashes and zero unresolved
      conditional paths.
- [ ] PKG-06B catalog contains every hard source contract with owner, baseline, window, and executable
      positive/negative test; no hard row is unresolved.
- [ ] `from-genesis-indexer`, Leios profile, submit gateway, checkpoint admin, Java coordinator, all 38
      node-app mains, relay sources, forge/fork tools, benchmark/test roots, and root ops/scripts have
      explicit ownership.
- [ ] Retained zw3rk bean has no production compile/runtime dependency on moved Kalxas or Bitgongjakso
      source, and no moved project needs an zw3rk sibling checkout in any build/test/runtime/package
      configuration.
- [ ] Supported core type/package allowlist and version policy are accepted.
- [ ] Immutable aligned artifacts/BOM, metadata, checksums/signing, SBOM/provenance, and retention are
      owned, non-overwritable, reproducible, and durably retrievable from D-06 by clean machines.
- [ ] Standalone consumers compile, package, resolve native/runtime dependencies, and launch on every
      supported platform without source substitution.
- [ ] Bitgongjakso wallet against Kalxas matches/handle mixed-version matrix is green.
- [ ] Kalxas `/v1/chain` provider/Bitgongjakso consumer fixtures and mixed-version matrix are green,
      including fail-soft absent-window and malformed/oversized response behavior; zw3rk active fork
      choice has no Kalxas dependency.
- [ ] PKG-04 JVM-only event/batch/spool fixtures and actually shared Java/TypeScript
      Claim/Bloom/BodyKeys/body-identity fixtures are deterministic and green. PKG-12 mixed-version/
      retention evidence is tracked separately as mandatory before DEP-02/03/04.
- [ ] Kalxas and Bitgongjakso disposable trees contain their root/build/Nix/workflow/config/script/doc/
      infrastructure inputs and no credential/raw-evidence/build-output/wrong-owner path; the zw3rk
      complement is a complete Bean node tree.
- [ ] All three repositories' dependency-closure and compatibility matrices are green from clean
      checkouts without sibling source.
- [ ] PKG-19B durable workflow definitions are present in all three future trees, use immutable D-06
      artifacts/contracts, have negative selection tests, and name the checks D-07/D-12 protect.
- [ ] Final history rehearsal preserves approved paths/history and has a reproducible provenance map.
- [ ] Source removal changes no deployed artifact/config and the cut runbook includes rollback.
- [ ] Kalxas and Bitgongjakso repository/release/security/operations ownership is staffed. If either is
      not, retain that source in the monorepo.

Passing this checklist means a source-ownership cut is technically and operationally defensible. It
does not authorize a deployment-authority transfer; DEP-01..DEP-05 and BDEP-01..BDEP-03 remain
separate gates.
