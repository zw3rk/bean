---
type: Research
title: "IOG node performance & diffusion testing frameworks — inventory"
---
# IOG node performance & diffusion testing frameworks — inventory

> **What this is.** A located, source-grounded catalogue of the performance/
> benchmarking/diffusion-measurement frameworks IOG (now IntersectMBO) ships for
> `cardano-node`, so bean can *study* them (rule 3) and reuse their metric
> definitions rather than reinvent. Paths are the **local reference checkouts**
> (`/Users/angerman/Projects/iohk/...`); canonical repos moved
> `input-output-hk` → **IntersectMBO**.
>
> Connects to: [chain-sync-and-block-adoption.md](chain-sync-and-block-adoption.md),
> [baselines/README.md](baselines/README.md),
> [../../plan/sync-measurement-harness.md](../../plan/sync-measurement-harness.md),
> [../pooltool/tip-notification.md](../pooltool/tip-notification.md),
> [../devnet/conway-devnet-and-crosscheck.md](../devnet/conway-devnet-and-crosscheck.md).

There is no single "framework" — IOG's perf testing is **three empirical tiers
plus a formal modeling tier**:

| Tier | What it measures | Where | bean analogue |
|---|---|---|---|
| 1. Workbench (P&T) | cluster runs under tx load: throughput, resources, **block propagation/adoption** | `cardano-node/bench/` + `nix/workbench/` | devnet + (none for load) |
| 2. Consensus replay | network-free replay of a real/synthetic chain DB: per-block ledger-op cost | `ouroboros-consensus-cardano/app/` + `ouroboros-consensus/bench/` | `benchmark/` JMH + replay baselines |
| 3. System tests | sync time across versions/eras | `cardano-node-tests` (Python) | `make soak` cross-check |
| 4. DeltaQ (formal) | *predictive* network/diffusion modeling | `ouroboros-leios` (DeltaQSD) | — |

---

## Tier 1 — the workbench (the Performance & Tracing team's framework)

Owned by IOG's **Performance & Tracing (P&T)** team and living **inside
`cardano-node`** (the standalone `cardano-benchmarking` repo and the old
`iohk-monitoring-framework` tx-generator are superseded by this):

**`cardano-node/bench/`**
- **`tx-generator/`** — the load generator. Two phases: (1) secure genesis funds
  + build initial UTxOs via the local protocol; (2) connect to nodes over **N2N**
  and stream txs at a configured rate. JSON-scripted (`test/script.json`).
- **`locli/`** ("log-classifier-investigator") — the **analysis engine** (see the
  diffusion section below). Filter-reduce queries over the nodes' structured
  trace `LogObject`s → the performance report. SQLite-backed persistence; a
  `locli-quick` reducer mode (`bench/locli/ChangeLog.md`, v2.2 May 2025).
- **`cardano-profile/`** — benchmark **profiles** (topology, genesis/protocol-
  params, dataset sizes, workload, scenario), computed to JSON.
- **`cardano-topology/`** — generates the cluster network topology.
- **`plutus-scripts-bench/`** — Plutus script workloads for script-heavy load.

**`cardano-node/nix/workbench/`** — the **orchestration** (`wb`, `run.sh`,
`scenario.sh`, `profile/`, `analyse/` with `chain-filters`, `genesis/`,
`service/`, `topology/`, `workload/`). Backends (`backend/`): **`supervisor`**
(local multi-node cluster) and **`nomad`** (cloud/AWS). No Docker — NixOS services.

**Observability feeding it** (`cardano-node/` top level): **`cardano-tracer/`**
(trace aggregation), and the tracing system **`trace-dispatcher/`,
`trace-forward/`, `trace-resources/`** (the last captures RTS/GC/heap/RSS).

**Pipeline:** profile → workbench materializes genesis/topology/service configs →
starts nodes + cardano-tracer + tx-generator on a backend → load runs while the
tracer collects LogObjects → **locli** reduces logs into the report.

---

## Tier 2 — consensus-level replay & micro-benchmarks (closest to bean)

In `/Users/angerman/Projects/iohk/ouroboros-consensus/`:

- **`db-analyser`** (`ouroboros-consensus-cardano/app/db-analyser.hs`) — replays a
  **real on-disk chain DB**, network-free, measuring ledger work. Analysis modes
  (`app/DBAnalyser/Parsers.hs`) — *this is the precedent for bean's sync harness*:
  `benchmark-ledger-ops`, `get-block-application-metrics`,
  `repro-mempool-and-forge`, `full-ledger-validation`, `minimum-block-validation`,
  `validate-all-blocks`, `count-tx-outputs`, `show-block-txs-size`,
  `show-block-header-size`, `store-ledger`, `trace-ledger`.
- **`db-synthesizer`** (`app/db-synthesizer.hs`) — **generates a synthetic chain
  DB** (`--blocks/--slots/--epochs` with KES/VRF/op-cert credentials) so replay/
  validation can be benchmarked with no live network.
- **`immdb-server`** (`app/immdb-server.hs`) — serves an ImmutableDB for sync
  benchmarking.
