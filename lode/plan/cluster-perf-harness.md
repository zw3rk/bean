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
> This is a **sketch / design** — not yet built. The closed-loop *single-process* ground-truth is
> already implemented (`PerfMeasurementGroundTruthTest`, `ClusterGroundTruthTest`); this is the
> step up to *real processes over real sockets*.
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

- **P1 — star cluster, follow-only (the useful minimum).** Reuse the existing devnet producer; launch
  K bean followers (isolated db/socket/port) each under `node-record`; let them follow ~M blocks;
  stop; `perf-cluster` the K recordings. Validates ingest+reach+diffusion-CDF over **real sockets**,
  and that the per-node `Noticed→…→Adopted` timestamps are independent per node. No new node code —
  only the orchestration script + config isolation.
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
- **Effort:** P1 is a day-ish (orchestration + config isolation, no node changes); P2/P3 are larger
  and owner-gated (network shaping, locli acquisition). Gate P1 behind a `make perf-cluster-devnet`
  target that, like the other devnet/soak targets, needs the prebuilt devnet binaries.

## Definition of done (P1)

- `make perf-cluster-harness K=<n>` (or a `scripts/perf-cluster-harness.sh`) brings up the producer +
  K bean followers on loopback, records each, and emits `perf-cluster` output over the collected
  `.jfr` — green on a developer machine with the devnet binaries.
- A short runbook in `lode/runbooks/` documents the prerequisites and the owner-gated steps.
- Cross-checked against the in-process ground-truth tests: the cluster CDF for a quiet local network
  shows near-zero inter-node spread (loopback), and tracks injected latency under P2.
