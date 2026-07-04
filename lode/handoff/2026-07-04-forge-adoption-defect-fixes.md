---
type: Handoff
title: "Forge adoption defect fixes handoff"
date: 2026-07-04
status: Implementation complete for catalogue defects; operational evidence gates pending
---

# Forge adoption defect fixes handoff

## Landing state

Implementation continued in the current goal worktree/branch:

- worktree: `/Users/angerman/Projects/iohk/bean-forge-adoption-fixes`
- branch: `goal/forge-adoption-defects`

Continuation commits:

1. `38609b85f test(blockfetch): reproduce FAD21 range scan amplification`
2. `3d2d85e26 network: cap blockfetch responder ranges`
3. `0784459f6 test(producer): reproduce public protocol-major pin`
4. `be58650f1 producer: guard public protocol-major overrides`
5. `8f70faeb2 test(node): cover FAD09 denominator edge cases`
6. `8497967df test(relay): reproduce relaxed mempool tx diffusion`
7. `cf4819145 relay: gate tx diffusion on full mempool validation`
8. `31503e206 relay: gate leios producer forging on relay fanout health`
9. `4b9ed74cf relay: bound public egress resource pressure`

Earlier implementation was completed in a separate worktree/branch:

- worktree: `/Users/angerman/Projects/iohk/bean-fad-fixes`
- branch: `fix/forge-adoption-defects`
- base in this worktree: `2c1d913cc docs(forge): catalogue relay adoption defects`
- amended catalogue source reconciled from: `5306f3e30 docs(forge): deepen adoption defect catalogue`

Commits on top of the catalogue:

1. `ca930c7de relay: verify fetched blocks before serving`
2. `0c5502ce1 network: harden mux liveness and tx submission`
3. `1af9cbffd relay: enforce relay-auth certificate policy`
4. `a4e37c5cb producer: track led-slot outcomes and diffusion pulls`
5. `188ea6098 ops: add forge adoption evidence gates`
6. `455a707f8 docs: record forge adoption defect fixes`
7. `f9f148155 docs(forge): reconcile adoption defect status`
8. `f7054c8b9 producer: pack forge body within block limits`
9. `4df7b9cb8 producer: stamp live enacted protocol major`
10. `ed5ad8820 producer: gate relaxed mempool from forge`
11. `783a3bbc9 producer: fail closed public snapshot trust`
12. `9a7040b72 relay: bind fetched bodies to headers`
13. `13d23cbb4 producer: ledger forge adoption by led slot`
14. `998ba27aa network: close sentry keepalive failures`
15. `0cd000661 relay: cap upstream pre-auth sources`
16. `72869f1e5 producer: gate adoption telemetry controls`
17. `d4348a3b1 ops: cross-check relay reach topology gates`

## Read-first links

1. [Original catalogue](../reports/2026-07-04-forge-adoption-defect-catalogue.md)
2. [Fix status report](../reports/2026-07-04-forge-adoption-defect-fixes.md)
3. [Forge adoption operational gates](../runbooks/forge-adoption-ops-gates.md)
4. [Relay auth keygen runbook](../runbooks/relay-auth-keygen.md)
5. [Adoption latency plan](../plan/adoption-latency.md)

## Accepted state

- FAD-01/02/03/04 correctness foundation is fixed with regression tests. The latest cross-check
  confirms `NodeFollower` and `bean-index` live fetch paths use the shared fetched-block verifier
  with the full ChainSync header, and the default `ChainReader.blockRange` no longer returns sparse
  ranges.
- FAD-05/06/07/12/13 security/liveness package is fixed with regression tests. The latest
  cross-check caps producer-upstream pre-auth sources, proves slow-loris timeout slot release, closes
  the sentry outbound keepalive gap, and adds separate TxSubmission2 negative tests for wrong count,
  wrong order, wrong txid, and advertised-size-only mismatch.
- FAD-08 preview rolls to tip-delivery ranking by default with an env rollback; preprod remains
  adoption-ranked by default. Darwin launchers now expose per-network peer-rank, forge-veto,
  max-slots-behind, and late-spin env knobs, and `forge-run` records `peer_rank` plus
  `follow_pipeline_depth`. Enforced veto remains blocked on live tip-delivery evidence and a
  calibrated policy, not the old wall-clock tip-gap rule alone.
