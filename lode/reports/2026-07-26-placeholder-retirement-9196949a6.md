---
type: Report
title: "Accepted placeholder retirement rebased onto the R4 parent"
date: 2026-07-26
---

# Accepted placeholder retirement rebased onto the R4 parent

## Result and authority

Commit `03ae4c51a5f95d766f289818b482b9bd5af975c9`, rebased onto exact R4 parent
`653f6d4bde1aedcbdb6bade506510061fdaa7e69`, implements the already accepted ADR-0041 §5
D-04B retirement and the zero-consumer `ledger-api` branch of LEAN-07:

- the optional `from-genesis-indexer` application is deleted; and
- the one-enum `ledger-api` placeholder and its `BootstrapMode` test are deleted.

This is local source and split-boundary evidence. It does not accept final API/artifact hashes,
authorize a source cut, create remotes, publish artifacts, deploy, or mutate live systems.
`bean-commons` is deliberately untouched.

The filename preserves the original package-base identifier for navigation. Base `9196949a6` and
implementation commit `76694e78b0ff579ce0a6f793c795907d0de3fa96` identify the pre-rebase
historical branch only. Its 27-project/79-production-edge/9-test-edge figures were relative to the
older R3 graph and are not current repository claims.

## Preserved history and supported path

Retirement removes current build/source roots, not their provenance:

- the former fold-during-sync application begins at `c6dda258c1c474edadfd50f2a38c33a71f5c67f5`;
- the placeholder enum begins at `f4699f3218ba005d7c265b9e221dbe5573a04f12`;
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md) records the accepted
  rationale;
- [sync-and-fold paths](../research/genesis-sync/sync-and-fold-paths.md) retains the historical
  one-process design and points to the supported replacement; and
- [Bean Index from-genesis](../plan/bean-index-from-genesis.md) retains the normal all-era
  backfill design.

Supported Bean Index operation remains the two-phase `ImmutableDbBackfill.run` backfill followed by
`BeanIndexMain.liveFollow`. At this report's cut, the unsupported application was gone while its
unused `ImmutableDbBackfill.runLive` primitive remained. That statement was superseded on
2026-07-30: the read-only settled-reader boundary removed the primitive and exactly its three
concurrent-writer/live-follow tests.

## Exact graph and manifest delta

Relative to the exact R4 parent, retirement removes:

- two Gradle projects;
- three production edges from the from-genesis composition;
- no test/integration edges;
- two PKG-10B temporary exceptions;
- one application distribution;
- two D-10 rows; and
- five tracked conditional paths represented by the two retired trees.

The current post-relay graph is therefore 30 projects, 88 direct production edges, 16
test/integration edges, five live exceptions, 11 application distributions, 18 unconditional
libraries, and two conditional bridge/tool/library projects. The universal manifest has 29
conditional classification rows expanding to 38 tracked unresolved paths; the retirement removes
five paths from the R4 parent's 43-path frontier.

The dependency checker now rejects reintroduction through settings, D-10/exception metadata,
retired source trees, production declarations of `FromGenesisLiveMain` or `BootstrapMode`, and
either retired tree as a manifest conditional. The project-inventory fixture independently proves
that `ledger-api` cannot return through generated metadata.

## Verification

Rebased red-first commit `08ee9ef1d` preserves the proof that the old checker accepted a restored
retired project before the guard landed. The rebased graph and generated inventory pass:

```sh
bash scripts/test/check-dependency-direction-test.sh
bash scripts/check-dependency-direction.sh
bash scripts/test/project-inventory-test.sh
bash scripts/generate-project-inventory.sh --check
bash scripts/check-three-owner-extraction-manifests.sh
```

The full focused build, policy, documentation, and non-API metadata verification is recorded in the
active split handoff. The source/reference audit preserves old ADRs, plans, reports, presentation
captures, API censuses, and coordination records as historical evidence rather than rewriting them
to hide prior state.

## R4 API census remains deliberately stale

The current API table and checker remain the accepted R4 artifacts at parent `1df6d5fb0`, carried
unchanged through `653f6d4bd`. No R5 is minted by this retirement. The API checker is expected to
fail only because the table still contains the now-absent consumer observations:

- 19 `consumer_project=from-genesis-indexer` rows:
  `API-R4-1390` through `API-R4-1404` plus the four
  `CONFIG-FROM.GENESIS.INDEXER-*` rows;
- those rows comprise 15 type observations and four configuration observations; and
- their presence is the sole accepted API-checker red condition on this layer.

The normal checker fails closed before row comparison with
`census-relevant drift from pinned base: config/architecture/module-layers.tsv`; its refresh
fixture likewise stops at the two deliberately deleted main-source paths. Those fail-fast messages
are the structural expression of the same authorized retirement. A direct table-to-tree audit
confirms that all and only the 19 rows above name the absent consumer: 15 `type`, four
`configuration`, and no surviving `from-genesis-indexer` or `ledger-api` tree.

A later explicit R5 refresh must remove those 19 stale observations and deterministically recompute
all subtotals, hashes, pair rows, statuses, and package assignments from the then-final code-only
base. This branch must not hand-edit the R4 table or checker to simulate that refresh.
