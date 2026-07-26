---
type: Report
title: "Accepted placeholder retirement at 9196949a6"
date: 2026-07-26
---

# Accepted placeholder retirement at `9196949a6`

## Result and authority

Commit `76694e78b0ff579ce0a6f793c795907d0de3fa96` implements the already accepted
ADR-0041 §5 D-04B retirement and the zero-consumer `ledger-api` branch of LEAN-07:

- the optional `from-genesis-indexer` application is deleted; and
- the one-enum `ledger-api` placeholder and its `BootstrapMode` test are deleted.

This is local source and split-boundary evidence. It does not accept final API/artifact hashes,
authorize a source cut, create remotes, publish artifacts, deploy, or mutate live systems.
`bean-commons` is deliberately untouched.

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
`BeanIndexMain.liveFollow`. The `ImmutableDbBackfill.runLive` library primitive remains and its
concurrent-writer/live-follow tests remain green; only the unsupported application that directly
composed six `node-app` implementation types is gone.

## Exact graph and manifest delta

Relative to the package base, retirement removes:

- two Gradle projects;
- three production edges from the from-genesis composition;
- two PKG-10B temporary exceptions;
- one application distribution;
- two D-10 rows; and
- five tracked conditional paths represented by the two retired trees.

The branch graph is therefore 27 projects, 79 direct production edges, nine test/integration edges,
five live exceptions, and ten application distributions. The provisional three-owner frontier
falls from 162 to 157 tracked conditional paths.

The dependency checker now rejects reintroduction through settings, D-10/exception metadata,
retired source trees, production declarations of `FromGenesisLiveMain` or `BootstrapMode`, and
either retired tree as a manifest conditional. The project-inventory fixture independently proves
that `ledger-api` cannot return through generated metadata.

## Verification

Red-first commit `f21ae74ad257db92a01341f1619ef43559bf63e2` demonstrated that the old checker accepted a
restored retired project before the guard landed. The implemented branch passed:

```sh
bash scripts/test/check-dependency-direction-test.sh
bash scripts/check-dependency-direction.sh
bash scripts/test/project-inventory-test.sh
bash scripts/generate-project-inventory.sh --check
bash scripts/check-helidon-confined.sh
bash scripts/check-three-owner-extraction-manifests.sh
nix develop -c gradle :bean-index:test \
  --tests com.zw3rk.bean.index.ingest.ImmutableDbBackfillTest \
  :node-app:compileJava --max-workers=1 --console=plain
```

The source/reference audit found no stale current build, settings, generated inventory, D-10, or
manifest claim. Old ADRs, plans, reports, presentation captures, API censuses, and coordination
records retain their historical references rather than being rewritten to hide prior state.

## Post-relay deterministic metadata refresh

Do not hand-edit the stale supported API table/checker on this branch. After relay and PKG-15
integration, regenerate at the final code-only base. This retirement contributes the exact delta:

- delete 19 `consumer_project=from-genesis-indexer` rows:
  `API-1441` through `API-1455` plus the four
  `CONFIG-FROM.GENESIS.INDEXER-*` rows;
- remove 15 type observations and four configuration observations;
- remove five `adapter-needed`, four `overapproximation`, and ten `prohibited` rows;
- remove all 19 `BLOCKED-D04B` statuses and their 15 `PKG-10B` plus four
  `PKG-10B,PKG-16C` assignments; and
- remove the checker branches that special-case the now-absent consumer, only as part of that
  deterministic generated refresh.

Against the current 1,711-row D-02B table before any other integrated API delta, that yields 1,692
rows, 1,587 production type rows, 695 proposed rows, and 997 non-proposed rows. Recompute rather
than copying these absolute counts if relay integration changes the observation set.

The combined post-relay graph expectation for PKG-15 plus this retirement is 28 projects, 80 direct
production edges, nine test/integration edges, three live exceptions, ten application
distributions, and two remaining conditional bridge/tool/library projects.