- FAD-09 has a single per-led-slot adoption ledger. Live producers write
  `forge-adoption-ledger-<network>.csv` by joining led-slot outcomes with structured
  `ForgeAdoptionTracker` verdicts; `scripts/forge-adoption-ledger.sh` builds the same schema from
  `led-slot-outcomes` plus external `forge-outcomes` for canonical-chain reports.
- FAD-15 now has stronger gates: Darwin resource samples include per-JVM GC count/time, and the ops
  gate checks evidence freshness, numeric completeness, host CPU/load/swap/free memory, per-JVM
  CPU/RSS, GC deltas, recent forge `wake_ms`, and slot-leap rows from `forge-loop-health`.
- FAD-16 backfills early pulls, records total pull counts beyond the first ten timing samples,
  observes optimized `blockRange` serves per decoded block, and uses non-observing BlockFetch
  preflight so failed sparse ranges do not emit pull telemetry.
- FAD-17 is fixed for the full producer path: live pparams retain block body/ex-unit limits,
  producer packing selects an in-budget subset, Dijkstra certificate segment bytes are accounted for,
  only selected mempool entries are drained, and `ForgeLoop` has a final fail-closed body-size guard.
- FAD-18 is fixed for the full producer path: each forge reads the live enacted pparams supplier for
  the header protocol major and Dijkstra/Conway era choice; explicit `--protocol-major` remains fixed
  and logs as a devnet/test-only override.
- FAD-20 is fixed fail-closed for producer content: relaxed mempools remain usable for observation
  and diffusion, but RB forge packing and Leios EB forging ignore relaxed or UTxO-only contents and
  forge empty bodies until UTxO + pparams full validation is armed.
- FAD-19 is fixed fail-closed for public producer snapshot trust: public preview/preprod/mainnet
  producers use strict Mithril verification, missing manifest/certificate-chain/beacon/digests
  abort before snapshot bytes are trusted or producer relay clients are started, and
  `--insecure-snapshot` requires the explicit dev/test
  `BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1` override. Darwin preview/preprod launchers no
  longer pass `--insecure-snapshot`.
- FAD-10/11/14/15 are operationally gated. FAD-10 rejects stale/weak/zero-parked relay reach samples.
  FAD-11 now has an active producer-dial-in Leios relay path and producer-side `RelayProducerHealthGate`.
  FAD-14 now has BlockFetch response byte budgets, relay tx-buffer byte caps, and relay RSS/HWM gate
  inputs. Live reach/topology/memory/resource evidence is still required before production claims.

## Blockers / pickup points

Production evidence is still required for operational FADs:

- Run `scripts/relay-reach-sample.sh` on schedule and require `scripts/forge-adoption-ops-gate.sh`
  to pass before claiming relay reach is adequate.
- Run `scripts/relay-resource-sample.sh` on schedule and require the same gate before claiming the
  256 MB relay fleet remains inside RSS/HWM limits under public fan-out.
- Run `scripts/darwin2-resource-sample.sh` on schedule and require the same gate before changing
  spin windows, co-hosting, or forge-veto enforcement.
- For Leios Fly, capture startup logs plus relay-health evidence proving public `:3003` follows the
  producer that dials in on `:4003` before treating it as bean diffusion.
- Keep `--forge-veto monitor` until tip-delivery rollout evidence exists; do not enforce from the
  old wall-clock gap alone.

Implementation remains:

1. FAD-14 operational hardening evidence: the byte caps and resource gate are implemented, but the
   adversarial 256 MB memory/fan-out soak still needs to run before raising public pressure.
2. FAD-08 enforced-veto policy still needs tip-delivery soak data and a threshold calibrated against
   real propagation misses.
3. FAD-10/FAD-11 still need live external-reach and Leios relay-health evidence.

## Verification

The existing branch recorded focused Gradle suites in the fix status report. Re-run the relevant suites
after each new producer slice; do not rely on the old branch record after changing shared pparams,
forge, or mempool code.

FAD-17 verification completed in this worktree:

- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.SnapshotLoaderTest`
- `:consensus:test --tests com.zw3rk.bean.consensus.BlockPackerTest`
- `:node-app:compileTestJava`
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest`

FAD-18 verification completed in this worktree:

- red test: missing `ProducerWiring.forgeProtocolMajorSupplier(...)` helper failed compilation.
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest.protocolMajorSupplierTracksLiveServedPparams --tests com.zw3rk.bean.node.ProducerWiringTest.explicitProtocolMajorOverrideStaysFixedAndIgnoresLivePparams`
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest`

FAD-20 verification completed in this worktree:

