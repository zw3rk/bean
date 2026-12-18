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

import static com.zw3rk.bean.node.BootServices.logUtxoOverlayHealth;
import static com.zw3rk.bean.node.FullNodeMain.armFromGenesisMempool;
import static com.zw3rk.bean.node.FullNodeMain.bootEpochSchedule;
import static com.zw3rk.bean.node.FullNodeMain.openChainDb;
import static com.zw3rk.bean.node.MempoolBoot.assembleMempool;
import static com.zw3rk.bean.node.SnapshotBoot.buildSnapshotValidators;
import static com.zw3rk.bean.node.SnapshotBoot.loadVerifiedSnapshot;
import static com.zw3rk.bean.node.SnapshotBoot.reconcileFromGenesisOverlay;
import static com.zw3rk.bean.node.SnapshotBoot.resumeSnapshotOverlay;
import static com.zw3rk.bean.node.SnapshotBoot.snapshotVerificationPolicy;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.node.SnapshotBoot.OverlayResume;
import com.zw3rk.bean.node.SnapshotBoot.Validators;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.TentativeHeaderPipelining;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Boot stage 2 of {@link FullNodeMain#run}: verify and load the snapshot, open the chain store and
 * the EB sidecar, assemble the mempool, start the relay clients, build the off-heap live UTxO,
 * construct the snapshot validators (or arm the from-genesis mempool), validate the ledger
 * checkpoint, and resume or reconcile the UTxO overlay.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class StorageStage {

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private StorageStage() {}

  /**
   * LF1: whether a snapshot-less (from-genesis) boot arms the full-validation mempool. Its own
   * condition, no longer the Leios wire alone: that coupling would leave every devnet without
   * {@code --leios} (whose wire is {@code NONE}) on a witness-only mempool, admitting transactions
   * no ledger rule checked — the stock node checks every one ({@code validateNewTransaction},
   * {@code Mempool/Impl/Common.hs:363-364} at {@code release-ouroboros-consensus-3.0.1.0}). A node
   * without {@code --leios} always arms it; a {@code --leios} node keeps today's rule (armed unless
   * its wire is {@code NONE}), so no Leios run changes.
   */
  /** C5-PP B2: the file in the db directory that keeps the PPARAMS-UNKNOWN marks. */
  static final String PPARAMS_UNKNOWN_FILE = "pparams-unknown.tsv";

  /** The current boot's PPARAMS-UNKNOWN {@code /metrics} section (C5-PP B2). */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration paramsUncertaintyMetrics;

  /**
   * Register this boot's PPARAMS-UNKNOWN section; the previous boot's section is released first,
   * as {@code FoldSinkStage} does for its cert counters, so a second boot in one JVM does not
   * render the first one's validator beside its own.
   */
  private static void registerParamsUncertaintyMetrics(BlockValidator blockValidator) {
    synchronized (StorageStage.class) {
      if (paramsUncertaintyMetrics != null) {
        paramsUncertaintyMetrics.close();
      }
      paramsUncertaintyMetrics =
          com.zw3rk.bean.node.perf.MetricsSections.shared()
              .register("pparams-unknown", blockValidator::protocolParamsUncertaintyMetrics);
    }
  }

  /**
   * C5-PP N4: the db the PPARAMS-UNKNOWN marks belong to: the network magic, the shelley genesis
   * file's hash, and the boot's anchor (the snapshot point, or the origin from genesis). A file
   * written under another identity is ignored ({@link
   * BlockValidator#persistProtocolParamsUncertainty}).
   */
  static String pparamsUnknownIdentity(long magic, Path shelleyGenesisFile, LedgerPoint anchor) {
    String genesis = "none";
    if (shelleyGenesisFile != null) {
      try {
        genesis =
            java.util.HexFormat.of()
                .formatHex(
                    com.zw3rk.bean.crypto.Blake2b.hash256(
                        java.nio.file.Files.readAllBytes(shelleyGenesisFile)));
      } catch (java.io.IOException | RuntimeException unreadable) {
        genesis = "unreadable";
      }
    }
    return "magic="
        + magic
        + " genesis="
        + genesis
        + " anchor="
        + (anchor == null
            ? "origin"
            : anchor.slot() + ":" + java.util.HexFormat.of().formatHex(anchor.hash()));
  }

  /**
   * C5-PP N4: forget the restored PPARAMS-UNKNOWN marks this boot re-derives. A TRUST resume
   * replays from {@code trustSettledSlot}, so marks after its epoch go; otherwise the boot folds
   * from the snapshot (marks after its epoch go) or from genesis (all go, but only when {@code
   * storeFoldsFromGenesis}: the WS56 re-fold refuses a front-pruned store and folds nothing,
   * STO25-1, so then nothing is re-derived and every mark stays; LedgerStage#markIncompleteRefold
   * marks such a boot from epoch 0 as well, review-3 F1). The replay sets again whatever is still
   * unknown.
   * Package-visible for the regression test.
   *
   * @param storeFoldsFromGenesis the chain store is empty or holds block 0 (a from-genesis boot)
   */
  static void forgetRederivedPparamsMarks(
      BlockValidator validator,
      Long trustSettledSlot,
      byte[] snapshotStateBytes,
      com.zw3rk.bean.consensus.runtime.EpochSchedule epochs,
      boolean storeFoldsFromGenesis) {
    long from;
    String how;
    if (trustSettledSlot != null) {
      if (epochs == null) {
        return; // the replay's start epoch is unknown: keep the marks
      }
      from = epochs.epochOf(trustSettledSlot);
      how = "the TRUST replay from slot " + trustSettledSlot;
    } else if (snapshotStateBytes != null) {
      from = com.zw3rk.bean.ledger.conway.SnapshotLoader.loadEpoch(snapshotStateBytes);
      how = "the fresh fold from the snapshot";
    } else if (storeFoldsFromGenesis) {
      from = -1L;
      how = "the re-fold from genesis";
    } else {
      return; // a front-pruned store: the re-fold re-derives nothing (F1)
    }
    if (validator.forgetProtocolParamsUncertaintyAfter(from)) {
      LOG.log(
          System.Logger.Level.INFO,
          "PPARAMS-UNKNOWN marks after epoch "
              + from
              + " forgotten: "
              + how
              + " re-derives those boundaries (C5-PP N4)");
    }
  }

  static boolean armsFromGenesisMempool(NodeConfig cfg) {
    return !cfg.leios() || cfg.leiosWire() != NodeConfig.LeiosWire.NONE;
  }

  /**
   * LF1: the ledger's {@code maxBlockBodySize} at boot, for the stock mempool capacity — the
   * snapshot's current protocol parameters when there is a snapshot (mainnet's shelley genesis
   * still says 65 536; the ledger says 90 112), else the shelley genesis a from-genesis net starts
   * from. Every boot has one of the two: the security parameter already requires the genesis
   * (K-KPARAM).
   */
  static long bootMaxBlockBodySize(
      byte[] snapshotStateBytes, Optional<ShelleyGenesis> shelleyGenesis) {
    if (snapshotStateBytes != null) {
      return com.zw3rk.bean.ledger.conway.SnapshotLoader.loadProtocolParams(snapshotStateBytes)
          .maxBlockBodySize();
    }
    Long fromGenesis =
        shelleyGenesis.map(g -> g.pparamScalars().get("maxBlockBodySize")).orElse(null);
    if (fromGenesis == null) {
      throw new IllegalStateException(
          "no protocol parameters to size the mempool from (no --snapshot, no --shelley-genesis)"
              + " — set --mempool-capacity-bytes");
    }
    return fromGenesis;
  }

  /**
   * HC11: whether {@code chainDb} holds no block past {@code snapshot} — a cold snapshot boot,
   * where the header monitor seeded from the snapshot then sees every header the follow adopts. A
   * warm restart's stored blocks past the snapshot are not replayed through the monitor.
   */
  static boolean holdsNothingPast(ChainDb chainDb, LedgerPoint snapshot) {
    return chainDb
        .tip()
        .map(tip -> snapshot != null && tip.slotNo() <= snapshot.slot())
        .orElse(true);
  }

  /**
   * HC11(a): declare the snapshot boot's header monitor's op-cert counters complete exactly when
   * {@link #holdsNothingPast} — the same gate the per-peer validators get from {@code
   * MultiPeerFollowBoot.withCompleteOcertBaseline} (complete seed only). On a cold boot an issuer
   * absent from the snapshot's map is judged against upstream's baseline 0 (ouroboros-consensus
   * 0ce94ef21 {@code Protocol/Praos.hs:648-671}); on a warm {@code --target} restart the monitor is
   * re-seeded from the snapshot without the stored chain, so its first counter is recorded and no
   * false CONS-5 divergence is raised. Returns {@code monitor} ({@code null} stays {@code null}).
   */
  static HeaderMonitor armHeaderMonitorOcertBaseline(
      HeaderMonitor monitor, ChainDb chainDb, LedgerPoint snapshot) {
    if (monitor != null) {
      monitor.setOcertBaselineComplete(holdsNothingPast(chainDb, snapshot));
    }
    return monitor;
  }

  /**
   * LF2 (step 7, gate G2), at open: a node that does not run the Dijkstra era ({@code --leios} off)
   * refuses a store that holds a Dijkstra chain, by name, and the boot stops here.
   *
   * <p>Eras only move forward along a chain, so the tip says whether a Dijkstra block is on it. A
   * Dijkstra block in the recovered volatile suffix is refused by its decoder already while the
   * store opens, and the recovery then discards the suffix in memory: the count of refusals across
   * the open shows it (nothing else runs at this point of the boot). The refusal is thrown before
   * {@code ServeStage} registers the store's close, so the store on disk is left as it was and
   * opens again under {@code --leios}.
   */
  static void refuseAStoredDijkstraChain(ChainDb chainDb, long dijkstraRefusalsBeforeOpen) {
    if (DijkstraIntake.refusedTotal() > dijkstraRefusalsBeforeOpen) {
      DijkstraIntake.admit(
          DijkstraIntake.Intake.STORED_BLOCK,
          Era.DIJKSTRA,
          () -> "a block of the stored volatile suffix");
    }
    chainDb.tip().ifPresent(tip -> DijkstraIntake.admitStoredTip(tip.header(), tip.hash()));
  }

  /** The context this stage hands to the stages after it. */
  record BootStorage(
      PendingHeaderBuffer announceBuffer,
      LedgerPoint basePoint,
      com.zw3rk.bean.node.relay.RelayBlockPushFeed blockPushFeed,
      BlockValidator blockValidator,
      ChainDb chainDb,
      ConsumerRegistry consumers,
      DiffusionTracker diffusion,
      EbTxStore ebTxStore,
      HeaderMonitor headerMonitor,
      LedgerCheckpointResume.Mode ledgerCheckpointMode,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      java.util.concurrent.atomic.AtomicReference<LeiosServable> leiosVoteLayerRef,
      Mempool mempool,
      int networkId,
      java.util.concurrent.atomic.AtomicReference<CandidateRegistry> peerCandidates,
      RawUtxoStore rawUtxo,
      ChainDbChainReader reader,
      TentativeHeaderPipelining tentativePipelining,
      com.zw3rk.bean.network.protocols.keepalive.RttTracker sharedRtt,
      boolean sigmaResume,
      Point snapshotPoint,
      String snapshotPostureRow,
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      SnapshotUtxoStores.Stores stores,
      com.zw3rk.bean.ledger.conway.ProtocolParams fromGenesisMempoolBase,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static BootStorage open(BootConfigStage.BootConfig bootConfig) throws Exception {
    final AdmissionMode admissionMode = bootConfig.admissionMode();
    final Path ancillaryVkey = bootConfig.ancillaryVkey();
    final NodeConfig cfg = bootConfig.cfg();
    final Path dbDir = bootConfig.dbDir();
    final boolean enforceBootstrapWitnesses = bootConfig.enforceBootstrapWitnesses();
    final boolean enforceExactChainExtensions = bootConfig.enforceExactChainExtensions();
    final boolean enforcePinnedSnapshotRoots = bootConfig.enforcePinnedSnapshotRoots();
    final boolean enforceValidation = bootConfig.enforceValidation();
    final boolean insecureSnapshot = bootConfig.insecureSnapshot();
    final LeiosParams leiosParams = bootConfig.leiosParams();
    final String network = bootConfig.network();
    final PraosParams praos = bootConfig.praos();
    final boolean producerMode = bootConfig.producerMode();
    final int securityParamK = bootConfig.securityParamK();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final Path shelleyGenesisFile = bootConfig.shelleyGenesisFile();
    final Path snapshotState = bootConfig.snapshotState();
    final NetworkTarget target = bootConfig.target();
    MithrilSnapshotVerification.VerificationPolicy snapshotPolicy =
        snapshotVerificationPolicy(
            producerMode, target, insecureSnapshot, enforcePinnedSnapshotRoots);
    SnapshotBundleLoader.Bundle snap =
        loadVerifiedSnapshot(
            snapshotPolicy, target, enforcePinnedSnapshotRoots, snapshotState, ancillaryVkey);
    // F-SNAPWARN: name the resolved snapshot trust on the posture banner, not only in a log line.
    String snapshotPostureRow =
        EnforcementPosture.snapshotRow(
            snapshotPolicy,
            NetworkTarget.isPublicCardanoMagic(target.magic()),
            NodeBootstrap.pinnedSnapshotNetwork(target.magic(), enforcePinnedSnapshotRoots),
            snap.verifiedBundle() == null ? null : snap.verifiedBundle().authenticated());
    byte[] snapshotStateBytes = snap.stateBytes();
    Point snapshotPoint = snap.point();
    Path tablesFile = snap.tablesFile();
    LedgerPoint basePoint = snap.basePoint();

    // The verified snapshot parent must be available during construction. ChainDb reloads the
    // durable last-k sidecar in its constructor, before any later configuration call could affect
    // its anchor, first block number, or expected parent hash.
    final long dijkstraRefusalsBeforeOpen = DijkstraIntake.refusedTotal();
    ChainDb chainDb =
        openChainDb(
            dbDir,
            cfg.immutableChunk(),
            target,
            snap,
            enforceExactChainExtensions,
            securityParamK,
            bootConfig
                .shelleyGenesis()
                .map(g -> java.util.OptionalLong.of(g.epochLength()))
                .orElse(java.util.OptionalLong.empty()));
    refuseAStoredDijkstraChain(chainDb, dijkstraRefusalsBeforeOpen);
    // #193 (RCA #189): the durable Endorser-Block tx-body sidecar. On a Linear-Leios net an
    // EB-carried stake / pool / delegation cert lives only in an Endorser Block, whose tx bodies
    // are
    // otherwise held in memory only (LeiosProducerService.ebTxsFor / LeiosRelayStore.txsFor)
    // — so every from-genesis restart dropped them and each affected pool read delegators=0 / σ=0
    // (never VRF-elected). This sidecar persists each adopted RB's EB tx bodies (keyed by the EB's
    // announce slot AND hash) alongside the ChainDb, so the boot CertState re-fold below folds them
    // and they survive
    // a
    // restart. Opened only on a Leios net (leios-wire != NONE) — null off it, so preview/preprod
    // and
    // the snapshot path see byte-for-byte no change. Honors --db-dir (lives at db/<net>/eb-txs).
    final EbTxStore ebTxStore =
        cfg.leiosWire() != NodeConfig.LeiosWire.NONE
            ? new EbTxStore(dbDir.resolve("eb-txs"))
            : null;
    if (ebTxStore != null) {
      // BF-3: every keyed read re-hashes the stored closure against its EB hash. Default MONITOR
      // counts and logs a mismatch and still serves it; enforce (opt-in) reads it as not held.
      com.zw3rk.bean.node.leios.EbTxClosureCheck.attach(ebTxStore);
    }
    // WS44: the durable per-block collateral-fee record. The UTxO sink writes the fee each
    // phase-2-invalid transaction forfeited (its collateral balance resolved in the UTxO); every σ
    // fold reads it, including the σ-only ones that run without a UTxO. Tiny: only blocks with an
    // invalid transaction have a record. Lives at db/<net>/collateral-fees.
    final com.zw3rk.bean.storage.CollateralFeeStore collateralFees =
        com.zw3rk.bean.storage.CollateralFeeStore.open(dbDir.resolve("collateral-fees"));
    // Relaxed mempool (witness-only), sized + configured for this net; see assembleMempool.
    final byte[] stateForMempoolSize = snapshotStateBytes;
    Mempool mempool =
        assembleMempool(
            cfg,
            enforceBootstrapWitnesses,
            admissionMode,
            chainDb,
            leiosParams,
            () -> bootMaxBlockBodySize(stateForMempoolSize, shelleyGenesis));
    // #169 (Lat-1) opportunistic announce: ONE shared fast-path buffer. The producer's ForgeLoops
    // publish each just-forged block into it; every serve-path reader below (public/N2C, the
    // authenticated relay-egress backfill, the inbound RelayServer) consults it FIRST, so a peer
    // parked at our tip is rolled the forged header forward at forge-time — without queuing behind
    // the ChainDB append's notifyAll herd. A pure diffusion accelerator; the served bytes are
    // byte-identical to the ChainDB serve. See lode/plan/opportunistic-announce-169.md.
    PendingHeaderBuffer announceBuffer = new PendingHeaderBuffer();
    // P0 tentative-header diffusion pipelining: ONE shared instance per ChainDb, served by every
    // production serve-path reader below AND published into by the multi-peer follower (wired in
    // MultiPeerFollowBoot). Null when the kill-switch is off ⇒ pure post-commit serve.
    TentativeHeaderPipelining tentativePipelining =
        TentativeHeaderPipelining.isEnabled()
            ? new TentativeHeaderPipelining(chainDb::pokeTipWaiters)
            : null;
    ChainDbChainReader reader =
        new ChainDbChainReader(chainDb, false, announceBuffer, tentativePipelining);
    // #172 (SW-2) trusted block PUSH: the forge-time bridge from every pool's ForgeLoop (which
    // offers each confirmed-on-chain block here, alongside the #169 announce publish) to the
    // authenticated relay-push clients. Cheap + always constructed; the bean.relay.blockPush flag
    // (default OFF) gates whether the push server/client threads actually run, so a flag-off node
    // behaves byte-for-byte as the pure pull path.
    com.zw3rk.bean.node.relay.RelayBlockPushFeed blockPushFeed =
        new com.zw3rk.bean.node.relay.RelayBlockPushFeed();
    // Consumer observability (#48) + diffusion timing (perf D10): construct the shared registry,
    // RTT
    // tracker and DiffusionTracker HERE — BEFORE startRelayClients (A2 ordering fix) — so the
    // tracker
    // (a DiffusionObserver) instruments the relay-egress serve path too, closing the measured blind
    // spot where a relay-only forge logged announce=blank,n_pulls=0 while the block LANDED. All
    // three
    // are shared instances used by every serve path below. See DiffusionWiring.
    DiffusionWiring.Telemetry telemetry = DiffusionWiring.build(network);
    ConsumerRegistry consumers = telemetry.consumers();
    com.zw3rk.bean.network.protocols.keepalive.RttTracker sharedRtt = telemetry.rtt();
    DiffusionTracker diffusion = telemetry.tracker();
    final java.util.concurrent.atomic.AtomicReference<CandidateRegistry> peerCandidates =
        new java.util.concurrent.atomic.AtomicReference<>();
    // Topology (i) (#58): if --relay is configured, dial our relays from behind NAT and serve our
    // chain over each authenticated connection (RelayUpstreamClient) — the producer→relay link.
    // Keep this after snapshot verification so a public producer never starts relay serving from an
    // unverified snapshot. It serves a BACKFILL reader (built from chainDb inside) so the relay can
    // fill its window from our recent settled chain even though we are snapshot-based (#33); the
    // strict `reader` above stays the public-serving / N2C reader (ADR-0020). A2: the tracker
    // instruments the egress so the relay's announce/pull of our forged blocks lands in
    // forge-diffusion's relay_* columns.
    // PLAN-RELAY-leios-carriage.md §2.1.A/§A8: a supplier over a reference set MUCH later (once
    // the real demoLeiosStore is built, ~2000 lines below) — the relay clients above start well
    // before that store exists. Each (re)connection re-reads the supplier, and so does the park loop
    // of a live link that has no Leios responders yet (E29), so it picks up the votes-only layer
    // the moment it becomes available, even on a link dialed before the store was built. null until then ⇒ every relay link is
    // byte-for-byte unchanged (no responder registered) until both this AND the property are set.
    final java.util.concurrent.atomic.AtomicReference<LeiosServable> leiosVoteLayerRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    // Emitter, mempool observers, and N2N listeners before these clients dial. Each one admits
    // txs through MempoolTxConsumer as soon as the link is up, and can announce or send a block.
    // A later onWired install no-ops while this emitter is live.
    FullNodeMain.maybeInstallLocliTrace(mempool);
    FullNodeMain.locliInstallAttemptedBeforeServers = true;
    LocliN2nTrace.install();
    RelayClientWiring.startRelayClients(
        cfg,
        target,
        chainDb,
        mempool,
        diffusion,
        announceBuffer,
        tentativePipelining,
        blockPushFeed,
        leiosVoteLayerRef::get);
    int networkId = target.magic() == 764824073L ? 1 : 0; // mainnet = 1, testnets = 0
    // Build (or reuse) the off-heap live UTxO once at boot — the sorted mmap base index (ADR-0010)
    // plus the durable LSM overlay (ADR-0022), so the heap stays bounded to the volatile window.
    // Both
    // stores are null on a pure relay. See StorageWiring; the subsequent overlay resume/realign
    // reconciliation (which mutates the ChainDb + snapshotPoint) stays here.
    SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir,
            tablesFile,
            networkId,
            shelleyGenesisFile,
            bootConfig.genesisInjection(),
            basePoint,
            LedgerPoint.GENESIS);
    final RawUtxoStore rawUtxo = stores.rawUtxo();
    final LiveUtxo snapshotUtxo = stores.snapshotUtxo();
    // Whether the durable LSM overlay runs were reopened from a prior run's checkpoint (vs created
    // fresh). Drives the snapshot-less stale-overlay reset below. False when there is no overlay.
    boolean overlayResumed = stores.overlayResumed();
    // After a snapshot is loaded, upgrade the mempool from relaxed (witness-only) to full Conway
    // phase-1 validation. Validate against the SAME live view query-utxo serves — the snapshot UTxO
    // PLUS the follow loop's post-snapshot overlay (POOL-1/STOR-1) — so submit-validation, queries
    // and block application never diverge: a post-snapshot output is spendable, and a snapshot
    // output already spent on-chain is correctly rejected rather than admitted and diffused
    // forever.
    // CONS-2: a monitor that phase-1-validates each adopted block against the live UTxO. Monitor
    // mode (default) logs divergences without blocking adoption, so a soak can confirm bean's
    // phase-1 agrees with the network on real blocks before enforce mode is enabled (enforcing
    // before that risks halting on a valid block — see BlockValidator).
    BlockValidator blockValidator = null;
    HeaderMonitor headerMonitor = null;
    // DIJKSTRA-PP31-FROMGENESIS: the parameter set the from-genesis arm below gave the mempool,
    // before the governed reference-script caps; null on every other boot.
    com.zw3rk.bean.ledger.conway.ProtocolParams fromGenesisMempoolBase = null;
    if (snapshotStateBytes != null && snapshotUtxo != null && rawUtxo != null) {
      Validators v =
          buildSnapshotValidators(
              snapshotStateBytes,
              snapshotUtxo,
              mempool,
              networkId,
              network,
              enforceValidation,
              enforceBootstrapWitnesses,
              basePoint,
              target,
              praos,
              bootConfig.vrfKeyBinding(),
              shelleyGenesis,
              bootConfig.leiosParamsForEpoch());
      blockValidator = v.blockValidator();
      // HC11(a): this arm builds the only header monitor, so the baseline gate belongs here (it
      // used to sit in the from-genesis arm below, where the monitor is always null).
      headerMonitor = armHeaderMonitorOcertBaseline(v.headerMonitor(), chainDb, basePoint);
    } else if (armsFromGenesisMempool(cfg) && snapshotUtxo != null && shelleyGenesis.isPresent()) {
      // WP6 — the snapshot-less from-genesis path (any devnet since LF1; see
      // armsFromGenesisMempool): arm full Conway/Dijkstra phase-1
      // validation from the GENESIS-seeded pparams + the live folded UTxO view, mirroring the
      // snapshot path above. Without this the mempool stays relaxed forever and the EB producer
      // refuses to forge (LeiosProducerNotifier gates on isFullValidationEnabled). The pparams are
      // the shelley-genesis scalars (the deployed values on a fresh create-testnet-data net;
      // Babbage/Conway-era additions absent ⇒ those checks inert — see
      // ShelleyGenesis.protocolParams). The UTxO view is the SAME live folded view query-utxo
      // serves, which keeps folding as the node catches up — admission validates against the view
      // at submit time, exactly like the snapshot path. SlotTime derives from the LOADED genesis
      // systemStart (never the name-keyed constant), so a respin/restart cannot skew phase-2
      // validRange conversion.
      // M9.2 P3 (§7) — dual-state full-validation admission. snapshotUtxo.liveView() resolves each
      // input through the CURRENT selected fork the multi-fork follower publishes via
      // SnapshotUtxoLsm.adoptHandle. On a Leios net that fork is the certified-EB fold P2's
      // EbFoldingBlockSink applied (the RB txs THEN the certified EB's closure, gated by Gate B),
      // so
      // promoting the mempool to full validation over this view makes admission validate against
      // the
      // DUAL STATE (RB + EB-tx) — the same authoritative state the fold produces, not the bare RB
      // tip. A mempool tx spending an EB-produced output is admitted; one double-spending an
      // EB-consumed input is rejected (pinned by Regression_leios_mempool_dual_state_admission).
      // Off-Leios the fold publishes the plain tip view, so the same arm validates against it. The
      // snapshot path arms the plain tip view — unchanged. The live dual-state realization is the
      // multi-fork sink's published
      // view (§6.3), not the D2 LeiosDualLedgerState unit, which stays the tested-only seam.
      if (armFromGenesisMempool(
          mempool,
          snapshotUtxo.liveView(),
          shelleyGenesis.get(),
          networkId,
          bootConfig.refScriptCapSchedule())) {
        fromGenesisMempoolBase = shelleyGenesis.get().protocolParams();
        // B5: a MONITOR block validator beside the mempool (see buildFromGenesisValidator);
        // --enforce-from-genesis arms ENFORCE phase-1 instead. ANDed with the global posture
        // so the --monitor kill-switch still disarms it.
        boolean fromGenesisEnforce = enforceValidation && cfg.enforceFromGenesis();
        blockValidator =
            SnapshotBoot.buildFromGenesisValidator(
                snapshotUtxo,
                fromGenesisMempoolBase,
                networkId,
                shelleyGenesis.get(),
                enforceValidation,
                fromGenesisEnforce);
        LOG.log(
            System.Logger.Level.INFO,
            fromGenesisEnforce
                ? "🌿 from-genesis block validator ARMED in ENFORCE mode (phase-1 rejects a"
                    + " followed block bean's phase-1 rejects — --enforce-from-genesis)"
                : "🌿 from-genesis block validator ARMED in MONITOR mode (phase-1 on the genesis"
                    + " parameters until the PPARAMS-SOURCE line hands it the network's;"
                    + " --enforce-from-genesis arms ENFORCE)");
        // I3: the single-peer header monitor from the same from-genesis seed the multi-peer
        // validators take (η₀, genesis Praos params, genesis epochs, empty initial stake /
        // ocert) — MONITOR by default, ENFORCE under --enforce-from-genesis (same ANDed
        // posture). A null return keeps today's unwired follow (loud, and the banner reports
        // OFF); fatal only when enforcement was explicitly requested (see the builder).
        headerMonitor =
            SnapshotBoot.buildFromGenesisHeaderMonitor(
                shelleyGenesis.get(),
                shelleyGenesisFile,
                network,
                target,
                praos,
                bootConfig.vrfKeyBinding(),
                bootConfig.leiosParamsForEpoch(),
                fromGenesisEnforce);
        if (headerMonitor != null) {
          headerMonitor.setMaxBlockHeaderSizeAt(blockValidator::maxBlockHeaderSizeAt);
          armHeaderMonitorOcertBaseline(headerMonitor, chainDb, basePoint);
        }
        LOG.log(
            System.Logger.Level.INFO,
            headerMonitor != null
                ? (fromGenesisEnforce
                    ? "🔎 from-genesis Praos header monitor ARMED in ENFORCE mode (VRF + KES +"
                        + " opcert reject diverging headers — --enforce-from-genesis)"
                    : "🔎 from-genesis Praos header monitor ARMED in MONITOR mode (VRF + KES +"
                        + " opcert divergences are logged, never rejected;"
                        + " --enforce-from-genesis arms ENFORCE)")
                : "⚠ no from-genesis Praos header monitor (seed unreadable) — the follow path"
                    + " does NOT validate headers on this boot");
      }
    }

    if (blockValidator != null) {
      // C5-PP B2: the PPARAMS-UNKNOWN marks outlive a restart (a TRUST resume cannot re-derive a
      // boundary whose tally threw), and /metrics reports them.
      blockValidator.persistProtocolParamsUncertainty(
          dbDir.resolve(PPARAMS_UNKNOWN_FILE),
          pparamsUnknownIdentity(target.magic(), shelleyGenesisFile, basePoint));
      registerParamsUncertaintyMetrics(blockValidator);
    }

    // (The experimental mmap-backed LedgerDb / MmappedUtxo has been retired per ADR-0010 / STOR-9 —
    // it was lossy, and RawUtxoStore is the clean off-heap successor; storage is a ledger-free
    // leaf.)

    // #157 WP-C/D/F — consistent ledger-state checkpoint resume (default-OFF, fail-closed). Read
    // the
    // rollout mode once; when ON, load + validate any on-disk LedgerCheckpoint against the
    // overlay's
    // resumed frontier + the #78 η checkpoint + the settled chain (LedgerCheckpointResume.validate
    // —
    // fails CLOSED to empty on any mismatch/corruption). ledgerResume is present only when ALL four
    // predicates hold. TRUST mode resumes σ+gov+η in lockstep with the overlay; VERIFY mode still
    // fresh-folds for leadership and only cross-checks the resume (below), so a latent resume bug
    // can
    // NEVER reach forging (a wrong resumed σ is the #149 wedge on live mainnet).
    final LedgerCheckpointResume.Mode ledgerCheckpointMode = LedgerCheckpointResume.mode();
    Optional<LedgerCheckpointResume.Validated> ledgerResume = Optional.empty();
    if (ledgerCheckpointMode.enabled() && snapshotStateBytes != null && snapshotUtxo != null) {
      ledgerResume =
          LedgerCheckpointResume.validate(
              LedgerCheckpointStore.load(dbDir),
              chainDb,
              snapshotUtxo.currentPoint(),
              PraosNonceCheckpoint.readForResume(PraosNonceCheckpoint.defaultPath(dbDir)),
              // PARAM-RESTORE: a Leios node needs the enacted-limits history of the checkpoint
              // (ledger-checkpoint.params) or the resume is refused and the node folds afresh.
              ParamRestore.historyRequired(bootConfig.leiosParamsSchedule()) ? dbDir : null,
              ParamRestore.payloadCheck(
                  bootConfig.leiosParamsSchedule(), bootConfig.refScriptCapSchedule()));
    }
    final boolean trustResume =
        ledgerCheckpointMode == LedgerCheckpointResume.Mode.TRUST && ledgerResume.isPresent();

    // A reloaded overlay may put us past the snapshot. Resuming from its checkpoint is safe ONLY
    // for a pure relay — OR a producer with a validated #157 checkpoint (σ+gov+η resume in
    // lockstep,
    // trustResume). Otherwise a live ledger state tracker (producer/leadership/σ) must fresh-fold
    // so
    // the σ state and the UTxO stay at the same point — its delegation/reward state is snapshot-
    // seeded and fold-advanced, so resuming the UTxO ahead of an un-persisted σ freezes σ at the
    // snapshot epoch and false-rejects canonical blocks on leadership (#157, the #149 wedge). See
    // OverlayResumePolicy.
    // OverlayResumePolicy outcome: the (possibly checkpoint-advanced) snapshotPoint, plus whether
    // σ/gov resume from the #157 checkpoint (TRUST mode with a validated checkpoint AND the overlay
    // kept) vs snapshot-seeded.
    OverlayResume overlayResume =
        resumeSnapshotOverlay(
            snapshotUtxo,
            basePoint,
            snapshotStateBytes,
            trustResume,
            chainDb,
            snapshotPoint,
            dbDir,
            ledgerResume.map(v -> v.checkpoint().settledPoint()).orElse(null),
            bootEpochSchedule(snapshotStateBytes != null, shelleyGenesis, network));
    snapshotPoint = overlayResume.snapshotPoint();
    final boolean sigmaResume = overlayResume.sigmaResume();
    // R7/B1: the overlay kept at the validated settled checkpoint (TRUST resume, C > P) leaves
    // the snapshot-seeded monitor behind: seed it at C from the validated #78 nonce checkpoint
    // (LedgerCheckpointResume already proved nonceCk.point == settledPoint) and mark it folded
    // to C, so the FinishStage replay folds only (C, tip] into a monitor that owns its range.
    // Fail-closed: a missing/mismatched checkpoint leaves the monitor virgin and the replay's
    // gap guard refuses with the existing message.
    if (sigmaResume
        && headerMonitor != null
        && snapshotUtxo != null
        && snapshotUtxo.currentPoint() != null) {
      SnapshotBoot.seedMonitorAtResume(
          headerMonitor,
          snapshotUtxo.currentPoint(),
          PraosNonceCheckpoint.readForResume(PraosNonceCheckpoint.defaultPath(dbDir)),
          bootEpochSchedule(snapshotStateBytes != null, shelleyGenesis, network),
          chainDb);
    }
    if (blockValidator != null) {
      // C5-PP N4: this boot's fold re-derives every boundary after the point it folds from, and
      // with them the marks set there (a skip, a suspect tally): forget the restored ones.
      forgetRederivedPparamsMarks(
          blockValidator,
          sigmaResume
              ? ledgerResume.map(v -> v.checkpoint().settledPoint().slotNo()).orElse(null)
              : null,
          snapshotStateBytes,
          bootEpochSchedule(snapshotStateBytes != null, shelleyGenesis, network),
          FromGenesisCertStateReplay.holdsFromGenesis(chainDb)); // the replay's own question
    }

    // Snapshot-less (from-genesis) net (e.g. magic-164): there is no snapshot base to rebuild over,
    // so the analogous reset returns the overlay to GENESIS and the follow re-advances it from slot
    // 0. We reset ONLY on a genuine divergence — a checkpoint that is NOT on the chain the local
    // store holds (an empty/wiped store under a non-genesis checkpoint, or an abandoned fork at the
    // checkpoint's slot). A benign checkpoint-lag — the overlay checkpoint trails the chain-store
    // tip but the store DOES hold a block at the checkpoint's (slot, hash) — must NOT reset: that
    // is
    // the normal non-clean-shutdown case (live: checkpoint slot 2330685 vs chain-store tip
    // 2331687),
    // and resetting on it forced a full from-genesis re-follow on EVERY restart that never
    // completed
    // before the next drop, so query utxo served almost nothing (magic-164, 2026-06-26). On a
    // benign
    // lag the follow instead resumes at the checkpoint and re-applies the small lag-gap forward
    // from
    // the local chain store (a fast catch-up). The overlay-AHEAD case is already reconciled by the
    // #74 realign heal on the first connection, so this is the rare genuine-divergence path only.
    // The reconcilability rule is the pure GenesisOverlayResume decision (unit-tested in
    // isolation),
    // with onChain wired to a chain-store membership lookup (slot + hash match a stored block).
    // (A never-flushed fresh overlay never enters this branch — overlayResumed is false.)
    if (snapshotUtxo != null && basePoint == null && overlayResumed) {
      reconcileFromGenesisOverlay(snapshotUtxo, chainDb, dbDir);
    }

    logUtxoOverlayHealth(snapshotUtxo, chainDb);
    return new BootStorage(
        announceBuffer,
        basePoint,
        blockPushFeed,
        blockValidator,
        chainDb,
        consumers,
        diffusion,
        ebTxStore,
        headerMonitor,
        ledgerCheckpointMode,
        ledgerResume,
        leiosVoteLayerRef,
        mempool,
        networkId,
        peerCandidates,
        rawUtxo,
        reader,
        tentativePipelining,
        sharedRtt,
        sigmaResume,
        snapshotPoint,
        snapshotPostureRow,
        snapshotStateBytes,
        snapshotUtxo,
        stores,
        fromGenesisMempoolBase,
        collateralFees);
  }
}
