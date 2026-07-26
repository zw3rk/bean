---
type: Report
title: "LEAN-05 forge adoption and PoolTool extraction at e5ad10f9b"
date: 2026-07-26
status: provisional
---

# LEAN-05 forge adoption and PoolTool extraction at `e5ad10f9b`

## Result and authority

This bounded package continues the accepted observability/performance branch from exact checkpoint
`e5ad10f9bdc8e88114c49cc06975529a9a05cd0c`. Its pre-edit recovery ref is
`backup/lean05-observability-perf-e5ad10f9b-pre-forge-pooltool`.

Red-first commit `7ef51a451` pins the module, event seam, distribution, task aliases, moved behavior
tests, and positive/negative structural boundary. Implementation commit `ec4731b07` extracts the
code and discharges the reverse edge. Manifest/graph commit `4afe8dd98` refreshes the provisional
three-owner path sets and authoritative project inventory.

This is local source-boundary evidence only. It does not merge the branch, refresh the supported
zw3rk API census, materialize a destination repository, publish an artifact, create or update a
remote, deploy, or mutate a live node.

## Exact closure

Bitgongjakso now owns one `node-ops-forge` application/distribution:

- 20 production Java sources;
- 16 behavior/regression tests;
- four deterministic `/v1/chain` contract resources;
- the `TipEventSinkProviderV1` service descriptor;
- default distribution entrypoint `ForgeOpsMain`; and
- preserved Gradle tasks `forgeAdoptionAuthoritative`, `forgeAdoptionSentry`, and
  `forgeAdoptionN2n`.

The production closure is the external Koios/KleioScan authoritative oracle, N2N and Sentry shadow
oracles, adoption merge/CSV/summary utilities, PoolTool reporter/provider, the distribution
dispatcher, and the Sentry consumer's narrow window client. `scripts/forge-winrate.sh` and
`scripts/regen-forge-pdfs.sh` retain their operator behavior while targeting the new task owner.

zw3rk retains the active node's `ForgeAdoptionLedger`, `ForgeAdoptionTracker`, `ProducerWiring`,
block producer/service, leadership schedule/provider, Leios voting key, pool keys, and producer
service. The package does not move or change active follow, fork choice, rollback, re-anchor, or
forge-decision behavior.

The re-audit found a wider test closure than the 2026-07-23 narrative inventory listed: the exact
moved set also includes `AuthoritativeVerdictCsvTest`, `ForgeMetricsCsvTest`,
`ForgeOutcomesCsvTest`, `ForgeWinRateSummaryTest`, and the three forge-adoption regression tests.
The inventory report now records all 20 production and 16 test roots.

## Neutral tip-event boundary

`node-observability-api` remains a dependency-free, pure-JDK zw3rk leaf and now exposes four
version-one types:

- `TipEventV1`;
- `TipEventSinkV1`;
- `TipEventSinkContextV1`; and
- `TipEventSinkProviderV1`.

`TipEventV1` publishes schema identity `cardano-bean.tip-event.v1` and defensively copies its hash
in both directions. `FullNodeMain` uses only these types and JDK `ServiceLoader`.
`TipEventSinkWiring` keeps the existing package-private `TipEvents` concurrency contract and
virtual-thread fanout. Provider failures are fail-soft. `node-app` declares no compile or runtime
dependency on `node-ops-forge`, and both `FullNodeMain` and `ProducerWiring` are free of moved
forge, passive-fork, and PoolTool imports.

The legacy PoolTool flags remain at the zw3rk composition boundary because they are an existing
operator contract and supply strings to the neutral provider context; they do not expose or depend
on the moved implementation. A configured key with no provider artifact logs that reporting is
disabled and leaves the node running.

The `node-ops-forge` install distribution contains the CLI, provider implementation, and service
descriptor. The PoolTool provider is enabled for a retained node by placing the
`node-ops-forge` provider JAR on that node's runtime classpath; `ServiceLoader` then discovers it.
That optional classpath assembly is not a reverse Gradle dependency and is intentionally absent
from the default zw3rk node distribution.

## Bounded Sentry closure

