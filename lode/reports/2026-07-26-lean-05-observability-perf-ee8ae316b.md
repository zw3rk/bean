---
type: Report
title: "LEAN-05 observability API and node-operations performance split at ee8ae316b"
date: 2026-07-26
status: provisional
---

# LEAN-05 observability API and node-operations performance split at `ee8ae316b`

## Result and authority boundary

This parallel LEAN-05 package starts from exact historical base
`ee8ae316b44307e29931a23ec492e372970efc9a`. Red-first commit `453fc40ca` pins the
boundary and behavior before implementation commit `cc42599eb`.

The package separates the shared observability vocabulary from the node application and moves the
operational JFR analysis tools out of the retained zw3rk benchmark project. It is provisional source
and split-boundary evidence. It does not merge the branch, refresh or accept the supported-zw3rk API
census, materialize a destination repository, publish an artifact, create a remote, deploy, or
mutate a live system. Before integration it must be rebased onto the accepted integration tip
(currently planned as R5 plus CUT-04/CUT-06) and fully reverified there.

## Exact source boundary

zw3rk retains the new pure-JDK `node-observability-api` project. After the bounded forge/PoolTool
continuation, its production surface is exactly:

- `com.zw3rk.bean.observability.Cdf`; and
- `com.zw3rk.bean.observability.jfr.BeanEventNames`;
- `com.zw3rk.bean.observability.tip.TipEventV1`;
- `com.zw3rk.bean.observability.tip.TipEventSinkV1`;
- `com.zw3rk.bean.observability.tip.TipEventSinkContextV1`; and
- `com.zw3rk.bean.observability.tip.TipEventSinkProviderV1`.

The project has no project or external production dependency. `node-app` depends on it and all
node-side metrics and JFR event users import the neutral packages. The old `node-app` copies and old
imports are absent.

Bitgongjakso owns the new `node-ops-perf` project. It contains exactly the seven operational
production tools previously under the benchmark performance tree:

- `BeanPerfMain`;
- `BlockProp`;
- `ClusterDiffusion`;
- `ClusterDiffusionMain`;
- `ForgePerf`;
- `JfrFields`; and
- `MachPerf`.

The six corresponding tests move with them. Test-local JFR emitters exercise the stable event-name
contract without importing node event classes. The project's only project dependency is
`node-observability-api`; it has no production, test, or integration edge to `node-app`.
Its offline JFR analysis tasks carry no unnecessary native-access grant.

The zw3rk `benchmark` project retains its core, JMH, and mempool benchmarks and its existing node
dependency. It no longer contains the operational performance source tree or exposes the
`perfAnalyse` and `perfCluster` tasks. Those tasks now belong to `node-ops-perf`. The Make
entrypoints and `scripts/perf-diff-devnet.sh` target the new project.

## Graph and inventory

After the forge/PoolTool continuation, the generated graph contains:

- 34 projects;
- 93 direct production edges;
- 17 direct test/integration edges;
- two live temporary exceptions;
- 12 application distributions;
- 22 unconditional libraries; and
- one conditional tool project.

The continuation adds `node-ops-forge -> node-observability-api`,
`node-ops-forge -> node-diffusion`, and `node-ops-forge -> network-protocols`. The
dependency-direction checker pins the observability project's pure-JDK surface, rejects any
observability project edge, and rejects a retained-node edge to either moved operations project.

These counts are branch-local and provisional. They are not the integration chain's authoritative
graph until the package is rebased and reconciled on the accepted integration tip.

## Red-first and behavioral evidence

Before the implementation existed:

- `scripts/test/lean05-observability-perf-split-test.sh` failed because the exact observability
  source set was absent;
- `:node-observability-api:test` failed compilation because `Cdf` and `BeanEventNames` did not
  exist; and
- `:node-ops-perf:test` failed because the moved production tools were absent and the historical
  tests still depended on node-side event fixtures.

After `cc42599eb`, the structural contract and both new project test suites pass. `CdfTest`
preserves the cumulative-distribution behavior. `BeanEventNamesTest` pins all eleven JFR event-name
strings. The moved analysis tests preserve block-propagation, cluster-diffusion, forge, field, and
machine aggregation behavior.

## R4 API artifact remains historical

The R4 supported-zw3rk API table, checker, refresh script, and reports are deliberately unchanged.
Their historical prohibited observations for benchmark consumers of node-side `Cdf` and
`BeanEventNames` no longer describe this branch-local source graph, but this parallel package does
not forecast, hand-edit, or mint a replacement census. The next combined census must recompute that
evidence after this package and all prerequisite branches are present.

## Verification

The exact structural, build, graph, inventory, manifest, lode, documentation, policy, shell, and
changed-Java formatting commands and their results are recorded in the shared split handoff and
the [forge/PoolTool continuation report](2026-07-26-lean-05-forge-pooltool-e5ad10f9b.md).
