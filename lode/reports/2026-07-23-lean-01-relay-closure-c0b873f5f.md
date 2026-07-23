---
type: Report
title: "LEAN-01A relay/follow closure and ownership inventory at c0b873f5f"
date: 2026-07-23
---

# LEAN-01A relay/follow closure and ownership inventory at c0b873f5f

## 1. Result and frozen evidence

This is the read-only characterization gate for LEAN-01. It does not move or change runtime code.
The inventory was reproduced from the literal clean base:

    c0b873f5fa84c0a41439450850dd9cde5d6a28c3

The authoritative coordination lease was checked on merged `master`
`cdc9c6d7655258602fe480da2bc02016466d2cef`. The lease permits this report only; generated indexes,
code, build logic, scripts, tests, runtime files, and live infrastructure are deliberately unchanged.

The mechanically sorted production closure is:

| Set | Reproduction command | Count |
|---|---|---:|
| relay production | `git ls-files 'node-app/src/main/java/com/zw3rk/bean/node/relay/**' \| LC_ALL=C sort` | 53 |
| follow production | `git ls-files 'node-app/src/main/java/com/zw3rk/bean/node/follow/**' \| LC_ALL=C sort` | 5 |
| relay test package | `git ls-files 'node-app/src/test/java/com/zw3rk/bean/node/relay/**' \| LC_ALL=C sort` | 91 |
| relay/follow imports outside those packages | `rg -l '^import com\.zw3rk\.bean\.node\.(relay\|follow)\.' node-app/src/main/java --glob '!**/relay/**' --glob '!**/follow/**' \| LC_ALL=C sort` | 8 |
| known node-local/follow/fork-oracle types imported by relay production | exact import census in section 4 | 18 |

The ownership conclusion is unambiguous:

- zw3rk retains `FullNodeMain`, `MultiPeerFollower`/`NodeFollower`, `ForgeLoop`, `Mempool`,
  `ChainDb`, active fork selection/adoption, and their running-node adapters.
- zw3rk first publishes a complete, supported follow/diffusion boundary. Lifecycle, cancellation,
  rollback, re-anchor, block delivery, and error semantics must cross together.
- Bitgongjakso then owns the relay server/client/swarm, relay auth and health, fleet/wavefront tools,
  passive fork analysis, Fly deployment, relay scripts, fixtures, and runbooks.
- Passive `/v1/chain` observation and reporting are not the active fork-choice implementation.
  Moving `NetworkForkMain` must not move the node's adoption decision.
- `Main --relay-mode` is conditional on the stage-3 `relay-app` launcher. It is removed from the zw3rk
  node distribution only after clean-checkout launch and Fly parity are green.
- `bean-commons` remains conditional on LEAN-07. The fresh census below proves only one production
  consumer, not whether the destination should move the utility, replace it locally, or delete the
  now-unused remainder.

## 2. Disposition and predicate vocabulary

Only these dispositions are used below:

| Disposition | Meaning |
|---|---|
| `MOVE_BITGONG` | Pure destination-owned tool or documentation can move without first exposing a node-internal runtime seam. |
| `RETAIN_ZW3RK` | Running node implementation or adapter remains zw3rk-owned. |
| `EXTRACT_ZW3RK_SEAM` | zw3rk must publish this neutral contract/runtime behavior as a supported artifact. |
| `MOVE_AFTER_SEAM` | Destination-owned implementation moves only after its signatures consume the released zw3rk seam and no node internals. |
| `REPLACE_IN_DESTINATION` | Destination must supply its own implementation of the named interface/value. |
| `EXCLUDE` | Historical or unrelated material is excluded from the executable closure. |
| `CONDITIONAL` | The owner and removal/move decision is gated by an explicit predicate and deadline. |

Completion predicates used by the exhaustive tables are:

- **CP-KEEP:** the retained source and its node-side tests pass in a clean zw3rk checkout with no
  dependency on `relay-app`, relay Fly assets, or Bitgongjakso source.
- **CP-SEAM:** a versioned zw3rk artifact covers the complete stated behavior; API/dependency checks
  reject `node-app` internals; zw3rk and an immutable external consumer both pass contract tests.
- **CP-MOVE:** CP-SEAM is complete; the destination source consumes released zw3rk artifacts only;
  destination tests and distribution launch pass; all zw3rk reverse dependencies on the moved class
  are removed.
- **CP-DIRECT:** destination clean-checkout tests and launch pass, and zw3rk has no compile/runtime
  dependency on the moved source.
- **CP-MAIN:** stage-3 `relay-app` reproduces CLI/env precedence, exit behavior, and Fly launch;
  `Main --relay-mode` and its node-distribution route are then deleted.
- **CP-COMMONS:** LEAN-07 records a per-type decision. `BoundedJson` is either moved behind a released
  artifact, replaced in Bitgongjakso, or deleted with the passive client; unused utilities are not
  copied by default.

Every `CONDITIONAL` row names its owner and predicate, and its deadline is exactly
`before PKG-16D starts`.

## 3. Exhaustive relay and follow production closure

The following table accounts for every one of the 53 relay production files and all 5 follow files
exactly once. `test_resource_paths` gives the principal subject test or named closure; section 7
accounts for the complete 91-file relay test package and operational fixtures.

