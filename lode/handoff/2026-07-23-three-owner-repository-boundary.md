---
type: Report
title: "Three-owner repository boundary — execution handoff"
date: 2026-07-23
---

# Three-owner repository boundary — execution handoff

> **Execution update:** preparation was instantiated later on 2026-07-23 at
> `1e24d1e5c903b655edc556e50e39206e7f14a6be`. Read the
> [scoped execution dossier](../reports/2026-07-23-three-owner-split-scope-and-execution.md) and
> [coordination ledger](2026-07-23-repository-boundary-coordination.md) first. The three historical
> documentation failures recorded below were repaired in `1e4620010`; `make docs-check` is green.

## Landing state

- The owner-directed three-way boundary report and execution-plan rewrite were committed as
  `8962030486a28c6ddfb855fc8298124123ac96be` and fast-forwarded into local `master`.
- Its integration base was `874bea30e01357c5965ed27751e54b142edd21a5`. The boundary was rechecked
  after the interrupted Mempool profile and relay-heartbeat work were recovered; the accepted
  post-recovery source basis before this documentation refresh is
  `2a62baab511fde52b3e46726b2703bdbd52fbc4d`.
- Scope was read-only source/build/workflow/config/infrastructure inspection plus documentation. No
  production/test/build behavior, artifact, remote, live service, deployment, credential, database,
  DNS, infrastructure, release, or tag changed.
- Nothing was pushed. The recovered worktrees, temporary backups, and their merged branches were
  removed after verification; ambiguous historical worktrees remain preserved and classified.

## Read first

1. [Three-owner boundary](../reports/2026-07-23-three-owner-repository-boundary.md)
2. [Updated execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
3. [Current-state code audit](../reports/2026-07-23-repository-boundaries-current-state-refresh.md)
4. [Pre-split worktree audit](2026-07-23-pre-split-worktree-audit.md)
5. [Mempool scalability handoff](2026-07-23-mempool-scalability-profile.md)
6. [Historical architecture report](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
7. [Prior two-owner handoff](2026-07-23-repository-boundaries-execution-refresh.md)

## Accepted owner direction

- zw3rk owns the Bean node: protocol, ledger, consensus, storage, node runtime, production block
  forging, and source-owned correctness/conformance tests.
- Bitgongjakso owns wallet, relay swarm, the operational control plane, integration/system testing,
  setup/deploy/manage/monitor scripts, forge operations/reporting, fork analysis/utilities, and node
  operations infrastructure.
- Kalxas owns sentries, indexer, ClickHouse, coordinator/public data APIs, analytics, and Kalxas
  operations infrastructure.
- Core block production remains zw3rk; external adoption oracles, CSV/report generation, fleet checks,
  and forge automation are Bitgongjakso.
- Running-node fork choice, rollback, reanchor, and peer governance remain zw3rk; passive `/v1/chain`
  clients, DAG/divergence explanation, adoption analysis, and operator-facing scans are Bitgongjakso;
  the `/v1/chain` provider remains Kalxas.
- Repository-local unit/property/conformance/component/release tests remain with their source owners.
  Bitgongjakso owns the immutable-artifact, three-repository end-to-end orchestration.
- Use separate rehearsed cuts: Kalxas first because its current boundary is more module-aligned;
  Bitgongjakso second after `node-app` relay/tools and repository-global operational material have clean
  supported seams. Deployment authority is a separate later program.

## Current physical constraints

- The dependency checker covers only 19 of 29 projects.
- `node-app` contains 38 production mains and 89,240 main-source Java lines.
- `node-app/.../relay` contains 53 production classes/13,557 lines and directly mixes relay runtime,
  swarm behavior, health, auth, fleet utilities, and node adapters.
- `node-app/.../forge` contains 24 classes/5,946 lines and mixes the core producer with adoption and
  reporting clients; it cannot move as a whole.
- `node-app/.../forkoracle` contains 10 classes/984 lines. Its passive closure is Bitgongjakso-bound.
- `bean-commons` has only two current production uses, both in that passive closure; move it with
  Bitgongjakso unless a fresh package-base census finds a real zw3rk node consumer.
- `from-genesis-indexer` is Kalxas-bound but still composes `node-app + bean-index + storage`; its
  supported sync seam or retirement remains a pre-cut design gate.
- The recovered exact-N Mempool/JFR benchmark harness is zw3rk-bound core-performance evidence.
  Heartbeat-derived relay wavefronts and their scraper/plot/test pipeline are Bitgongjakso-bound
  relay-monitoring assets.

## Blockers and pickup points

1. Appoint the coordinator and record a fresh literal `BASE_SHA` and exclusive lane leases.
2. Land PKG-00's three-owner ADR and name the still-missing D-07/D-12 repository, release, security,
   integration-control-plane, and operations owners. D-09/D-11 are directionally resolved; their exact
   checked closures are not.
3. Accept D-10 and make the 29-project dependency inventory truthful before trusting architecture
   success output.
4. Run the exact baseline dossier, then characterize wallet HTTP, `/v1/chain`, sentry wire, relay/follow,
   node tool roots, and the active hot correctness paths.
5. Build separate checked Kalxas, Bitgongjakso, and zw3rk-retained manifests. Do not use whole-tree
   wildcards for `node-app`, `scripts`, `lode`, `cloud`, or repository roots.
6. Establish and publish the supported zw3rk BOM/artifacts before converting either downstream build.
7. Do not issue relay, producer, follow, fork, replay, checkpoint, Mithril, Mempool, or FullNode
   structural work until the coordinator records a quiet window and current regression closure.
8. Do not create remotes, move/remove source, publish, deploy, transfer credentials, or modify live
   infrastructure without the explicit later gates.

## Verification

Verified for the three-owner documentation change:

    git diff --check master...HEAD
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

The diff and generated-index predicates were green for this historical documentation change. Its
three then-existing documentation failures were repaired separately in `1e4620010`; the clean-slate
audit records the green current gate. Do not advance `.tech-debt-baseline` merely because that
documentation repair landed.

## Next safe move

The next safe move is coordinator setup, PKG-00/PKG-00B, and the architecture-truth/characterization
train. Treat the three-owner report as the ownership authority and the execution plan as the package
authority. Recompute counts and closures at the assigned base; the values above describe the audited
state and are not permanent constants.
