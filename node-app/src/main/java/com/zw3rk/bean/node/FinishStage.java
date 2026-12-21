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

import static com.zw3rk.bean.node.BootServices.printEnforcementPosture;
import static com.zw3rk.bean.node.BootServices.resolveEpochNonceView;
import static com.zw3rk.bean.node.BootServices.startLeadershipScheduleEmitter;
import static com.zw3rk.bean.node.BootServices.startRelaySelfCheck;
import static com.zw3rk.bean.node.MempoolBoot.seedMempoolReadiness;
import static com.zw3rk.bean.node.SnapshotBoot.replayFromGenesisUtxoWindow;
import static com.zw3rk.bean.node.SnapshotBoot.replaySettledChainIntoCoreSink;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 11 of {@link FullNodeMain#run}: the leadership schedule emitter, the relay self check,
 * the enforcement posture banner, the settled-chain and from-genesis replays, the mempool readiness
 * seed, and the follow seam ({@link BootHooks#onWired}).
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class FinishStage {

  private FinishStage() {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static void finish(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      LedgerStage.LedgerContext ledgerContext,
      PeerSelectionStage.PeerSelection peerSelection,
      FoldSinkStage.FoldSinks foldSinks,
      FollowSinkStage.FollowSinks followSinks,
      ProductionStage.Production production,
      BootHooks hooks)
      throws Exception {
    final BlockValidator blockValidator = bootStorage.blockValidator();
    final ChainDb chainDb = bootStorage.chainDb();
    final boolean enforceBootstrapWitnesses = bootConfig.enforceBootstrapWitnesses();
    final boolean enforceExactChainExtensions = bootConfig.enforceExactChainExtensions();
    final boolean enforceValidation = bootConfig.enforceValidation();
    final BlockSink foldedUtxoSink = foldSinks.foldedUtxoSink();
    final FromGenesisEpochNonce fromGenesisEpochNonce = ledgerContext.fromGenesisEpochNonce();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final Path leadershipIcal = bootConfig.leadershipIcal();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final LiveEpochNonce liveEpochNonce = production.liveEpochNonce();
    final Mempool mempool = bootStorage.mempool();
    final String network = bootConfig.network();
    final List<String> peers = peerSelection.peers();
    final java.util.List<Path> poolKeysDirs = bootConfig.poolKeysDirs();
    final PraosParams praos = bootConfig.praos();
    final boolean producerMode = bootConfig.producerMode();
    final ChainDbChainReader reader = bootStorage.reader();
    final BlockSink replaySink = followSinks.replaySink();
    final AtomicBoolean running = localServices.running();
    final BlockSink settledReplayCoreSink = followSinks.settledReplayCoreSink();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final String snapshotPostureRow = bootStorage.snapshotPostureRow();
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final SnapshotUtxoStores.Stores stores = bootStorage.stores();
    final NetworkTarget target = bootConfig.target();
    // --leadership-ical: emit our pools' leadership schedule from the live state, one file per
    // epoch (leadership-<epoch>.ics beside the --ical path) — the current epoch and the next.
    // Each epoch's η comes from the live follow (the next epoch's once past the
    // randomness-stabilisation window), and σ from the ledger tracker's self-frozen mark — so the
    // running node writes the schedules directly (no Mithril snapshot at the prior epoch needed).
    // A virtual thread polls until the inputs are available and re-emits when the epoch advances.
    //
    // η source by follow topology (EpochNonceView) — the SAME η the producer forges with:
    //   - multi-peer:            LiveEpochNonce (the network η published on each adoption);
    //   - single-peer + snapshot: HeaderMonitorEpochNonceView (the monitor's per-header-folded
    // η);
    //   - from-genesis (any peers): FromGenesisEpochNonce (#119) — the real network η folded from
    //                             η₀ + the local chain; checked FIRST so the schedule uses the
    //                             SAME real Praos nonce the producer now forges with (above), not
    //                             the neutral genesis seed;
    //   - single-peer genesis (no producer): SeedEpochNonceView — the neutral genesis seed, kept
    //                             only as a defensive fallback (superseded by #119 when
    // producing).
    final boolean fromGenesisSeed = snapshotStateBytes == null && shelleyGenesis.isPresent();
    EpochNonceView nonceView =
        resolveEpochNonceView(
            fromGenesisEpochNonce,
            liveEpochNonce,
            headerMonitor,
            fromGenesisSeed,
            producerMode,
            shelleyGenesis,
            reader);
    // R2 NEW C-2: hand the topology-appropriate nonce view to the Peras session (late-bound;
    // LedgerStage's boot provisioning ran before this view existed) and re-provision now that
    // it is available — covers --peers (LiveEpochNonce) and from-genesis (FromGenesisEpochNonce
    // / SeedEpochNonceView) boots the old HeaderMonitor-only wiring silently missed.
    var perasBootSession = PerasDiffusionWiring.bootSession();
    if (perasBootSession != null) {
      perasBootSession.setEpochNonceView(nonceView);
      if (ledgerStateTracker != null) {
        LedgerStage.provisionPerasEpochContexts(
            perasBootSession,
            ledgerStateTracker,
            ledgerContext.govWiring() != null ? ledgerContext.govWiring().govEpochs() : null,
            snapshotStateBytes,
            nonceView,
            ledgerStateTracker.appliedPointLockFree().map(p -> p.slot()).orElse(0L));
      }
    }
    startLeadershipScheduleEmitter(
        leadershipIcal,
        producerMode,
        nonceView,
        target,
        network,
        shelleyGenesis,
        praos,
        ledgerStateTracker,
        poolKeysDirs,
        fromGenesisSeed,
        running);

    startRelaySelfCheck(
        producerMode, ledgerStateTracker, reader, target, poolKeysDirs, network, running);

    printEnforcementPosture(
        enforceValidation,
        peers,
        headerMonitor,
        blockValidator,
        enforceBootstrapWitnesses,
        enforceExactChainExtensions,
        snapshotPostureRow);

    // R7/B1: on --peers the single-peer header monitor is dead weight (forge η is the
    // LiveEpochNonce seeded from the checkpoint at C; nothing reads the monitor), so the replay
    // runs without it — the gap guard never fires where there is nothing to protect.
    replaySettledChainIntoCoreSink(
        snapshotStateBytes,
        settledReplayCoreSink,
        snapshotUtxo,
        chainDb,
        replaySink,
        peers.isEmpty() ? headerMonitor : null,
        bootConfig.syncTimers(),
        followSinks.localAdoptionSink());

    // WS44: the re-applied window records its forfeited collateral too, so a block the previous
    // run added to the chain store but never applied gets its record for the next boot's σ fold.
    // The live follow has already interposed one recorder inside a Leios folder. This call shares
    // that recorder; a raw sink is wrapped here, which is the non-Leios path.
    replayFromGenesisUtxoWindow(
        snapshotStateBytes,
        snapshotUtxo,
        foldedUtxoSink == null || snapshotUtxo == null
            ? foldedUtxoSink
            : NodeBootstrap.recordingUtxoSlot(
                foldedUtxoSink, snapshotUtxo, bootStorage.collateralFees()),
        chainDb,
        followSinks.localAdoptionSink());

    // ZD54: the replays above drive the Leios UTxO fold sink with no closure stall; the live follow
    // that starts next gets it.
    if (foldedUtxoSink instanceof EbFoldingBlockSink liveFold) {
      liveFold.armDeferredClosureStall();
    }
    // F5: the replays above reapplied the adopted chain without acting on certificate verdicts
    // (upstream ReapplyVal skips the check); the follow applies fresh blocks, so arm the shared
    // gate. Every sink is armed, though they share one gate, so none is left behind.
    for (BlockSink fold :
        java.util.Arrays.asList(
            foldedUtxoSink, foldSinks.foldedLedgerStateSink(), foldSinks.foldedGovernanceSink())) {
      if (fold instanceof EbFoldingBlockSink eb) {
        eb.certEnforceGate().armLive();
      }
    }

    // #204: every replay path above has now finished, so this is the first instant at which the
    // chain store and the derived state can legitimately agree. Seed the forge's
    // mempool-readiness
    // point — but only from a point they demonstrably SHARE.
    seedMempoolReadiness(
        mempool,
        chainDb,
        ledgerStateTracker,
        snapshotUtxo != null,
        snapshotUtxo == null ? null : snapshotUtxo.currentPoint());

    // Follow seam: all boot wiring is complete; the (blocking, network) follow loop has NOT
    // started. In production this is a no-op (BootHooks.PRODUCTION); a test harness observes the
    // wired components here and unwinds before any peer is dialed. See BootHooks/BootProbe.
    hooks.onWired(
        new BootProbe(
            chainDb,
            mempool,
            ledgerStateTracker,
            snapshotUtxo,
            peers,
            target,
            producerMode,
            blockValidator,
            headerMonitor,
            stores,
            ledgerContext.ratifyMonitorArmed() ? ledgerContext.ratifyMonitor() : null,
            ledgerContext.paramFollower()));
  }
}