| path | kind | target_owner | disposition | role | direct_dependencies | retained_node_dependencies | test_resource_paths | entrypoints | producing_package | completion_predicate | deadline |
|---|---|---|---|---|---|---|---|---|---|---|---|
| node-app/src/main/java/com/zw3rk/bean/node/relay/BodyStore.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay body-window contract | none | none | Relay block/window tests | none | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/CarryStallDetector.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | carry-progress liveness state | none | none | CarryStallDetectorTest; Regression_155 | none | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/ChainDbChainReader.java | relay_source | zw3rk | RETAIN_ZW3RK | running-node `ChainDb` reader adapter | `ChainReader`, `Point`, `Tip`, `PendingHeaderBuffer`, `ChainDb`, `StoredBlock` | `ChainDb`, active follow, `FullNodeMain`, `NodeFollower`, forge serve, N2C, Leios follow | ChainDbChainReaderTest; active-node regressions | node wiring only | current `node-app`; future zw3rk node adapter | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/DiskBodyStore.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | disk-backed relay body cache | `HashKey` | storage value codec until seam | DiskBodyStoreTest | relay runtime | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/HeartbeatWavefront.java | relay_source | Bitgongjakso | MOVE_BITGONG | heartbeat wavefront aggregation | none | none | HeartbeatWavefrontTest | TipWavefrontMain | current `node-app`; future `relay-tools` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/InMemoryBodyStore.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | in-memory relay body cache | none | none | relay body/window tests | relay runtime | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/LoggingChainReader.java | relay_source | zw3rk | RETAIN_ZW3RK | node-side reader observability adapter | `ChainReader`, `Point`, `Tip`, `BlockView`, `ConsumerRegistry`, `DiffusionObserver`, `DiffusionPath` | active node consumer/diffusion accounting | LoggingChainReaderTest; ConsumerObservabilityTcpTest | node wiring only | current `node-app`; future zw3rk node adapter | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java | relay_source | zw3rk | RETAIN_ZW3RK | running-node TxSubmission-to-Mempool adapter | `Mempool`, `TxConsumer` | `Mempool` | MempoolDiffusionTest; MempoolTxConsumerCapTest | node/forge wiring | current `node-app`; future zw3rk node adapter | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxProvider.java | relay_source | zw3rk | RETAIN_ZW3RK | running-node Mempool-to-TxSubmission adapter | `Mempool`, `TxProvider`, `TxSubmission2` | `Mempool` | MempoolTxProviderTest; MempoolTxProviderLockFreeServeTest | node wiring | current `node-app`; future zw3rk node adapter | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/MultiNetworkRelay.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | multi-network process lifecycle | relay service/runtime values | none after seam | MultiNetworkRelayTest; IsolationTest; StartupTest | RelayMain | current `node-app`; future `relay-app` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/N2nDuplex.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | combined N2N follow/respond/Tx duplex | `Mempool`, `Mux`, `ChainReader`, TxSubmission client/provider | `NodeFollower` and Mempool currently consume it | N2nDuplexTest; ForgeDiffuseTest | node and relay wiring | current `node-app`; future `relay-runtime` after zw3rk replacement | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/N2nResponders.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | N2N responder composition | `Mempool`, `Mux`, chain-sync/block-fetch/keepalive, Leios stores, TxSubmission server | current Mempool and chain reader parameters | N2nRespondersTest; relay TCP tests | relay listener/runtime | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java | relay_source | Bitgongjakso | MOVE_BITGONG | passive fleet `/v1/chain` fork analysis CLI | `Point`; seven fork-oracle types; fleet health rows | no active fork-choice dependency may move | NetworkForkMainTest; RelayForkDetectionTest | Gradle `networkFork`; Make `net-fork-scan`, `am-i-forked`, `diverge` | current `node-app`; future `fork-analysis`/`relay-tools` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/ParkTrackingChainReader.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | parked-reader state decorator | `ChainReader`, `Point`, `Tip` | neutral reader seam | relay park/freshness tests | relay runtime | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/PublicPeerFilter.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | public/dialable peer policy | `PeerAddress` | released network value | PublicPeerFilterTest; Regression_156 | relay bootstrap/swarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuth.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay bearer challenge/authentication | CBOR, `Ed25519`, `MuxChannel` | released mux/crypto artifacts | RelayAuthTest; Regression_relay7 | relay listener/client | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuthCert.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay authorization certificate | CBOR, `Ed25519` | released crypto artifact | RelayAuthCertTest | auth/keygen | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuthKeygen.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay certificate CLI | `Ed25519` | released crypto artifact | RelayAuthKeygenTest; auth runbook | Gradle `relayAuthKeygen` | current `node-app`; future `relay-tools` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBackoff.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay reconnect backoff | none | none | RelayBackoffTest | relay runtime | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPush.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | trusted block-push wire protocol | CBOR, `ProtocolException` | released protocol values | RelayBlockPushTest; Regression_172; Regression_199 | relay/producer backhaul | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPushClient.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | producer-side trusted push client | `ForgeLoop`, `MuxChannel`, `MuxException`, `BlockView` | `ForgeLoop` must be replaced by zw3rk block-produced seam | Regression_172; ForgeDiffuseTest | `RelayClientWiring` | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPushFeed.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | forge-to-push lifecycle/feed bridge | `ForgeLoop` | active `ForgeLoop` and `FullNodeMain` | Regression_172; ForgeDiffuseTest | `FullNodeMain`/`RelayClientWiring` | current `node-app`; future `relay-runtime` after zw3rk producer seam | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPushServer.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | trusted block-push receiver | mux/protocol responders, `BlockHeader`, `FollowSink`, `ChainDb` | `ChainDb` must be hidden by append/rollback seam | Regression_172; Regression_199 | relay listener | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayBootstrapDialer.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | bootstrap handshake/peer discovery | mux, handshake, keepalive, peer sharing | released network protocols | RelayBootstrapDialerTest; RelayResolveUpstreamsTest | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayDiffusionRecorder.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay diffusion metrics recorder | `DiffusionObserver`, `DiffusionPath`, `MetricsCsvPath` | neutral metrics values must be released | RelayDiffusionRecorderTest; relay-diffusion script test | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayEgressAuth.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | egress auth configuration | none | none | auth/egress tests | RelayClientWiring/relay client | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayEgressStatus.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | egress status state | none | none | RelayEgressStatusTest | RelayClientWiring | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFleetHealthMain.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | fleet health/fork collector and aggregator | `Relay`, `Point` | released protocol values only | RelayFleetHealthMainTest; relay-fly-health-test.sh | Gradle `relayFleetHealth`; Make `relay-fly-health`, `relay-fork-check` | current `node-app`; future `relay-tools` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFollowDeadlines.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | network/follow deadline policy | none | none | Regression_relay6 | RelayFollower/RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFollower.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | single-upstream active relay follower | `FollowDial`, `FollowPolicy`, `FollowSession`, `N2nFollowEngine`, chain clients, `TxProvider` | complete zw3rk follow seam | RelayFollowerTest; RelayNetworkFollowTest; follow regressions | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFreshnessSpikeMain.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay freshness probe CLI | `Tip` | released protocol value | relay freshness/follow tests | Gradle `relayFreshnessSpike` | current `node-app`; future `relay-tools` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayHealthCheck.java | relay_source | zw3rk | EXTRACT_ZW3RK_SEAM | reusable N2N health probe also used by full node | `Relay`, mux, handshake, chain sync, `Point`, `Tip` | `FullNodeMain` self-check | RelayHealthCheckTest | full-node self-check and relay tools | current `node-app`; future zw3rk health SPI plus destination adapter | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayHeartbeat.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay heartbeat value/format | `Tip` | released protocol value | RelayHeartbeatTest; service heartbeat test | RelayService/fleet scripts | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayMain.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay CLI/config/process root | `LoadSheddable`, `NetworkTarget`; entire relay assembly | neutral config/process values; no node entrypoint | RelayMainTest; MultiNetworkRelay tests; Fly parity | Gradle `relay`; Make `relay`; current `Main --relay-mode` | current `node-app`; future `relay-app` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayMemoryGovernor.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay memory load shedding | `LoadSheddable`, `ProcessMemory` | neutral memory descriptor seam | RelayMemoryGovernorTest; LivenessShedGateTest | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayPeerRegistry.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay peer registry | `PeerAddress` | released network value | RelayPeerRegistryTest | RelayService/swarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayProbeMain.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | single relay health probe CLI | `Relay`, `Point` | released protocol values | relay probe/health tests | Gradle `relayProbe` | current `node-app`; future `relay-tools` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayProducerHealthGate.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | producer egress/freshness gate | `Relay`, `Point` | zw3rk producer receives neutral gate result only | RelayProducerHealthGateTest | `RelayClientWiring`/`FullNodeMain` | current `node-app`; future `relay-runtime` plus zw3rk adapter | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayService.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | complete relay process assembly | `ChainReader`, Leios store, peer/relay server, relay components | neutral follow and protocol artifacts | RelayServiceTest; HeartbeatTest; LeiosWiringTest; TCP tests | RelayMain | current `node-app`; future `relay-app` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelaySwarm.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | multi-peer network-follow/swarm lifecycle | `Tip`, `FollowDial`, `FollowPolicy`, `FollowSession` | complete zw3rk follow seam | RelaySwarmTest; PeerDepartTest; network-follow regressions | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayTxForwarder.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay TxSubmission fanout | CBOR, `ConwayTx`, Tx consumer/provider/protocol | ledger transaction type must be behind supported protocol surface | RelayTxForwarderTest; MempoolDiffusionTest | RelayService/responders | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamClient.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | relay-to-upstream N2N client | `Mempool`, mux, `ChainReader`, handshake/keepalive, diffusion values | Mempool and reader signatures must be removed | RelayUpstreamClientTest; Regression_101 upstream | relay client wiring | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamListener.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | inbound relay N2N listener | mux/bearer, handshake, keepalive, `RelayServer`, TxSubmission client | released network/follow seams | RelayUpstreamListenerTest; TCP tests | RelayService | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmBackhaulWatchdog.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | stalled-backhaul cancellation/redial | none | follow cancellation semantics | SwarmBackhaulWatchdogTest; backhaul regressions | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmBodyFetcher.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | swarm body fetch and verification | `Point`, `BlockView`, `FetchedBlockVerifier` | released block view/verifier contract | BlockFetchTelemetryTest; Regression_146 | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmConnectionPool.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | pooled peer mux/fetch sessions | mux, `Point`, block-fetch, handshake | released network protocols | SwarmConnectionPoolTest; refetch regression | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmFollowStallGuard.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | follow stall detection/cancellation | none | follow cancellation semantics | SwarmFollowStallGuardTest; relay stall regressions | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmPeers.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | desired/current peer set | none | none | SwarmPeersTest; Regression_relay13 | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmTipGossip.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | intra-fleet tip gossip | `Point` | released protocol value | SwarmTipGossipTest; Regression_101 storm | RelaySwarm | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/TipArrival.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | observed-tip arrival value | none | none | TipArrivalTest; Regression_176 | relay metrics/tools | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/TipWavefront.java | relay_source | Bitgongjakso | MOVE_BITGONG | tip propagation aggregation | none | none | TipWavefrontTest; script fixtures | TipWavefrontMain | current `node-app`; future `relay-tools` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/TipWavefrontMain.java | relay_source | Bitgongjakso | MOVE_BITGONG | wavefront collector/CSV CLI | wavefront values only | none | TipWavefrontMainTest; wavefront script tests | Gradle `relayTipWavefront`; Make `relay-tip-wavefront`, `relay-wavefront-pdf` | current `node-app`; future `relay-tools` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/relay/WindowedChainReader.java | relay_source | Bitgongjakso | MOVE_AFTER_SEAM | bounded relay chain/window plus rollback/re-anchor | `ChainReader`, `Point`, `Tip`, `FetchedBlockVerifier`, `BlockHeader`, `FollowSink`, `ChainDb` | `ChainDb` append/rollback/re-anchor must be hidden by seam | WindowedChainReaderTest; ArrivalTest; regressions 32, 33, 58, relay2, relay3, relay12 | RelayService/follow sink | current `node-app`; future `relay-runtime` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowDial.java | follow_source | zw3rk | EXTRACT_ZW3RK_SEAM | cancellable dial/session factory | none | neutral lifecycle contract | RelayFollowerTest; RelaySwarmTest | zw3rk follow artifact | current `node-app`; future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowPolicy.java | follow_source | zw3rk | EXTRACT_ZW3RK_SEAM | active follow policy including `networkFollow` | none | policy and deadlines | RelayNetworkFollowTest; follow regressions | zw3rk follow artifact | current `node-app`; future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowSession.java | follow_source | zw3rk | EXTRACT_ZW3RK_SEAM | owns mux, handshake, keepalive, chain-sync, block-fetch and Tx lifecycle | mux/protocol clients, `TxProvider` | complete close/cancel/failure semantics | RelayFollowerTest; RelaySwarmTest; watchdog tests | zw3rk follow artifact | current `node-app`; future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowSink.java | follow_source | zw3rk | EXTRACT_ZW3RK_SEAM | append/rollback/re-anchor sink contract | `Point`, `Tip`, `ChainDb` | abstract `ChainDb`; keep node adapter zw3rk | WindowedChainReader tests; RelayBlockPush regressions | zw3rk follow artifact | current `node-app`; future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/N2nFollowEngine.java | follow_source | zw3rk | EXTRACT_ZW3RK_SEAM | chain-sync/block-fetch follow engine | CBOR, chain sync/fetch, `Point`, `Tip`, `ChainDb` | abstract storage and preserve rollback/re-anchor behavior | RelayNetworkFollowTest; RelayFollowerTest; regressions 58, 87, 176 | zw3rk follow artifact | current `node-app`; future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |

