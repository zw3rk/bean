---
type: Runbook
title: "Runbook — block-propagation parity: bean vs cardano-node + locli"
---
# Runbook — block-propagation parity (bean vs cardano-node + locli)

The IOG-parity gate for the live-performance framework
([../plan/live-performance-framework.md](../plan/live-performance-framework.md) §6, D11): does bean's
measured block-propagation CDF agree with what IOG's **locli** computes from a stock **cardano-node**
observing the **same blocks**? The comparison is `scripts/perf-diff.sh`; `make perf-diff-devnet`
orchestrates it. The locli/cardano-node leg is **owner-gated** (external Haskell build + a running
chain) — like `make fork-choice-diff` / `make soak`.

## Inputs

1. **A chain both tools observe.** Either the private devnet (`scripts/devnet/{setup,run}.sh`,
   [../research/devnet/conway-devnet-and-crosscheck.md](../research/devnet/conway-devnet-and-crosscheck.md))
   or Preview. Both bean and the cardano-node follow it over the same wall-clock window.
2. **bean's recording (automated).** Follow the chain with JFR on:
   ```sh
   make node-record PROFILE=live OUT=run.jfr      # Ctrl-C after a window of blocks
   ```
3. **The locli reference (owner-gated).**
   - Build `locli` from the reference checkout: `cardano-node/bench/locli`
     ([../research/performance/iog-perf-frameworks.md](../research/performance/iog-perf-frameworks.md)).
   - Run a stock cardano-node following the same chain with the workbench tracing enabled, then run
     locli's **block-propagation** analysis over its logs (the `BlockProp` reduction —
     `cdfPeerAdoption` / the end-to-end propagation tail).
   - Transcribe locli's propagation **p99 (ms)** into a tiny reference file `ref.json`:
     ```json
     {"noticedToAdoptedMs":{"p99": 920.0}}
     ```

## Run the gate

```sh
make perf-diff-devnet BEAN_JFR=run.jfr REF_JSON=ref.json
```

This reduces `run.jfr` to bean's blockprop JSON (the `:benchmark:perfAnalyse` task) and runs
`perf-diff.sh`, which compares `noticedToAdoptedMs.p99` within a tolerance (`PERF_DIFF_TOL`, default
25 % — two independent implementations agree within a band, not bit-for-bit).

- exit 0 → **agree** (parity holds).
- exit 1 → **diverge** (investigate: vantage-point differences, window mismatch, or a real bug).
- exit 2 → usage / missing input.

## Notes

- **Vantage point matters.** locli on a single producer measures forge→adopt across its cluster;
  bean (a follower) measures noticed→adopted. For a like-for-like comparison run both as **followers**
  of the same chain (or compare against locli's per-peer adoption tail), and keep the observation
  window the same. The 25 % band absorbs the residual difference; tighten it as the setup is pinned.
- **Tolerance / metric** are overridable: `PERF_DIFF_TOL=0.15`, `PERF_DIFF_METRIC=.noticedToAdoptedMs.p50`.
- This gate is the manual P3 of the cluster harness ([../plan/cluster-perf-harness.md](../plan/cluster-perf-harness.md));
  once that harness lands, a cardano-node + locli node can join the same loopback cluster and this
  becomes a single automated run.
