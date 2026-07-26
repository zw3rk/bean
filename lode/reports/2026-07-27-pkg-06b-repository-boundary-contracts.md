---
type: Report
title: PKG-06B Repository Boundary Contract Catalog
date: 2026-07-27
---

# PKG-06B repository boundary contract catalog

## Landing state

- Base: `cbc1b6fcd57af9c509ad4123747c5f3b0435a781`.
- Branch: `split/pkg06b-boundary-contracts-cbc1b6fcd`.
- Merge, push, publication, and deployment: not performed.
- Canonical inventory:
  `config/architecture/repository-boundary-contracts.tsv`.
- Checker: `scripts/check-repository-boundary-contracts.sh`.

## Scope and evidence

The catalog has 49 stable contract IDs across the source API, artifact, configuration, HTTP,
observability, storage, and wire categories plus deployment surfaces and infrastructure. It covers
the PKG-06B inventory named in the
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

This is an inventory, not D-02B acceptance. Four hard-source rows remain `SOURCE-BLOCKED`:

- the Bitgongjakso and Kalxas Java surface projections pending the exact R12/D-02B decision;
- the provisional BOM/artifact family; and
- the accepted test-fixture family.

`--require-source-ready` therefore fails intentionally until those four predicates land. Six
deployment-only rows remain `DEPLOY-BLOCKED`; each names its producer, accountable owner, and
completion predicate. They do not block source characterization and grant no deployment authority.

## Verification

- `bash scripts/check-repository-boundary-contracts.sh`
- `bash scripts/test/repository-boundary-contracts-test.sh`
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final`
- `bash -n scripts/check-repository-boundary-contracts.sh
  scripts/test/repository-boundary-contracts-test.sh`
- `nix develop -c shellcheck scripts/check-repository-boundary-contracts.sh
  scripts/test/repository-boundary-contracts-test.sh`
- `bash scripts/lode-index.sh --check`
- `git diff --check`

The source-ready gate is expected to stop on four unresolved hard-source rows. No live service,
remote, artifact publication, materialization, or deployment is part of this package.

The fixture gate includes negative cases for nonexistent positive/negative scripts, malformed
`repo:` tokens, index-only paths deleted from the current worktree, unauthorized deployment
producers, and category/status swaps that preserve aggregate counts.

## Next safe move

Refresh the catalog at the literal cut-freeze SHA after exact R12/D-02B acceptance and immutable
artifact-family finalization. Re-run source readiness after every boundary fixture, test command,
artifact coordinate, or deployment identity change.