Count audit for this table: `relay_source = 53`, `follow_source = 5`, total `58`.

## 4. Exact 18-type imported surface and reverse references

These are the 18 node-local, follow, and fork-oracle types imported directly by relay production.
Same-package references, fully qualified references, and external reverse consumers were then checked
with a symbol census; the reverse-reference column below records the full production result by
basename. Each type appears exactly once.

| path | kind | target_owner | disposition | role | direct_dependencies | retained_node_dependencies | test_resource_paths | entrypoints | producing_package | completion_predicate | deadline |
|---|---|---|---|---|---|---|---|---|---|---|---|
| node-app/src/main/java/com/zw3rk/bean/node/ConsumerRegistry.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | neutral consumer observation registry | reverse: `ConsumerSummaryLogger`, `DiffusionTracker`, `DiffusionWiring`, `FullNodeMain`, `MultiPeerFollower`, `LoggingChainReader` | first five remain node-side | ConsumerObservabilityTcpTest and node diffusion tests | none | current `node-app`; future neutral zw3rk runtime-values artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/DiffusionObserver.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | diffusion event contract | reverse: `DiffusionPath`, `DiffusionTracker`, `FullNodeMain`, `MultiPeerFollower`, `RelayClientWiring`, `LoggingChainReader`, `RelayDiffusionRecorder`, `RelayService`, `RelayUpstreamClient` | node tracker/follower remain | relay diffusion and node observer tests | none | current `node-app`; future neutral zw3rk runtime-values artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/DiffusionPath.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | diffusion path value | reverse: `DiffusionObserver`, `DiffusionTracker`, `LoggingChainReader`, `RelayDiffusionRecorder`, `RelayUpstreamClient` | node diffusion tracker remains | relay diffusion tests | none | current `node-app`; future neutral zw3rk runtime-values artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/MetricsCsvPath.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | metrics path/value helper | reverse: `DiffusionTracker`, `ForgeAdoptionLedger`, `ProducerService`, `LeiosVoteLedger`, `RelayDiffusionRecorder` | node/forge/Leios consumers remain | metrics and relay diffusion tests | none | current `node-app`; future neutral zw3rk runtime-values artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/NetworkTarget.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | network name/magic target value | reverse: `FullNodeMain`, `HistoryRetention`, `Main`, `NodeBootstrap`, `ProducerWiring`, `RelayClientWiring`, `ReplayBenchmarkMain`, `N2NAdoptionMain`, `RelayMain` | all except relay launcher remain zw3rk | network/config and RelayMain tests | node and relay CLIs | current `node-app`; future neutral zw3rk config artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/ProcessMemory.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | process-memory sample/value | reverse: `FullNodeMain`, `RelayMemoryGovernor` | full-node memory governance remains | RelayMemoryGovernorTest and node memory tests | none | current `node-app`; future neutral zw3rk runtime-values artifact | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowDial.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | follow dial contract | reverse: `FollowSession`, `RelayFollower`, `RelaySwarm` | zw3rk owns contract | RelayFollowerTest; RelaySwarmTest | follow artifact | future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowPolicy.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | follow/network-follow policy | reverse: `FollowSession`, `FollowSink`, `N2nFollowEngine`, `RelayFollower`, `RelaySwarm`, `RelayUpstreamListener`, `WindowedChainReader` | zw3rk owns contract | RelayNetworkFollowTest; follow regressions | follow artifact | future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowSession.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | complete cancellable session lifecycle | reverse: `FollowDial`, `N2nDuplex`, `RelayFollower`, `RelaySwarm`, `SwarmBackhaulWatchdog`, `SwarmFollowStallGuard` | zw3rk owns contract | follower/swarm/watchdog tests | follow artifact | future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/FollowSink.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | append/rollback/re-anchor sink | reverse: `FollowSession`, `N2nFollowEngine`, `RelayBlockPushServer`, `WindowedChainReader` | zw3rk keeps node storage adapter | window/re-anchor/block-push tests | follow artifact | future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/follow/N2nFollowEngine.java | imported_surface | zw3rk | EXTRACT_ZW3RK_SEAM | N2N follow engine | reverse: follow package plus `RelayBlockPushServer`, `RelayFollower`, `RelaySwarm`, `RelayUpstreamListener`, `SwarmBackhaulWatchdog` | zw3rk owns supported behavior | network-follow/follower/regression tests | follow artifact | future `node-follow-runtime` | CP-SEAM | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/BranchInfo.java | imported_surface | Bitgongjakso | MOVE_BITGONG | passive branch description | reverse: `Divergence`, `DivergenceAnalyzer`, `NetworkForkMain` | none | NetworkForkMainTest | networkFork CLI | current `node-app`; future `fork-analysis` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainDag.java | imported_surface | Bitgongjakso | MOVE_AFTER_SEAM | passive observed-chain DAG | reverse: fork-oracle package, `NetworkForkMain`, `SentryAdoptionOracle` | active adoption consumes a narrow zw3rk decision input, not destination DAG source | fork-oracle and adoption tests | networkFork/adoption diagnostics | current `node-app`; future `fork-analysis` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainSnapshot.java | imported_surface | Bitgongjakso | MOVE_AFTER_SEAM | passive `/v1/chain` snapshot | reverse: `ChainDag`, `SentryChainClient`, `SentryChainException`, `NetworkForkMain`, `SentryAdoptionOracle` | active adoption boundary must not import destination implementation | fork-oracle and adoption tests | networkFork/adoption diagnostics | current `node-app`; future `fork-analysis` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/Divergence.java | imported_surface | Bitgongjakso | MOVE_BITGONG | passive divergence result | reverse: fork-oracle package and `NetworkForkMain` | unrelated same-name methods are not dependencies | NetworkForkMainTest; divergence tests | networkFork CLI | current `node-app`; future `fork-analysis` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/DivergenceAnalyzer.java | imported_surface | Bitgongjakso | MOVE_BITGONG | passive divergence analysis | reverse: fork-oracle package and `NetworkForkMain` | none | divergence tests | networkFork CLI | current `node-app`; future `fork-analysis` | CP-DIRECT | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/SentryChainClient.java | imported_surface | Bitgongjakso | MOVE_AFTER_SEAM | passive sentry `/v1/chain` HTTP client | reverse: `ChainBlock`, `ChainSnapshot`, `SentryChainException`, `NetworkForkMain`, `SentryAdoptionMain`, `SentryAdoptionOracle` | active adoption gets an zw3rk-owned observation/decision port | sentry client, networkFork, adoption tests | networkFork/adoption diagnostics | current `node-app`; future `fork-analysis` | CP-MOVE | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forkoracle/SentryChainException.java | imported_surface | Bitgongjakso | MOVE_AFTER_SEAM | passive client error/value | reverse: `SentryChainClient`, `NetworkForkMain`, `SentryAdoptionOracle` | active adoption maps destination failure through zw3rk port | sentry client and adoption tests | networkFork/adoption diagnostics | current `node-app`; future `fork-analysis` | CP-MOVE | before PKG-16D starts |

