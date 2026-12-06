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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * The PRODUCTION composition of a snapshot boot, up to the follow seam, handed to the catch-up
 * parity harness ({@code bench/CatchUpParityMain}; plan {@code
 * lode/plan/2026-10-07-fast-sync-node-default.md}, section 5, as changed by review finding R4).
 *
 * <p>It calls the boot stages of {@link FullNodeMain#run} in the same order with the same
 * arguments, so the sinks, trackers, validators, the settled bracket, the ledger checkpointer and
 * the pulser sidecar are the node's own and not a hand-built list. It stops where {@link
 * FullNodeMain#run} would start the blocking follow; the harness then drives blocks through the
 * follow sink or the settled catch-up stage. The stages are package-private, which is why this
 * class lives here and not in {@code bench}.
 *
 * <p>Two things belong to the follow stage and are taken here at the same moment, the follow seam:
 * the seed of the settled nonce checkpointer ({@link MultiPeerFollowBoot#settledSeed}, which {@link
 * FollowStage} takes before the settled catch-up stage runs), and the checkpointer over it ({@link
 * MultiPeerFollowBoot#settledNonceCheckpointer}, the follower's own construction site). So a run
 * has ONE settled nonce checkpointer per boot, seeded as the node seeds it, and the gate sees the
 * node's wiring.
 *
 * <p>One thing differs from the node on purpose: the settled ledger checkpointer is driven by the
 * harness alone. In the node the periodic {@code overlay-checkpoint} loop calls {@link
 * SettledLedgerCheckpointer#advance} every 60 s; the harness calls it at its digest points, and the
 * class is not thread-safe. The boot therefore hands the stages after {@link LocalServicesStage} a
 * holder of its own for that checkpointer (see {@link #withOwnLedgerCheckpointerHolder}); the loop
 * keeps the holder it was started with, which stays empty, so it never reaches the checkpointer.
 * The loop's UTxO overlay persist is unchanged.
 *
 * <p>Drift guard: {@code Regression_fs_w3_parity_composition} pins the stage order against {@link
 * FullNodeMain}.
 */
public final class CatchUpParityComposition implements AutoCloseable {

  private final BootConfigStage.BootConfig bootConfig;
  private final StorageStage.BootStorage bootStorage;
  private final LocalServicesStage.LocalServices localServices;
  private final LedgerStage.LedgerContext ledgerContext;
  private final ValidationStage.ArmedValidation armedValidation;
  private final FoldSinkStage.FoldSinks foldSinks;
  private final FollowSinkStage.FollowSinks followSinks;
  private final ProductionStage.Production production;
  private final PeerSelectionStage.PeerSelection peerSelection;
  private final NodeToClientServer localClient;
  private boolean closed;
  private volatile PeerHeaderValidator headerValidator;

  /** The settled nonce checkpointer of this boot, or null when the boot has no snapshot. */
  private final SettledNonceCheckpointer settledNonceCheckpointer;

  /** The holder the periodic overlay-checkpoint loop of this boot reads. It stays empty. */
  private final java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
      periodicLoopLedgerCheckpointer;

  private CatchUpParityComposition(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      LedgerStage.LedgerContext ledgerContext,
      PeerSelectionStage.PeerSelection peerSelection,
      ValidationStage.ArmedValidation armedValidation,
      FoldSinkStage.FoldSinks foldSinks,
      FollowSinkStage.FollowSinks followSinks,
      ProductionStage.Production production,
      NodeToClientServer localClient,
      java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
          periodicLoopLedgerCheckpointer) {
    this.periodicLoopLedgerCheckpointer = periodicLoopLedgerCheckpointer;
    // The follow seam: what FollowStage does before the settled catch-up stage (the seed) and what
    // followMultiPeer does with it (the checkpointer).
    this.settledNonceCheckpointer =
        bootStorage.snapshotStateBytes() == null
            ? null
            : MultiPeerFollowBoot.settledNonceCheckpointer(
                MultiPeerFollowBoot.settledSeed(
                    bootStorage.snapshotStateBytes(),
                    bootStorage.snapshotPoint(),
                    bootStorage.chainDb(),
                    bootConfig.dbDir(),
                    FullNodeMain.followEpochSchedule(
                        false, bootConfig.shelleyGenesis(), bootConfig.network())),
                FullNodeMain.followEpochSchedule(
                    false, bootConfig.shelleyGenesis(), bootConfig.network()),
                bootConfig.praos().randomnessStabilisationWindow());
    this.bootConfig = bootConfig;
    this.bootStorage = bootStorage;
    this.localServices = localServices;
    this.ledgerContext = ledgerContext;
    this.peerSelection = peerSelection;
    this.armedValidation = armedValidation;
    this.foldSinks = foldSinks;
    this.followSinks = followSinks;
    this.production = production;
    this.localClient = localClient;
  }

  /**
   * Boot the node as {@link FullNodeMain#run} does, with the node's own command line, and return at
   * the follow seam. The boot replay of an already stored chain has run when this returns. The
   * caller closes the result.
   */
  public static CatchUpParityComposition boot(String[] args) throws Exception {
    // The boot guards of FullNodeMain.run: libsodium Ed25519 required, the VRF and BLS seams armed.
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumVrf();
    NativeCrypto.installLibsodiumBls();
    BootConfigStage.BootConfig bootConfig = BootConfigStage.resolve(args);
    StorageStage.BootStorage bootStorage = StorageStage.open(bootConfig);
    LocalServicesStage.LocalServices started;
    LocalServicesStage.LocalServices localServices;
    try {
      started = LocalServicesStage.start(bootConfig, bootStorage);
      localServices = withOwnLedgerCheckpointerHolder(started);
    } catch (Exception | Error failed) {
      // AD6: the storage is already open; do not leak it when the local services fail to start.
      abortBoot(
          failed,
          null,
          () -> bootStorage.chainDb().close(),
          () -> bootStorage.stores().close());
      throw failed;
    }
    N2cCertRbStats n2cCertRbStats = N2cCertRbStats.exported();
    NodeToClientServer localClient =
        new NodeToClientServer(
            bootConfig.socket(),
            bootConfig.target().magic(),
            bootStorage.mempool(),
            localServices.queries(),
            bootStorage.reader(),
            N2cCertRbClosures.of(
                bootStorage.chainDb(),
                bootStorage.reader(),
                bootStorage.ebTxStore(),
                localServices.certRbFoldProgress(),
                n2cCertRbStats),
            n2cCertRbStats);
    try {
      ServeStage.Serving serving =
          ServeStage.start(bootConfig, bootStorage, localServices, localClient, null);
      LedgerStage.LedgerContext ledgerContext =
          LedgerStage.build(bootConfig, bootStorage, localServices, serving);
      PeerSelectionStage.PeerSelection peerSelection =
          PeerSelectionStage.select(bootConfig, ledgerContext, null);
      ValidationStage.ArmedValidation armedValidation =
          ValidationStage.arm(bootConfig, bootStorage, ledgerContext, localServices);
      FoldSinkStage.FoldSinks foldSinks =
          FoldSinkStage.build(bootConfig, bootStorage, ledgerContext, localServices);
      FollowSinkStage.FollowSinks followSinks =
          FollowSinkStage.compose(
              bootConfig, bootStorage, ledgerContext, peerSelection, armedValidation, foldSinks);
      ProductionStage.Production production =
          ProductionStage.start(
              bootConfig,
              bootStorage,
              localServices,
              ledgerContext,
              peerSelection,
              foldSinks,
              followSinks,
              null);
      FinishStage.finish(
          bootConfig,
          bootStorage,
          localServices,
          ledgerContext,
          peerSelection,
          foldSinks,
          followSinks,
          production,
          BootHooks.PRODUCTION);
      return new CatchUpParityComposition(
          bootConfig,
          bootStorage,
          localServices,
          ledgerContext,
          peerSelection,
          armedValidation,
          foldSinks,
          followSinks,
          production,
          localClient,
          started.ledgerCheckpointerRef());
    } catch (Exception | Error failed) {
      // AD6: mirror close(): stop the LocalServices loops, then the listener, ChainDb and stores.
      abortBoot(
          failed,
          localServices.running(),
          localClient::close,
          () -> bootStorage.chainDb().close(),
          () -> bootStorage.stores().close());
      throw failed;
    }
  }

  /**
   * AD6: unwind a failed boot. Clears {@code running} (when given) so the started loops stop, then
   * runs every closer in order, each guarded: a closer that throws is attached to {@code failed}
   * as suppressed and never stops the remaining closers.
   */
  static void abortBoot(
      Throwable failed, java.util.concurrent.atomic.AtomicBoolean running, AutoCloseable... closers) {
    if (running != null) {
      running.set(false);
    }
    for (AutoCloseable closer : closers) {
      try {
        closer.close();
      } catch (Exception | Error closeFailed) {
        failed.addSuppressed(closeFailed);
      }
    }
  }

  // ── the handles the harness reads and drives ──

  /**
   * {@code started} with a holder of this harness's own for the settled ledger checkpointer. {@link
   * LedgerStage} puts the checkpointer into the holder it is given, and the periodic {@code
   * overlay-checkpoint} loop that {@link LocalServicesStage#start} started reads the holder of
   * {@code started}. With two holders the loop finds none and never calls {@link
   * SettledLedgerCheckpointer#advance}, so the harness's digest step is that checkpointer's only
   * caller while a run is going (the class is not thread-safe). Every other service is the same
   * object.
   */
  private static LocalServicesStage.LocalServices withOwnLedgerCheckpointerHolder(
      LocalServicesStage.LocalServices started) {
    return new LocalServicesStage.LocalServices(
        started.certCommitteeWarmer(),
        started.certObservationReport(),
        started.chainQueryState(),
        started.ingest(),
        new java.util.concurrent.atomic.AtomicReference<>(),
        started.ledgerGateRef(),
        started.forensicsRef(),
        started.multiForkSinkRef(),
        started.queries(),
        started.relayHealthReady(),
        started.running(),
        started.sigmaFoldReport(),
        started.committeeStatus(),
        started.snapshotQueryState(),
        started.demoObserverDrain(),
        started.certRbFoldProgress(),
        started.followSeedFloor(),
        started.nonceCheckpointSeal());
  }

  /**
   * The settled ledger checkpointer the periodic {@code overlay-checkpoint} loop of this boot can
   * reach: always null (see {@link #withOwnLedgerCheckpointerHolder}). For the test that pins it.
   */
  SettledLedgerCheckpointer periodicLoopLedgerCheckpointer() {
    return periodicLoopLedgerCheckpointer.get();
  }

  public ChainDb chainDb() {
    return bootStorage.chainDb();
  }

  /** The follow sink: what the follower applies every adopted block to (settled bracket inside). */
  public BlockSink followSink() {
    return followSinks.followSink();
  }

  /** The core sink: what the boot replay and the settled catch-up stage apply to. */
  public BlockSink coreSink() {
    return followSinks.settledReplayCoreSink();
  }

  public LiveUtxo snapshotUtxo() {
    return bootStorage.snapshotUtxo();
  }

  public MultiForkUtxoSink multiForkSink() {
    return foldSinks.multiForkSink();
  }

  public LedgerStateTracker ledgerStateTracker() {
    return ledgerContext.ledgerStateTracker();
  }

  public GovernanceTracker governanceTracker() {
    return ledgerContext.governanceTracker();
  }

  public RatifyMonitor ratifyMonitor() {
    return armedValidation.ratifyMonitor();
  }

  /** The settled sigma and governance checkpointer, or null when the checkpoint mode is off. */
  public SettledLedgerCheckpointer ledgerCheckpointer() {
    return localServices.ledgerCheckpointerRef().get();
  }

  public BlockValidator blockValidator() {
    return bootStorage.blockValidator();
  }

  public PraosParams praos() {
    return bootConfig.praos();
  }

  public String network() {
    return bootConfig.network();
  }

  public Path dbDir() {
    return bootConfig.dbDir();
  }

  public Point snapshotPoint() {
    return bootStorage.snapshotPoint();
  }

  public LedgerPoint basePoint() {
    return bootStorage.basePoint();
  }

  /** The per-phase timers this boot was started with (off unless the flag is set). */
  public SyncTimers syncTimers() {
    return bootConfig.syncTimers();
  }

  /** The follower's store-then-fold into {@code sink}, with its rollback of the store. */
  public SettledCatchUpStore.Applier applier(BlockSink sink) {
    return SettledCatchUpWiring.applier(chainDb(), sink);
  }

  /**
   * The settled catch-up stage's wiring, built by {@link FollowStage} 's own call: the follower's
   * body check, header validator, ledger gate and nonce checkpoint writer, over {@code coreSink}
   * (the harness passes its observing wrapper of {@link #coreSink()}). Null when the boot has no
   * snapshot or no core sink.
   */
  public SettledCatchUpBoot.Deps stageDeps(List<String> peers, BlockSink coreSink) {
    AnchoredBranchLedger ancestors =
        foldSinks.multiForkSink() != null && bootStorage.blockValidator() != null
            ? new AnchoredBranchLedger(
                    foldSinks.multiForkSink(),
                    bootStorage.blockValidator(),
                    ledgerContext.ledgerStateTracker(),
                    ledgerContext.governanceTracker())
                .withClosures(BranchClosures.of(foldSinks)) // as FollowStage builds it
                .withBoundaryCut()
            : null;
    return SettledCatchUpWiring.multiPeer(
        peers,
        bootConfig.target(),
        bootConfig.network(),
        bootStorage.snapshotStateBytes(),
        bootStorage.snapshotPoint(),
        bootConfig.praos(),
        bootStorage.chainDb(),
        bootConfig.dbDir(),
        coreSink,
        bootStorage.blockValidator(),
        ancestors,
        false,
        () -> true,
        production.liveEpochNonce(),
        new SettledDistributionCache(ledgerContext.ledgerStateTracker()),
        localServices.snapshotQueryState(),
        bootConfig.shelleyGenesis(),
        bootConfig.vrfKeyBinding(),
        v -> headerValidator = v,
        bootConfig.syncTimers(),
        bootConfig.leiosParamsForEpoch());
  }

  /**
   * The Praos nonce state of the header validator the checks of {@link #stageDeps} use: the
   * follower's own reference for the nonce handoff. Empty before {@code stageDeps} was called.
   */
  public Optional<NonceTuple> headerNonce() {
    PeerHeaderValidator v = headerValidator;
    return v == null
        ? Optional.empty()
        : Optional.of(
            new NonceTuple(
                v.currentEpoch(), v.lastFoldedSlot(), v.praosNonces(), v.opcertCountersSnapshot()));
  }

  /**
   * A header validator's nonce state: epoch, slot of the last folded header, the five nonces and
   * the op-cert counters.
   */
  public record NonceTuple(
      long epoch,
      long lastFoldedSlot,
      com.zw3rk.bean.ledger.conway.PraosNonces nonces,
      java.util.Map<String, Long> opcert) {}

  /**
   * One tick of the settled Praos nonce checkpointer of this boot ({@link
   * SettledNonceCheckpointer}, seeded as {@link FollowStage} seeds it: from {@link
   * MultiPeerFollowBoot#settledSeed}, taken at the follow seam before any stage ran): it folds the
   * settled chain and rewrites the checkpoint file at the settled tip. The node runs this every 15
   * s on its {@code nonce-checkpoint} thread; the ledger checkpointer keys to that file, so the
   * parity digest runs this before it. Every call returns a task over the SAME checkpointer.
   */
  public Runnable settledNonceAdvance() {
    SettledNonceCheckpointer checkpointer = settledNonceCheckpointer;
    return checkpointer == null ? () -> {} : () -> checkpointer.advance(bootStorage.chainDb());
  }

  /**
   * The live pool distribution the header validator reads, memoised per epoch once the epoch is
   * settled. The tracker rebuilds the whole distribution from the stake snapshot on every call
   * (stack samples of a mainnet run: every sample of the main thread inside {@code
   * StakeSnapshot.stakeByPool}, about 0.8 s per block in a 400-block run), and the validator asks
   * once per header, which made the 10,845-block mainnet span a multi-hour run. An epoch at or
   * below {@link PoolDistributionSource#leadershipSettledEpoch()} is, by that method's contract,
   * immutable, so its answer is the same on every call; an unsettled or absent answer is never
   * cached. The validator, the gate and every check stay the follower's own. Both drivers use this
   * source, so it cannot create a difference between them.
   */
  static final class SettledDistributionCache implements PoolDistributionSource {
    private final PoolDistributionSource delegate;
    private final java.util.Map<Long, PoolDistribution> settled = new java.util.HashMap<>();

    SettledDistributionCache(PoolDistributionSource delegate) {
      this.delegate = delegate;
    }

    @Override
    public synchronized Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
      PoolDistribution known = settled.get(epoch);
      if (known != null) {
        return Optional.of(known);
      }
      // The frontier is read BEFORE the answer: an epoch that is settled now was settled when the
      // answer was computed.
      boolean immutable = epoch <= delegate.leadershipSettledEpoch();
      Optional<PoolDistribution> answer = delegate.poolDistributionForEpoch(epoch);
      if (immutable && answer.isPresent()) {
        settled.put(epoch, answer.get());
      }
      return answer;
    }

    @Override
    public long currentEpoch() {
      return delegate.currentEpoch();
    }

    @Override
    public long leadershipSettledEpoch() {
      return delegate.leadershipSettledEpoch();
    }
  }

  /** The pulser freeze sidecar bytes at {@code point}, as the checkpointer would write them. */
  public Optional<byte[]> pulserSidecar(Point point) {
    RatifyMonitor monitor = armedValidation.ratifyMonitor();
    return monitor == null ? Optional.empty() : monitor.exportPulserSidecar(point);
  }

  /** The boot's {@code sigmaDependentStateReady()}: whether the forge would be allowed to lead. */
  public boolean forgeReady() {
    LedgerStateTracker tracker = ledgerContext.ledgerStateTracker();
    return tracker != null && tracker.sigmaDependentStateReady();
  }

  /** Close what the boot opened, in the production order: the listener, the UTxO stores. */
  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    localServices.running().set(false);
    try {
      localClient.close();
    } finally {
      try {
        bootStorage.chainDb().close();
      } finally {
        bootStorage.stores().close();
      }
    }
  }
}
