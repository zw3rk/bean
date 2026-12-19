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

import static com.zw3rk.bean.node.BootServices.recordForgeRunProvenance;
import static com.zw3rk.bean.node.BootServices.startTipEventSinks;
import static com.zw3rk.bean.node.FullNodeMain.followEpochSchedule;
import static com.zw3rk.bean.node.LeiosBootWiring.buildLeiosProducerService;
import static com.zw3rk.bean.node.LeiosBootWiring.leiosMaxKeyAgeEpochs;
import static com.zw3rk.bean.node.LeiosBootWiring.maxEbTxBytesAt;
import static com.zw3rk.bean.node.LeiosBootWiring.startDemoLeiosWire;
import static com.zw3rk.bean.node.LeiosBootWiring.startLeiosCommitteeRefresher;
import static com.zw3rk.bean.node.LeiosBootWiring.wireEbTxObservers;
import static com.zw3rk.bean.node.LeiosBootWiring.wireOf;
import static com.zw3rk.bean.node.LeiosBootWiring.wireVoteClosureCheck;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosLateVoteGate;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 10 of {@link FullNodeMain#run}: the producer side — the live epoch nonce and tip event
 * bus, the restart and provenance records, the Leios producer service with its reference script
 * cap, vote ledger, vote-closure check and committee refresher, the demo Leios store and wire, and
 * (in producer mode) the block producer.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class ProductionStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private ProductionStage() {}

  /**
   * rc-2026w47 (ouroboros-consensus #2534): relay a peer's vote only while its announcing RB is
   * among the newest 8 blocks of our chain ({@code LeiosVotable.LEIOS_VOTE_WINDOW}), and only once.
   * Without it a vote the bounded dedup gate had forgotten was relayed again, which fed the vote
   * storm. A relayed vote's signature must also decode as a G1 point in the subgroup, as the peers'
   * decoders require. The tally still sees every vote (rc-2026w46 counts any point).
   */
  static void relayVotesInWindow(LeiosRelayStore store, ChainDb chainDb) {
    store.setVotable(
        com.zw3rk.bean.node.leios.LeiosChainVoteWindow.of(chainDb),
        com.zw3rk.bean.crypto.BlsVote::isSignaturePoint);
  }

  /** The late-vote gate's {@code /metrics} section; replaced by a later install (tests). */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration lateVoteMetrics;

  /**
   * BF-4 (W51 adversarial review N1, §7 item 3): screen every peer vote batch through a {@link
   * LeiosLateVoteGate} before the relay filter and the tally see it. A vote past upstream's {@code
   * voteUntil} is never counted or relayed; past the grace it ends the session; in the grace band
   * its signature is checked once under the claimed seat's key (the producer's committee) and a bad
   * one ends the session; every verdict lands in one {@link
   * com.zw3rk.bean.network.protocols.leios.demo.LeiosInvalidVoteCache} shared by all connections.
   *
   * <p>Deadlines come from the producer's announcing-RB contexts, falling back to the newest blocks
   * of the chain ({@link com.zw3rk.bean.node.leios.LeiosChainVoteDeadlines}); a node with no
   * producer checks no signature (its late votes are dropped, never relayed). Default ON (owner
   * directive 2026-12-18); {@code -Dcardano.bean.leios.vote.lateGate=off} installs nothing.
   * Package-visible for the wiring regression.
   *
   * @param chain the chain-window deadlines, or {@code null} when no Leios parameters are known
   * @param producer the producer service, or {@code null} on a relay
   * @param mode the {@link LeiosLateVoteGate#PROPERTY} value
   * @return the installed gate, or {@code null} when it is switched off or nothing can be placed
   */
  static LeiosLateVoteGate installLateVoteGate(
      LeiosRelayStore store,
      LeiosLateVoteGate.Deadlines chain,
      LeiosProducerService producer,
      String mode,
      java.util.function.LongSupplier clock) {
    if (!LeiosLateVoteGate.enabled(mode)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 leios: late-vote gate OFF ("
              + LeiosLateVoteGate.PROPERTY
              + "="
              + mode
              + "): late peer votes are taken as before BF-4");
      return null;
    }
    LeiosLateVoteGate.Deadlines deadlines;
    if (producer == null) {
      if (chain == null) {
        return null; // nothing to place a vote in time with
      }
      deadlines = chain;
    } else {
      deadlines =
          rb -> {
            long own = producer.peerVoteDeadlineMillis(rb);
            return own != LeiosLateVoteGate.UNKNOWN_DEADLINE || chain == null
                ? own
                : chain.voteUntilMillis(rb);
          };
    }
    LeiosLateVoteGate gate =
        new LeiosLateVoteGate(
            deadlines,
            producer == null ? LeiosLateVoteGate.Signatures.NONE : producer::verifyLatePeerVote,
            new com.zw3rk.bean.network.protocols.leios.demo.LeiosInvalidVoteCache(),
            clock);
    store.setLateVoteGate(gate);
    synchronized (ProductionStage.class) {
      if (lateVoteMetrics != null) {
        lateVoteMetrics.close();
      }
      lateVoteMetrics =
          com.zw3rk.bean.node.perf.MetricsSections.shared()
              .register("leios-late-votes", gate::prometheus);
    }
    LOG.log(
        System.Logger.Level.INFO,
        "🌿 leios: late-vote gate ON (BF-4): votes past voteUntil are dropped, past +"
            + LeiosLateVoteGate.VOTE_LATE_GRACE_MILLIS / 1000
            + " s or badly signed end the session"
            + (producer == null ? " (relay: no signature check)" : ""));
    return gate;
  }

  /**
   * w44 egress: hand the demo store's first-held closures to the egress credit (inert unless a
   * scheduled egress policy is installed). Package-visible for the wiring regression.
   */
  static boolean egressClosures(
      LeiosRelayStore store, java.util.function.LongUnaryOperator onsetMillis) {
    return com.zw3rk.bean.node.egress.EgressFreshBlockSink.attachClosures(
        store, onsetMillis, System::currentTimeMillis);
  }

  /** The context this stage hands to the stages after it. */
  record Production(
      LeiosRelayStore demoLeiosStore,
      LeiosProducerService leiosProducer,
      LiveEpochNonce liveEpochNonce,
      TipEvents tipEvents) {}

  /**
   * The forge's per-slot epoch rules: the block validator's, except that a from-genesis boot gets
   * null, as before B5 (review of B5: there the validator is a MONITOR built for counting; arming
   * the forge's re-judge from it would change the body the producer writes, which needs its own
   * reviewed change).
   */
  static java.util.function.LongFunction<BlockValidator.Rules> forgeRulesSource(
      BlockValidator validator, Object fromGenesisMempoolBase) {
    return validator == null || fromGenesisMempoolBase != null ? null : validator::rulesForSlot;
  }

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static Production start(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      LedgerStage.LedgerContext ledgerContext,
      PeerSelectionStage.PeerSelection peerSelection,
      FoldSinkStage.FoldSinks foldSinks,
      FollowSinkStage.FollowSinks followSinks,
      RelayServer relay)
      throws Exception {
    final PendingHeaderBuffer announceBuffer = bootStorage.announceBuffer();
    final com.zw3rk.bean.node.relay.RelayBlockPushFeed blockPushFeed = bootStorage.blockPushFeed();
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final LeiosClosureDivergence closureDivergence = foldSinks.closureDivergence();
    final com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal =
        foldSinks.closureFetchJournal();
    final com.zw3rk.bean.node.leios.LeiosClosureRepair closureRepair = foldSinks.closureRepair();
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources =
        foldSinks.closureSources();
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook =
        foldSinks.offerBook();
    final LeiosEbValidatingGate concreteEbGate = foldSinks.concreteEbGate();
    final java.util.concurrent.atomic.AtomicReference<
            com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore>
        demoLeiosStoreRef = foldSinks.demoLeiosStoreRef();
    final DiffusionTracker diffusion = bootStorage.diffusion();
    final EbTxStore ebTxStore = bootStorage.ebTxStore();
    final boolean enforceValidation = bootConfig.enforceValidation();
    final java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef =
        peerSelection.followerRef();
    final ForgeAdoptionTracker forgeAdoption = followSinks.forgeAdoption();
    final ForgeAdoptionLedger forgeAdoptionLedger = followSinks.forgeAdoptionLedger();
    final ForgePoisonBench forgePoisonBench = followSinks.forgePoisonBench();
    final FromGenesisEpochNonce fromGenesisEpochNonce = ledgerContext.fromGenesisEpochNonce();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector =
        peerSelection.leiosHeaderDetector();
    final LeiosParams leiosParams = bootConfig.leiosParams();
    final java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch =
        bootConfig.leiosParamsForEpoch();
    final com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule =
        bootConfig.leiosParamsSchedule();
    final java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef =
        foldSinks.leiosProducerRef();
    final java.util.concurrent.atomic.AtomicReference<LeiosServable> leiosVoteLayerRef =
        bootStorage.leiosVoteLayerRef();
    final int listenPort = bootConfig.listenPort();
    final BlockSink localAdoptionSink = followSinks.localAdoptionSink();
    final Mempool mempool = bootStorage.mempool();
    final String network = bootConfig.network();
    final List<String> peers = peerSelection.peers();
    final java.util.List<Path> poolKeysDirs = bootConfig.poolKeysDirs();
    final PraosParams praos = bootConfig.praos();
    final boolean producerMode = bootConfig.producerMode();
    final int producerProtocolMajor = bootConfig.producerProtocolMajor();
    final AtomicBoolean relayHealthReady = localServices.relayHealthReady();
    final AtomicBoolean running = localServices.running();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final SinglePeerForkReorg singlePeerForkReorg = followSinks.singlePeerForkReorg();
    final SnapshotNodeQueryState snapshotQueryState = localServices.snapshotQueryState();
    // W42-8-R1: tags 40/41 read this schedule. Unbound, the dispatcher refuses them.
    if (leiosParamsForEpoch != null) {
      long maxKeyAge = leiosMaxKeyAgeEpochs(shelleyGenesis);
      if (snapshotQueryState != null) {
        snapshotQueryState.bindLeiosCommittee(leiosParamsForEpoch, maxKeyAge);
      }
      ChainNodeQueryState chainQueryState = localServices.chainQueryState();
      if (chainQueryState != null) {
        chainQueryState.bindLeiosCommittee(leiosParamsForEpoch, maxKeyAge);
      }
    }
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final NetworkTarget target = bootConfig.target();
    // G7: optional block production (--producer), on a virtual thread alongside the follow.
    // Forges
    // on the shared ChainDb tip with the live η (maintained across epochs) + this pool's live σ
    // (from the tracker); the produced block is appended to the ChainDb the node serves, so peers
    // adopt it. Forges only slots the pool leads — needs active stake on a real network.
    // Multi-peer producer η feed (LiveEpochNonce): under the multi-peer follow the shared
    // HeaderMonitor is NOT fed headers, so the producer reads the network η of the selected chain
    // from the winning per-peer validator, published here on each adoption (the single-peer path
    // instead feeds the HeaderMonitor and uses its liveEpochNonce). null ⇒ single-peer.
    LiveEpochNonce liveEpochNonce = peers.isEmpty() ? null : new LiveEpochNonce();
    // #137 event-driven forge veto: the shared tip-event bus — the multi-peer follow publishes
    // each adoption (T4), the producer's late-spin awaits a fresh tip on it (T5/T6). Created in
    // main so it reaches both the producer wiring below and followMultiPeer; harmless on the
    // pure-relay path (it publishes with no awaiter).
    TipEvents tipEvents = new TipEvents();
    startTipEventSinks(cfg, producerMode, poolKeysDirs, network, tipEvents, running);
    LatencyStats latency = new LatencyStats(); // realtime-path telemetry (forge/adopt/serve + lag)
    // #61: self-annotate this (re)start + build version into forge-restarts-<network>.csv (the
    // sibling of forge-metrics-<network>.csv) so the forge PDF marks restart/version events
    // automatically — previously appended by hand in the deploy swap script. Gated on producer
    // mode: a pure relay/follower forges nothing, so it writes no restart row. Best effort.
    ProducerService.recordRestart(producerMode, network, BuildVersion.gitShort());
    recordForgeRunProvenance(
        cfg,
        producerMode,
        network,
        snapshotStateBytes,
        poolKeysDirs,
        listenPort,
        peers,
        shelleyGenesis,
        ProducerWiring.birthEraFor(bootConfig.nodeConfig(), shelleyGenesis));

    // M9 T2 (--leios-produce): build the live Leios producer service when a forging node opts in.
    // It owns the EB forge / vote / aggregate / cert-embed loop (LeiosProducerService). DEFAULT
    // OFF — when the flag is absent (or the node is not producing) this stays null, no Leios
    // mini-protocol is served or consumed, and the forge embeds a null leios_cert (byte-for-byte
    // the pre-Leios behaviour, so a magic-164 node from this branch is unaffected). The committee
    // is built from the live per-pool stake distribution; gated on the ledger-state tracker being
    // available (the σ source — present on the from-genesis devnet path). Defensive: any build
    // failure disables Leios production, never the node.
    final EpochSchedule leiosEpochs =
        followEpochSchedule(
            snapshotStateBytes == null && shelleyGenesis.isPresent(), shelleyGenesis, network);
    final WireGeneration demoWire = wireOf(LeiosPrototype.active());
    final java.util.function.LongUnaryOperator maxEbTxBytes =
        maxEbTxBytesAt(demoWire, leiosParamsForEpoch, leiosEpochs);
    final LeiosProducerService leiosProducer =
        (cfg.leiosProduce() && producerMode)
            ? buildLeiosProducerService(
                ledgerStateTracker,
                poolKeysDirs,
                network,
                mempool,
                // The SAME seam the follow path resolves its schedule through (and the same shape
                // ProducerWiring's forgeEpochs uses), so the Leios committee's epoch boundaries
                // cannot drift from the chain the node follows and forges.
                leiosEpochs,
                leiosMaxKeyAgeEpochs(shelleyGenesis),
                leiosParamsForEpoch,
                // S4c: the adopted tip's BLS-key joins (same monitor, M1).
                () -> followSinks.liveLedger())
            : null;
    // DIJKSTRA-REFSCRIPT-CAPS: the forge's EB overflow share stops at the governed
    // maxRefScriptSizePerEndorserBlock (key 48) in force; ungoverned (w35) stays uncapped.
    // LEI30-1: and at the governed maxEndorserBlockExecutionUnits (key 47) in force; ungoverned
    // stays unbudgeted (MAX_VALUE).
    if (leiosProducer != null && leiosParamsSchedule != null) {
      leiosProducer.setEbRefScriptCapSource(leiosParamsSchedule::maxRefScriptSizePerEbFor);
      leiosProducer.setEbExUnitsSources(
          leiosParamsSchedule::maxEbExUnitsMemFor, leiosParamsSchedule::maxEbExUnitsStepsFor);
    }
    // B3.4b: publish the producer to the EB-fold decorator's lazy source (null ⇒ decorator
    // inert).
    leiosProducerRef.set(leiosProducer);
    if (leiosProducer != null) {
      // The certified-EB closure fault counters ride the periodic 🌿 status line, so a divergence
      // or a data-availability gap is visible every cycle instead of once, in a banner.
      leiosProducer.setClosureDivergence(closureDivergence);
      leiosProducer.setClosureRepair(closureRepair);
      // magic-164 respin vote gate: bean votes only when its currently SELECTED TIP is the
      // announcing RB — wire the ChainDb tip hash as the selected-tip source.
      leiosProducer.setSelectedTipSupplier(
          () -> chainDb.tip().map(com.zw3rk.bean.storage.ImmutableDb.StoredBlock::hash));
      // rc-2026w44: the vote timing (keys 40/41) is read from the tip's parameters when an EB's
      // closure arrives, as upstream reads ChainDB.getCurrentLedger on AcquiredEbTxs.
      leiosProducer.setSelectedTipSlotSupplier(
          () ->
              chainDb
                  .tip()
                  .map(com.zw3rk.bean.storage.ImmutableDb.StoredBlock::slotNo)
                  .orElse(-1L));
      // BF-6 (LEIOS-W51 N7): a restart must not forfeit a vote round. The first vote tick
      // re-emits each stored, re-hash-verified closure whose announcing RB is on the local chain
      // and whose window is still open; every vote gate then runs unchanged. Default on.
      if (ebTxStore != null
          && com.zw3rk.bean.node.leios.LeiosRestartReemit.enabled(
              System.getProperty(com.zw3rk.bean.node.leios.LeiosRestartReemit.PROPERTY))) {
        leiosProducer.setStoredAcquisitionSource(new LeiosStoredAcquisitions(chainDb, ebTxStore));
        // The lazy half: the chain store can lose its volatile suffix on a hard kill while the
        // closure store survives, and the RB then returns through the follow. The index check is
        // lock-free and in memory; only a stored record costs a read.
        leiosProducer.setStoredClosureLookup(LeiosStoredAcquisitions.lookup(ebTxStore));
      }
      // WS93: certify only bits that network-adopted certificates in IMMUTABLE blocks prove (the
      // own-bit fix of L-VOTEID). Without a certificate verifier there is no evidence, so this
      // node certifies nothing rather than embed a bean-local bitfield.
      leiosProducer.setSeatEvidenceSource(
          seatEvidenceSource(foldSinks.seatEvidenceBook(), chainDb));
      // SHADOW (count only): judge the full-vote certificate like a network one, never embed it.
      if (LeiosProducerService.CERT_SHADOW && foldSinks.ledgerCertVerifier() != null) {
        final com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier shadowVerifier =
            foldSinks.ledgerCertVerifier();
        final EbFoldingBlockSink.CertVerifier quiet =
            new EbFoldingBlockSink.CertVerifier() {
              @Override
              public EbFoldingBlockSink.CertVerdict verify(byte[] cert, byte[] parent) {
                return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
              }

              @Override
              public EbFoldingBlockSink.CertVerdict verify(
                  byte[] cert, byte[] parent, long parentSlot) {
                return shadowVerifier.verifyShadow(cert, parent, parentSlot);
              }
            };
        final com.zw3rk.bean.node.leios.LeiosCertShadow certShadow =
            new com.zw3rk.bean.node.leios.LeiosCertShadow(
                quiet,
                MetricsCsvPath.fromProperty(
                    "bean.leios.cert.shadow.csv", network, "cert-shadow.csv"),
                50L * 1024 * 1024);
        foldSinks.ledgerCertVerifier().setCertShadow(certShadow);
        leiosProducer.setCertShadow(certShadow);
      }
      // Opt-in full-vote certificate embed (default proven = off): the judge is the ledger
      // committee of the parent's epoch, the same check a peer applies (verifyShadow records no
      // network evidence).
      final com.zw3rk.bean.node.leios.LeiosCertEmbed certEmbed =
          com.zw3rk.bean.node.leios.LeiosCertEmbed.fromProperties(System::getProperty);
      leiosProducer.setCertEmbed(certEmbed);
      if (foldSinks.ledgerCertVerifier() != null) {
        final com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier embedVerifier =
            foldSinks.ledgerCertVerifier();
        leiosProducer.setFullCertVerifier(
            new EbFoldingBlockSink.CertVerifier() {
              @Override
              public EbFoldingBlockSink.CertVerdict verify(byte[] cert, byte[] parent) {
                return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
              }

              @Override
              public EbFoldingBlockSink.CertVerdict verify(
                  byte[] cert, byte[] parent, long parentSlot) {
                return embedVerifier.verifyShadow(cert, parent, parentSlot);
              }
            });
      }
      // F5: under certificate enforcement (the default) the forge checks a proven certificate with
      // the same ledger-committee judge its own fold sinks apply at adoption, so it never forges a
      // CertRB it would refuse. With no ledger verifier the sinks refuse every CertRB (NOT_WIRED),
      // so the forge embeds none. The judge never waits for a committee to be built (R2-1), and its
      // refusals ride the shared leios-cert status line and metrics.
      if (EbFoldingBlockSink.liveCertEnforce()) {
        leiosProducer.setEmbedSelfCheckIfWarm(
            com.zw3rk.bean.node.leios.LeiosProducerService.ledgerSelfCheck(
                foldSinks.ledgerCertVerifier()));
      }
      leiosProducer.setCertObservation(localServices.certObservationReport().get());
      LOG.log(
          System.Logger.Level.INFO,
          "🏅 cert: certShadow={0} {1}",
          com.zw3rk.bean.node.leios.LeiosProducerService.CERT_SHADOW,
          certEmbed.bootLine());
      // E35: the network's certificates are the adaptive EB cap's primary signal.
      if (foldSinks.ledgerCertVerifier() != null) {
        foldSinks.ledgerCertVerifier().setCertifiedListener(leiosProducer::onNetworkCertificate);
        // w44 adaptive endorsements: the certificate's signers widen bean's view of the voters.
        foldSinks
            .ledgerCertVerifier()
            .setSignersListener(leiosProducer::onNetworkCertificateSigners);
      }
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 --leios-produce: live Leios EB/vote/cert production ENABLED — "
              + leiosProducer.status());
    }
    // Per-EB vote accounting (owner standard: vote on EVERY announced EB; every miss must be
    // RCA-able individually): one final row per announced EB in vote-ledger-<network>.csv —
    // voted (closure path + seats) or a classified miss. Attached BEFORE the follow starts so
    // every announcement intake is ledgered; the same params as the producer so the ledger's
    // window arithmetic matches the vote gate. See LeiosVoteLedger and
    // :node-ops-tools:voteMisses for the per-miss RCA report.
    final com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger =
        leiosProducer != null
            ? new com.zw3rk.bean.node.leios.LeiosVoteLedger(network, leiosParams)
            : null;
    if (voteLedger != null) {
      voteLedger.setDeadlineSource(leiosProducer::voteDeadlineSlot); // the gate's governed window
      leiosProducer.setVoteAccounting(voteLedger);
      LOG.log(System.Logger.Level.INFO, "🗳 vote-ledger: per-announced-EB vote accounting ENABLED");
    }
    wireVoteClosureCheck(leiosProducer, concreteEbGate);
    // #116 committee freeze fix: refresh the Leios committee from the LIVE tracker as the follow
    // catches up across epochs. A from-genesis node boots at epoch 0 (committee = the bootstrap
    // pool only); without this the committee never reflects the live tip stake ("size 1, 0 local
    // committee pool(s)" forever). A virtual thread polls the tracker's epoch and re-selects the
    // committee from poolDistributionForEpoch when it advances.
    if (leiosProducer != null && ledgerStateTracker != null) {
      startLeiosCommitteeRefresher(
          ledgerStateTracker,
          leiosProducer,
          running::get,
          leiosMaxKeyAgeEpochs(shelleyGenesis),
          // S4c: the adopted tip's BLS-key joins (the epoch poll moves in S4d).
          () -> followSinks.liveLedger());
    }
    // #116 demo wire (--leios-wire demo): the demo-servable store for the magic-164 prototype's
    // DemoLeiosNotify(18)/DemoLeiosFetch(19). A PRODUCER routes its forged EBs into it
    // (enableDemoWire); a pure FOLLOWER (EB1/#131 — no --leios-produce) still needs one so the
    // dedicated EB fetch below can populate it and EbFoldingBlockSink can fold. Null off the demo
    // wire (the deployed --leios-wire none producer is unaffected).
    final LeiosRelayStore demoLeiosStore =
        cfg.leiosWire() == NodeConfig.LeiosWire.DEMO
            ? (leiosProducer != null ? leiosProducer.enableDemoWire() : new LeiosRelayStore())
            : null;
    if (leiosProducer != null && demoLeiosStore != null) {
      // E33: the forge's own closure persist is queued off the forge thread; drain it before the
      // sidecar closes at shutdown (ServeStage.storeCloseSteps).
      localServices.demoObserverDrain().set(() -> leiosProducer.drainDemoObserver(10_000));
    }
    if (demoLeiosStore != null) {
      relayVotesInWindow(demoLeiosStore, chainDb);
      installLateVoteGate(
          demoLeiosStore,
          leiosParamsForEpoch == null
              ? null
              : com.zw3rk.bean.node.leios.LeiosChainVoteDeadlines.of(
                  chainDb,
                  FollowSinkStage.egressOnsetMillis(bootConfig),
                  slot -> leiosParamsForEpoch.apply(leiosEpochs.epochOf(slot))),
          leiosProducer,
          System.getProperty(LeiosLateVoteGate.PROPERTY),
          System::currentTimeMillis);
      // Count first: the relayed votes an rc-2026w49 receiver would disconnect on, on /metrics.
      com.zw3rk.bean.node.leios.LeiosVoteRelayMetrics.register(demoLeiosStore);
      // LF4 (rc-2026w41): an rc-2026w41 subscriber is offered an EB only while its slot is at least
      // --leios-min-offer-lead above our immutable tip. The durable immutable tip is a cheap
      // lock-free read and never ahead of the live one, so it errs towards offering. A w36
      // subscriber reads neither.
      // rc-2026w49 has no offer lead (LeiosOfferDiscipline.effectiveMinOfferLead): 0 there,
      // whatever --leios-min-offer-lead says, as upstream ignores LeiosMinOfferLead.
      long minOfferLead =
          com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferDiscipline.effectiveMinOfferLead(
              demoWire, cfg.leiosMinOfferLead());
      if (minOfferLead != cfg.leiosMinOfferLead()) {
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 leios offers: no offer lead on "
                + demoWire
                + " (upstream ignores LeiosMinOfferLead); the configured "
                + cfg.leiosMinOfferLead()
                + " slots do not apply");
      }
      demoLeiosStore.setOfferLead(
          () -> chainDb.immutable().tipSlot().orElse(0L), minOfferLead);
      // w44 egress: an EB closure first held (fetched or forged) refills the egress credit by its
      // bytes while its announcement is fresh (LeiosDemoLogic.hs:1112-1132). Inert unscheduled.
      egressClosures(demoLeiosStore, FollowSinkStage.egressOnsetMillis(bootConfig));
    }
    // B3.4b: publish the demo store to the EB-fold source — the dedicated EB fetch (below)
    // deposits
    // the relay's EBs into it, and EbFoldingBlockSink folds them (by slot) at RB adoption.
    demoLeiosStoreRef.set(demoLeiosStore);
    // PLAN-RELAY-leios-carriage.md §A8: hand the relay-egress serve loop (started well before
    // this store existed — see leiosVoteLayerRef above) a VOTES-ONLY view of it, so the producer
    // can serve DemoLeiosNotify(18) on its authenticated --relay backhaul without also exposing
    // the EB-offer seed or any body (votesOnlyLayer's block/txs are always empty). Off the demo
    // wire, or with cardano.bean.leios.relay.serveVotes unset, this reference is simply unused.
    // -Dcardano.bean.leios.relay.serveFull: serve the FULL Leios layer on the authenticated
    // backhaul — votes AND EB offers AND bodies — instead of the votes-only view.
    //
    // Why the votes-only default exists: a fresh subscription seeds up to 2 x MAX_RETAINED_EBS
    // (16 384) EB offers, and that seed was not wanted on this link.
    //
    // Why serving the full layer is worth it: our own relays currently CANNOT serve our EBs to
    // anyone. A peer that learns of our announcement from an RB header and then asks a relay for
    // the closure gets Optional.empty() — and without the closure it cannot vote on that
    // announcement at all. Public peers dialling us already receive the full store
    // (relay.leiosRelay(demoLeiosStore) below); only the swarm is stripped, which is the opposite
    // of what a distribution tier is for. Default OFF so the seed cost is an explicit choice.
    boolean serveFull = Boolean.getBoolean("cardano.bean.leios.relay.serveFull");
    leiosVoteLayerRef.set(
        demoLeiosStore == null
            ? null
            : (serveFull ? demoLeiosStore : demoLeiosStore.votesOnlyLayer()));
    if (demoLeiosStore != null) {
      // Backhaul replay: an own announcement is re-offered on a reconnect only while its RB is
      // still in our chain (not an orphan).
      demoLeiosStore.setReplayRbOnChain(chainDb::contains);
    }
    if (demoLeiosStore != null && serveFull) {
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 leios: serving the FULL layer (votes + EBs + bodies) on the --relay backhaul");
    }
    // magic-164 respin: tap every vote batch deposited into the demo store — votes received off
    // the wire (the dedicated EB-layer follow forwards them via putVotes) AND bean's own cast
    // votes (diffused through the same store) — into the producer's per-announcing-RB tally.
    // Own votes were already offered at cast time; the tally dedups them.
    if (demoLeiosStore != null && leiosProducer != null) {
      demoLeiosStore.setVoteObserver(leiosProducer::onDemoVotes);
    }
    wireEbTxObservers(ebTxStore, voteLedger, demoLeiosStore, leiosProducer);
    startDemoLeiosWire(
        demoLeiosStore,
        leiosProducer,
        voteLedger,
        closureSources,
        closureFetchJournal,
        offerBook,
        target,
        relay,
        listenPort,
        running,
        demoWire,
        maxEbTxBytes);

    if (producerMode) {
      // FORGE-6: the single --target path wires () -> Long.MIN_VALUE tip signals, so every
      // network-sync gate fails open (netFresh=true, following=false). Announce it loudly at
      // startup so a real-network single-target producer is never silently gate-open (deliberate
      // for a sole-producer devnet; a hazard when following one relay — the #68/#137 orphan
      // class).
      ProducerWiring.gateOpenStartupWarning(/* networkTipSignalsWired= */ liveEpochNonce != null)
          .ifPresent(System.err::println);
      ProducerWiring.startBlockProducer(
          new ProducerWiring.ProducerSpec(
              poolKeysDirs,
              producerProtocolMajor,
              network,
              target,
              chainDb,
              ledgerStateTracker,
              // The G3 tip-divergence gate consults the HeaderMonitor; under multi-peer the
              // per-peer
              // validators already enforce-validate every adopted header, so pass null (the gate
              // then
              // skips — see startBlockProducer's mayForge) and feed η via liveEpochNonce instead.
              peers.isEmpty() ? headerMonitor : null,
              snapshotStateBytes,
              shelleyGenesis, // T1.5 (#51): from-genesis consensus seed on a snapshot-less devnet
              praos, // K-FPARAM / C-KESGEN: the one f/window/KES bounds the validators also use
              snapshotQueryState != null ? snapshotQueryState::protocolParametersCbor : null,
              mempool,
              localAdoptionSink,
              enforceValidation,
              // η override source: on the from-genesis path, the real network nonce folded from the
              // local chain (#119) — overrides both the neutral single-peer self-seed and the
              // neutral
              // multi-peer LiveEpochNonce seed; otherwise the multi-peer LiveEpochNonce (null ⇒
              // single-peer + snapshot uses the HeaderMonitor).
              fromGenesisEpochNonce != null ? fromGenesisEpochNonce.followSource() : liveEpochNonce,
              // Network-tip source for the caught-up gate: the best tip peers announce (published
              // on
              // liveEpochNonce). Null bridge (single-peer) ⇒ unknown ⇒ the gate stays open
              // (fail-open).
              liveEpochNonce != null ? liveEpochNonce::networkTipSlot : () -> Long.MIN_VALUE,
              // #68 liveness: wall-clock millis of the last peer announcement; an old stamp ⇒ the
              // follow is blind, so the gate's wall-clock backstop engages. Long.MIN_VALUE on the
              // single-peer path ⇒ "fresh" (backstop disabled — a sole producer must keep forging).
              liveEpochNonce != null
                  ? liveEpochNonce::networkTipObservedAtMillis
                  : () -> Long.MIN_VALUE,
              // #71: precise slot-boundary wakeup (sleep-then-spin) — off by default; cuts the
              // Thread.sleep overshoot out of forge `wake`. Tunable pre-boundary window.
              cfg.forgeSpinToBoundary(),
              cfg.forgeSpinPreBoundaryMillis(),
              latency,
              diffusion,
              // #114: the per-forge network adoption verdict — onForged registers each block we
              // forge;
              // its follow-sink half (composed above) resolves ADOPTED/ORPHANED. Null ⇒ verdict
              // off.
              forgeAdoption,
              forgeAdoptionLedger,
              forgePoisonBench,
              // #101 fork-choice gate: the highest validated cross-peer candidate height (via the
              // follower, populated once the multi-peer follow starts). mayForge skips when bean's
              // tip
              // is behind it. Null-safe ⇒ the single-peer path fails the gate open. #104: adoption
              // is
              // continuous on the follower's selection ticker — NOT triggered from the forge
              // thread.
              () -> {
                MultiPeerFollower f = followerRef.get();
                return f != null ? f.bestCandidateBlockNo() : Long.MIN_VALUE;
              },
              // P1.1 (#143): the VRF-aware fork-gate snapshot — the best validated candidate's tip
              // view
              // + hash, published TOGETHER by the follower (torn-free) so the gate can VRF-tiebreak
              // an
              // equal-height fork. Null on the single-peer path (no follower) ⇒ the gate fails
              // open.
              () -> {
                MultiPeerFollower f = followerRef.get();
                return f != null ? f.bestCandidateView() : null;
              },
              // feat/partition-forge-veto: the follower's partition signal for the leader-only
              // forge
              // veto (behind -Dcardano.bean.forge.partitionVeto). HEALTHY when no follower exists
              // yet
              // or on the single-peer path (no MultiPeerFollower) ⇒ never vetoes there (guardrail
              // 5).
              () -> {
                MultiPeerFollower f = followerRef.get();
                return f != null ? f.partitionState() : MultiPeerFollower.PartitionState.HEALTHY;
              },
              // P1.1 (#143): the equal-height self-abandon policy
              // (NodeConfig#abandonOwnForkAtEqualHeight
              // — the no-relay multi-peer producer, e.g. leios). Only under it does the gate's
              // equal-height VRF tiebreak arm; a relayed producer keeps the strict height-only
              // forge.
              cfg.abandonOwnForkAtEqualHeight(),
              // #171: the single-peer reorg shared with the --target follow (null on multi-peer).
              // The
              // producer only READS it (forgeShouldDeferToNetworkBranch) to skip a forge onto a
              // known-losing private fork — it never reorgs (the follow loop owns all sink
              // mutation).
              singlePeerForkReorg,
              // #137 event-driven forge veto: the shared tip bus + rollout mode + tunables K/W.
              // Stale-tip redesign 2026-11-28: + the K-explicit bit and the probability bound P —
              // the effective lag threshold is derived from f + P unless K was explicitly set.
              tipEvents,
              cfg.forgeVetoMode(),
              cfg.forgeMaxSlotsBehind(),
              cfg.forgeMaxSlotsBehindSet(),
              cfg.forgeVetoStalePBound(),
              cfg.forgeLateSpinMillis(),
              // leios-512 fix #1: the independent ahead-fork veto mode + the follower-sourced,
              // self-forge-excluding delivery-drought signal (stamp + net density). Null / 0.0 when
              // the
              // multi-peer follow isn't up yet ⇒ the veto fails open, exactly like the partition
              // watch.
              cfg.aheadForkVetoMode(),
              followerRef::get, // the follower is the DeliveryDroughtView (null ⇒ fail open)
              () -> {
                MultiPeerFollower f = followerRef.get();
                return f != null ? f.activeSlotsPerSecond() : 0.0;
              },
              cfg.noDeliveryVetoMode(),
              cfg.noDeliveryVetoWindowMillis(),
              relayHealthReady::get,
              leiosProducer, // M9 T2: EB forge on each RB + the on-chain cert source (null ⇒ off)
              // #168 (LX2): --leios-header-mode (auto|v1|v2) + the shared network-format detector.
              // AUTO (default) ⇒ the forge auto-switches 10→12-field once the detector confirms the
              // network moved (byte-identical to today until then); v1/v2 force it.
              cfg.leiosHeaderMode(),
              leiosHeaderDetector,
              // #169 (Lat-1): the shared opportunistic-announce buffer each pool's ForgeLoop
              // publishes
              // its forged block into, so the serve path rolls the header forward at forge-time.
              announceBuffer,
              // #172 (SW-2): the trusted block-push sink each pool's ForgeLoop offers its forged
              // block
              // to, so the authenticated relay-push client diffuses it at forge-time (flag-gated).
              blockPushFeed,
              running::get,
              // WS76 F5: the forging slot's epoch rules; null without a block validator and on a
              // from-genesis boot, where the validator is a MONITOR and must never feed the forge
              // (review of B5: it would re-judge the held mempool and size the body at a default
              // major).
              forgeRulesSource(bootStorage.blockValidator(), bootStorage.fromGenesisMempoolBase()),
              // S4b (fold-l0): the forge's η/σ read the adopted tip (null on a boot with no
              // stateful stack ⇒ the tracker/monitor arms, as today).
              followSinks.liveLedger(),
              // WB-11: the schedule's birth era shapes the forged blocks (empty ⇒ the legacy
              // rule judges the stamped major alone).
              ProducerWiring.birthEraFor(bootConfig.nodeConfig(), shelleyGenesis),
              // The from-genesis boot's live enacted major: the forge era follows a governance
              // hard fork (PV 11 to 12) instead of the frozen genesis major.
              ledgerContext.paramFollower() == null
                  ? null
                  : ledgerContext.paramFollower().enactedProtocolMajor()));
    }
    return new Production(demoLeiosStore, leiosProducer, liveEpochNonce, tipEvents);
  }

  /**
   * WS93: the producer's evidence source over {@code book}, counting a certificate once its block
   * is in the immutable store (k deep). Empty for every committee when {@code book} is {@code
   * null}.
   */
  static LeiosProducerService.SeatEvidenceSource seatEvidenceSource(
      com.zw3rk.bean.node.leios.LeiosSeatEvidenceBook book, ChainDb chainDb) {
    if (book == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios: no certificate verifier, so no network evidence — this node assembles no"
              + " certificate");
      return (epoch, keys) -> Optional.empty();
    }
    return (epoch, keys) ->
        Optional.of(
            book.evidenceFor(
                epoch,
                keys,
                chainDb.immutable().tip().map(ImmutableDb.StoredBlock::slotNo).orElse(-1L)));
  }
}
