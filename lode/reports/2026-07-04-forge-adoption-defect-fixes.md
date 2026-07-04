---
type: Report
title: "Forge adoption defect catalogue - fix status"
date: 2026-07-04
---

# Forge adoption defect catalogue - fix status

Follow-up to [the forge adoption defect catalogue](2026-07-04-forge-adoption-defect-catalogue.md).
Implementation branch/worktree:

- current branch: `goal/forge-adoption-defects`
- current worktree: `/Users/angerman/Projects/iohk/bean-forge-adoption-fixes`
- original fix branch: `fix/forge-adoption-defects`
- original base: `2c1d913cc docs(forge): catalogue relay adoption defects`

Related handoff:
[Forge adoption defect fixes handoff](../handoff/2026-07-04-forge-adoption-defect-fixes.md).

## Commits

- `ca930c7de relay: verify fetched blocks before serving`
- `0c5502ce1 network: harden mux liveness and tx submission`
- `1af9cbffd relay: enforce relay-auth certificate policy`
- `a4e37c5cb producer: track led-slot outcomes and diffusion pulls`
- `188ea6098 ops: add forge adoption evidence gates`
- `455a707f8 docs: record forge adoption defect fixes`
- `f9f148155 docs(forge): reconcile adoption defect status`
- `f7054c8b9 producer: pack forge body within block limits`
- `4df7b9cb8 producer: stamp live enacted protocol major`
- `ed5ad8820 producer: gate relaxed mempool from forge`
- `783a3bbc9 producer: fail closed public snapshot trust`
- `9a7040b72 relay: bind fetched bodies to headers`
- `13d23cbb4 producer: ledger forge adoption by led slot`
- `998ba27aa network: close sentry keepalive failures`
- `0cd000661 relay: cap upstream pre-auth sources`
- `72869f1e5 producer: gate adoption telemetry controls`
- current slice: `ops: cross-check relay reach topology gates`
- continuation `38609b85f test(blockfetch): reproduce FAD21 range scan amplification`
- continuation `3d2d85e26 network: cap blockfetch responder ranges`
- continuation `0784459f6 test(producer): reproduce public protocol-major pin`
- continuation `be58650f1 producer: guard public protocol-major overrides`
- continuation `8f70faeb2 test(node): cover FAD09 denominator edge cases`
- continuation `8497967df test(relay): reproduce relaxed mempool tx diffusion`
- continuation `cf4819145 relay: gate tx diffusion on full mempool validation`
- continuation `31503e206 relay: gate leios producer forging on relay fanout health`
- continuation `4b9ed74cf relay: bound public egress resource pressure`

## Status by FAD

