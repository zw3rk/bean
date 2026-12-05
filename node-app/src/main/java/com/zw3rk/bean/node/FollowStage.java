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

import static com.zw3rk.bean.node.FullNodeMain.followEpochSchedule;
import static com.zw3rk.bean.node.FullNodeMain.shouldOpenCipLeios;
import static com.zw3rk.bean.node.LeiosBootWiring.maxEbTxBytesAt;
import static com.zw3rk.bean.node.LeiosBootWiring.wireOf;
import static com.zw3rk.bean.node.MultiPeerFollowBoot.followMultiPeer;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 12 of {@link FullNodeMain#run}: the blocking follow. With peers, the optional settled
 * catch-up stage, the deep re-anchor guard and the multi-peer follower; with a single target, the
 * single-peer settled catch-up stage and {@link NodeFollower#follow}. Returns only at shutdown.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class FollowStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private FollowStage() {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static void follow(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      LedgerStage.LedgerContext ledgerContext,
      PeerSelectionStage.PeerSelection peerSelection,
      FoldSinkStage.FoldSinks foldSinks,
      FollowSinkStage.FollowSinks followSinks,
      ProductionStage.Production production)
      throws Exception {
    final PendingHeaderBuffer announceBuffer = bootStorage.announceBuffer();
    final LedgerPoint basePoint = bootStorage.basePoint();
    final java.util.function.Supplier<java.util.Set<String>> bigLedgerView =
        peerSelection.bigLedgerView();
    final BlockValidator blockValidator = bootStorage.blockValidator();
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final ChainNodeQueryState chainQueryState = localServices.chainQueryState();
    final List<String> configuredRoots = bootConfig.configuredRoots();
    final ConsumerRegistry consumers = bootStorage.consumers();
    final Path dbDir = bootConfig.dbDir();
    final LeiosRelayStore demoLeiosStore = production.demoLeiosStore();
    final DiffusionTracker diffusion = bootStorage.diffusion();
    final java.util.function.Supplier<List<String>> dynamicPeersFinal =
        peerSelection.dynamicPeersFinal();
    final BlockSink followSink = followSinks.followSink();
    final java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef =
        peerSelection.followerRef();
    final ForgeAdoptionTracker forgeAdoption = followSinks.forgeAdoption();
    final FromGenesisEpochNonce fromGenesisEpochNonce = ledgerContext.fromGenesisEpochNonce();
    final GovernanceTracker governanceTracker = ledgerContext.governanceTracker();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final int hotTarget = bootConfig.hotTarget();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector =
        peerSelection.leiosHeaderDetector();
    final LeiosProducerService leiosProducer = production.leiosProducer();
    final java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef =
        foldSinks.leiosProducerRef();
    final LiveEpochNonce liveEpochNonce = production.liveEpochNonce();
    final Mempool mempool = bootStorage.mempool();
    final MultiForkUtxoSink multiForkSink = foldSinks.multiForkSink();
    final String network = bootConfig.network();
    final java.util.concurrent.atomic.AtomicReference<CandidateRegistry> peerCandidates =
        bootStorage.peerCandidates();
    final NodeConfig.PeerGovernorMode peerGovernorMode = bootConfig.peerGovernorMode();
    final List<String> peers = peerSelection.peers();
    final PraosParams praos = bootConfig.praos();
    final AtomicBoolean running = localServices.running();
    final BlockSink settledReplayCoreSink = followSinks.settledReplayCoreSink();
    final com.zw3rk.bean.network.protocols.keepalive.RttTracker sharedRtt =
        bootStorage.sharedRtt();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final SinglePeerForkReorg singlePeerForkReorg = followSinks.singlePeerForkReorg();
    final SinglePeerValidationWindow singlePeerValidationWindow =
        followSinks.singlePeerValidationWindow();
    final Point snapshotPoint = bootStorage.snapshotPoint();
    final SnapshotNodeQueryState snapshotQueryState = localServices.snapshotQueryState();
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final NetworkTarget target = bootConfig.target();
    final TipEvents tipEvents = production.tipEvents();
    final boolean warmPool = bootConfig.warmPool();
    // The follow loop blocks the main thread until shutdown; the N2C server + tx-diffusion run on
    // virtual threads. The shared mempool links a client submit to N2N diffusion. With a snapshot
    // we catch up from its chain point rather than re-syncing the whole chain from genesis.
    //
    // The settled catch-up stage (-Dcardano.bean.sync.fastCatchUp, default off; workstream W4 of
    // lode/plan/2026-10-07-fast-sync-node-default.md): the turbo fetch engine delivers the settled
    // residue, and the follower's own checks and composed core sink apply it. BEAN_TURBO_RESIDUE is
    // a deprecated alias that changes nothing. The Deps are built only when the switch is on.
    // L-A1: the exact-ancestor reconstruction the follower's gate judges below-tip branches with
    // (null without the off-heap UTxO sink or a validator). One object for the stage and the
    // follow. P10: on a node that folds certified Endorser Block closures it judges a branch with
    // them (BranchClosures.of is null everywhere else).
    final AnchoredBranchLedger branchAncestorLedger =
        multiForkSink != null && blockValidator != null
            ? new AnchoredBranchLedger(
                    multiForkSink, blockValidator, ledgerStateTracker, governanceTracker)
                .withClosures(BranchClosures.of(foldSinks))
                .withBoundaryCut() // ZD8: the gate does not judge past an epoch boundary
            : null;
    // mithril-boot-stall: the 30 s 📶 sync line and the one-shot no-adoption alarm, on every node
    // kind (multi-peer, single-peer, peerless), before the blocking follow starts.
    SyncStatusReporter.start(
        syncStatusSampler(
            chainDb,
            snapshotPoint,
            slotClock(network, shelleyGenesis),
            !peers.isEmpty() ? followerRef : null,
            localServices.ledgerGateRef()),
        running::get);
    // RT2: history retention must keep the seed the multi-peer follower folds new peers from; the
    // single-peer and peerless paths fold no seed, so they do not limit the pruner.
    localServices
        .followSeedFloor()
        .set(!peers.isEmpty() ? followSeedFloor(followerRef) : () -> Long.MAX_VALUE);
    // H1: the shutdown seals the multi-peer follower's settled nonce checkpointer.
    if (!peers.isEmpty()) {
      localServices
          .nonceCheckpointSeal()
          .set(
              ceiling -> {
                MultiPeerFollower follower = followerRef.get();
                return follower == null
                    ? java.util.Optional.empty()
                    : follower.sealNonceCheckpoint(ceiling);
              });
    }
    if (!peers.isEmpty()) {
      // FS-W4b: the seed of the settled nonce checkpointer is taken HERE, before the stage can
      // write its handoff checkpoint at the chain tip, which is k blocks above the settled tip. A
      // settled checkpointer seeded from that file would stand still for k blocks, and with it the
      // settled ledger checkpoint and the pulser sidecar (MultiPeerFollowBoot#settledSeed). The
      // per-peer validators still take their seed after the stage, inside followMultiPeer, so they
      // start at the handoff block from the nonce state the stage verified.
      final MultiPeerFollowBoot.SnapshotSeed settledNonceSeed =
          snapshotStateBytes != null
              ? MultiPeerFollowBoot.settledSeed(
                  snapshotStateBytes,
                  snapshotPoint,
                  chainDb,
                  dbDir,
                  FullNodeMain.followEpochSchedule(false, shelleyGenesis, network))
              : null;
      com.zw3rk.bean.node.sync.SettledCatchUpBoot.maybeRunMultiPeer(
          () ->
              SettledCatchUpWiring.multiPeer(
                  peers,
                  target,
                  network,
                  snapshotStateBytes,
                  snapshotPoint,
                  praos, // K-KPARAM / KGP-RESIDUE: the genesis k and ⌈4k/f⌉
                  chainDb,
                  dbDir, // FX4: the praos-nonce checkpoint honors --db-dir (the path
                  // followMultiPeer
                  // reads)
                  settledReplayCoreSink,
                  blockValidator,
                  branchAncestorLedger,
                  bootConfig.producerMode(),
                  running::get,
                  liveEpochNonce, // R1: the forge gate's network-tip seam
                  ledgerStateTracker,
                  snapshotQueryState,
                  shelleyGenesis,
                  bootConfig.vrfKeyBinding(),
                  bootConfig.syncTimers(),
                  bootConfig.leiosParamsForEpoch()));
      // RCA option 3 (lode/research/storage/utxo-reorg-view-corruption.md): the deep-re-anchor
      // UTxO self-heal, active ONLY on the off-heap LSM path (the sole live path whose settled
      // runs can hold orphaned folded state a rollback cannot value-undo). When a trusted deep
      // re-anchor rolls back below the settled overlay's flushed frontier, the guard re-derives
      // the
      // live UTxO from the (canonical) local ChainDb — reusing the same reset + SettledSinkReplay
      // primitives the fast-restart boot uses (see DeepReanchorRederive). Null (no self-heal) on
      // a
      // persist-only / non-LSM follow, where the corruption class cannot arise.
      ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard =
          (snapshotUtxo instanceof SnapshotUtxoLsm lsmForHeal && multiForkSink != null)
              ? deepReanchorGuard(
                  lsmForHeal,
                  multiForkSink,
                  foldSinks.foldedUtxoSink(),
                  settledReplayCoreSink,
                  chainDb,
                  basePoint != null ? basePoint : LedgerPoint.GENESIS,
                  followSinks.localAdoptionSink())
              : null;
      // A keyless relay on a snapshot-less net arrives with a null ledger seed (LedgerStage only
      // armed the from-genesis nonce engine for producers) and followMultiPeer refused it below.
      // The engine's inputs are genesis-only — η₀ from the shelley-genesis bytes plus the genesis
      // epoch schedule/k/f, no keys or pools — so a relay builds the identical seed and its
      // validators accept exactly the chain a producer forges on.
      final FromGenesisEpochNonce followGenesisSeed =
          followGenesisSeed(
              fromGenesisEpochNonce,
              snapshotStateBytes,
              shelleyGenesis,
              bootConfig.shelleyGenesisFile(),
              chainDb,
              !peers.isEmpty());
      followMultiPeer(
          peers,
          target,
          network,
          chainDb,
          dbDir, // FX4: the praos-nonce checkpoint honors --db-dir (was hardcoded db/<network>)
          followSink,
          deepReanchorGuard, // RCA option 3: deep-re-anchor UTxO self-heal (null off the LSM
          // path)
          ledgerStateTracker, // G1b: the live per-epoch σ source for the per-peer validators
          snapshotStateBytes,
          snapshotPoint,
          settledNonceSeed, // FS-W4b: the settled nonce checkpointer folds on from this seed
          mempool, // Stage 1: diffuse our chain + mempool over every peer connection
          liveEpochNonce, // multi-peer producer η feed (null when not producing)
          tipEvents, // #137: the follow publishes adoptions here for the producer's late-spin
          running::get,
          dynamicPeersFinal, // --ledger-peers: re-sample the follow set live (#100 blend
          // included)
          followerRef, // #76: holder the sticky wrapper reads servedAtMillis through
          diffusion,
          consumers, // #48: track each peer consuming our chain (keyed by connection id)
          sharedRtt, // #170: the shared RttTracker the DiffusionTracker reads for per-pull RTT
          peerGovernorMode, // peer-governor rollout: OFF (default) / SHADOW (compute + log only)
          configuredRoots, // the --peers roots the SHADOW governor treats as local roots
          bigLedgerView, // #59: the big-ledger backbone the FLAG/ENFORCE trim must never shed
          warmPool, // #64: the warm/hot split (--warm-pool); OFF ⇒ every connected peer consumes
          hotTarget, // #64: the hot ceiling (the configured ledger-peer count)
          cfg.followPipelineDepth(), // adoption-latency.md: pipelined-ChainSync window depth
          cfg.peerRank(), // adoption-latency.md Part B: tip-delivery ranking (default ADOPTION)
          // #171: a PRODUCER with NO diffusion relay is a NAT'd edge producer whose own forge
          // cannot reach the network, so at equal height it must abandon its private fork for the
          // network's branch (the leios/magic-164 case). A relayed producer (preview/preprod)
          // diffuses via --relay and keeps the strict VRF tiebreak; a pure follower never forges.
          // Lever 2 (--abandon-equal-height-fork) forces abandon ON even with an owned relay for
          // the leios/magic-164 net that orphans bean's forge regardless — see
          // NodeConfig#abandonOwnForkAtEqualHeight.
          cfg.abandonOwnForkAtEqualHeight(),
          // E53: our own relays (--relay, --relay-health, our pools' registered relays) echo our
          // chain and must never read as "the network holds our blocks" in the drought evidence.
          OwnRelayPeers.supplier(
              java.util.stream.Stream.concat(cfg.relays().stream(), cfg.relayHealth().stream())
                  .toList(),
              bootConfig.producerMode()
                  ? NodeBootstrap.ownPoolIds(cfg.poolKeysDirs(), network)
                  : java.util.Set.of(),
              ledgerStateTracker == null ? null : ledgerStateTracker::relaysOf),
          // From-genesis multi-peer seed: on a snapshot-less net (magic-164/leios) the per-peer
          // validators seed from the #119 nonce fold + #117 live distribution — the ledger's own
          // on the producer path, or the keyless-relay seed resolved above (the identical
          // genesis-derived engine). On the snapshot path both are ignored.
          followGenesisSeed,
          shelleyGenesis,
          praos, // K-FPARAM / C-KESGEN: the per-peer validators' f, window and KES bounds
          // #168 (LX2): observe canonical adopts for the auto-detect forge switch (multi-peer).
          leiosHeaderDetector,
          leiosProducerRef::get,
          // #169 (Lat-1): the shared opportunistic-announce buffer for the outbound-duplex serve.
          announceBuffer,
          // P0: the shared per-ChainDb tentative-header pipelining (null ⇒ post-commit serve).
          bootStorage.tentativePipelining(),
          // Bind the real settled op-cert counters into whichever N2C query state is live
          // (exactly
          // one is non-null — see N2cWiring.QueryDispatch).
          snapshotQueryState,
          chainQueryState,
          // A1: the configured ledger validator, so the multi-peer branch commit gets the same
          // ledger stage the single-peer follow has always had.
          blockValidator,
          // L-A1: the SAME exact-ancestor reconstruction the single-peer window uses, so the gate
          // judges a fork below the tip (and the bootstrap branch) instead of reporting it
          // unjudgeable. Null without the off-heap UTxO sink or a validator: those branches then
          // stay STATE_UNAVAILABLE, exactly as before.
          branchAncestorLedger,
          // WS57 L2d: publish the gate for /metrics.
          localServices.ledgerGateRef(),
          bootConfig.vrfKeyBinding(),
          bootConfig.syncTimers(),
          bootConfig.leiosParamsForEpoch(),
          // Seal ceiling: η is never folded past the block the shutdown can persist the UTxO at.
          () -> {
            MultiForkUtxoSink sink = localServices.multiForkSinkRef().get();
            return sink == null ? Long.MAX_VALUE : sink.nonceFoldCeilingSlot();
          });
      MultiPeerFollower started = followerRef.get();
      if (started != null) {
        peerCandidates.set(started.registry());
      }
    } else if (target.isPeerless()) {
      // Peerless (magic-only, no upstream): no dial. The retired fallback targeted the local
      // listen endpoint and self-dialled; here nothing is dialled at all. The node keeps serving
      // its local chain (and forging when producing); park the main thread until shutdown.
      LOG.log(
          System.Logger.Level.INFO,
          "🫘 peerless: no upstream for magic "
              + target.magic()
              + " on "
              + network
              + " — serving the local chain, dialling nothing");
      // A stray interrupt must not end the park while the node runs (main would return, leaving a
      // node that serves but is no longer supervised by its follow): absorb it, as the follows do.
      while (running.get()) {
        try {
          Thread.sleep(1_000);
        } catch (InterruptedException interrupted) {
          if (!StrayInterrupt.absorb("peerless park", running.get())) {
            break;
          }
        }
      }
    } else {
      // Single-peer (--target): the stage does not run here (one WARNING when the switch is on).
      com.zw3rk.bean.node.sync.SettledCatchUpBoot.maybeRunSinglePeer();
      WireGeneration demoWire = wireOf(LeiosPrototype.active());
      LocliBlockFetchTrace.installFromBoot(target.magic(), shelleyGenesis);
      NodeFollower.follow(
          FollowParams.builder(
                  target.host(), target.port(), target.magic(), chainDb, running::get, 5_000)
              .withMempool(mempool)
              .withFallbackStart(snapshotPoint)
              .withLedger(followSink)
              // CONS-2: the phase-1 block monitor (logs divergences; does not block adoption).
              .withBlockValidator(blockValidator)
              // CONS-1: the Praos header monitor (logs header-validation divergences; never
              // rejects).
              .withHeaderMonitor(headerMonitor)
              // M9 T2: when Leios production is on, consume peers' EBs + votes (the sink feeds
              // our
              // voting loop + aggregator) and serve OUR EBs/votes to the peer over the same mux
              // (the producer store backs the Leios responder bundle). Both null ⇒ no Leios here.
              .withLeiosSink(
                  shouldOpenCipLeios(cfg.leiosWire(), leiosProducer != null)
                      ? leiosProducer.sink()
                      : null)
              .withLeiosStore(
                  shouldOpenCipLeios(cfg.leiosWire(), leiosProducer != null)
                      ? leiosProducer.store()
                      : null)
              // #116 demo wire (mux 18/19): threaded through, but #165 keeps this OUTBOUND
              // chain-sync bearer from opening it — the live relay resets a chain-syncing
              // connection that also runs LeiosNotify (NodeFollower.followBearerOpensDemoLeios).
              // The demo EB layer rides its own dedicated connection (leios-eb-fetch /
              // LeiosEbFollower.follow, started above) + the inbound --listen serve
              // (relay.leiosRelay), never this link.
              .withDemoLeiosStore(demoLeiosStore)
              .withDemoWire(demoWire)
              .withMaxEbTxBytesAt(
                  maxEbTxBytesAt(
                      demoWire,
                      bootConfig.leiosParamsForEpoch(),
                      followEpochSchedule(
                          bootStorage.snapshotStateBytes() == null
                              && bootConfig.shelleyGenesis().isPresent(),
                          bootConfig.shelleyGenesis(),
                          bootConfig.network())))
              // #114: observe EVERY followed (fetched) network block — even ones that don't link
              // to our tip because we forged onto our own fork — so the per-forge adoption
              // verdict
              // can see the network racing past our orphaned blocks. Null off the producer path.
              .withForgeAdoption(forgeAdoption)
              // #171: the reorg engine shared with the producer. This loop accumulates the
              // network
              // branch + reorgs onto it (all sink mutation here); the producer only reads its
              // defer snapshot. Null (loop uses its own strict-Praos instance) for a pure
              // follower.
              .withSharedForkReorg(singlePeerForkReorg)
              .withForkValidationWindow(singlePeerValidationWindow)
              // #168 (LX2): observe each canonical adopt's Dijkstra Leios header format for the
              // auto-detect forge switch (single-peer --target path — the live magic-164 follow).
              .withLeiosHeaderDetector(leiosHeaderDetector)
              // WS97: start the closure prefetch at ChainSync header-receipt time (the earliest
              // safe point), not only when the announcing RB is later applied — the SAME pool
              // FoldSinkStage already wired onto the fold sinks (schedule() is dedup'd per EB
              // hash, so calling it twice for one announcement is harmless).
              .withClosurePrefetcher(foldSinks.closurePrefetchPool())
              // CLEAN-3: a corrupt-block dump must honour --db-dir, not always land in a
              // cwd-relative db/ that may not exist.
              .withDumpDir(dbDir)
              // WS64 item 4: publish the follow's RejectedBlockForensics for ServeStage's /metrics
              // supplier.
              .withForensicsRef(localServices.forensicsRef())
              .build());
    }
  }

  /**
   * The begin-of-slot wall-clock time of a slot, as the header monitor's clock reads it (the loaded
   * genesis for a respun or unnamed net, else the named table), or null when neither is known.
   */
  static java.util.function.LongUnaryOperator slotClock(
      String network, Optional<ShelleyGenesis> shelleyGenesis) {
    try {
      com.zw3rk.bean.ledger.conway.SlotTime clock =
          shelleyGenesis.isPresent() && FullNodeMain.genesisClockOverridesNamedTable(network)
              ? FullNodeMain.slotTimeFromGenesis(shelleyGenesis.get())
              : com.zw3rk.bean.ledger.conway.SlotTime.forNetwork(network);
      return clock::posixMillis;
    } catch (RuntimeException unknownNetwork) {
      return null;
    }
  }

  /**
   * One {@link SyncStatus.Sample} from the live store, the follower (multi-peer, else the
   * single-peer shape) and the branch ledger gate. On an empty store the position is the snapshot
   * point.
   */
  static java.util.function.Supplier<SyncStatus.Sample> syncStatusSampler(
      ChainDb chainDb,
      Point snapshotPoint,
      java.util.function.LongUnaryOperator slotClock,
      java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef,
      java.util.concurrent.atomic.AtomicReference<MultiPeerBranchLedgerGate> gateRef) {
    return () -> {
      var tip = chainDb.tip();
      java.util.OptionalLong tipBlockNo =
          tip.isPresent()
              ? java.util.OptionalLong.of(tip.get().blockNo())
              : java.util.OptionalLong.empty();
      java.util.OptionalLong position =
          tip.isPresent()
              ? java.util.OptionalLong.of(tip.get().slotNo())
              : snapshotPoint != null && !snapshotPoint.isOrigin()
                  ? java.util.OptionalLong.of(snapshotPoint.slotNo())
                  : java.util.OptionalLong.empty();
      java.util.OptionalLong positionMillis =
          slotClock != null && position.isPresent()
              ? java.util.OptionalLong.of(slotClock.applyAsLong(position.getAsLong()))
              : java.util.OptionalLong.empty();
      SyncStatus.Peers peers = SyncStatus.Peers.SINGLE_PEER;
      java.util.OptionalLong best = java.util.OptionalLong.empty();
      if (followerRef != null) {
        MultiPeerFollower follower = followerRef.get();
        if (follower == null) {
          peers = new SyncStatus.Peers(0, 0, 0);
        } else {
          var tips = follower.registry().candidateTips();
          best =
              tips.values().stream().mapToLong(com.zw3rk.bean.consensus.SelectView::blockNo).max();
          peers =
              new SyncStatus.Peers(
                  follower.connectedPeerCount(), tips.size(), follower.registry().bannedCount());
        }
      }
      MultiPeerBranchLedgerGate gate = gateRef == null ? null : gateRef.get();
      SyncStatus.Counters counters =
          new SyncStatus.Counters(
              MultiPeerFollower.hashOnlyAnchorRefusals(),
              gate == null ? 0 : gate.unavailableBranches(),
              gate == null ? 0 : gate.divergentBranches() + gate.phase2DivergentBranches());
      return new SyncStatus.Sample(
          System.currentTimeMillis(), tipBlockNo, position, positionMillis, best, peers, counters);
    };
  }

  /**
   * The from-genesis nonce seed the multi-peer follow validates with. The producer path passes
   * through unchanged (the ledger built the engine); a keyless {@code --peers} node on a
   * snapshot-less net — null ledger seed, genesis loaded — builds the same engine through {@link
   * BootServices#buildFromGenesisEpochNonce}, whose inputs are genesis-only (η₀ from the
   * shelley-genesis bytes, the genesis epoch schedule/k/f; no keys or pools), so the relay's
   * validators accept exactly the chain a producer forges on. Null everywhere else, so the
   * snapshot, single-peer/peerless and seedless shapes are untouched (the seedless one still
   * refuses inside {@code followMultiPeer}).
   */
  static FromGenesisEpochNonce followGenesisSeed(
      FromGenesisEpochNonce ledgerSeed,
      byte[] snapshotStateBytes,
      Optional<ShelleyGenesis> shelleyGenesis,
      Path shelleyGenesisFile,
      ChainDb chainDb,
      boolean hasPeers)
      throws IOException {
    if (ledgerSeed != null) {
      return ledgerSeed;
    }
    // The builder's first gate is named producerMode (LedgerStage only armed it for producers);
    // here it arms the identical genesis-derived seed for any peered snapshot-less genesis boot.
    return BootServices.buildFromGenesisEpochNonce(
        hasPeers, snapshotStateBytes, shelleyGenesis, shelleyGenesisFile, chainDb);
  }

  /**
   * The deep-re-anchor UTxO self-heal guard. The re-derive resets the UTxO through {@code
   * foldedUtxoSink}, the Leios-aware wrapper around the multi-fork sink, so its endorsement-block
   * reuse set unwinds with the reset; resetting the raw sink would leave marks that make the replay
   * drop closure transactions. Without the wrapper (no Leios folding) the raw sink is used.
   */
  static ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard(
      com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm lsm,
      BlockSink multiForkSink,
      BlockSink foldedUtxoSink,
      BlockSink coreSink,
      com.zw3rk.bean.storage.ChainDb chainDb,
      com.zw3rk.bean.ledger.conway.LedgerPoint base) {
    return deepReanchorGuard(lsm, multiForkSink, foldedUtxoSink, coreSink, chainDb, base, null);
  }

  /** As above; {@code orderingSink} (the local-adoption coordinator) orders the re-derive. */
  static ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard(
      com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm lsm,
      BlockSink multiForkSink,
      BlockSink foldedUtxoSink,
      BlockSink coreSink,
      com.zw3rk.bean.storage.ChainDb chainDb,
      com.zw3rk.bean.ledger.conway.LedgerPoint base,
      BlockSink orderingSink) {
    BlockSink sink = foldedUtxoSink != null ? foldedUtxoSink : multiForkSink;
    // The reorg that triggered the re-derive already rolled the certificate evidence to the
    // ancestor; the re-derive must not forget certificates in (base, ancestor].
    java.util.function.Consumer<com.zw3rk.bean.ledger.conway.LedgerPoint> reset =
        sink instanceof EbFoldingBlockSink eb ? eb::rollbackForRederive : sink::rollbackTo;
    DeepReanchorRederive rederive =
        new DeepReanchorRederive(lsm, sink, reset, coreSink, chainDb, base, orderingSink);
    // F5: the re-fold reapplies the adopted chain; certificate verdicts do not bind inside it (the
    // gate is shared by the UTxO, σ and governance fold sinks).
    if (sink instanceof EbFoldingBlockSink eb) {
      com.zw3rk.bean.node.leios.LeiosCertEnforceGate gate = eb.certEnforceGate();
      rederive.setReapplyScope(() -> gate.reapply()::close);
    }
    return rederive;
  }

  /**
   * RT2: the pruner floor of a multi-peer follow: the slot of the follower's validator seed, or
   * {@code 0} (prune nothing) until the follower exists. Package-visible for tests.
   */
  static java.util.function.LongSupplier followSeedFloor(
      java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef) {
    return () -> {
      MultiPeerFollower follower = followerRef.get();
      return follower == null ? 0L : follower.validatorSeedFloorSlot();
    };
  }
}