- red test: missing `Mempool.isFullValidationEnabled()` and
  `ProducerWiring.forgeableMempoolSnapshot(...)` failed compilation.
- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.MempoolTest.validationPostureIsObservableForForgeSafety :node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest.fullValidationMempoolCanFeedForge --tests com.zw3rk.bean.node.ProducerWiringTest.relaxedMempoolCannotFeedForge --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest.relaxedMempoolYieldsNoEbEvenWhenItHoldsTransactions`
- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.MempoolTest :node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest --tests com.zw3rk.bean.node.regression.Regression_137_leios_eb_forge_drains_mempool`
- attempted `LeiosDemoWireLoopbackTest` failed before the mempool path on native `libblst.dylib`
  initialization in this direct-shell environment.

FAD-11/FAD-14/FAD-21 continuation verification completed in `bean-forge-adoption-fixes`:

- FAD-11: `RelayProducerHealthGateTest`, `RelayMainTest`, `RelayUpstreamListenerTest`,
  `NodeConfigTest`, `scripts/test/leios-relay-topology-test.sh`,
  `scripts/test/darwin-bean-node-launcher-test.sh`, and `scripts/test/relay-fly-health-test.sh`.
- FAD-14/FAD-21 focused:
  `Regression_FAD14_blockfetch_response_byte_budget`,
  `Regression_FAD21_blockfetch_range_preflight_cap`, `BlockFetchServerTest`,
  `RelayTxForwarderTest`, `RelayMainTest`, and `scripts/test/forge-adoption-ops-gate-test.sh`.
- FAD-14/FAD-21 broader: full `:network-protocols:test` and `:node-app:test --tests
  'com.zw3rk.bean.node.relay.*'`.

FAD-19 verification completed in this worktree:

- red test: the strict-policy tests first failed compilation on missing
  `MithrilSnapshotVerification.VerificationPolicy`, `MithrilSnapshotVerification.verify(...)`, and
  `NodeBootstrap.snapshotVerificationPolicy(...)`.
- `:node-app:test --tests com.zw3rk.bean.node.MithrilSnapshotVerificationTest`
- `:node-app:test --tests com.zw3rk.bean.node.MithrilSnapshotVerificationTest --tests com.zw3rk.bean.node.mithril.MithrilAncillaryVerifierTest --tests com.zw3rk.bean.node.mithril.CardanoDatabaseDigestsTest --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifiesRealGenesisCertificate --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.rejectsGenesisUnderTheWrongKey --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifyChainAcceptsTheLoneGenesis --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.verifyChainJsonParsesAndVerifiesAPersistedChain --tests com.zw3rk.bean.node.mithril.MithrilCertificateChainTest.rejectsABrokenLink`
- broad `:node-app:test --tests 'com.zw3rk.bean.node.mithril.*'` is not a valid FAD-19 signal
  in this shell: unrelated BLS-backed Mithril tests failed on native `SymbolLookup` /
  `MithrilBlsTest` initialization before the targeted strict-policy surfaces.

FAD-01/FAD-04 relay chain/body truth cross-check completed in this worktree:

- red test: missing `NodeFollower.validateFetchedBlock(byte[], BlockHeader, Point)` failed
  compilation; the old path only accepted an expected header hash.
- `:network-protocols:test --tests com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest :node-app:test --tests com.zw3rk.bean.node.NodeFollowerTest.rejectsABlockWhoseDecodedHeaderFieldsDoNotMatchTheChainSyncHeader :bean-index:test --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest.n2nBlockSourceAcceptsOnlyBlockFetchBytesBoundToTheRollForwardHeader --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest.n2nBlockSourceRejectsFetchedBodyNotBoundToTheRollForwardHeader`
- `:network-protocols:test --tests com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifierTest --tests com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServerTest --tests com.zw3rk.bean.network.protocols.blockfetch.BlockViewDijkstraTest :node-app:test --tests com.zw3rk.bean.node.NodeFollowerTest --tests com.zw3rk.bean.node.BlockLifecycleEventsTest --tests com.zw3rk.bean.node.PerfMeasurementGroundTruthTest :bean-index:test --tests com.zw3rk.bean.index.ingest.DijkstraIngestTest`

FAD-09 KPI ledger verification completed in this worktree:

- red test: `ForgeAdoptionLedgerTest` first failed compilation on missing `ForgeAdoptionLedger` and
  structured `ForgeAdoptionTracker.AdoptionVerdict`.
