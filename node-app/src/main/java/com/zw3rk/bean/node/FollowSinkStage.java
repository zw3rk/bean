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
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import java.util.Optional;

/**
 * Boot stage 9 of {@link FullNodeMain#run}: compose the follow sink — the core state fan-out, the
 * settled-replay sink (checkpoint-verifying in VERIFY mode), the Leios announcement and
 * from-genesis nonce observers, the local-adoption coordinator, the forge adoption ledger, poison
 * bench and adoption tracker — and the single-peer validation window and fork reorg.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class FollowSinkStage {

  private FollowSinkStage() {}

  /**
   * A slot's wall-clock onset in POSIX ms for the egress freshness window: the network's (virtual)
   * system start plus the slot at the Shelley slot length; -1 for every slot when unknown.
   */
  static java.util.function.LongUnaryOperator egressOnsetMillis(
      BootConfigStage.BootConfig bootConfig) {
    Optional<java.time.Instant> start =
        FullNodeMain.networkSystemStart(bootConfig.target().magic(), bootConfig.shelleyGenesis());
    long slotMs =
        bootConfig
            .shelleyGenesis()
            .map(com.zw3rk.bean.node.genesis.ShelleyGenesis::slotLengthMillis)
            .orElse(1_000L);
    if (start.isEmpty()) {
      return slot -> -1L;
    }
    long s0 = start.get().toEpochMilli();
    return slot -> s0 + slot * slotMs;
  }

  /**
   * upstream's {@code praosFreshMaxBytes} ({@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Leios.hs:144-148} at
   * {@code 2416493b}): the block body plus, with Leios, the EB and its closure at their maxima,
   * here from the governed Leios parameters of the slot's epoch. Without Leios, the genesis {@code
   * maxBlockBodySize} (bean does not track a governed change of it here).
   */
  static java.util.function.LongUnaryOperator egressFreshMax(
      BootConfigStage.BootConfig bootConfig, StorageStage.BootStorage bootStorage) {
    if (!bootConfig.cfg().leios()) {
      long rb =
          bootConfig
              .shelleyGenesis()
              .map(g -> g.pparamScalars().getOrDefault("maxBlockBodySize", 90_112L))
              .orElse(90_112L);
      return slot -> rb;
    }
    com.zw3rk.bean.consensus.runtime.EpochSchedule epochs =
        FullNodeMain.followEpochSchedule(
            bootStorage.snapshotStateBytes() == null && bootConfig.shelleyGenesis().isPresent(),
            bootConfig.shelleyGenesis(),
            bootConfig.network());
    java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams> params =
        bootConfig.leiosParamsForEpoch();
    return slot -> {
      com.zw3rk.bean.consensus.leios.LeiosParams p = params.apply(epochs.epochOf(slot));
      return p.sizeRb() + p.sizeEb() + p.sizeEbTx();
    };
  }

  /** The context this stage hands to the stages after it. */
  record FollowSinks(
      BlockSink followSink,
      ForgeAdoptionTracker forgeAdoption,
      ForgeAdoptionLedger forgeAdoptionLedger,
      ForgePoisonBench forgePoisonBench,
      BlockSink localAdoptionSink,
      BlockSink replaySink,
      BlockSink settledReplayCoreSink,
      SinglePeerForkReorg singlePeerForkReorg,
      SinglePeerValidationWindow singlePeerValidationWindow,
      // S4a (fold-l0): the LiveLedger over today's trackers, or null on a boot with no
      // stateful stack (persist-only). S4b+ move the forge and N2C readers onto it.
      // The mempool stays on the tracker (owner decision 2026-11-30).
      com.zw3rk.bean.consensus.ledger.LiveLedger liveLedger) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static FollowSinks compose(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LedgerStage.LedgerContext ledgerContext,
      PeerSelectionStage.PeerSelection peerSelection,
      ValidationStage.ArmedValidation armedValidation,
      FoldSinkStage.FoldSinks foldSinks)
      throws Exception {
    final BlockValidator blockValidator = bootStorage.blockValidator();
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final EbFoldingBlockSink.ClosureResolver ebClosure = foldSinks.ebClosure();
    final BlockSink foldedGovernanceSink = foldSinks.foldedGovernanceSink();
    final BlockSink foldedLedgerStateSink = foldSinks.foldedLedgerStateSink();
    final BlockSink foldedUtxoSink = foldSinks.foldedUtxoSink();
    final FromGenesisEpochNonce fromGenesisEpochNonce = ledgerContext.fromGenesisEpochNonce();
    final GovernanceEnactor govEnactor = ledgerContext.govEnactor();
    final GovernanceTracker governanceTracker = ledgerContext.governanceTracker();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final LedgerCheckpointResume.Mode ledgerCheckpointMode = bootStorage.ledgerCheckpointMode();
    final Optional<LedgerCheckpointResume.Validated> ledgerResume = bootStorage.ledgerResume();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef =
        foldSinks.leiosProducerRef();
    final Mempool mempool = bootStorage.mempool();
    final MultiForkUtxoSink multiForkSink = foldSinks.multiForkSink();
    final String network = bootConfig.network();
    final java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
        parentAnnouncement = foldSinks.parentAnnouncement();
    final List<String> peers = peerSelection.peers();
    final boolean producerMode = bootConfig.producerMode();
    final ProtocolVersionEnactor pvEnactor = ledgerContext.pvEnactor();
    final RatifyMonitor ratifyMonitor = armedValidation.ratifyMonitor();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    // S3 (fold-l0 R3): the volatile-tip publisher, owned by the composite as its last member. It
    // reads the same trackers the composite folds, so it is built only with the full stateful
    // stack (persist-only boots build no publisher); in L0 the record has no readers yet (S4).
    // The ordering probe resolves the coordinator lazily: it is created below, wrapping this
    // composite.
    final AdoptionSinkCoordinator[] orderingRef = new AdoptionSinkCoordinator[1];
    final TipPublisher tipPublisher =
        (snapshotUtxo == null
                || ledgerStateTracker == null
                || governanceTracker == null
                || multiForkSink == null)
            ? null
            : new TipPublisher(
                ledgerStateTracker,
                headerMonitor,
                headerMonitor != null ? headerMonitor::enactedProtocolMajor : () -> -1L,
                () -> orderingRef[0] != null && orderingRef[0].isOrderingHeldByCurrentThread(),
                multiForkSink.appliedPoint().orElse(LedgerPoint.ORIGIN));
    // master: the composed governance/UTxO/ledger-state sink the follow loop feeds.
    BlockSink followSink =
        NodeBootstrap.composeFollowSink(
            snapshotUtxo,
            foldedUtxoSink,
            foldedGovernanceSink,
            pvEnactor,
            govEnactor,
            foldedLedgerStateSink,
            mempool,
            ratifyMonitor,
            ebClosure,
            // MW7: the certification-gated EB mempool drain resolves a CertRB's parent hash to
            // the parent's announcement — (announce slot, EB hash), the same identity
            // EbFoldingBlockSink folds by — so a certified EB's txs are drained at the CertRB,
            // not just racily at the announcing RB. Reuses the parentAnnouncement resolver built
            // above; inert on a non-Leios chain (it short-circuits on a non-Dijkstra header).
            parentAnnouncement,
            // WS44: the UTxO slot records each block's forfeited collateral for σ.
            bootStorage.collateralFees(),
            // Fast-sync plan W0: each sink of the fan-out timed; nothing added when off.
            bootConfig.syncTimers(),
            tipPublisher);
    // WS39: every live application and rollback of the σ+gov pair goes through this composite, so
    // the settled checkpointer's decision log wraps it here, before any replay or follow uses it.
    if (followSink != null) {
      followSink = ledgerContext.settledBracket().apply(followSink);
    }
    // Fast-sync plan W0: one block through the whole core sink, bracket included, and the count
    // that paces the summary lines. The same sink again when the timers are off.
    followSink = bootConfig.syncTimers().timedApply(followSink);
    // Fast-restart (lode/research/consensus/fast-restart-rca.md): capture the CORE state sink —
    // the composed UTxO/governance/σ fan-out BEFORE the observer wrappers below (forge-adoption,
    // Leios announcement) are layered on. The boot-time SettledSinkReplay folds the local settled
    // chain through THIS sink (not the wrapped one), so replaying historical blocks advances the
    // UTxO + σ without emitting spurious forge-adoption verdicts / announcement voting contexts.
    final BlockSink settledReplayCoreSink = followSink;
    // #157 WP-F: in VERIFY mode wrap the core replay sink so the FRESH boot fold cross-checks the
    // live σ + governance against the validated checkpoint at its settled point, byte-for-byte,
    // and
    // logs any divergence — without touching the fold or leadership (a latent resume bug can
    // never
    // reach forging). Identity when not verifying. TRUST mode resumes the state instead (no fresh
    // fold to compare); the offline LedgerCheckpointParityTest is TRUST's byte-exact gate.
    final BlockSink replaySink =
        (ledgerCheckpointMode == LedgerCheckpointResume.Mode.VERIFY
                && ledgerResume.isPresent()
                && settledReplayCoreSink != null
                && ledgerStateTracker != null
                && governanceTracker != null)
            ? new CheckpointVerifyingBlockSink(
                settledReplayCoreSink, ledgerResume.get(), ledgerStateTracker, governanceTracker)
            : settledReplayCoreSink;
    // magic-164 respin: observe every adopted Dijkstra RB whose 12-field header carries a
    // leios_announcement and register its announcing-RB voting context with the producer
    // (onRbAnnouncement) — announcements ride ChainSync headers on the respun net, so adoption
    // is where "RB X announced EB Y" is learned. Lazy producer ref (built below); inert on a
    // non-producing follower or off the Leios wire.
    if (cfg.leiosWire() != NodeConfig.LeiosWire.NONE && followSink != null) {
      followSink = new LeiosAnnouncementBlockSink(followSink, leiosProducerRef::get);
    }
    // #119: fan the followed blocks into the from-genesis nonce engine too, so its epoch nonce η
    // stays current with the chain (a passive observer — empty appliedPoint, so it never
    // constrains the follow's resume point; idempotent on re-delivery). Both follow topologies
    // (single- and multi-peer) feed followSink, so the producer's η tracks the adopted chain.
    if (fromGenesisEpochNonce != null && followSink != null) {
      followSink = new CompositeBlockSink(List.of(followSink, fromGenesisEpochNonce));
    }
    // w44 egress: every adopted block, followed or self-forged (the local-adoption coordinator
    // below wraps this), refills the egress credit by its size and its announced EB's, once and
    // while fresh. Identity unless a scheduled egress policy is installed.
    followSink =
        com.zw3rk.bean.node.egress.EgressFreshBlockSink.wrapIfScheduled(
            followSink,
            egressOnsetMillis(bootConfig),
            egressFreshMax(bootConfig, bootStorage),
            chainDb.tip().map(b -> b.slotNo()).orElse(-1L));
    // M-04: self-forges enter the same stateful adoption fan-out as followed blocks. Capture it
    // before the network-only forge-adoption observer below: a local apply must advance ledger
    // state/readiness, but must not pretend the network has observed our forge.
    final AdoptionSinkCoordinator localAdoptionSink =
        followSink == null ? null : new AdoptionSinkCoordinator(followSink);
    orderingRef[0] = localAdoptionSink;
    followSink = localAdoptionSink;
    // S4a (fold-l0 §4): the LiveLedger over today's trackers. Built only with the full
    // stateful stack (the publisher's condition, plus the ordering lock the adapter's R2
    // capture needs): persist-only boots keep the tracker wiring. The tracker stays
    // authoritative — every LiveLedger read answers from the same tracker state, through the
    // same component monitors — and tip()/atTip() take no ordering lock (M1). The mempool
    // keeps its tracker wiring (owner decision 2026-11-30: in-composite atTip() names N-1
    // while the tracker sits at N); the forge, N2C/relay and Leios polls move onto this in
    // S4b+.
    final com.zw3rk.bean.consensus.ledger.LiveLedger liveLedger =
        (tipPublisher == null || localAdoptionSink == null)
            ? null
            : new TrackerLiveLedger(
                ledgerStateTracker,
                governanceTracker,
                headerMonitor,
                multiForkSink,
                localAdoptionSink,
                tipPublisher::tip);
    if (liveLedger != null) {
      ledgerContext.liveLedger().set(liveLedger);
    }
    // FAD-09: the per-led-slot KPI ledger joins local led-slot outcomes with the later adoption
    // verdicts into forge-adoption-ledger-<network>.csv. Producer-only; relays/followers forge no
    // denominator rows.
    final ForgeAdoptionLedger forgeAdoptionLedger =
        producerMode ? new ForgeAdoptionLedger(network) : null;
    // #114/#151: the per-forge network ADOPTION verdict (📥 [adoption] … ADOPTED/ORPHANED). The
    // verdict is read off bean's OWN local-canonical chain: because bean follows the network and
    // rolls back off orphaned blocks, once the followed frontier settles past a forge's slot
    // chainDb.atNumber(N) is authoritative — it carries our hash iff the network kept our block,
    // a different hash iff it replaced it. (The prior "follow it back by hash" design was
    // inverted:
    // ChainSync never re-delivers a block we already hold, so every canonical self-forge timed
    // out
    // to ORPHANED — preprod 0% while ~80% on-chain; task #149 RCA.) The follow feed advances the
    // observed network frontier via the composite sink + NodeFollower.onFollowed; the local
    // oracle
    // is trusted only while bean's follow tracks the network (the tip-slot supplier feeds the
    // liveness guard) so a wedged fork can't masquerade as adopted. Producer-only — a pure
    // follower
    // forges nothing. Feeds watch-forge-adoption-<network>.sh and the FAD-09 adoption ledger.
    // 2026-08-28 orphan-run containment (defects A+B of the RCA): the poison bench consumes the
    // tracker's verdict stream, joins it with each forge's body manifest, and (a) ALWAYS raises
    // the [forge-poison] alarm on a run of consecutive non-empty orphans — a producer must never
    // again fail silently for 8.5 h — and (b) under -Dcardano.bean.forge.poisonBench=true also
    // benches the riders of refusal-shaped orphans out of future bodies (opt-in; see
    // ProducerWiring.POISON_BENCH). The winner-slot oracle is the same local-canonical chain the
    // tracker reads its verdicts from.
    final ForgePoisonBench forgePoisonBench =
        producerMode
            ? new ForgePoisonBench(
                n ->
                    chainDb
                        .atNumber(n)
                        .map(sb -> java.util.OptionalLong.of(sb.slotNo()))
                        .orElse(java.util.OptionalLong.empty()),
                System.out::println)
            : null;
    final ForgeAdoptionTracker forgeAdoption =
        producerMode
            ? new ForgeAdoptionTracker(
                ForgeAdoptionTracker.DEFAULT_GRACE_SLOTS,
                System.out::println,
                verdict -> {
                  // FAD-09 ledger first (the pre-bench behaviour), then the poison bench.
                  if (forgeAdoptionLedger != null) {
                    forgeAdoptionLedger.onAdoptionVerdict(verdict);
                  }
                  forgePoisonBench.onVerdict(verdict);
                },
                n -> chainDb.atNumber(n).map(ImmutableDb.StoredBlock::hash),
                () -> chainDb.tip().map(ImmutableDb.StoredBlock::slotNo).orElse(Long.MIN_VALUE))
            : null;
    if (forgeAdoption != null && followSink != null) {
      followSink = new CompositeBlockSink(List.of(followSink, forgeAdoption));
    }

    // #171 adopt-best-before-forge (LIVE-SAFE): on the single-peer (--target) PRODUCER path,
    // share
    // ONE SinglePeerForkReorg between the follow loop and the producer. The follow loop
    // accumulates
    // the network's competing branch (forked below our tip because we forged our own fork and
    // lost
    // the height race) and, with the equal-height ABANDON policy on, reorgs onto it the instant
    // the
    // network matches our height — dropping our un-diffusable private fork. The producer only
    // READS
    // the engine's lock-free forgeShouldDeferToNetworkBranch snapshot to skip a forge that would
    // land on that known-losing fork. ALL reorg / sink mutation stays on the follow thread — the
    // producer never enters the sink apply path (the reverted first #171 reorged from the forge
    // thread and wedged the live node). Built over the FINALISED followSink so its reorg re-folds
    // exactly the sink the follow feeds. Null on the multi-peer path (peers present — it has its
    // own selectAndMaybeSwitch) and for a pure follower ⇒ preview/preprod (--peers) + relays are
    // entirely untouched.
    // P10: on a node that folds certified Endorser Block closures the window judges a branch with
    // them (BranchClosures.of is null everywhere else).
    final SinglePeerValidationWindow singlePeerValidationWindow =
        new SinglePeerValidationWindow(
            headerMonitor,
            multiForkSink,
            blockValidator,
            ledgerStateTracker,
            governanceTracker,
            BranchClosures.of(foldSinks));
    // M-2: when a --peras boot session is armed, the single-peer fork choice must weigh
    // Peras-boosted branches too (bootSession.certStore()::weightSnapshot), never only blockNo.
    var perasBootSession = PerasDiffusionWiring.bootSession();
    final SinglePeerForkReorg singlePeerForkReorg =
        (peers.isEmpty() && producerMode)
            ? (perasBootSession != null
                ? new SinglePeerForkReorg(
                    chainDb,
                    followSink,
                    /* abandonOwnForkAtEqualHeight= */ true,
                    singlePeerValidationWindow,
                    perasBootSession.certStore()::weightSnapshot)
                : new SinglePeerForkReorg(
                    chainDb,
                    followSink,
                    /* abandonOwnForkAtEqualHeight= */ true,
                    singlePeerValidationWindow))
            : null;
    // S3 (fold-l0 B2): every replay driver — the boot settled replay, the multi-peer catch-up,
    // the deep re-anchor re-derive — runs through these two sinks. Each call takes the same
    // adoption ordering lock the follow holds (per call, reentrant), so the replay's per-block
    // publishes satisfy the tip publisher's debug ordering check. The guard wraps the sinks
    // instead of routing replay through the coordinator itself, which sits outside the observer
    // layers (Leios announcements, the nonce engine, egress credits) the replay must bypass —
    // while the follow path keeps using the coordinator directly, unchanged. A null coordinator
    // means null sinks (persist-only boots build no stateful stack), and nulls pass through
    // untouched.
    final BlockSink guardedReplaySink =
        localAdoptionSink == null ? replaySink : localAdoptionSink.guardReplaySink(replaySink);
    final BlockSink guardedSettledReplayCoreSink =
        localAdoptionSink == null
            ? settledReplayCoreSink
            : localAdoptionSink.guardReplaySink(settledReplayCoreSink);
    return new FollowSinks(
        followSink,
        forgeAdoption,
        forgeAdoptionLedger,
        forgePoisonBench,
        localAdoptionSink,
        guardedReplaySink,
        guardedSettledReplayCoreSink,
        singlePeerForkReorg,
        singlePeerValidationWindow,
        liveLedger);
  }
}