| FAD | Status | Evidence |
|---|---|---|
| FAD-01 fetched-block verifier | Fixed | `FetchedBlockVerifier` verifies fetched body identity/body hash before storage/re-serve; `NodeFollower` and `bean-index` live fetch paths now delegate to it with the full ChainSync header. |
| FAD-02 Dijkstra/parsed-era follow | Fixed | Parsed-era verifier/follow paths accept Conway and Dijkstra instead of wedging at the Leios fork; `bean-index` N2N follow now verifies Dijkstra fetched bodies before decode/index. |
| FAD-03 relay re-anchor gaps | Fixed | `WindowedChainReader` drops stale disconnected tails on forward re-anchor. |
| FAD-04 contiguous BlockFetch | Fixed | BlockFetch server and the default `ChainReader.blockRange` no longer return successful sparse/non-contiguous ranges. |
| FAD-05 upstream pre-auth surface | Fixed | Upstream listener gates protocols before relay-auth, caps global active connections, caps per-source pre-auth connections with IPv6 /64 grouping, and times out silent handshake/auth dialers so admission slots are released. |
| FAD-06 mux DoS surfaces | Fixed | Bearer teardown, bounded scanner depth, zero-read guard, and SDU streaming are in place. |
| FAD-07 keepalive failure liveness | Fixed | Follow shells close on keepalive failure instead of leaving dead sessions selected; sentry outbound capture paths now close their owning mux/connection on failed keepalive probes too. |
| FAD-08 tip-delivery rollout | Partial/gated | Darwin preview defaults to `tip-delivery` with `BEAN_PREVIEW_PEER_RANK=adoption` rollback; preprod defaults to `adoption`. Darwin launchers expose per-network `BEAN_*_PEER_RANK`, `BEAN_*_FORGE_VETO`, `BEAN_*_FORGE_MAX_SLOTS_BEHIND`, and `BEAN_*_FORGE_LATE_SPIN_MS`; `forge-run` now records `peer_rank` and `follow_pipeline_depth`. Enforced veto remains blocked on live tip-delivery evidence and a calibrated policy that is not just wall-clock tip gap. |
| FAD-09 led-slot denominator | Fixed | `forge-adoption-ledger-<network>.csv` is now a single per-led-slot KPI ledger. The live producer joins `led-slot-outcomes` with structured `ForgeAdoptionTracker` verdicts; `scripts/forge-adoption-ledger.sh` joins the same led-slot rows with external `forge-outcomes` verdicts keyed by hash. |
| FAD-10 relay external reach | Operational gate; evidence pending | `scripts/forge-adoption-ops-gate.sh` fails stale, weak-ratio, zero-parked, and malformed reach samples from `relay-reach-trend.csv`; `relay-reach-sample.sh` now follows the active checkout via `REPO` and has env overrides for app/nets/window/devshell. Live reach evidence is still required before a 90% adoption claim. |
| FAD-11 Leios producer relay mode | Fixed/gated; evidence pending | `31503e206` wires the active Fly Leios process as a producer-dial-in relay: producer auth/dial on `:4003`, public fan-out on `:3003`, magic-164 upstream test coverage, and `RelayProducerHealthGate` that holds producer forging until the public fan-out carries the producer tip. Live producer-tip equality evidence remains required before counting Leios adoption. |
| FAD-12 relay-auth policy | Fixed | v2 certs bind network/counter/expiry; policy supports min counter and revocation. |
| FAD-13 TxSubmission2 binding | Fixed | Returned tx bodies must match requested txid/size/count/order before consumer handoff, with separate negative tests for wrong count, wrong order, wrong txid, and advertised-size-only mismatch. |
| FAD-14 relay memory/fan-out | Fixed/gated; soak pending | Mux no longer buffers whole outbound messages. `4b9ed74cf` adds BlockFetch response byte budgets, relay TxSubmission2 buffer byte caps, explicit Fly tx-buffer byte settings, `scripts/relay-resource-sample.sh`, and ops-gate fail-closed checks for missing/high relay RSS/HWM evidence. A 256 MB adversarial fan-out soak is still required. |
| FAD-15 Darwin co-hosting pressure | Gated; evidence pending | Darwin resource CSV includes per-JVM GC count/time; the ops gate now enforces evidence freshness, numeric completeness, host CPU/load/swap/free memory, per-JVM CPU/RSS, GC deltas, recent forge `wake_ms`, and zero `forge-loop-health` slot-leap rows. Live leader-window evidence is still required before changing spin/veto posture. |
| FAD-16 diffusion telemetry gaps | Fixed | Early pulls are backfilled; total pulls are uncapped; `blockRange` emits per-block pull events. BlockFetch range preflight now uses non-observing `peekBlock`, so successful ranges count exactly one pull per served block and failed sparse ranges count zero pulls. |
| FAD-17 block packing | Fixed | `ProtocolParams` retains `maxBlockBodySize` and `maxBlockExUnits`; `BlockPacker` selects a deterministic in-budget subset, accounts for Dijkstra certificate segments, and producer wiring drains only selected txs. `ForgeLoop` has a final fail-closed body-size guard. |
| FAD-18 protocol-major stamping | Fixed | `ForgeLoop` reads a protocol-major supplier on every forge; producer wiring supplies live enacted pparams unless an explicit `--protocol-major` override is active and logged as devnet/test-only. |
| FAD-19 snapshot trust | Fixed/fail-closed | Public-network producer snapshots now use strict Mithril verification before relay startup; missing manifest, certificate chain, beacon binding, or digests abort startup. `--insecure-snapshot` on public producers requires `BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1`, and Darwin preview/preprod no longer pass it by default. |
| FAD-20 snapshot-less mempool validation | Fixed/fail-closed | `Mempool` exposes whether UTxO + pparams full validation is armed; RB forge packing and Leios EB forging ignore relaxed or UTxO-only mempool contents and forge empty bodies until full validation is available. |
| FAD-21 BlockFetch invalid range amplification | Fixed | `38609b85f` reproduced invalid range scan amplification; `3d2d85e26` caps responder range preflight by block count and rejects detached/non-descendant/over-limit ranges before any observable body serve. `4b9ed74cf` adds the complementary response byte budget. |

