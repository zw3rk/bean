---
type: Handoff
title: "Repository boundaries and lean architecture review"
date: 2026-07-17
---

# Repository boundaries and lean architecture review — handoff

## Landing state

- Review branch: review/architecture-extraction-2026-07-17.
- Review worktree: /Users/angerman/Projects/iohk/bean-architecture-extraction-review.
- Evidence baseline: full review at c2c1b1ce2d024e026e8a33db5b5b84955aa1c376, reconciled through
  current master c90c88ed3a00e4a1b7d32bb8c56f9e945b9518f1.
- Scope was read-only analysis plus documentation. No production/test code, build configuration,
  deployment configuration, live service, or infrastructure state was changed.
- The report and this handoff are not merged or pushed by this handoff.

## Read first

1. [Repository boundaries and lean architecture report](../reports/2026-07-17-repository-boundaries-and-lean-architecture.md)
2. [Kalxas platform state of the union](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
3. [Node/relay/sentry deep review](../reports/2026-07-13-node-relay-sentry-deep-review.md)
4. [Deep code/security review](../reports/2026-07-15-deep-code-security-review.md)
5. [G2 remediation landing state](2026-07-16-remediation-landing.md)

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

## Blockers and pickup points

No implementation is blocked; implementation was outside this review's scope. The source cut must not
begin until the report's explicitly identified hard gates are satisfied; internal Kalxas cleanup can
continue before or after source ownership but must precede the affected deployment-authority cutover.
The most immediate pickup points are:

1. approve the canonical Kalxas path/ownership ADR;
2. make dependency-direction enforcement discover and classify all 29 Gradle projects;
3. inventory and version the Java, CBOR, TypeScript, SQL, HTTP, artifact and infrastructure contracts;
4. define the supported core API/dependency budget, then prove signed Cardano Bean artifacts and an
   aligned BOM can package and launch an external consumer on supported platforms;
5. remove sentry-ingest's dependency on the whole bean-index application;
6. assign from-genesis-indexer, index Leios profiling, transaction submission and the Java coordinator;
7. add downstream compatibility CI for the declared support window, including wallet matches/handle
   HTTP contracts;
8. dry-run the filtered-history source cut before opening the real repository migration.

## Verification

The report was reconciled against current master rather than copying stale findings. In particular, it
records MultiPeerConfig as completed groundwork rather than repeating the retired mutable-setter TODO.

Documentation verification for this branch should include:

    git diff --check
    bash scripts/lode-index.sh --check
    nix develop --accept-flake-config -c make docs-check

Observed on 2026-07-17:

- git diff --check: pass;
- bash scripts/lode-index.sh --check: pass;
- docs-check: the two new documents and generated indices are accepted, but the repository-wide gate
  remains red on unrelated baseline issues: two broken links in
  2026-07-16-remediation-landing.md (the missing remediation implementation handoff and the old code
  security report name), and missing frontmatter in the newly landed
  research/consensus/follow-stall-all-peers-wedge.md. These were not modified because this review was
  documentation-only and they belong to other active workstreams.

## Next safe move

Review and accept or amend R0.1, the canonical boundary ADR decision. Do not create the Kalxas
repository or move source yet. Once the path inventory and ownership decisions are accepted, implement
R0.2-R1.12 inside Cardano Bean in small, independently verified changes and use the report's done
criteria as the extraction gate.
