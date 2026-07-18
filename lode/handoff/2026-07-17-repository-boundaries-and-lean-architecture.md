---
type: Report
title: "Repository boundaries and lean architecture review"
date: 2026-07-17
---

# Repository boundaries and lean architecture review — handoff

## Landing state

- The original review landed on master in commit f5f93b980.
- The 2026-07-18 reconciliation and execution plan were prepared on branch
  `plan/architecture-execution-2026-07-18` in worktree
  `/Users/angerman/Projects/iohk/bean-architecture-execution-plan`.
- Evidence baseline: full review at c2c1b1ce2d024e026e8a33db5b5b84955aa1c376, first reconciled
  through 27453aa06d557356c23259c5d205e54ca6e27a6d, and updated through current local master
  5125dc37b1b1904009671eeb511501b117078354.
- Scope was read-only analysis plus documentation. No production/test code, build configuration,
  deployment configuration, live service, or infrastructure state was changed.
- The 2026-07-18 plan/reconciliation branch is not merged or pushed by this handoff.

## Read first

1. [Repository boundaries and lean architecture report](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
2. [Kalxas platform state of the union](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
3. [Node/relay/sentry deep review](../reports/2026-07-13-node-relay-sentry-deep-review.md)
4. [Deep code/security review](../reports/2026-07-15-deep-code-security-review.md)
5. [G2 remediation landing state](2026-07-16-remediation-landing.md)
6. [Multi-agent repository-boundary execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
7. [Execution-plan handoff](2026-07-18-repository-boundaries-execution-plan.md)

## Accepted review state

The review recommends a broad, two-repository end state:

- Cardano Bean retains the correctness core, node, producer, relay, wallet for now, and core tests/tools.
- Kalxas owns bean-index, all sentry modules, the coordinator and public API Workers, ClickHouse
  product contracts, product deployment definitions, and Kalxas documentation.

The recommendation is conditional on boundary-hardening prerequisites. Current master has no published
core artifact/BOM boundary, has reverse/application-module dependency leaks, and relies on colocated
Java/TypeScript/SQL/HTTP contracts. Therefore:

- land prerequisites in the monorepo;
- make one rehearsed, history-preserving source-ownership cut;
- do not deploy as a side effect of moving source;
- transfer deployment authority later, component by component, with rollback and provenance.

No other repository should be created in the same migration. Wallet is a later product decision. Relay
should first become a lean in-repo application distribution. Index and sentry should remain together in
the broad initial Kalxas repository unless stable later consumers and owners justify another split.

The 2026-07-18 delta does not change that verdict. It adds no Kalxas path or Gradle project edge. The
new wallet CLI raises the value of the shared N2C seam, deployed relay network-follow strengthens the
retained-core decision and adds acceptance criteria to the relay distribution, new eta/Leios
diagnostics raise the priority of a supported node-tools distribution, and the deployed #199 producer
fix further reinforces that producer correctness plus darwin-2 operations remain with Cardano Bean.

## Blockers and pickup points

Implementation has not begun. The source cut must not begin until the report's hard gates and the new
plan's final acceptance checklist are satisfied. Internal Kalxas cleanup can continue before or after
source ownership but must precede the affected deployment-authority cutover. The immediate pickup
points are:

1. approve the canonical Kalxas path/ownership ADR;
2. make dependency-direction enforcement discover and classify all 29 Gradle projects;
3. inventory and version the Java, CBOR, TypeScript, SQL, HTTP, artifact and infrastructure contracts;
4. define the supported core API/dependency budget, then prove signed Cardano Bean artifacts and an
   aligned BOM can package and launch an external consumer on supported platforms;
5. independently remove sentry-ingest's dependency on the whole bean-index application as lean/
   deployment-readiness work; this internal Kalxas cleanup is not by itself a hard source-cut gate;
6. assign from-genesis-indexer, index Leios profiling, transaction submission and the Java coordinator;
7. add downstream compatibility CI for the declared support window, including wallet matches/handle
   HTTP contracts;
8. execute the plan's first bounded Spark train with exclusive path leases;
9. dry-run the filtered-history source cut before opening the real repository migration.

## Verification

The report was reconciled against current master rather than copying stale findings. In particular, it
records MultiPeerConfig as completed groundwork rather than repeating the retired mutable-setter TODO.

Documentation verification for this branch should include:

    git diff --check
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

Observed on 2026-07-17 and confirmed unchanged before the 2026-07-18 documentation update:

- git diff --check: pass;
- bash scripts/lode-index.sh --check: pass;
- docs-check: the two new documents and generated indices are accepted, but the repository-wide gate
  remains red on unrelated baseline issues: two broken links in
  2026-07-16-remediation-landing.md (the missing remediation implementation handoff and the old code
  security report name), and missing frontmatter in the newly landed
  research/consensus/follow-stall-all-peers-wedge.md. These were not modified because this review was
  documentation-only and they belong to other active workstreams.

## Next safe move

Review the 2026-07-18 execution plan, then accept or amend the currently decidable D-01A, D-02A, and
D-03 through D-10 rows plus R0.1, the canonical boundary ADR decision. Do not create the Kalxas
repository or move source yet. Once the relevant owner
decisions are accepted, issue PKG-01, PKG-03, and PKG-04 to three disjoint Spark agents using the plan's
prompt header, lane leases, evidence template, and stop conditions. The coordinator alone integrates
their branches with ff-only merges.