Count audit for this table: `imported_surface = 18`.

## 5. Reverse-reference closure outside relay/follow

This is the production reverse edge set that must be resolved before a source move. Eight rows are
the exact sorted result of direct `relay`/`follow` imports outside those packages; `Main` is the ninth
application-level edge but uses a fully qualified `RelayMain.run` reference instead of an import.
The additional rows record the requested owner-critical implementations and fully qualified
block-push references. No row authorizes moving the active node implementation.

| path | kind | target_owner | disposition | role | direct_dependencies | retained_node_dependencies | test_resource_paths | entrypoints | producing_package | completion_predicate | deadline |
|---|---|---|---|---|---|---|---|---|---|---|---|
| node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java | reverse_reference | zw3rk | RETAIN_ZW3RK | full-node composition; reader, health, Mempool and block-push wiring | imports `ChainDbChainReader`, `LoggingChainReader`, `MempoolTxConsumer`, `RelayHealthCheck`; fully qualifies `RelayBlockPushFeed`; calls `RelayClientWiring` | all active node state, adoption, forge and storage | full node/adoption/forge regressions | node launcher | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/N2cWiring.java | reverse_reference | zw3rk | RETAIN_ZW3RK | N2C reader wiring | `ChainDbChainReader` | N2C and `ChainDb` | N2C tests | node launcher | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java | reverse_reference | zw3rk | RETAIN_ZW3RK | active node network follower | `ChainDbChainReader`, `LoggingChainReader`, `N2nDuplex` | active chain selection/storage | follower tests | node launcher | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/RelayClientWiring.java | reverse_reference | zw3rk | RETAIN_ZW3RK | running-node adapter to destination relay egress | reader, auth, egress, producer-health, upstream client and block-push | zw3rk-owned adapter remains; signatures narrow to released port | relay client/producer health tests | `FullNodeMain` | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeServeMain.java | reverse_reference | zw3rk | RETAIN_ZW3RK | forge service composition | `ChainDbChainReader`, `MempoolTxConsumer` | `ForgeLoop`, Mempool, ChainDb | forge serve/diffusion tests | forge serve CLI | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forge/N2NAdoptionMain.java | reverse_reference | zw3rk | RETAIN_ZW3RK | active adoption diagnostic CLI | fleet health row values and `NetworkTarget` | active adoption policy | N2N adoption tests | N2N adoption CLI | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forge/N2NAdoptionOracle.java | reverse_reference | zw3rk | RETAIN_ZW3RK | active N2N adoption oracle | fleet health row values | active fork/adoption decision | oracle tests | producer/node | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosFollowMain.java | reverse_reference | zw3rk | RETAIN_ZW3RK | Leios active follow composition | `ChainDbChainReader` | node reader/storage | Leios follow tests | Leios follow CLI | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/Main.java | reverse_reference | zw3rk/Bitgongjakso coordinator | CONDITIONAL | current shared distribution router | fully qualified `RelayMain.run` for `--relay-mode` | normal node route remains | RelayMainTest; installDist/Fly launch | installed `node-app` script | current `node-app`; future separate `relay-app` | CP-MAIN; owner: LEAN-01 stage-3 coordinator | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java | reverse_reference | zw3rk | RETAIN_ZW3RK | active multi-peer fork choice/follow | consumer/diffusion values and node follow state | active fork choice | multi-peer/fork regressions | `FullNodeMain` | `node-app` | CP-KEEP | before PKG-16D starts |
| consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java | reverse_reference | zw3rk | RETAIN_ZW3RK | block production lifecycle | currently exposed to `RelayBlockPushClient`/`Feed` | consensus/producer implementation | consensus and ForgeDiffuseTest | full node/forge | `consensus` | CP-KEEP | before PKG-16D starts |
| ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java | reverse_reference | zw3rk | RETAIN_ZW3RK | running-node mempool implementation | currently exposed to relay adapters/duplex/responders/upstream | node transaction admission | Mempool adapter/diffusion tests | full node/forge | `ledger-conway` | CP-KEEP | before PKG-16D starts |
| storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java | reverse_reference | zw3rk | RETAIN_ZW3RK | canonical node chain store | currently exposed to readers/follow sink/engine/block-push/window | node persistence and rollback | ChainDb and relay window regressions | full node/follow | `storage` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forge/SentryAdoptionMain.java | reverse_reference | zw3rk | RETAIN_ZW3RK | operator entrypoint around active adoption | `SentryChainClient` | active decision remains zw3rk; passive HTTP acquisition is replaceable | sentry adoption tests | adoption CLI | `node-app` | CP-KEEP | before PKG-16D starts |
| node-app/src/main/java/com/zw3rk/bean/node/forge/SentryAdoptionOracle.java | reverse_reference | zw3rk | RETAIN_ZW3RK | active adoption decision/oracle | `ChainDag`, `ChainSnapshot`, `SentryChainClient`, `SentryChainException` | decision contract and safety policy | adoption oracle tests | producer/node | `node-app` | CP-KEEP | before PKG-16D starts |
| bean-commons/src/main/java/com/zw3rk/bean/commons/json/BoundedJson.java | reverse_reference | LEAN-07 coordinator | CONDITIONAL | bounded JSON helper used only by passive sentry client | sole production external consumer: `SentryChainClient` | no proven zw3rk runtime consumer after passive client moves | BoundedJsonTest; sentry client tests | none | current `bean-commons`; destination undecided | CP-COMMONS; owner: LEAN-07 coordinator | before PKG-16D starts |