- `:node-app:test --tests ForgeAdoptionLedgerTest --tests ForgeAdoptionTrackerTest --tests ProducerServiceCsvTest --tests ProducerServiceTest`
- `bash -n scripts/forge-adoption-ledger.sh scripts/test/forge-adoption-ledger-test.sh`
- `bash scripts/test/forge-adoption-ledger-test.sh`
- `nix develop --accept-flake-config -c shellcheck scripts/forge-adoption-ledger.sh scripts/test/forge-adoption-ledger-test.sh`

FAD-07/FAD-13 relay hardening cross-check completed in this worktree:

- red test: `SentryKeepAliveLoopTest` first failed compilation on missing `SentryKeepAliveLoop`.
- `:sentry-protocol:test --tests SentryKeepAliveLoopTest --tests CapturePeerConnectionLoopbackTest --tests SentryFollowerLoopbackTest :network-protocols:test --tests KeepAliveRunnerTest`
- `:network-protocols:test --tests TxSubmission2LoopbackTest`

FAD-05 producer-upstream admission cross-check completed in this worktree:

- `:node-app:test --tests RelayUpstreamListenerTest`

FAD-08/FAD-15/FAD-16 adoption-control cross-check completed in this worktree:

- `:network-protocols:test --tests BlockFetchServerTest :node-app:test --tests BlockFetchTelemetryTest --tests LoggingChainReaderTest --tests ProducerServiceTelemetryCsvTest --tests ProducerServiceCsvTest --tests com.zw3rk.bean.node.forge.regression.Regression_forge_metrics_header_stable`
- `bash -n scripts/forge-adoption-ops-gate.sh scripts/darwin2-resource-sample.sh scripts/test/forge-adoption-ops-gate-test.sh ops/darwin-2/bean-node.sh scripts/test/darwin-bean-node-launcher-test.sh`
- `bash scripts/test/forge-adoption-ops-gate-test.sh`
- `bash scripts/test/darwin-bean-node-launcher-test.sh`
- A direct run including `ForgeServiceTest` is not a valid signal in this shell because it fails on
  native `libsodium.dylib` initialization before the telemetry assertions.

FAD-10/FAD-11 reach/topology cross-check completed in this worktree:

- `bash -n scripts/relay-reach-sample.sh scripts/forge-adoption-ops-gate.sh scripts/test/forge-adoption-ops-gate-test.sh cloud/relay-fly/entrypoint-leios.sh scripts/relay-fly-health.sh scripts/test/leios-relay-topology-test.sh scripts/test/relay-fly-health-test.sh`
- `bash scripts/test/forge-adoption-ops-gate-test.sh`
- `bash scripts/test/leios-relay-topology-test.sh`
- `bash scripts/test/relay-fly-health-test.sh`
- `nix develop --accept-flake-config -c shellcheck scripts/relay-reach-sample.sh scripts/forge-adoption-ops-gate.sh scripts/test/forge-adoption-ops-gate-test.sh cloud/relay-fly/entrypoint-leios.sh scripts/relay-fly-health.sh scripts/test/leios-relay-topology-test.sh scripts/test/relay-fly-health-test.sh`

The direct broad `:consensus:test` run is not a valid FAD-17 signal in this shell: it ran unrelated
native crypto/BLS tests and failed on native initialization (`SymbolLookup` / `BlsVote`) before the
focused packer surface.

Additional shell checks passed:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n scripts/forge-adoption-ledger.sh scripts/test/forge-adoption-ledger-test.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
bash scripts/lode-index.sh
bash scripts/lode-index.sh --check
./scripts/lode-check.sh
make docs-check
git diff --check
sh -n ops/darwin-2/bean-node.sh
```

`scripts/forge-adoption-ops-gate.sh` was exercised against synthetic passing and failing CSV inputs.
Direct `shellcheck` was unavailable in this shell (`command not found`), but the Nix shellcheck path
passed for the new FAD-09 scripts.
`./scripts/lode-check.sh` and `make docs-check` passed with the pre-existing broken-link warning in
`lode/handoff/2026-07-04-forge-provenance-snapshot.md`.

## Next safe move

Continue with final verification and commit hygiene. Remaining non-code evidence items are live
FAD-10 relay reach samples, FAD-11 relay-health tip equality evidence, FAD-14 adversarial fan-out soak,
FAD-15 leader-window resource samples, and deeper FAD-08 enforced-veto policy if enforcement is in scope.
