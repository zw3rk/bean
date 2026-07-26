---
type: Report
title: PKG-06B Repository Boundary Contract Catalog
date: 2026-07-27
---

# PKG-06B repository boundary contract catalog

## Landing state

- Base: `cbc1b6fcd57af9c509ad4123747c5f3b0435a781`.
- Branch: `split/pkg06b-boundary-contracts-cbc1b6fcd`.
- Test-fixture retirement follow-up: base
  `02e6c91d7a2a9365c0c9b6bddf257fdd0fae0d69`, branch
  `split/retire-test-fixture-contract-02e6c91d7`.
- Merge, push, publication, and deployment: not performed.
- Canonical inventory:
  `config/architecture/repository-boundary-contracts.tsv`.
- Checker: `scripts/check-repository-boundary-contracts.sh`.

## Scope and evidence

The catalog has 48 stable contract IDs across the source API, artifact, configuration, HTTP,
observability, storage, and wire categories plus deployment surfaces and infrastructure. The
canonical catalog SHA-256 after retiring the stale fixture contract is
`ad5018eeabbe8f1b6e108f480095f88b6c45473dcf639beb12117bea6899c5c8`. It covers the PKG-06B
inventory named in the
[lean execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md):

- the proposed zw3rk Java/native/resource family, Cardano N2N/N2C/ledger wire, and immutable local
  node distribution;
- SentryEvent, IngestBatch, spool, Claim, Bloom, BodyKeys, body identity, and the R2 key namespace;
- ClickHouse schema, ingest writer, API reader, and Bean Index anchor paths;
- Kalxas-provider wallet `/matches`, `/handle`, and `/v1/chain` contracts;
- zw3rk-provider relay/follow, node CLI/config, metrics, health, and log contracts;
- public REST, SSE, and MCP surfaces, configuration examples, Nix/tar/image identities, and
  deployment/infrastructure pins.

Every row names provider and consumer accountability, current identity, compatibility window,
baseline, generator, positive and negative commands, migration/rollback, gate, decision, and
status. Repository tokens are normalized and must resolve to tracked files or trees that are
actually present in the current worktree; command paths must be regular files, and the accepted
command forms are parsed instead of treated as prose. The checked stable-ID set prevents an
interface from being silently added or removed. A closed semantic mapping also pins every ID to
its exact category, provider owner/path, consumer owner/path, gate, decision, and status, so
count-preserving relabels or regex-valid fake producer predicates fail.

## Readiness

This is an inventory, not D-02B acceptance. Three hard-source rows remain `SOURCE-BLOCKED`:

- the Bitgongjakso and Kalxas Java surface projections pending the exact R12/D-02B decision;
- the provisional BOM/artifact family.

`ARTIFACT-TEST-FIXTURES-V0` is retired from the closed scope. PKG-07C had already removed every
non-zw3rk `testkit` edge, the current graph contains only zw3rk test-scope consumers, and `testkit`
remains forbidden from the publication family. The dependency-direction checker is the authoritative
project-edge parser: it rejects any Bitgongjakso or Kalxas edge to `testkit`, rejects zw3rk production
scope, parses literal, named-path, alias, `add`, and custom test-configuration forms, and fails closed
on variable, interpolated, concatenated, or Groovy declarations. Typed and untyped one-level
`Project` aliases and hyphenated quoted configurations are covered. Per build file, the checker
first tokenizes Kotlin lexical states with source positions, including escaped and triple strings,
character literals, line comments, and nested block comments. It rejects unbalanced lexical or
delimiter states, then scans each settings-project build file for supported dependency invocations
without depending on `apply`, `run`, `with`, or other scope-function names. Every direct project call
and expanded one-level alias use in that file must be classified exactly once. Normally that
classification emits a graph edge. The sole non-edge classification is a literal `.file(...)`
task-wiring reference whose target already has an emitted MAIN edge in the same build file; a
TEST-only edge never authorizes it. Dynamic project paths, unmatched references, and accounting
mismatches are hard failures. A code-visible canonical `::project` callable reference also fails
closed, including when `project` is backticked. Code-visible canonical `findProject` identifiers
also fail closed, whether direct, qualified, or backticked; comments and strings remain inert.
Dynamic project discovery is outside the accepted source grammar and the final cut separately
cross-checks the resolved Gradle graph. The repository root build is outside this
per-settings-project scan. A custom configuration counts as test/integration scope only when its
name proves that scope.
Gradle type-safe project accessors are deliberately unsupported. Both settings and project-build
lexers canonicalize backticked identifiers. Every code-visible canonical
`enableFeaturePreview(...)` call in settings fails regardless of argument spelling or string
encoding, and every code-visible canonical `projects` identifier in a settings-project build fails
regardless of punctuation, parenthesization, or aliasing. Comments and strings remain inert;
wrong-case identifiers and unrelated legitimate backticks such as plugin accessors and the
backticked `in` member on `System` remain accepted. Version catalogs do not provide an equivalent
project-dependency accessor. The publication checker separately continues to reject a `testkit`
artifact coordinate; it does not duplicate project-graph parsing. No cross-repository fixture
artifact is required by the current cut.

`--require-source-ready` therefore fails intentionally until those three predicates land. Six
deployment-only rows remain `DEPLOY-BLOCKED`; each names its producer, accountable owner, and
completion predicate. They do not block source characterization and grant no deployment authority.

## Verification

- `bash scripts/check-repository-boundary-contracts.sh`
- `bash scripts/test/repository-boundary-contracts-test.sh`
- `bash scripts/check-dependency-direction.sh`
- `bash scripts/test/check-dependency-direction-test.sh`
- `bash scripts/check-local-artifact-publication.sh`
- `bash scripts/test/local-artifact-publication-test.sh`
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final`
- `bash -n scripts/check-repository-boundary-contracts.sh
  scripts/test/repository-boundary-contracts-test.sh
  scripts/check-dependency-direction.sh
  scripts/test/check-dependency-direction-test.sh
  scripts/check-local-artifact-publication.sh
  scripts/test/local-artifact-publication-test.sh`
- `nix develop -c shellcheck scripts/check-repository-boundary-contracts.sh
  scripts/test/repository-boundary-contracts-test.sh
  scripts/check-dependency-direction.sh
  scripts/test/check-dependency-direction-test.sh
  scripts/check-local-artifact-publication.sh
  scripts/test/local-artifact-publication-test.sh`
- `bash scripts/lode-index.sh --check`
- `git diff --check`

The source-ready gate is expected to stop on three unresolved hard-source rows. No live service,
remote, artifact publication, materialization, or deployment is part of this package.

The fixture gate includes negative cases for nonexistent positive/negative scripts, malformed
`repo:` tokens, index-only paths deleted from the current worktree, unauthorized deployment
producers, and category/status swaps that preserve aggregate counts.

The repository-boundary aggregate fixture invokes both the dependency-direction authority and the
artifact-publication boundary before validating the 48-row catalog.

## Next safe move

Refresh the catalog at the literal cut-freeze SHA after exact R12/D-02B acceptance and immutable
artifact-family finalization. Re-run source readiness after every boundary fixture, test command,
artifact coordinate, or deployment identity change.