## 6. Seven public relay mains and launch closure

Exactly seven classes in the 53-file set declare public `main` entrypoints:

| Main | Current Gradle task | Make/script/container route | Destination |
|---|---|---|---|
| `RelayMain` | `:node-app:relay` | Make `relay`; `Main --relay-mode`; `cloud/relay-fly/entrypoint.sh` | `relay-app` |
| `RelayAuthKeygen` | `:node-app:relayAuthKeygen` | `lode/runbooks/relay-auth-keygen.md` | `relay-tools` |
| `RelayProbeMain` | `:node-app:relayProbe` | direct Gradle/operator use | `relay-tools` |
| `RelayFreshnessSpikeMain` | `:node-app:relayFreshnessSpike` | direct Gradle/operator use | `relay-tools` |
| `RelayFleetHealthMain` | `:node-app:relayFleetHealth` | Make `relay-fly-health`, `relay-fork-check`; `scripts/relay-fly-health.sh` | `relay-tools` |
| `NetworkForkMain` | `:node-app:networkFork` | Make `net-fork-scan`, `am-i-forked`, `diverge` | `fork-analysis` |
| `TipWavefrontMain` | `:node-app:relayTipWavefront` | Make `relay-tip-wavefront`, `relay-wavefront-pdf`; two scripts | `relay-tools` |