- **micro-benchmarks** (`ouroboros-consensus/bench/`): **`mempool-bench`**,
  **`ChainSync-client-bench`**, **`PerasCertDB-bench`**.

---

## Tier 3 — system tests
`github.com/IntersectMBO/cardano-node-tests` (Python/pytest) — system/integration
tests incl. **chain-sync timing** across node versions/eras ("sync tests"). P&T
publishes periodic update reports at `updates.cardano.intersectmbo.org`.

---

## Cluster diffusion & block adoption — locli `BlockProp` (the answer to "where is it measured")

The cluster-wide **block diffusion / propagation / adoption** measurement is
**`bench/locli/src/Cardano/Analysis/BlockProp.hs`**. From every host's LogObject
stream it reconstructs each block's lifecycle and computes the timeline **as seen
by each observer**:

```
forger:    Forged ───────────────────────────► Adopted ──► Announced
observer:  Noticed ─► Requested ─► Fetched ─► Sending ─► Adopted ─► Announced
```

(field roots `bf*`/`bfe*` = forger, `bo*`/`boe*` = observer; events
`Notice/Request/Fetch/Sending/Adopt/Announce`). It then aggregates across all
blocks and hosts into **CDFs** (`Data/CDF.hs` — percentile distributions, the
P&T report's lingua franca):

- **propagation front:** `cdfPeerNoticeFirst`, `cdfPeerFetchFirst` (earliest peer
  to notice/fetch — the diffusion edge), and `boFetchedCum = boNoticed +
  boRequested + boFetched` (cumulative time-to-fetched = end-to-end block prop).
- **per-peer steps:** `cdfPeerRequest`, `cdfPeerFetch`, `cdfPeerSend`,
  `cdfPeerAnnounce`, `cdfPeerAdoption`.
- **forger:** `cdfForgerForge`, `cdfForgerAdoption`.
- **chain quality:** `cdfDensity`, `cdfBlockGap`, `cdfBlockBattle` (slot-battles/
  forks), `cdfBlocksChainedRatio`, `cdfBlocksFilteredRatio`, `cdfBlockSize`.

The companion **`Cardano/Analysis/MachPerf.hs`** does per-machine performance
(resource series + leadership-check timing). `Cardano/Report.hs` (+ `Org.hs`)
renders the report; `API/ChainFilter.hs` selects the analysis window.

> **This is the empirical block-adoption/diffusion framework.** A run on the
> workbench (or any cluster emitting the same traces) yields the propagation CDF
> — e.g. "fraction of nodes that adopted each block within Δt of forge".

### DeltaQ / DeltaQSD — the *predictive* diffusion framework (Tier 4)
`github.com/input-output-hk/ouroboros-leios` ships a web-based **DeltaQSD**
modeling tool (ΔQ systems-development theory, extended for load + **gossip
diffusion**), used to compute EB diffusion statistics + certification
probabilities for (Linear) Leios. Where locli *measures* diffusion from a real
run, DeltaQ *predicts* it from a network model. (`ouroboros-network` also carries
IOSim-based diffusion simulation tests — `github.com/IntersectMBO/ouroboros-network`.)

---

## Relevance to bean

- **`db-analyser`** is the direct precedent for
  [sync-measurement-harness.md](../../plan/sync-measurement-harness.md) +
  [baselines/](baselines/README.md): port its metric set
  (`benchmark-ledger-ops`, `get-block-application-metrics`) for our network-free
  replay; **`db-synthesizer`** is the model for generating test chains.
- **`bench/` micro-suites** ≈ bean's `benchmark/` JMH benches (`BlockDecodeBench`,
  `WitnessVerifyBench`, `Ed25519VerifyBench`, `UtxoLookupBench`).
- **locli `BlockProp`** is the model to copy *if* bean measures its own block
  propagation/adoption — directly relevant to the multi-peer producer work
  (memory `diffusion-deploy-gate`; [conway-devnet-and-crosscheck.md](../devnet/conway-devnet-and-crosscheck.md))
  and complements [pooltool tip-notification](../pooltool/tip-notification.md).
  bean already emits forge/adoption events; the missing piece is the
  cross-host CDF reduction over the `Noticed→Adopted` timeline.
- bean has **no** workbench/tx-generator/locli-load analogue — that's the
  cluster-load tier, only worth building if/when bean wants multi-node load tests
  beyond the devnet cross-check.

## Sources
- `bench/locli/src/Cardano/Analysis/{BlockProp,MachPerf}.hs`, `Data/CDF.hs`,
  `bench/{tx-generator,cardano-profile,cardano-topology}/`, `nix/workbench/`
  (`IntersectMBO/cardano-node`).
- `ouroboros-consensus-cardano/app/{db-analyser,db-synthesizer,immdb-server}.hs`,
  `ouroboros-consensus/bench/` (`IntersectMBO/ouroboros-consensus`).
- `IntersectMBO/cardano-node-tests`; `input-output-hk/ouroboros-leios` (DeltaQSD);
  `IntersectMBO/ouroboros-network`.
