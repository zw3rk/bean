---
type: Plan
title: "Local multi-node cluster perf harness — the IOG-workbench analogue (sketch)"
---
# Local multi-node cluster perf harness (sketch)

> **What this would deliver.** A one-command local harness that stands up a small **cluster** of
> bean nodes on loopback, lets blocks diffuse through it, records a `.jfr` per node, and runs
> `make perf-cluster` over them — the realistic, cluster-scale validation of the diffusion
> measurement framework and bean's analogue of IOG's `nix/workbench` + supervisor backend +
> tx-generator + locli ([../research/performance/iog-perf-frameworks.md](../research/performance/iog-perf-frameworks.md)).
> **Status:** phase **P1 (star cluster, follow-only) is implemented** — `make perf-cluster-harness`;
> **P2/P3 remain a sketch.** The closed-loop *single-process* ground-truth was already done
> (`PerfMeasurementGroundTruthTest`, `ClusterGroundTruthTest`); P1 is the step up to *real processes
> over real sockets*.
>
> Builds on: [live-performance-framework.md](live-performance-framework.md) (the framework + `make
> node-record`/`perf-cluster`/`perf-diff`), [../research/devnet/conway-devnet-and-crosscheck.md](../research/devnet/conway-devnet-and-crosscheck.md)
> (the existing 1+1 devnet), and the `perf-diff` parity leg.

## Why it's a real lift (the gap)

bean's devnet (`scripts/devnet/{setup,run}.sh`) is **1 stock cardano-node + 1 bean** — built for
byte-exact *interop*, not diffusion. There is no topology that runs **K bean followers** so a block
forged once is *observed adopting at K independent nodes* — which is precisely what a diffusion CDF
needs. The analyser side is done (`perf-cluster` reduces a directory of per-node `.jfr`); the
missing piece is the **orchestration**: launch K isolated bean processes, point them at one
producer, record each, collect, analyse.

## Topology (smallest-useful-first)

```
        ┌─────────────────────────┐
        │ producer                │   blocks
        │ (devnet cardano-node,   │──────────────┐
        │  or a bean --producer)  │              │ N2N ChainSync/BlockFetch
        └─────────────────────────┘              ▼
   ┌───────────────┐   ┌───────────────┐   ┌───────────────┐
   │ bean follower │   │ bean follower │ … │ bean follower │   (K of them, loopback)
   │ db0 sock0 jfr0│   │ db1 sock1 jfr1│   │ dbK sockK jfrK│   each: make node-record
   └───────────────┘   └───────────────┘   └───────────────┘
                          collect jfr0..jfrK  →  make perf-cluster RECS=<dir>
```

Each follower is a normal `make node` instance with **isolated** `--db`, `--socket`,
`--metrics-port`, and its own `node-record OUT=jfrN`. They all dial the one producer (and,
optionally, each other — `--listen` + `--peers` — for true peer-to-peer fan-out rather than a star).

## Components & the IOG-workbench mapping

| IOG workbench piece | bean harness piece |
|---|---|
| `nix/workbench` profile | a small `cluster.json` (node count K, ports, peer wiring, optional latency) |
| `supervisor` backend (local cluster) | `scripts/perf-cluster-harness.sh` — spawn/await/collect/teardown K + producer |
| `tx-generator` (load) | **v1: none** — block diffusion alone (the producer forges); later: devnet `cardano-cli` tx submit, or bean's own TxSubmission2 |
| `cardano-tracer` | JFR (`make node-record` per node) |
| `locli` | `bean-perf` (`make perf-cluster` / `perf-analyse`) |
| `cardano-topology` | the loopback wiring in `cluster.json` |

## Phases

- **P1 — star cluster, follow-only (the useful minimum). DONE — `make perf-cluster-harness`.**
  `scripts/perf-cluster-harness.sh` launches K self-contained `make dist` followers (`bin/cardano-bean`
  → FullNodeMain, bundled JDK + native), each isolated by a distinct `--network` label (own
  `db/<label>` + socket) + `--metrics-port`, each pointed at the producer via `--target host:port:magic`
  and recording its own `.jfr` (JFR via `JDK_JAVA_OPTIONS`); after `RUN_SECS` it stops them gracefully
  (SIGTERM → shutdown hook → JFR dumponexit) and runs `make perf-cluster` over the recordings.
  - **The dist binary, not `gradle :node-app:fullNode`** — Gradle serialises a project's tasks, so K
    concurrent `fullNode` invocations would block each other; the standalone dist does not.
  - **One small node change was needed** (correcting this sketch's earlier "no node code"):
    `NetworkTarget.fromSpec` + a `--target host:port:magic` flag on FullNodeMain, so a follower can
    point at the loopback producer (or any relay/devnet) rather than only the three named networks —
    an independently-useful capability, unit-tested (`NetworkTargetTest`).
  - Owner-gated **run**: needs a running producer (the devnet — `scripts/devnet/{setup,run}.sh`) and a
    buildable dist; like `make soak`/`fork-choice-diff`, it is not a CI test. The orchestration itself
    is shellcheck-gated.
- **P2 — controlled-latency experiments.** Inject inter-node delay (`tc netem` on Linux; `dnctl`/
  `pfctl` on macOS) and assert the measured diffusion CDF tracks the injected latency — the
  multi-process analogue of the in-process ground-truth tests, the strongest "measures reality" gate.
- **P3 — self-hosted producer + parity.** Replace/augment the producer with a **bean `--producer`**
  (bean forges, the others follow) for a fully self-hosted workbench; and run the **`perf-diff`
  parity leg** ([live-performance-framework.md](live-performance-framework.md) §6, D11) — a stock
  cardano-node + locli on the same blocks, gating bean's blockprop CDF against locli's.

## Open questions / risks

- **OPEN:** macOS network shaping (`dnctl`/`pfctl`) is fiddlier than Linux `tc netem`; P2 may be
  Linux-first (CI runners are Linux), with macOS as a manual path.
- **OPEN:** process supervision — a plain bash spawn+`trap`-teardown (like `scripts/devnet`) is
  enough for P1; a longer soak may want the resilience patterns from
  [../runbooks/m6-soak-crosscheck.md](../runbooks/m6-soak-crosscheck.md).
- **OPEN:** clock alignment across nodes is moot locally (one host, one clock); on multi-host it needs
  NTP, and `ClusterDiffusion` already anchors on the earliest adopter to tolerate loose sync.
- **Effort:** P1 took one small node change (`--target`) plus the orchestration script; P2/P3 are
  larger and owner-gated (network shaping, locli acquisition).

## Definition of done

- **P1 (met):** `make perf-cluster-harness K=<n> PRODUCER=<host:port:magic> RUN_SECS=<s>` launches K
  self-contained dist followers against the producer, records a `.jfr` each, stops them gracefully,
  and runs `perf-cluster` over the recordings. Shellcheck-gated; the **run** is owner-gated (needs a
  running producer + a built dist), like `make soak`. The `--target` enabler is unit-tested.
- **Still open:** P2 (`tc netem`/`dnctl` latency injection, asserting the cluster CDF tracks the
  injected delay — the multi-process analogue of the in-process ground-truth) and P3 (bean
  `--producer` cluster + the automated `perf-diff` parity leg).
- Cross-check: on loopback (P1) a quiet run shows near-zero inter-node spread; P2 makes it track
  injected latency.