The installed `node-app` script currently launches `Main`, so the Fly image contains the full node
distribution merely to reach `RelayMain`. `cloud/relay-fly/entrypoint.sh` appends
`-Dbean.relay.networkFollow=true` when `NETWORK_FOLLOW` is non-empty and executes
`/opt/node-app/bin/node-app --relay-mode`. `fly.toml` currently sets `NETWORK_FOLLOW = "1"`.
Stage 3 must preserve that exact environment/property/launcher path before CP-MAIN can pass.

## 7. Tests, resources, infrastructure, scripts, and documents

### 7.1 Test ownership

The 91 sorted files under `node-app/src/test/java/com/zw3rk/bean/node/relay` are one mechanical
closure. Tests follow their subjects:

- retain in zw3rk: `ChainDbChainReaderTest`, `ConsumerObservabilityTcpTest`, `ForgeDiffuseTest`,
  `LoggingChainReaderTest`, `MempoolDiffusionTest`, `MempoolTxConsumerCapTest`,
  `MempoolTxProviderLockFreeServeTest`, and `MempoolTxProviderTest`;
- become zw3rk seam/contract tests and are also run against the external consumer:
  `N2nDuplexTest`, `RelayHealthCheckTest`, `RelayNetworkFollowTest`, and the lifecycle,
  cancellation, rollback and re-anchor portions of follower/swarm/window regression tests;
- all other relay-package tests move with their Bitgongjakso subject after CP-SEAM. Shared
  cross-boundary tests are split into provider contract and destination assembly assertions rather
  than copied with mutable source dependencies.