The moved Sentry adoption consumer does not import retained passive `forkoracle` or
`bean-commons`. `SentryChainWindowClient` consumes only the `settle_depth`, block hash,
predecessor, slot, and block-number fields the adoption decision needs. Its JDK parser rejects
bodies above 4 MiB, nesting above 32, strings above 1 MiB, more than 50,000 aggregate entries,
malformed shapes, non-200 responses, and transport failures. The oracle memoizes failure and
returns `UNKNOWN`; it cannot manufacture an orphan verdict from an invalid feed.

This duplicates a deliberately narrow external-response reader instead of widening the package
into the broader passive fork-analysis closure. The retained `forkoracle` and its `bean-commons`
dependency remain for a later bounded package.

## Graph and manifests

The accepted checkpoint had 33 projects, 90 direct production edges, 17 test/integration edges,
two exceptions, 11 application distributions, 22 unconditional libraries, and one conditional
project.

This package has 34 projects, 93 direct production edges, 17 test/integration edges, two
exceptions, 12 application distributions, 22 unconditional libraries, and one conditional
project. The three added edges are:

- `node-ops-forge -> node-observability-api`;
- `node-ops-forge -> node-diffusion`; and
- `node-ops-forge -> network-protocols`.

There is no `node-app -> node-ops-forge` production, runtime, test, or integration edge.

The provisional manifests now classify 8,384 tracked paths: 5,436 zw3rk-retained, 2,194
Kalxas-moved, 498 Bitgongjakso-moved, 88 repository-global replacements, 86 generated/shared
contracts, 49 exclusions, and 33 conditionals. This package resolves the three former PoolTool
conditionals. The universal, Bitgongjakso, and zw3rk manifest SHA-256 values at `4afe8dd98` are:

- `e04d995a4debd121684fad385b094d80e5f9dbcff8db4e6cb0a268607a96a141`;
- `30442d2cd21e520d28af445bd0d76a490043cf74ba0b70adb48b2f7e3bd17fdf`; and
- `5448a6f5b570afabf5367d2a88f8a27bb0db95e3ce2a62d9d52f39be8e7e3de0`.

The provisional resolved row-set SHA-256 is
`e0f82de8222abb0b6992527992866799d10c7fed86c753858b25d20aea320f0c`.

## Verification

The following focused evidence is green on the package:

- `:node-observability-api:test :node-ops-forge:test :node-app:test` with one worker;
- `:node-observability-api:check :node-ops-forge:check :node-app:check`, `installDist`, and
  aggregate CLI `--help` with one worker;
- the LEAN-05 forge/PoolTool structural contract;
- the extended observability/performance structural contract;
- dependency-direction checker fixtures;
- authoritative project inventory regeneration/check;
- provisional three-owner and Kalxas manifest checks; and
- exact changed-file formatting plus `git diff --check`.

The installed distribution contains the versioned `TipEventSinkProviderV1` service descriptor,
its launcher prints aggregate help, and Gradle still exposes the authoritative, sentry, and N2N
forge-adoption task aliases. The current manifest/lode bookkeeping after adding this report is
8,385 tracked paths with 33 non-lode conditionals and 1,836 exact lode paths with zero lode
conditionals.

Changed package scripts pass ShellCheck and Bash syntax checks. A direct repository-wide
ShellCheck still reports three unrelated baseline warnings (two SC2209 warnings in the lode
resolver and one SC2034 warning in the preview-pool registration script). The supported-API
checker remains intentionally red on the unchanged earlier `benchmark/build.gradle.kts` D-02B
authority marker because this package does not refresh that census. The separate tech-debt ritual
is due at 72 commits; its baseline was not advanced. The final gate matrix and exact commands are
recorded in the shared handoff.

## Rebase and publication risk

The current CUT-04 pinned artifact family predates `node-observability-api`. After rebase, that
zw3rk leaf must be added to the pinned artifact family and exercised by a clean
Bitgongjakso-consumer build before destination independence can be claimed. This package does not
hand-edit or refresh the historical R4 API census and does not claim that artifact/publication
gate.

The optional PoolTool provider is likewise not bundled into the default zw3rk node distribution.
Destination packaging must make the provider JAR/classpath assembly explicit and test service
discovery from published artifacts. Until both items are accepted after rebase, this package is
source-clean but not final split or deploy authority.