## New operator gates

Run these before claiming a 90%+ adoption rollout is healthy:

```bash
scripts/relay-reach-sample.sh
scripts/relay-resource-sample.sh
scripts/darwin2-resource-sample.sh
scripts/forge-adoption-ops-gate.sh
scripts/forge-adoption-ledger.sh led-slot-outcomes-preview.csv forge-outcomes-preview.csv
```

Gate details live in [forge adoption operational gates](../runbooks/forge-adoption-ops-gates.md).
The ops gate also consumes recent `forge-metrics-<network>.csv` and
`forge-loop-health-<network>.csv` files from `FORGE_CSV_DIR` for FAD-15 wake/slot-leap evidence.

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

Relay/sentry hardening targeted cross-check:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain \
  :sentry-protocol:test \
    --tests SentryKeepAliveLoopTest \
    --tests CapturePeerConnectionLoopbackTest \
    --tests SentryFollowerLoopbackTest \
  :network-protocols:test \
    --tests KeepAliveRunnerTest \
    --tests TxSubmission2LoopbackTest
```

Producer-upstream FAD-05 admission cross-check:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test --tests RelayUpstreamListenerTest
```

Producer/diffusion telemetry:

```bash
nix develop -c gradle :node-app:test \
  --tests 'com.zw3rk.bean.node.DiffusionTrackerTest' \
  --tests 'com.zw3rk.bean.node.relay.LoggingChainReaderTest' \
  --tests 'com.zw3rk.bean.node.forge.ProducerServiceTest' \
  --tests 'com.zw3rk.bean.node.forge.ProducerServiceCsvTest' \
  --offline --console=plain --no-build-cache --rerun-tasks

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests ForgeAdoptionLedgerTest \
  --tests ForgeAdoptionTrackerTest \
  --tests ProducerServiceCsvTest \
  --tests ProducerServiceTest

bash -n scripts/forge-adoption-ledger.sh scripts/test/forge-adoption-ledger-test.sh
bash scripts/test/forge-adoption-ledger-test.sh
nix develop --accept-flake-config -c shellcheck \
  scripts/forge-adoption-ledger.sh scripts/test/forge-adoption-ledger-test.sh

nix develop -c gradle :node-app:test \
  --tests 'com.zw3rk.bean.node.regression.Regression_75_schedule_driven_forge_no_per_slot_vrf_batch' \
  --tests 'com.zw3rk.bean.node.forge.BlockProducerTest' \
  --offline --console=plain --no-build-cache --rerun-tasks

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain \
  :network-protocols:test --tests BlockFetchServerTest \
  :node-app:test \
    --tests BlockFetchTelemetryTest \
    --tests LoggingChainReaderTest \
    --tests ProducerServiceTelemetryCsvTest \
    --tests ProducerServiceCsvTest \
    --tests com.zw3rk.bean.node.forge.regression.Regression_forge_metrics_header_stable

bash -n scripts/forge-adoption-ops-gate.sh scripts/darwin2-resource-sample.sh \
  scripts/test/forge-adoption-ops-gate-test.sh ops/darwin-2/bean-node.sh \
  scripts/test/darwin-bean-node-launcher-test.sh
bash scripts/test/forge-adoption-ops-gate-test.sh
bash scripts/test/darwin-bean-node-launcher-test.sh

bash -n scripts/relay-reach-sample.sh cloud/relay-fly/entrypoint-leios.sh \
  scripts/relay-fly-health.sh scripts/test/leios-relay-topology-test.sh \
  scripts/test/relay-fly-health-test.sh
bash scripts/test/leios-relay-topology-test.sh
bash scripts/test/relay-fly-health-test.sh
nix develop --accept-flake-config -c shellcheck \
  scripts/relay-reach-sample.sh scripts/forge-adoption-ops-gate.sh \
  scripts/test/forge-adoption-ops-gate-test.sh cloud/relay-fly/entrypoint-leios.sh \
  scripts/relay-fly-health.sh scripts/test/leios-relay-topology-test.sh \
  scripts/test/relay-fly-health-test.sh
```