The exact set is reproducible by the command in section 1. Its alphabetical first/last paths are
`BlockFetchTelemetryTest.java` and `WindowedChainReaderTest.java`; no test outside that sorted range
is silently claimed by this package. The required focused gate is:

    RelayNetworkFollowTest
    RelayFollowerTest
    RelayServiceTest
    RelaySwarmTest
    Regression_32_*
    Regression_33_*
    Regression_58_*
    Regression_87_*
    relay/Regression_101_*
    relay/Regression_146_*
    relay/Regression_172_*
    relay/Regression_176_*
    relay/Regression_194_*

### 7.2 Fly closure

All nine tracked files move to Bitgongjakso after the stage-3 launcher exists:

    cloud/relay-fly/.dockerignore
    cloud/relay-fly/.gitignore
    cloud/relay-fly/Dockerfile
    cloud/relay-fly/README.md
    cloud/relay-fly/entrypoint-leios.sh
    cloud/relay-fly/entrypoint.sh
    cloud/relay-fly/fly.toml
    cloud/relay-fly/mem.sh
    cloud/relay-fly/scale.sh

`entrypoint-leios.sh` is retained as historical/deployment context only until the destination confirms
whether it is still an executable route; it must not be treated as the active process group. The
active path is `entrypoint.sh -> --relay-mode -> RelayMain`.

### 7.3 Script and fixture closure

The name-derived script closure is 29 paths: 9 production scripts, 11 fixture files, and 9 tests.
They move to Bitgongjakso with the subject after their destination entrypoints replace Gradle
`node-app` calls. The exact sorted groups are:

    scripts/check-relay-proxy-proto.sh
    scripts/relay-diffusion-merge.py
    scripts/relay-fly-health.sh
    scripts/relay-fly-telemetry.sh
    scripts/relay-reach-sample.sh
    scripts/relay-resource-sample.sh
    scripts/relay-tip-wavefront.sh
    scripts/relay-wavefront-pdf.sh
    scripts/relay-wavefront-plot.R

    scripts/test/fixtures/relay-fly-telemetry/aaaaaaaaaa0001.json
    scripts/test/fixtures/relay-fly-telemetry/bbbbbbbbbb0002.json
    scripts/test/fixtures/relay-fly-telemetry/machines.json
    scripts/test/fixtures/relay-tip-wavefront/framachine0001.json
    scripts/test/fixtures/relay-tip-wavefront/grumachine0003.json
    scripts/test/fixtures/relay-tip-wavefront/iadmachine0002.json
    scripts/test/fixtures/relay-tip-wavefront/machines.json
    scripts/test/fixtures/relay-tip-wavefront/nrtmachine0007.json
    scripts/test/fixtures/relay-tip-wavefront/sinmachine0006.json
    scripts/test/fixtures/relay-tip-wavefront/sjcmachine0005.json
    scripts/test/fixtures/relay-tip-wavefront/stopmachine004.json

    scripts/test/leios-relay-topology-test.sh
    scripts/test/regen-forge-pdfs-relay-overlay-test.sh
    scripts/test/relay-diffusion-merge-test.sh
    scripts/test/relay-fly-health-test.sh
    scripts/test/relay-fly-telemetry-test.sh
    scripts/test/relay-proxy-proto-test.sh
    scripts/test/relay-tip-wavefront-test.sh
    scripts/test/relay-wavefront-pdf-test.sh
    scripts/test/relay-wavefront-plot-test.R

Forge/adoption scripts that merely consume relay evidence stay with Bitgongjakso node operations or
zw3rk producer operations according to their primary subject; a filename mention is not authority to
move active `ForgeLoop` or adoption code.

### 7.4 Runbooks and historical evidence

These three operational runbooks follow the relay deployment:

    lode/runbooks/light-relay-deploy.md
    lode/runbooks/relay-auth-keygen.md
    lode/runbooks/relay-fly-deploy.md

The 14 relay-named plans, two handoffs, and nine relay-named reports/security findings remain
historical evidence during extraction. They are copied or linked by the final manifest only after
relative links and ownership statements are rewritten; they are not executable completion evidence.

## 8. Behavioral seam requirements

The stage-2 zw3rk seam is not complete unless it preserves every boundary below:

| Boundary | Current anchors | Required contract evidence |
|---|---|---|
| lifecycle | `FollowDial`, `FollowSession`, `RelayFollower`, `RelaySwarm`, `MultiNetworkRelay` | one owner for start/close; idempotent close; no orphan threads/sockets; startup failure closes already-open resources |
| cancellation | `FollowSession`, `SwarmBackhaulWatchdog`, `SwarmFollowStallGuard`, `RelayFollowDeadlines` | blocked mux/fetch/chain-sync work terminates by deadline; interrupt ownership and redial semantics remain characterized |
| rollback | `FollowSink`, `N2nFollowEngine`, `WindowedChainReader`, `ChainDb` | rollback point validation, bounded-window mutation, body/header consistency, and committed-store adapter semantics are explicit |
| re-anchor | `N2nFollowEngine`, `WindowedChainReader`, relay2/relay3/sw1 regressions | stale/nonlanding/deep-backfill recovery chooses a bounded known point and cannot silently wipe the shared window |
| network-follow | `FollowPolicy.networkFollow`, `RelayService`, `RelayFollower`, `RelaySwarm` | concurrent bootstrap follows share the intended window, fanout/deadlines/backoff match, and `NETWORK_FOLLOW` parity is tested |
| block-push | `RelayBlockPush*`, `ForgeLoop`, `FullNodeMain`, `RelayClientWiring` | zw3rk publishes a neutral block-produced/accepted port; forge and ChainDb types do not leak into destination APIs; pull and push remain coherent |
| responder | `N2nResponders`, `RelayUpstreamListener`, `N2nDuplex` | supported chain-sync/block-fetch/keepalive/TxSubmission composition with protocol-violation and shutdown behavior |
| auth | `RelayAuth`, `RelayAuthCert`, `RelayEgressAuth`, `RelayAuthKeygen` | certificate/challenge/wire compatibility and redial preemption are pinned; retained crypto dependencies are explicitly budgeted |
| metrics | `ConsumerRegistry`, `DiffusionObserver`, `DiffusionPath`, `MetricsCsvPath`, wavefront values | neutral event/value schema, bounded cardinality, CSV compatibility, and destination script fixtures remain green |
| health | `RelayHealthCheck`, `RelayHeartbeat`, `RelayFleetHealthMain`, `RelayProducerHealthGate` | distinguish node self-check, relay liveness, fleet aggregation, producer gate, and passive fork report; failure/exit contracts are pinned |

