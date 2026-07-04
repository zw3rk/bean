---
type: Report
title: "Forge adoption defect catalogue - fix status"
date: 2026-07-04
---

# Forge adoption defect catalogue - fix status

Follow-up to [the forge adoption defect catalogue](2026-07-04-forge-adoption-defect-catalogue.md).
Implementation branch/worktree:

- branch: `fix/forge-adoption-defects`
- worktree: `/Users/angerman/Projects/iohk/bean-fad-fixes`
- base: `89d729dda docs(forge): catalogue relay adoption defects`

Related handoff:
[Forge adoption defect fixes handoff](../handoff/2026-07-04-forge-adoption-defect-fixes.md).

## Commits

- `68163a89f relay: verify fetched blocks before serving`
- `4aff2ec7f network: harden mux liveness and tx submission`
- `cee244c9c relay: enforce relay-auth certificate policy`
- `23d3f2ff1 producer: track led-slot outcomes and diffusion pulls`
- `a1cb126ff ops: add forge adoption evidence gates`

## Status by FAD

| FAD | Status | Evidence |
|---|---|---|
| FAD-01 fetched-block verifier | Fixed | `FetchedBlockVerifier` verifies fetched body identity/body hash before storage/re-serve. |
| FAD-02 Dijkstra/parsed-era follow | Fixed | Parsed-era verifier/follow paths accept Conway and Dijkstra instead of wedging at the Leios fork. |
| FAD-03 relay re-anchor gaps | Fixed | `WindowedChainReader` drops stale disconnected tails on forward re-anchor. |
| FAD-04 contiguous BlockFetch | Fixed | BlockFetch server no longer returns successful sparse/non-contiguous ranges. |
| FAD-05 upstream pre-auth surface | Fixed | Upstream listener gates protocols before relay-auth and caps connections. |
| FAD-06 mux DoS surfaces | Fixed | Bearer teardown, bounded scanner depth, zero-read guard, and SDU streaming are in place. |
| FAD-07 keepalive failure liveness | Fixed | Follow shells close on keepalive failure instead of leaving dead sessions selected. |
| FAD-08 tip-delivery rollout | Fixed/gated | Darwin preview defaults to `tip-delivery` with `BEAN_PREVIEW_PEER_RANK=adoption` rollback; preprod remains gated. |
| FAD-09 led-slot denominator | Fixed | `led-slot-outcomes` CSV/JFR records reason and `eligible_led` per observable led outcome. |
| FAD-10 relay external reach | Operational gate | `scripts/forge-adoption-ops-gate.sh` fails weak reach samples from `relay-reach-trend.csv`. |
| FAD-11 Leios producer relay mode | Operational gate | Fly Leios relay has explicit `LEIOS_MODE=public-upstream|producer-fanout` and refuses fake producer mode. |
| FAD-12 relay-auth policy | Fixed | v2 certs bind network/counter/expiry; policy supports min counter and revocation. |
| FAD-13 TxSubmission2 binding | Fixed | Returned tx bodies must match requested txid/size/count/order before consumer handoff. |
| FAD-14 relay memory/fan-out | Fixed/gated | Mux no longer buffers whole outbound messages; relay soak/reach gates are documented and scripted. |
| FAD-15 Darwin co-hosting pressure | Operational gate | Darwin resource CSV is gated for CPU/load/swap/free memory/per-JVM RSS. |
| FAD-16 diffusion telemetry gaps | Fixed | Early pulls are backfilled; total pulls are uncapped; `blockRange` emits per-block pull events. |

## New operator gates

Run these before claiming a 90%+ adoption rollout is healthy:

```bash
scripts/relay-reach-sample.sh
scripts/darwin2-resource-sample.sh
scripts/forge-adoption-ops-gate.sh
```

Gate details live in [forge adoption operational gates](../runbooks/forge-adoption-ops-gates.md).

## Verification run

Correctness foundation:

```bash
nix develop -c gradle :network-protocols:test \
  --tests 'com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifierTest' \
  --tests 'com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest' \
  :node-app:test \
  --tests 'com.zw3rk.bean.node.relay.WindowedChainReaderTest' \
  --tests 'com.zw3rk.bean.node.regression.Regression_relay_swarm_reanchor_leading_tip' \
  --offline --console=plain --no-build-cache --rerun-tasks
```

Network security/liveness:

```bash
nix develop -c gradle :network-mux:test \
  --tests 'com.zw3rk.bean.network.mux.MuxProtocolGuardTest' \
  --tests 'com.zw3rk.bean.network.mux.MuxReadTimeoutTest' \
  :network-protocols:test \
  --tests 'com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunnerTest' \
  --tests 'com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2LoopbackTest' \
  :node-app:test \
  --tests 'com.zw3rk.bean.node.relay.RelayUpstreamListenerTest' \
  --tests 'com.zw3rk.bean.node.relay.RelayServiceTest' \
  :node-app:compileJava --offline --console=plain --no-build-cache --rerun-tasks
```

Relay auth:

```bash
nix develop -c gradle :node-app:test \
  --tests 'com.zw3rk.bean.node.relay.RelayAuthTest' \
  --tests 'com.zw3rk.bean.node.relay.RelayAuthCertTest' \
  --tests 'com.zw3rk.bean.node.relay.RelayAuthKeygenTest' \
  --tests 'com.zw3rk.bean.node.relay.RelayUpstreamListenerTest' \
  --tests 'com.zw3rk.bean.node.relay.RelayUpstreamClientTest' \
  --tests 'com.zw3rk.bean.node.relay.MultiNetworkRelayIsolationTest' \
  --tests 'com.zw3rk.bean.node.relay.Regression_relay_backhaul_stall_frees_follow' \
  --tests 'com.zw3rk.bean.node.relay.Regression_producer_backhaul_stall_redials' \
  :node-app:compileJava --offline --console=plain --no-build-cache --rerun-tasks
```

Producer/diffusion telemetry:

```bash
nix develop -c gradle :node-app:test \
  --tests 'com.zw3rk.bean.node.DiffusionTrackerTest' \
  --tests 'com.zw3rk.bean.node.relay.LoggingChainReaderTest' \
  --tests 'com.zw3rk.bean.node.forge.ProducerServiceTest' \
  --tests 'com.zw3rk.bean.node.forge.ProducerServiceCsvTest' \
  --offline --console=plain --no-build-cache --rerun-tasks

nix develop -c gradle :node-app:test \
  --tests 'com.zw3rk.bean.node.regression.Regression_75_schedule_driven_forge_no_per_slot_vrf_batch' \
  --tests 'com.zw3rk.bean.node.forge.BlockProducerTest' \
  --offline --console=plain --no-build-cache --rerun-tasks
```

Operational script checks:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
scripts/forge-adoption-ops-gate.sh  # exercised with synthetic pass/fail CSV inputs
```

## Remaining risk

FAD-10, FAD-11, FAD-14, and FAD-15 are intentionally not marked as production-proven. They now have
release gates and fail-closed topology naming, but they still require live evidence:

- relay reach windows with external pulls for recent forged blocks,
- Leios `producer-fanout` startup/health evidence before counting Fly `:3003` as bean diffusion,
- adversarial relay memory/fan-out soak evidence before increasing public pressure,
- darwin-2 resource samples across leader-slot windows.

## Next safe move

Deploy the committed branch to a single preview producer first, run the reach/resource samplers for
one epoch, and gate with `scripts/forge-adoption-ops-gate.sh` before rolling preprod or enabling
stricter forge-veto behavior.