FAD-17 block packing:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :ledger-conway:test \
  --tests com.zw3rk.bean.ledger.conway.SnapshotLoaderTest

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :consensus:test \
  --tests com.zw3rk.bean.consensus.BlockPackerTest

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:compileTestJava

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests com.zw3rk.bean.node.ProducerWiringTest
```

Notes:

- The first red runs failed on the new missing `ProtocolParams` accessors and missing `BlockPacker`.
- A combined direct `:consensus:test` run broadened past `BlockPackerTest` and failed existing native
  crypto/BLS tests in the direct store-path environment (`SymbolLookup` / `BlsVote` initialization),
  so FAD-17 verification used the focused packer test plus node-app compile/test checks.

FAD-18 protocol-major stamping:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests com.zw3rk.bean.node.ProducerWiringTest.protocolMajorSupplierTracksLiveServedPparams \
  --tests com.zw3rk.bean.node.ProducerWiringTest.explicitProtocolMajorOverrideStaysFixedAndIgnoresLivePparams

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests com.zw3rk.bean.node.ProducerWiringTest
```

FAD-20 snapshot-less mempool safety:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :ledger-conway:test \
  --tests com.zw3rk.bean.ledger.conway.MempoolTest.validationPostureIsObservableForForgeSafety \
  :node-app:test \
  --tests com.zw3rk.bean.node.ProducerWiringTest.fullValidationMempoolCanFeedForge \
  --tests com.zw3rk.bean.node.ProducerWiringTest.relaxedMempoolCannotFeedForge \
  --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest.relaxedMempoolYieldsNoEbEvenWhenItHoldsTransactions

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :ledger-conway:test \
  --tests com.zw3rk.bean.ledger.conway.MempoolTest \
  :node-app:test \
  --tests com.zw3rk.bean.node.ProducerWiringTest \
  --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest \
  --tests com.zw3rk.bean.node.regression.Regression_137_leios_eb_forge_drains_mempool
```

Notes:

- The direct `LeiosDemoWireLoopbackTest` run is not a valid FAD-20 signal in this shell: it failed
  before the mempool gate on native `libblst.dylib` initialization.

FAD-19 public snapshot trust:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests com.zw3rk.bean.node.MithrilSnapshotVerificationTest

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain :node-app:test \
  --tests com.zw3rk.bean.node.MithrilSnapshotVerificationTest \
  --tests com.zw3rk.bean.node.mithril.MithrilAncillaryVerifierTest \
  --tests com.zw3rk.bean.node.mithril.CardanoDatabaseDigestsTest \
  --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifiesRealGenesisCertificate \
  --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.rejectsGenesisUnderTheWrongKey \
  --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifyChainAcceptsTheLoneGenesis \
  --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifyChainJsonParsesAndVerifiesAPersistedChain \
  --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.rejectsABrokenLink
```

Notes:

- Red test: the new strict-policy tests first failed compilation on missing
  `MithrilSnapshotVerification.VerificationPolicy`, `MithrilSnapshotVerification.verify(...)`, and
  `NodeBootstrap.snapshotVerificationPolicy(...)`.
- A broad `:node-app:test --tests 'com.zw3rk.bean.node.mithril.*'` run is not a valid FAD-19
  signal in this shell: it reached unrelated native BLS-backed tests and failed on `SymbolLookup` /
  `MithrilBlsTest` initialization. The targeted non-native verifier/ancillary/digest/genesis-chain
  suite above passed.

Operational script checks:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
scripts/forge-adoption-ops-gate.sh  # exercised with synthetic pass/fail CSV inputs
```

FAD-19 documentation/checks:

```bash
bash scripts/lode-index.sh
bash scripts/lode-index.sh --check
./scripts/lode-check.sh
make docs-check
git diff --check
sh -n ops/darwin-2/bean-node.sh
```

Notes:

- `./scripts/lode-check.sh` and `make docs-check` passed with the pre-existing warning:
  `lode/handoff/2026-07-04-forge-provenance-snapshot.md ->
  2026-07-04-forge-telemetry-deployment-todo.md`.

FAD-01/FAD-04 relay chain/body truth cross-check:

```bash
PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain \
  :network-protocols:test \
  --tests com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest \
  :node-app:test \
  --tests com.zw3rk.bean.node.NodeFollowerTest.rejectsABlockWhoseDecodedHeaderFieldsDoNotMatchTheChainSyncHeader \
  :bean-index:test \
  --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest.n2nBlockSourceAcceptsOnlyBlockFetchBytesBoundToTheRollForwardHeader \
  --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest.n2nBlockSourceRejectsFetchedBodyNotBoundToTheRollForwardHeader