The shared window is destination-owned relay state. The node's canonical `ChainDb` is not. The
stage-2 sink/reader interfaces must therefore expose the minimum append/read/rollback/re-anchor
semantics while their `ChainDb` adapters stay in zw3rk.

## 9. Current distribution closure and budget gate

The exact characterization command completed successfully:

    nix develop --accept-flake-config -c gradle :node-app:installDist \
      --max-workers=1 --offline --no-build-cache --rerun-tasks --console=plain

Current `node-app/build/install/node-app` content is **21,743,119 bytes** in **19 jars**
(allocated size 21,786,624 bytes). This is the whole-node distribution, not an acceptable final relay
bundle:

| Jar | Bytes |
|---|---:|
| `bcprov` | 8,324,412 |
| `bean-commons` | 27,632 |
| `cbor` | 21,744 |
| `commons-codec` | 372,687 |
| `commons-compress` | 1,087,319 |
| `commons-io` | 508,826 |
| `commons-lang3` | 674,238 |
| `consensus` | 158,598 |
| `crypto` | 25,104 |
| `crypto-ffi-sodium` | 35,949 |
| `ledger-byron` | 31,114 |
| `ledger-conway` | 614,315 |
| `ledger-dijkstra` | 38,782 |
| `network-mux` | 22,861 |
| `network-protocols` | 426,695 |
| `node-app` | 1,647,294 |
| `plutus-uplc` | 230,833 |
| `storage` | 153,496 |
| `zstd-jni` | 7,327,847 |

Before any source move, the coordinator must record an agreed numeric size ceiling and dependency
allowlist. The final relay distribution must exclude unrelated `ledger-conway`, Plutus, consensus,
crypto-FFI, snapshot/zstd, node diagnostics, and producer tooling. Authentication crypto and
BouncyCastle may remain only with an explicit closure justification. This report records the
baseline; it does not invent an unapproved ceiling.

## 10. Fresh `bean-commons` consumer census

The module has ten tracked files: build logic; four production utilities (`BoundedHttp`,
`AtomicFiles`, `VerifiedArtifact`, `BoundedJson`); `package-info`; and four tests. The fresh production
and project-edge census is:

- the only Gradle consumer is `node-app` via `implementation(project(":bean-commons"))`;
- the only production import outside `bean-commons` is
  `node-app/.../forkoracle/SentryChainClient.java -> BoundedJson`;
- `BoundedHttp`, `AtomicFiles`, and `VerifiedArtifact` have no external production consumer;
- tests of those utilities are internal to `bean-commons`.

Thus the final zw3rk node has no proven need for `bean-commons` after the passive sentry client is
removed. The module still remains `CONDITIONAL`, owner LEAN-07 coordinator, predicate CP-COMMONS,
deadline `before PKG-16D starts`.

## 11. Ordered implementation plan and stop conditions

1. Freeze the relay/follow/fork/adoption lane and accept this count/ownership inventory.
2. Agree the relay dependency allowlist and numeric distribution ceiling.
3. Extract and publish `node-follow-runtime` with full lifecycle/cancellation/rollback/re-anchor
   contracts and zw3rk `ChainDb`/active-node adapters.
4. Extract the six neutral node runtime/config/metrics values, with consumer tests from released
   artifacts.
5. Introduce neutral producer block-created/accepted and health/adoption ports; keep
   `ForgeLoop`, Mempool, ChainDb, active fork choice, and running adapters zw3rk-owned.
6. Create Bitgongjakso `relay-runtime`, `relay-app`, `relay-tools`, and passive `fork-analysis`
   modules. Move code and subject tests only after their prerequisite seam is green.
7. Replace all seven Gradle/Make/script entrypoints and prove `NETWORK_FOLLOW` Fly parity.
8. Build the destination distribution, enforce the allowlist/ceiling, and run immutable
   clean-checkout consumer tests.
9. Move Fly/scripts/fixtures/runbooks, remove `Main --relay-mode`, and prove zw3rk builds and runs
   without destination source.

Stop on any network-follow/fork/freshness behavior change, incomplete cancellation ownership,
rollback/re-anchor mismatch, producer/internal type leak, unagreed size budget, active sibling work in
the same lane, or need for a sibling source checkout. A relay implementation remaining in the final
zw3rk tree is not accepted.

## 12. Verification evidence

Completed at the frozen base:

- focused offline Gradle suite, one worker: `RelayNetworkFollowTest`, `RelayFollowerTest`,
  `RelayServiceTest`, `RelaySwarmTest`, and the named regression families 32, 33, 58, 87, 101, 146,
  172, 176, 194 — **PASS**, 40 tasks, 58 seconds;
- `:node-app:installDist`, offline, one worker, rerun — **PASS**, 19 jars,
  21,743,119 content bytes;
- fixture-backed scripts: `leios-relay-topology-test.sh`, `relay-fly-health-test.sh`,
  `relay-fly-telemetry-test.sh`, `relay-proxy-proto-test.sh`, `relay-tip-wavefront-test.sh` —
  **PASS**;
- sorted closure count audit — **53 relay + 5 follow + 18 imported surfaces**;
- no code, build, script, test, generated index, runtime, or live-infrastructure edit was made.
