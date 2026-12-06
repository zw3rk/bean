/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.BootServices.n2cEpochSchedule;
import static com.zw3rk.bean.node.BootServices.n2cSafeFromTip;
import static com.zw3rk.bean.node.BootServices.n2cShelleySlotLengthMs;
import static com.zw3rk.bean.node.BootServices.n2cSystemStartMillis;
import static com.zw3rk.bean.node.BootServices.startMemoryReportLoop;
import static com.zw3rk.bean.node.BootServices.startOverlayCheckpointLoop;
import static com.zw3rk.bean.node.GovernanceBoot.enactedProtocolMajor;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 3 of {@link FullNodeMain#run}: build the N2C query surface, start the relay health
 * gate, the memory report and overlay checkpoint loops, the history pruner and EB collector and the
 * consumer summary, and take the process-wide tx-ingest registry. Everything the node's two
 * listeners (N2C and inbound N2N) need exists once this stage returns.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class LocalServicesStage {

  private LocalServicesStage() {}

  /** The context this stage hands to the stages after it. */
  record LocalServices(
      java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer,
      java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport,
      ChainNodeQueryState chainQueryState,
      TxIngestActivity ingest,
      java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer> ledgerCheckpointerRef,
      // WS57 L2d: the multi-peer branch ledger gate, set once FollowStage/MultiPeerFollowBoot
      // builds one (stage 12), read lazily by ServeStage's /metrics supplier (stage 4, already
      // running by then). Null before that, off single-peer (--target), and OFF/unwired.
      java.util.concurrent.atomic.AtomicReference<MultiPeerBranchLedgerGate> ledgerGateRef,
      // WS64 item 4: the single-peer follow's wedge-forensics forensics instance, set once
      // NodeFollower#follow builds one (stage 12, single-peer --target path only), read lazily by
      // ServeStage's /metrics supplier. Null before that, and off the multi-peer (--peers) path,
      // which has no per-block RejectedBlockForensics today (WS64 scoped item 2's capture to the
      // path that actually produced the #156 wedge; the multi-peer gate still gets item 1's
      // structured exception message via BranchBlock's hash).
      java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics> forensicsRef,
      java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef,
      LocalStateQueryDispatcher queries,
      AtomicBoolean relayHealthReady,
      AtomicBoolean running,
      java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport,
      // NDC fix5 (R5): the committee seam's counters as one status line, set by LedgerStage once
      // the
      // seam is built (the committee is wired much later in the boot); null until then.
      java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<String>>
          committeeStatus,
      SnapshotNodeQueryState snapshotQueryState,
      // E33: set by ProductionStage when a Leios producer mirrors forged EBs into the demo store;
      // ServeStage's shutdown drains it BEFORE the EB tx sidecar closes. Empty otherwise.
      java.util.concurrent.atomic.AtomicReference<Runnable> demoObserverDrain,
      // rc-2026w44: how far the certified-EB fold has got, written by FoldSinkStage's UTxO fold
      // and read by the N2C LocalChainSync CertRB source (N2cCertRbClosures).
      CertRbFoldProgress certRbFoldProgress,
      // RT2: the multi-peer follower's validator-seed floor for history retention, set by
      // FollowStage before the follow starts; read by the pruner on every tick.
      java.util.concurrent.atomic.AtomicReference<java.util.function.LongSupplier>
          followSeedFloor,
      // H1: seals the settled nonce checkpoint at shutdown and names its block; set by FollowStage
      // on a multi-peer node, empty otherwise (ShutdownCheckpointAlignment).
      java.util.concurrent.atomic.AtomicReference<
              java.util.function.LongFunction<
                  java.util.Optional<com.zw3rk.bean.storage.ImmutableDb.StoredBlock>>>
          nonceCheckpointSeal) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static LocalServices start(
      BootConfigStage.BootConfig bootConfig, StorageStage.BootStorage bootStorage)
      throws Exception {
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final ConsumerRegistry consumers = bootStorage.consumers();
    final EbTxStore ebTxStore = bootStorage.ebTxStore();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final ChainDbChainReader reader = bootStorage.reader();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final NetworkTarget target = bootConfig.target();
    // N2C query surface a cardano-cli talks to over the socket. See N2cWiring; the
    // NodeToClientServer
    // socket lifecycle stays below in the try-with-resources.
    Long n2cSystemStartMs = n2cSystemStartMillis(target, shelleyGenesis);
    com.zw3rk.bean.consensus.runtime.EpochSchedule n2cEpochSchedule =
        n2cEpochSchedule(target, shelleyGenesis);
    N2cWiring.QueryDispatch n2c =
        N2cWiring.buildQueryDispatch(
            snapshotStateBytes,
            snapshotUtxo,
            reader,
            target.magic(),
            chainDb,
            n2cSystemStartMs,
            n2cEpochSchedule,
            n2cSafeFromTip(target, shelleyGenesis),
            n2cShelleySlotLengthMs(target, shelleyGenesis),
            shelleyGenesis.orElse(null));
    SnapshotNodeQueryState snapshotQueryState = n2c.snapshotQueryState();
    ChainNodeQueryState chainQueryState = n2c.chainQueryState();
    LocalStateQueryDispatcher queries = n2c.queries();
    // R6/F5: a producing node refuses tag 8 by default (the gather would stall block application
    // under the tracker lock); --allow-debug-epoch-state opts in. Armed here so every session —
    // tip or pinned past-point (atPoint re-arms it) — refuses the same way.
    if (snapshotQueryState != null) {
      snapshotQueryState.setRefuseDebugEpochState(
          cfg.producerMode() && !cfg.allowDebugEpochState());
    }
    // K-OBSOLETE: the single-peer header monitor refuses (enforce) every header once the ledger has
    // ENACTED a protocol major bean does not support — upstream's ObsoleteNode envelope check.
    if (headerMonitor != null && snapshotQueryState != null) {
      headerMonitor.setEnactedProtocolMajor(enactedProtocolMajor(snapshotQueryState));
    }
    // N2C nonces on the snapshot/single-peer path: no SettledNonceCheckpointer runs here (that is
    // the multi-peer follow's), so the serving query state would answer NeutralNonce placeholders
    // and `leadership-schedule --next` would refuse with "Candidate nonce is still evolving".
    // Bind the header monitor's live PraosState instead — seeded from the snapshot's own nonces
    // and evolved by every validated header. Volatile-vs-settled staleness is schedule-neutral:
    // candidate/lab only change at epoch boundaries (fork-stable), and evolving is only
    // inequality-checked by the CLI. Exactly one of the two states is non-null (N2cWiring builds
    // the snapshot state on the snapshot path and the chain state on the from-genesis path).
    // R6/F7: on the multi-peer path the monitor is NEVER fed (the per-peer validators feed
    // LiveEpochNonce instead), so binding it serves the unfed snapshot seed against an advancing
    // tip for the whole stage-3→12 boot window — the same stale-η wrong list as the settled lag.
    // Leave the multi-peer states unbound (NeutralNonce ⇒ the CLI refuses, safe) until
    // MultiPeerFollowBoot rebinds them to the settled-lag-guarded checkpointer.
    if (headerMonitor != null && bootConfig.peers().isEmpty()) {
      if (snapshotQueryState != null) {
        snapshotQueryState.bindPraosNonces(headerMonitor::nonces);
      }
      if (chainQueryState != null) {
        chainQueryState.bindPraosNonces(headerMonitor::nonces);
      }
    }

    AtomicBoolean running = new AtomicBoolean(true);
    AtomicBoolean relayHealthReady =
        RelayClientWiring.startRelayProducerHealthGate(cfg, target, reader, running);

    // The σ-fold census surface. The stake fold drops a transaction it cannot apply rather than
    // wedging the follow (LedgerStateTracker.recordFoldFailure) — a deliberate liveness choice, but
    // one whose cost (delegations / registrations / pool params / withdrawals permanently missing
    // from σ) used to leave nothing behind but a single stderr line. Publishing the tracker here
    // lets the ALWAYS-ON status loop below re-print the running count every 30s for as long as the
    // node runs, so a σ hole cannot scroll away. The tracker is built much later in the boot, hence
    // the holder; until then (and on a node with no σ tracker at all) the loop prints nothing
    // extra,
    // and a clean fold prints nothing either — the line only ever appears when σ is actually
    // diverging.
    java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport =
        new java.util.concurrent.atomic.AtomicReference<>();
    // L-CERT: the certificate verdict counters ride the same 30s line, and the same
    // tick pre-builds the current epoch's committee so it is cached before the boundary.
    final java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer =
        new java.util.concurrent.atomic.AtomicReference<>();

    // NDC fix5 (R5): the committee counters ride the same 30s line (see LedgerStage).
    final java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<String>>
        committeeStatus = new java.util.concurrent.atomic.AtomicReference<>();

    startMemoryReportLoop(
        running, sigmaFoldReport, certObservationReport, certCommitteeWarmer, committeeStatus);

    // Periodic UTxO-overlay checkpoint: persist the live overlay on the follow cadence, not only at
    // shutdown. Without this the on-disk checkpoint trails the chain-store tip by however far the
    // overlay advanced since the last clean exit — so after a non-clean shutdown the lag-gap a
    // restart must re-apply grows unbounded (on a from-genesis net it could span the whole chain).
    // Checkpointing every minute keeps the lag (and hence any restart catch-up) small. persist() is
    // synchronized against apply(), so it serializes safely with the follow loop's block-apply; it
    // folds + flushes + compacts + checkpoints, which is why this runs on its own cadence rather
    // than per block. Skipped when there is no overlay (a pure relay with no UTxO view).
    // ADR-0023 A1: the multi-fork follow sink (set below, ~the followSink composition) owns the
    // volatile UTxO window in adoptHandle mode, so it — not the SnapshotUtxoLsm directly — drives
    // the
    // durable fold + checkpoint. The periodic + shutdown checkpoint persist through it when present
    // (else the legacy SnapshotUtxoLsm.persist for the non-SnapshotUtxoLsm / persist-only paths).
    final java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    // #157 WP-D: the settled σ+gov checkpointer, set below once the trackers are built. Read on the
    // 60s overlay-checkpoint cadence + the node-shutdown hook to (re)write the LedgerCheckpoint at
    // the
    // settled tip, alongside the UTxO Option-C + #78 η checkpoints. Null (no writes) when the
    // feature
    // is OFF or no snapshot/tracker is active.
    final java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
        ledgerCheckpointerRef = new java.util.concurrent.atomic.AtomicReference<>();
    startOverlayCheckpointLoop(
        snapshotUtxo,
        chainDb,
        multiForkSinkRef,
        ledgerCheckpointerRef,
        running,
        bootConfig.syncTimers(),
        n2cEpochSchedule);
    // WS57 L2d: empty until FollowStage/MultiPeerFollowBoot (stage 12) builds the multi-peer
    // branch ledger gate; ServeStage (stage 4, already running) reads it lazily per /metrics
    // scrape.
    final java.util.concurrent.atomic.AtomicReference<MultiPeerBranchLedgerGate> ledgerGateRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    // WS64 item 4: empty until FollowStage (stage 12, single-peer --target path) builds the
    // follow's RejectedBlockForensics; ServeStage reads it lazily per /metrics scrape.
    final java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics> forensicsRef =
        new java.util.concurrent.atomic.AtomicReference<>();

    // Optional history truncation (ADR-0020): prune settled segments older than the retention
    // window
    // so the on-disk store stays bounded. Archival (the default) starts no pruner. The prune floor
    // is
    // our UTxO-overlay checkpoint slot, so we never prune the point a restart resumes from.
    final LiveUtxo overlayForPrune = snapshotUtxo;
    // STO25-1: a snapshot-less (from-genesis) node seeds CertState/GovernanceState at GENESIS and
    // every boot replays the chain from block 0 (FromGenesisCertStateReplay) — there is no settled
    // ledger checkpoint flooring the pruner on that path. Unless this node is a pure relay with no
    // ledger state to rebuild (no overlay), pin the prune floor at 0L so HistoryRetention retains
    // the genesis prefix the replay needs instead of pruning it away.
    final boolean replaysFromGenesis = snapshotStateBytes == null && overlayForPrune != null;
    // RT2: a multi-peer follow folds every new peer's validator from its seed over the stored
    // chain, so the pruner must not go below that seed either. Until FollowStage wires the
    // follower's floor, a multi-peer node prunes nothing; a node without one is not limited.
    final java.util.concurrent.atomic.AtomicReference<java.util.function.LongSupplier>
        followSeedFloor =
            new java.util.concurrent.atomic.AtomicReference<>(
                initialFollowSeedFloor(
                    !bootConfig.peers().isEmpty() || bootConfig.ledgerPeerTarget() > 0));
    // RT3: and not below the point the NEXT boot folds the ledger from. A snapshot node with a
    // ledger tracker fresh-folds from the snapshot at every restart (#157) unless TRUST ledger
    // checkpoints let it resume at the last settled ledger checkpoint.
    final com.zw3rk.bean.ledger.conway.LedgerPoint snapshotBase = bootStorage.basePoint();
    final boolean trustCheckpoints =
        bootStorage.ledgerCheckpointMode()
            == com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Mode.TRUST;
    final java.util.function.LongSupplier foldFrontierSlot =
        () -> {
          if (replaysFromGenesis) {
            return 0L;
          }
          long floor =
              Math.min(pruneCheckpointFloor(overlayForPrune), followSeedFloor.get().getAsLong());
          return Math.min(
              floor,
              restartFoldFloor(
                  snapshotStateBytes != null,
                  snapshotBase,
                  trustCheckpoints,
                  lastLedgerCheckpointSlot(ledgerCheckpointerRef.get())));
        };
    final com.zw3rk.bean.storage.RetentionPolicy retention =
        HistoryRetention.policy(
            cfg.historyRetention(),
            target,
            shelleyGenesis
                .map(g -> java.util.OptionalLong.of(g.epochLength()))
                .orElse(java.util.OptionalLong.empty()));
    HistoryRetention.warnIfInert(retention, replaysFromGenesis);
    HistoryRetention.warnIfSnapshotBound(
        retention, snapshotStateBytes != null && !replaysFromGenesis, trustCheckpoints);
    HistoryRetention.startPruner(
        retention,
        chainDb,
        // The Leios EB tx sidecar shares the chain's retention horizon (null off a Leios net), so
        // a non-archival node drops certified and uncertified EB history with the blocks.
        ebTxStore,
        foldFrontierSlot,
        running::get);
    // S-EBTX-GROW: under ANY retention, including the archival default, collect the EBs no settled
    // CertRB certified — upstream's volatile LeiosDb partition. Certified closures stay, like
    // upstream's immutable partition and like the settled blocks that reference them. Inert off a
    // Leios net, and until the boot re-fold has rebuilt the certified set.
    //
    // E34: the collector's frontier is the overlay's REAL fold point, never foldFrontierSlot. That
    // supplier is the chain pruner's checkpoint floor, which a from-genesis node pins at 0 so the
    // replay keeps the genesis prefix; fed to the collector it made the frontier
    // min(settled, 0) = 0, so the from-genesis Leios producer collected nothing and eb-txs grew
    // without bound (54 GB on darwin-2). The collector keeps certified closures itself, so the
    // genesis-prefix floor has no business here.
    if (ebTxStore != null) {
      startEbTxCollector(
          ebTxStore, chainDb, overlayForPrune, running::get, HistoryRetention::startEbTxCollector);
    }
    // The shared ConsumerRegistry + DiffusionTracker are constructed EARLIER (before
    // startRelayClients, A2) so the relay-egress serve path is instrumented too — the serve paths
    // (RelayServer inbound + MultiPeerFollower outbound duplex + the producer→relay egress) feed
    // the
    // tracker announce/pull timings via LoggingChainReader → forge-diffusion.csv.
    // Periodic consumer summary (~30s): consumers=N parked=P fetched-last-window=F median
    // RequestNext interval=… — observability only, throttled, no behaviour change.
    ConsumerSummaryLogger.start(consumers, running::get);
    // Prompt TTL eviction (2026-11-02): one tick per slot removes held txs whose invalid_hereafter
    // the wall clock has passed, when no admission does it first. Logs its switch once.
    MempoolExpiryTicker.start(bootStorage.mempool(), running::get);
    // A2.4 of the de-static plan: the process-wide tx-ingest registry, passed explicitly to every
    // owner that used to hardwire TxIngestActivity.shared() internally (RelayServer, MetricsServer)
    // — always shared() here, so behaviour is byte-identical; a fresh instance would split the
    // registry TxSubmission2Server's own defaults still report to, silently blinding /metrics.
    final TxIngestActivity ingest = TxIngestActivity.shared();
    return new LocalServices(
        certCommitteeWarmer,
        certObservationReport,
        chainQueryState,
        ingest,
        ledgerCheckpointerRef,
        ledgerGateRef,
        forensicsRef,
        multiForkSinkRef,
        queries,
        relayHealthReady,
        running,
        sigmaFoldReport,
        committeeStatus,
        snapshotQueryState,
        new java.util.concurrent.atomic.AtomicReference<>(),
        new CertRbFoldProgress(),
        followSeedFloor,
        new java.util.concurrent.atomic.AtomicReference<>(ceiling -> java.util.Optional.empty()));
  }

  /**
   * RT3: the slot the next boot folds the ledger from, below which nothing may be pruned. A
   * snapshot node with a ledger tracker ({@code trackerActive}) fresh-folds from {@code
   * snapshotBase} unless TRUST ledger checkpoints are on and the one on disk is resumable (it
   * carries the pulser sidecar, which exists once the node has crossed an epoch boundary), in which
   * case it resumes at that checkpoint. A node without a tracker is not limited here.
   * Package-visible for tests.
   */
  static long restartFoldFloor(
      boolean trackerActive,
      com.zw3rk.bean.ledger.conway.LedgerPoint snapshotBase,
      boolean trustCheckpoints,
      java.util.OptionalLong lastLedgerCheckpointSlot) {
    if (!trackerActive || snapshotBase == null) {
      return Long.MAX_VALUE;
    }
    if (trustCheckpoints && lastLedgerCheckpointSlot.isPresent()) {
      return Math.max(snapshotBase.slot(), lastLedgerCheckpointSlot.getAsLong());
    }
    return snapshotBase.slot();
  }

  /** The slot of the settled ledger checkpoint on disk a TRUST restart can resume from, if any. */
  private static java.util.OptionalLong lastLedgerCheckpointSlot(
      SettledLedgerCheckpointer checkpointer) {
    return checkpointer == null ? java.util.OptionalLong.empty() : checkpointer.resumableSlot();
  }

  /**
   * RT2: the pruner's follow-seed floor before the follower exists: {@code 0} (prune nothing) on a
   * multi-peer node, whose follower will fold new peers from a seed the store must still hold;
   * unlimited otherwise. Package-visible for tests.
   */
  static java.util.function.LongSupplier initialFollowSeedFloor(boolean multiPeer) {
    return multiPeer ? () -> 0L : () -> Long.MAX_VALUE;
  }

  /** Starts the uncertified-EB collector thread; {@link HistoryRetention#startEbTxCollector}. */
  @FunctionalInterface
  interface EbCollectorStarter {
    Thread start(
        EbTxStore ebTxStore,
        ChainDb chainDb,
        java.util.function.LongSupplier foldFrontierSlot,
        java.util.function.BooleanSupplier running);
  }

  /**
   * Wires the uncertified-EB collector (E34): its fold frontier is {@link #ebCollectorFoldFrontier}
   * of the live overlay and nothing else. Taking the overlay (not a supplier) means the pruner's
   * checkpoint floor, pinned at 0 for a from-genesis node, cannot be passed here by mistake. The
   * {@code starter} is a seam so a test sees which frontier the collector gets. Package-visible.
   */
  static Thread startEbTxCollector(
      EbTxStore ebTxStore,
      ChainDb chainDb,
      LiveUtxo overlay,
      java.util.function.BooleanSupplier running,
      EbCollectorStarter starter) {
    return starter.start(ebTxStore, chainDb, ebCollectorFoldFrontier(overlay), running);
  }

  /**
   * The chain pruner's checkpoint floor: the slot of the overlay's DURABLE resume point, so a
   * restart's resume point is never pruned (ZD59). The live applied point advances on every block,
   * ahead of the durable checkpoint, and would let the pruner cut into history the restart still
   * needs. {@link Long#MAX_VALUE} when there is no overlay; {@code 0} (retain everything) when an
   * LSM overlay has no resume point yet. Another {@link LiveUtxo} has no separate durable point, so
   * its applied point is the floor, as before. Package-visible for tests.
   */
  static long pruneCheckpointFloor(LiveUtxo overlay) {
    if (overlay == null) {
      return Long.MAX_VALUE;
    }
    com.zw3rk.bean.ledger.conway.LedgerPoint point =
        overlay instanceof com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm lsm
            ? lsm.resumePoint()
            : overlay.currentPoint();
    if (point == null) {
      return overlay instanceof com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm
          ? 0L
          : Long.MAX_VALUE;
    }
    return point.slot();
  }

  /**
   * The uncertified-EB collector's fold frontier (E34): the slot the live UTxO overlay has folded
   * through. Below it, every CertRB on our chain has been through the live fold (or the boot
   * re-fold), so every certified closure is already marked. {@code 0} — collect nothing — while the
   * overlay has folded nothing yet; {@link Long#MAX_VALUE} when there is no overlay, so the settled
   * tip alone bounds the collection (unchanged). Unlike the chain pruner's floor this is never
   * pinned at 0 for a from-genesis node: that pin is what kept the collector inert on darwin-2.
   * Package-visible for tests.
   */
  static java.util.function.LongSupplier ebCollectorFoldFrontier(LiveUtxo overlay) {
    if (overlay == null) {
      return () -> Long.MAX_VALUE;
    }
    return () -> {
      com.zw3rk.bean.ledger.conway.LedgerPoint point = overlay.currentPoint();
      return point == null ? 0L : point.slot();
    };
  }
}