PATH=/nix/store/xmn0kibdl749a2yk9z32jwwf9psvcpnd-gradle-9.4.1/bin:/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3/bin:$PATH \
JAVA_HOME=/nix/store/p0fy6lv6h3f4sbax86n6mh08fpzw34hf-temurin-bin-25.0.3 \
gradle --no-daemon --console=plain \
  :network-protocols:test \
  --tests com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifierTest \
  --tests com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest \
  --tests com.zw3rk.bean.network.protocols.blockfetch.BlockViewDijkstraTest \
  :node-app:test \
  --tests com.zw3rk.bean.node.NodeFollowerTest \
  --tests com.zw3rk.bean.node.BlockLifecycleEventsTest \
  --tests com.zw3rk.bean.node.PerfMeasurementGroundTruthTest \
  :bean-index:test \
  --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest
```

Notes:

- Red test: the new `NodeFollower` full-header test first failed compilation because only the
  hash-only verifier helper existed.
- Positive coverage: matching Conway/Dijkstra fetched bodies are accepted and tag-24 BlockFetch
  wrappers are stripped before storage.
- Negative/regression coverage: body/header mismatches are rejected in `NodeFollower` and
  `bean-index`; default `blockRange` returns empty when an interior or tail body is missing.

Continuation verification completed on `goal/forge-adoption-defects`:

```bash
nix develop -c gradle :network-protocols:test \
  --tests com.zw3rk.bean.network.protocols.regression.Regression_FAD14_blockfetch_response_byte_budget \
  --tests com.zw3rk.bean.network.protocols.regression.Regression_FAD21_blockfetch_range_preflight_cap \
  --tests com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest \
  --console=plain --no-build-cache --rerun-tasks

nix develop -c gradle :node-app:test \
  --tests com.zw3rk.bean.node.relay.RelayTxForwarderTest \
  --tests com.zw3rk.bean.node.relay.RelayMainTest \
  --tests com.zw3rk.bean.node.relay.RelayProducerHealthGateTest \
  --tests com.zw3rk.bean.node.NodeConfigTest \
  --console=plain --no-build-cache --rerun-tasks

nix develop -c bash scripts/test/leios-relay-topology-test.sh
nix develop -c bash scripts/test/forge-adoption-ops-gate-test.sh

nix develop -c gradle :network-protocols:test :node-app:test \
  --tests 'com.zw3rk.bean.node.relay.*' \
  --console=plain --no-build-cache --rerun-tasks

nix develop -c gradle :node-app:test \
  --tests com.zw3rk.bean.node.relay.RelayMainTest \
  --tests com.zw3rk.bean.node.relay.RelayTxForwarderTest \
  --console=plain --no-build-cache --rerun-tasks

bash -n scripts/relay-resource-sample.sh scripts/forge-adoption-ops-gate.sh \
  cloud/relay-fly/entrypoint.sh cloud/relay-fly/entrypoint-leios-relay.sh
```

## Remaining risk

FAD-10, FAD-11, FAD-14, and FAD-15 are intentionally not marked as production-proven. They now have
release gates and fail-closed topology/resource controls, but they still require live evidence:

- relay reach windows with external pulls for recent forged blocks,
- Leios relay-health evidence proving Fly `:3003` follows the bean producer tip before counting it as
  bean diffusion,
- adversarial relay memory/fan-out soak evidence before increasing public pressure,
- darwin-2 resource samples across leader-slot windows.

FAD-09 is closed for local and external verdict sources, but it still needs live operator evidence
before a 90% claim: the ledger reports adopted / eligible led slots, while the rollout must prove
the denominator is fed continuously and that external `forge-outcomes` is refreshed for public
networks. FAD-17/FAD-18/FAD-19/FAD-20 remaining risk is operational: the full producer path now
packs against live pparams, stamps live majors, requires
verified public-network snapshots, and will not forge relaxed or UTxO-only mempool contents, but a
live busy-mempool / hard-fork-boundary / snapshot-refresh soak should still confirm
dropped-for-size/ex-units telemetry, live-major logs, strict snapshot artifact availability,
fail-closed relaxed-mempool warnings, and adoption behavior under pressure. FAD-20 is intentionally
a fail-closed producer content fix; snapshot-less tx inclusion still needs full validation pparams
wiring to resume non-empty blocks safely.

## Next safe move

Continue with FAD-08/FAD-15/FAD-16 adoption-control, resource-pressure, and diffusion-tracker
cross-checks.
