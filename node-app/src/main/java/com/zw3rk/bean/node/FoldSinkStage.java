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

import static com.zw3rk.bean.node.FullNodeMain.DEFAULT_CLOSURE_STALL_MILLIS;
import static com.zw3rk.bean.node.LeiosBootWiring.ledgerCertVerifier;

import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import com.zw3rk.bean.node.leios.LeiosParkFallbackTracker;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosSharedClosureBudget;
import com.zw3rk.bean.node.leios.LeiosSidecarClosures;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 8 of {@link FullNodeMain#run}: build the multi-fork UTxO sink and the Leios EB fold —
 * the closure resolvers, the targeted and repair fetches, the shared closure budget, Gate B, the
 * certificate verifier, and the three certification-gated fold sinks (UTxO, sigma, governance).
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class FoldSinkStage {

  /** The previous boot's cert-metrics section, so a second boot in one JVM does not double it. */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration certMetrics;

  /** Register the cert counters once per boot; the previous boot's section is released first. */
  private static void registerCertMetrics(LeiosCertObservation observation) {
    synchronized (FoldSinkStage.class) {
      if (certMetrics != null) {
        certMetrics.close();
      }
      certMetrics =
          com.zw3rk.bean.node.perf.MetricsSections.shared()
              .register("leios-cert", observation::prometheus);
    }
  }

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private FoldSinkStage() {}

  /**
   * Gate B's enforce switch: the synthetic-divergence soak stays MONITOR until the owner flips
   * this to {@code =true} (mirrors the header / phase-2 enforce flips, enforcement-flips.md).
   * Default OFF — an explicit opt-in — so production never changes behaviour unless the operator
   * asks (P4). LF1: the property only boots with {@code --leios} (see {@link
   * NodeConfig#LEIOS_ONLY_PROPERTIES}).
   */
  public static final String EB_ENFORCE_PROPERTY = "cardano.bean.leios.eb.enforce";

  /**
   * Whether Gate B parks a certified EB whose closure fails phase-1 validation (ENFORCE) or
   * records the disagreement and folds the certified closure anyway (MONITOR, the default). A
   * ledger-bearing CIP closure never falls back to {@code ACCEPT_ALL} when its live handle is
   * unavailable: MONITOR records it {@code BODY_ONLY} (and still folds it) and ENFORCE parks it.
   * Default OFF: only an explicit {@code -Dcardano.bean.leios.eb.enforce=true} opts in (P4).
   */
  public static boolean ebEnforceEnabled() {
    return Boolean.getBoolean(EB_ENFORCE_PROPERTY);
  }

  /** The context this stage hands to the stages after it. */
  record FoldSinks(
      LeiosClosureDivergence closureDivergence,
      com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal,
      com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool closurePrefetchPool,
      com.zw3rk.bean.node.leios.LeiosClosureRepair closureRepair,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook,
      LeiosEbValidatingGate concreteEbGate,
      java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore>
          demoLeiosStoreRef,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      BlockSink foldedGovernanceSink,
      BlockSink foldedLedgerStateSink,
      BlockSink foldedUtxoSink,
      java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef,
      MultiForkUtxoSink multiForkSink,
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement,
      com.zw3rk.bean.node.leios.LeiosSeatEvidenceBook seatEvidenceBook,
      com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier ledgerCertVerifier) {}

  /**
   * The closure prefetch pool, over the side-effect-free peek resolver (ZD80): its announce-time
   * "already held?" question must not mark the EB certified in the sidecar.
   */
  static com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool closurePrefetchPool(
      com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool.Dial dial,
      EbFoldingBlockSink.ClosureResolver inMemory,
      com.zw3rk.bean.storage.EbTxStore sidecar,
      String primaryPeerKey) {
    return new com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool(
        dial, LeiosSidecarClosures.peek(inMemory, sidecar), primaryPeerKey);
  }

  /**
   * The closure pool with a separate dial for certified EBs: {@code dial} serves the
   * announce-time {@code schedule}, {@code certifiedDial} the forward judge's {@code
   * scheduleCertified}.
   */
  static com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool closurePrefetchPool(
      com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool.Dial dial,
      com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool.Dial certifiedDial,
      EbFoldingBlockSink.ClosureResolver inMemory,
      com.zw3rk.bean.storage.EbTxStore sidecar,
      String primaryPeerKey) {
    return new com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool(
        dial, certifiedDial, LeiosSidecarClosures.peek(inMemory, sidecar), primaryPeerKey);
  }

  /**
   * One closure dial over the configured sources. {@code certified} picks {@link
   * com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources#sweepCertified} (an EB a
   * chain block certifies: offerers first, then the ring) over the offer-only gated {@code sweep}
   * (an announce-time guess). A miss with no store yet: the demo wire has not started. Never
   * throws (ClosureFetcher contract).
   */
  static EbFoldingBlockSink.ClosureFetcher closureDial(
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources,
      java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore>
          storeRef,
      java.util.function.Function<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore,
              com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources.OutcomeSourceFetcher>
          fetchAt,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources.AttemptObserver observer,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook,
      boolean certified) {
    return (announceSlot, ebHash) -> {
      var store = storeRef.get();
      if (store == null) {
        return false;
      }
      try {
        var point =
            new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(announceSlot, ebHash);
        long timeout =
            com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                .TARGETED_REPLY_TIMEOUT_NANOS;
        return certified
            ? closureSources.sweepCertified(
                point, timeout, fetchAt.apply(store), observer, offerBook)
            : closureSources.sweep(point, timeout, fetchAt.apply(store), observer, offerBook);
      } catch (RuntimeException never) {
        // ClosureFetcher contract: NEVER throws. fetchClosure already swallows connection and
        // protocol failures (returns false); this backstop keeps a future regression from
        // escaping into the fold sink and wedging the follow. (DEF-5: KEEP.)
        return false;
      }
    };
  }

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static FoldSinks build(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LedgerStage.LedgerContext ledgerContext,
      LocalServicesStage.LocalServices localServices)
      throws Exception {
    final LedgerPoint basePoint = bootStorage.basePoint();
    final java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer =
        localServices.certCommitteeWarmer();
    final java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport =
        localServices.certObservationReport();
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final List<String> configuredRoots = bootConfig.configuredRoots();
    final Path dbDir = bootConfig.dbDir();
    final EbTxStore ebTxStore = bootStorage.ebTxStore();
    final GovernanceTracker governanceTracker = ledgerContext.governanceTracker();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch =
        bootConfig.leiosParamsForEpoch();
    final java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef =
        localServices.multiForkSinkRef();
    final String network = bootConfig.network();
    final int networkId = bootStorage.networkId();
    final AtomicBoolean running = localServices.running();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final SnapshotNodeQueryState snapshotQueryState = localServices.snapshotQueryState();
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final NetworkTarget target = bootConfig.target();
    // ADR-0023 L2.3 A1 (#64): the follower owns a MultiForkUtxo (one LedgerHandle per candidate
    // over the snapshot's shared settled backing) and drives the volatile UTxO window through a
    // MultiForkUtxoSink — which publishes the selected fork to the live N2C view via
    // SnapshotUtxoLsm.adoptHandle. The SnapshotUtxoLsm therefore LEAVES the composite follow sink
    // (its apply/rollback path and adoptHandle cannot coexist — see the handoff "single large
    // swap"): the multi-fork sink takes the UTxO sink slot, the SnapshotUtxoLsm becomes the query
    // view only. The substrate is the same MultiForkUtxo the eager all-candidate fetch (A2) and
    // the O(1) winner adopt (A3) build on. Built only over the real off-heap SnapshotUtxoLsm; the
    // persist-only (no-UTxO) and non-SnapshotUtxoLsm paths fall back to the prior composition.
    MultiForkUtxoSink multiForkSink = null;
    BlockSink utxoSink = snapshotUtxo;
    // #131 — the durable settled frontier the Leios EB fold uses (below) to skip Gate B for
    // already-settled certified EBs on a realign resume. Defaults to a NO-skip sentinel
    // (Long.MIN_VALUE): only the real off-heap SnapshotUtxoLsm has durable settled runs whose
    // flushed watermark can sit AHEAD of the chain-store tip after a REALIGN_TO_TIP restart.
    java.util.function.LongSupplier durableSettledFrontier = () -> Long.MIN_VALUE;
    if (snapshotUtxo instanceof SnapshotUtxoLsm lsm) {
      LedgerPoint forkBase = lsm.currentPoint() != null ? lsm.currentPoint() : basePoint;
      com.zw3rk.bean.storage.MultiForkUtxo forks =
          new com.zw3rk.bean.storage.MultiForkUtxo(lsm.settledBacking(), "main");
      // The window bound reads the same durable tip the periodic overlay-checkpoint persist uses.
      multiForkSink =
          new MultiForkUtxoSink(
              forks,
              "main",
              lsm,
              forkBase,
              () -> chainDb.immutable().tipSlot().orElse(Long.MIN_VALUE));
      utxoSink = multiForkSink;
      multiForkSinkRef.set(multiForkSink); // the periodic + shutdown checkpoint persist via it
      // Gate B validates against MultiForkUtxo handles rooted on lsm.settledBacking(); its
      // highestFlushedSlot() is exactly that backing's durable settled frontier — an EB at/below
      // it re-reads its own already-folded spend as a double-spend, so skip Gate B there (#131).
      // (Distinct from lsm.resumePoint(), which realignTo pulls back below the ahead runs.)
      durableSettledFrontier = lsm::highestFlushedSlot;
    }

    // B3.4b (lode/plan/leios-block-adoption-milestone.md): fold each adopted RB's fetched
    // Endorser-Block tx bodies into the UTxO sink, so an EB-carried spend is applied — else the
    // producer's live UTxO is incomplete on a Leios net and it forges double-spends (the
    // from-genesis-utxo-eb-gap defect). The EB txs are captured by the leios producer's fetch
    // sink
    // (built below), resolved lazily via leiosProducerRef; inert (pure RB-only apply) off the
    // Leios
    // path. Independent decorator — composes with the mempool-prune sink
    // (fix/leios-mempool-drain).
    final java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<
            com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore>
        demoLeiosStoreRef = new java.util.concurrent.atomic.AtomicReference<>();
    // The by-slot Endorser-Block tx-body source, resolved lazily (its backers are built below):
    // CIP wire → the producer's fetch sink; demo wire → the dedicated EB fetch's relay store.
    // Feeds BOTH (a) the UTxO fold (EbFoldingBlockSink, #129) and (b) the mempool EB-tx drain
    // (MempoolPruneBlockSink, MW4/#131). Empty (a no-op) on --leios-wire none.
    final EbFoldingBlockSink.ClosureResolver ebTxsInMemory =
        (slot, ebHash) -> {
          java.util.Optional<java.util.List<byte[]>> cip =
              java.util.Optional.ofNullable(leiosProducerRef.get())
                  .flatMap(lp -> lp.ebTxsFor(slot, ebHash));
          if (cip.isPresent()) {
            return cip;
          }
          return java.util.Optional.ofNullable(demoLeiosStoreRef.get())
              .flatMap(s -> s.txsFor(slot, ebHash));
        };
    // #193 (RCA #189) the live fold's closure resolver: the in-memory sources, the durable
    // sidecar, and the write-through that keeps the two in step (LeiosSidecarClosures.live).
    //
    // The WRITE half is unchanged — resolving an adopted RB's anchored EB tx bodies persists them
    // keyed by (announce slot, EB hash), so the from-genesis boot re-fold replays them after a
    // restart instead of dropping the EB-carried delegations; first-writer-wins, so the two fold
    // sinks sharing this resolver never double-write. The READ half is what was missing: only the
    // BOOT resolver ever called ebTxStore.get, so every restart re-downloaded the EB history it
    // already owned and a closure that WAS durable was invisible to the live fold. Inert when the
    // sidecar is off (non-Leios ⇒ ebTxStore == null ⇒ the bare in-memory resolver).
    final EbFoldingBlockSink.ClosureResolver ebClosure =
        LeiosSidecarClosures.live(ebTxsInMemory, ebTxStore);
    BlockSink foldedUtxoSink = utxoSink;
    // #167/WP7: the CertState/σ tracker needs the SAME EB fold as the UTxO sink — else an
    // EB-carried delegation / pool-reg / stake cert never counts for leadership σ. WP7: the fold
    // is CERTIFICATION-GATED (the upstream rule): an announced EB's txs apply only when the
    // direct-child CertRB is adopted (closure THEN the empty cert block, unvalidated); an EB
    // never certified never reaches the ledger; a cert block whose closure is missing PARKS
    // (throws — the follow retries; never apply-as-empty, upstream bug #2114). The parent
    // announcement resolves from the sink's own registry, else the ChainDb header lookup (a
    // resume right at a cert block).
    java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
        parentAnnouncement = parentAnnouncement(chainDb);
    // WP9: the targeted on-demand closure fetch — a CertRB whose parent's announced closure is
    // not held pulls the EB + txs from the target relay on a short-lived connection, depositing
    // at the standard populate point (demo store → #193 persist → the closure resolver).
    // Never throws; a genuine miss falls back to the loud body-only continue (never a wedge).
    final NetworkTarget fetchTarget = target;
    // MULTI-SOURCE (2026-08-26): the backstop sweeps EVERY closure source, not just --target.
    // It runs after the vote window is already lost, so there is no schedule left to protect and
    // breadth beats timing (the ladder, which IS in-window, rotates one source per rung instead).
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources =
        com.zw3rk.bean.node.leios.LeiosClosureSourceResolver.resolve(
            fetchTarget, configuredRoots);
    // SELF-DIAGNOSING FETCH (2026-08-30): every dial is journaled — source, outcome, elapsed —
    // and the concession banner summarizes the campaign instead of a bare attempt count. The
    // 00:28Z body-only loss could not be root-caused because connectivity, timing and fetch-path
    // failures all collapsed into "after 3 targeted fetch attempts". Observability only: same
    // sweep, same order, same timeouts; log volume and memory are bounded per EB (journal doc).
    final com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal =
        new com.zw3rk.bean.node.leios.LeiosClosureFetchJournal();
    final com.zw3rk.bean.consensus.runtime.EpochSchedule closureEpochs =
        FullNodeMain.followEpochSchedule(
            snapshotStateBytes == null && shelleyGenesis.isPresent(), shelleyGenesis, network);
    // THE OFFER BOOK (default OFF). Built here — before the targeted fetch below — so the
    // CertRB-backstop sweep and the closure-prefetch dial consult the SAME book the demo-wire
    // intake links write (handed to the wire boot below via the FoldSinks record). Under
    // -Dcardano.bean.leios.closure.offerOnly=true the sweep dials only offering peers and spends
    // nothing on an un-offered EB instead of blind-dialling the configured ring.
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook =
        com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook.armedOrNull();
    // The store-bound per-source fetch both dials below share: a direct LeiosFetch by point.
    final java.util.function.Function<
            com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore,
            com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources.OutcomeSourceFetcher>
        fetchAt =
            store ->
                (source, point, replyTimeoutNanos) ->
                    LeiosBootWiring.fetchClosureAt(
                        source, point, store, replyTimeoutNanos, leiosParamsForEpoch, closureEpochs);
    // targetDial: the ANTICIPATORY dial (announce-time prefetch). Offer-only gated: with nobody
    // offering it spends nothing and waits for the offer.
    EbFoldingBlockSink.ClosureFetcher targetDial =
        closureDial(
            closureSources, demoLeiosStoreRef, fetchAt, closureFetchJournal, offerBook, false);
    // certifiedDial: the dial for an EB a chain block certifies (the certifying fetch, the repair,
    // the forward judge's CN55 hold). Offerers first, then the ring: a certified EB announced
    // while this node was down will never be offered to it, and gating it on the book wedged
    // darwin-2 at the first such block after an outage (2026-12-12).
    EbFoldingBlockSink.ClosureFetcher certifiedDial =
        closureDial(
            closureSources, demoLeiosStoreRef, fetchAt, closureFetchJournal, offerBook, true);
    // WS85: bounded parallel closure prefetch — spend the announce→certify gap on a background,
    // bounded-concurrency fetch instead of leaving every closure's full dial time serialized onto
    // the certifying RB (WS72 measured 2.5-13 s per closure, serially, on a from-genesis follow).
    // targetDial (NOT the shared budget) is used on purpose, same reason as the repair queue below:
    // a prefetch's dial must never spend a certified EB's shared-budget round. Primary peer key
    // only (see LeiosClosurePrefetchPool's class doc) — exact for the common single-source case.
    // Constructed BEFORE the shared budget below (WS97): the certifying fetch needs to ask it
    // whether an EB's prefetch is already in flight before dialling.
    final String prefetchPrimaryPeerKey =
        closureSources.all().isEmpty()
            ? null
            : closureSources.all().get(0).host() + ":" + closureSources.all().get(0).port();
    final com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool closurePrefetchPool =
        closurePrefetchPool(
            targetDial::fetch,
            certifiedDial::fetch,
            ebTxsInMemory,
            ebTxStore,
            prefetchPrimaryPeerKey);
    // WS97 — the certifying fetch JOINS an in-flight prefetch for the same EB instead of dialling a
    // second connection for it (WS93 measured both the prefetch's own dial AND the certifying
    // fetch's redundant re-dial being SERVED for the same EB). A round that finds a live prefetch
    // returns a miss for THIS round without dialling; obtainClosure's own bounded poll
    // (awaitClosure) already runs after every fetch round regardless of its result, and picks up
    // the deposit once the prefetch lands — exactly as it already does after any other missed
    // round, so no new waiting is introduced here. Only the certifying path (via the shared budget
    // below) joins; the repair sweep keeps dialling certifiedDial directly — by the time repair runs
    // (long after the certifying application is over) any prefetch for this EB is long since done.
    EbFoldingBlockSink.ClosureFetcher targetDialJoiningPrefetch =
        (announceSlot, ebHash) ->
            !closurePrefetchPool.joinInFlight(ebHash) && certifiedDial.fetch(announceSlot, ebHash);
    // ONE budget per certified EB, spent across BOTH fold sinks. The UTxO and σ folds are
    // separate
    // EbFoldingBlockSink instances that each ran their own 3-round obtain loop, so a certified EB
    // was asked for twice and the two halves could reach DIFFERENT verdicts — measured live: the
    // UTxO sink gave up and folded body-only while σ obtained the same closure moments later, so
    // σ
    // folded transactions the UTxO half never saw. The dial itself is unchanged (the same single
    // --target connection above, now join-aware per WS97); only the redundant SECOND campaign is
    // suppressed, and the first sink keeps all of its own retries.
    EbFoldingBlockSink.ClosureFetcher closureFetcher =
        new LeiosSharedClosureBudget(targetDialJoiningPrefetch);
    // REPAIR (2026-08-26): a conceded closure is no longer terminal. certifiedDial (NOT the shared
    // budget, and NOT the join-aware wrapper above) is used here on purpose — the budget exists to
    // stop the two fold sinks dialing twice for ONE application, and the repair loop runs long
    // after that application is over, when nothing is in flight to join.
    final com.zw3rk.bean.node.leios.LeiosClosureRepair closureRepair =
        new com.zw3rk.bean.node.leios.LeiosClosureRepair(
            certifiedDial,
            (announceSlot, ebHash, certifyingPoint) ->
                com.zw3rk.bean.node.leios.LeiosRefoldMarker.request(
                    dbDir,
                    "EB "
                        + java.util.HexFormat.of()
                            .formatHex(ebHash)
                            .substring(0, Math.min(12, ebHash.length * 2))
                        + " (announce slot "
                        + announceSlot
                        + ") became obtainable again after a body-only fold"));
    closureRepair.start(running::get);
    // How long a live fold holds rather than conceding a closure. Following latency is
    // recoverable in seconds; a body-only fold is not recoverable without a rebuild.
    final long liveClosureStallMillis =
        Long.getLong("cardano.bean.leios.closure.stallMillis", DEFAULT_CLOSURE_STALL_MILLIS);
    BlockSink foldedLedgerStateSink = ledgerStateTracker;
    // L-GOV: the governance fold needs the SAME certified closure the UTxO and σ folds get. Off
    // the Leios path it stays the bare tracker; on it, the block below wraps it exactly as σ is
    // wrapped, at its existing position in the fan-out, so the sink ORDER — and therefore what
    // the two enactors and the RATIFY monitor read — is unchanged.
    BlockSink foldedGovernanceSink = governanceTracker;
    // The ONE certified-EB closure fault record, shared by BOTH fold sinks (UTxO + σ) so a
    // certified RB both of them see counts once, and read by the periodic Leios status line. A
    // one-shot stderr banner let 2,120 dropped closures run for 32 epochs unnoticed; the counters
    // and the latched first occurrence are what make that impossible to miss again.
    final LeiosClosureDivergence closureDivergence = new LeiosClosureDivergence();
    // L-CERT verdict record, shared by every fold sink (see LeiosCertObservation).
    final LeiosCertObservation certObservation = new LeiosCertObservation();
    // F5: one enforcement gate for every fold sink, armed by FinishStage after the boot replays.
    final com.zw3rk.bean.node.leios.LeiosCertEnforceGate certEnforceGate =
        com.zw3rk.bean.node.leios.LeiosCertEnforceGate.afterBootReplay();
    // Hoisted out of the leios-wire block below (which only names the interface type) so the
    // vote-time closure-validate wiring further down can reach the concrete Gate B instance and
    // call its memo-free validateForVote(...). Stays null off the Leios wire.
    LeiosEbValidatingGate concreteEbGate = null;
    // WS93: the network evidence the producer's certificates are restricted to — every VALID
    // certificate the follow verifies, with its certifying slot. null without a cert verifier.
    com.zw3rk.bean.node.leios.LeiosSeatEvidenceBook seatEvidenceBook = null;
    // SHADOW: handed to the production stage so the cert shadow verifies like the follow does.
    LeiosLedgerCertVerifier shadowCertVerifier = null;
    if (cfg.leiosWire() != NodeConfig.LeiosWire.NONE) {
      // M9.2 P2 (§6.3): Gate B — phase-1-validate a certified EB's tx closure BEFORE it folds
      // into
      // live UTxO/σ, replacing the unvalidated best-effort fold. ONE shared gate (over the live
      // multi-fork UTxO's selected handle — the state the EB builds on) validates each certified
      // EB
      // ONCE and drives BOTH the UTxO fold and the σ/CertState fold to the same verdict. Default
      // MONITOR (record the disagreement and fold the certified closure anyway — never wedge,
      // WP9); flip to ENFORCE (park the CertRB, inside the fallback window) only after the
      // synthetic divergence soak, owner-gated via -Dcardano.bean.leios.eb.enforce=true (mirrors
      // the header / phase-2 enforce flip, enforcement-flips.md). A ledger-bearing CIP closure
      // never falls back to ACCEPT_ALL when its live handle is unavailable: MONITOR records it
      // BODY_ONLY (and still folds it) and ENFORCE parks it. DEMO is
      // an explicit synthetic-payload profile whose undecodable load entries have no ledger
      // effects and may still be skipped.
      EbFoldingBlockSink.ClosureValidator ebGate;
      // M9.2 enforce-safety: the ONE park → MONITOR auto-fallback tracker, shared by BOTH fold
      // sinks (UTxO + σ) and — crucially — reused across every reconnect, so a
      // persistently-parking
      // CertRB's window state survives the park → reconnect → re-fetch loop (else the counter
      // would
      // reset each reconnect and the guard would never fire). Inert in monitor (the gate never
      // parks). Every wire profile now has a gate; only DEMO selects the explicit synthetic
      // validation profile.
      LeiosParkFallbackTracker parkFallback = new LeiosParkFallbackTracker();
      LeiosEbValidatingGate.Mode ebMode =
          ebEnforceEnabled()
              ? LeiosEbValidatingGate.Mode.ENFORCE
              : LeiosEbValidatingGate.Mode.MONITOR;
      MultiForkUtxoSink liveForkSink = multiForkSink;
      ebGate =
          concreteEbGate =
              StatefulValidationWiring.buildEbValidatingGate(
                  cfg.leiosWire(),
                  liveForkSink,
                  ebMode,
                  snapshotQueryState,
                  shelleyGenesis,
                  networkId,
                  ledgerStateTracker,
                  governanceTracker);
      // ZD18: Phase-2 translates script validity intervals to POSIX time. Give Gate B the same
      // schedule the block validator and mempool use, not the applier's Unix-epoch default.
      try {
        concreteEbGate.setSlotTime(
            shelleyGenesis.isPresent() && FullNodeMain.genesisClockOverridesNamedTable(network)
                ? FullNodeMain.slotTimeFromGenesis(shelleyGenesis.get())
                : com.zw3rk.bean.ledger.conway.SlotTime.forNetwork(network));
      } catch (RuntimeException noSchedule) {
        LOG.log(
            System.Logger.Level.WARNING,
            "Gate B has no slot schedule for network "
                + network
                + "; its Phase-2 judges validity intervals on the default clock: "
                + noSchedule);
      }
      // NDC-A16: Gate B counts count-first rules (SCRIPT_WELL_FORMED, ...) on every certified
      // closure; fold them into the live BlockValidator's monitored totals, the ones the soak and
      // the monitored-rule reports read, instead of leaving them on a per-closure applier.
      if (ledgerContext.blockValidatorForEnact() != null) {
        concreteEbGate.setMonitoredSink(ledgerContext.blockValidatorForEnact()::recordMonitored);
        concreteEbGate.setGovernanceContextSources(
            ledgerContext.blockValidatorForEnact()::hardForkBaseForSlot,
            ledgerContext.blockValidatorForEnact()::enactedGovViewForSlot);
      }
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔐 Leios EB Gate B (phase-1 EB-tx validation, M9.2 P2): %s, profile=%s",
              ebMode == LeiosEbValidatingGate.Mode.ENFORCE
                  ? "ENFORCE — parks a CertRB carrying an invalid EB tx (owner-gated, post-soak);"
                      + " a verdict on account/certificate state already past the CertRB is"
                      + " unjudged and FOLDS instead of a bounded park"
                  : "monitor — records a divergent EB; the certified closure folds anyway"
                      + " (default; never wedges)",
              cfg.leiosWire() == NodeConfig.LeiosWire.DEMO ? "synthetic-demo" : "ledger-bearing"));
      // ZD18 / F5 (decision 2026-11-10): the fold path never decides. Upstream applies a certified
      // closure with ValidateNone (Shelley/Ledger/Leios.hs:209-251): no phase 1 and no phase 2 at
      // the fold, the quorum certificate is the sole authority. The DISAGREEMENT counts stay as
      // the monitor; the real gate is the certificate check (cert.enforce, on by default, F5).
      LOG.log(
          System.Logger.Level.INFO,
          "🔐 Leios fold path: Gate B never decides a certified closure — the certificate is the"
              + " authority (upstream applies it with ValidateNone); verdicts are DISAGREEMENT"
              + " counts; the certificate verdict refuses a CertRB unless"
              + " -Dcardano.bean.leios.cert.enforce=false");
      // P3: the #131 durable settled frontier decides whether Gate B runs at all for a given
      // CertRB. It was invisible during the park-cascade RCA; name it at wiring time (and on
      // the skip path itself, in EbFoldingBlockSink) so "did Gate B run here?" is answerable.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🧊 Leios Gate B durable settled frontier at wiring: %d (a certified EB at or below"
                  + " it folds UNVALIDATED — #131 realign)",
              durableSettledFrontier.getAsLong()));
      if (ebMode == LeiosEbValidatingGate.Mode.ENFORCE) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🛟 Leios EB park→monitor auto-fallback: a CertRB persistently parking past %d ms"
                    + " converges onto the certificate fold (never a permanent wedge; survives"
                    + " reconnects)",
                parkFallback.windowMillis()));
      }
      // #131 — both fold sinks share ONE frontier (the UTxO sink's durable settled runs). Safe as
      // a
      // shared supplier because the σ sink (LedgerStateTracker) has NO independent durable
      // frontier:
      // it is re-folded from genesis to the chain-store tip on each boot
      // (FromGenesisCertStateReplay
      // .rebuild), and the chain-store tip is ≤ the UTxO runs' flushed watermark on a REALIGN
      // restart — so σ never leads the UTxO runs, and its per-point idempotency guard makes any
      // below-frontier re-fold a first-time-correct-once no-op.
      EbFoldingBlockSink utxoFoldSink =
          new EbFoldingBlockSink(
              utxoSink,
              ebClosure,
              parentAnnouncement,
              10_000,
              closureFetcher,
              ebGate,
              durableSettledFrontier,
              parkFallback);
      // L-CERT / L-CERTFOLLOW: ONE certificate verifier for every node, producer or not — a
      // committee built from this node's ledger state for the announcing PARENT's epoch, with τ
      // from that epoch's parameters (upstream Forker.applyBlock). The producer's installed
      // committee is NOT used (C1): it is the committee of the epoch bean is in now, with a
      // constant τ, and at a boundary it is the wrong one for a CertRB whose parent is in the
      // epoch before.
      //
      // F5 (owner 2026-11-14): a freshly applied CertRB without a VALID certificate is refused, as
      // upstream Forker.applyBlock; -Dcardano.bean.leios.cert.enforce=false observes only. The
      // boot replays reapply the adopted chain first, so the shared gate arms after them
      // (FinishStage), as upstream's ReapplyVal skips the check.
      final LeiosLedgerCertVerifier ledgerCertVerifier =
          ledgerCertVerifier(
              ledgerStateTracker,
              snapshotStateBytes == null && shelleyGenesis.isPresent(),
              shelleyGenesis,
              network,
              leiosParamsForEpoch,
              // S4c: the LiveLedger FollowSinkStage fills once the composite exists.
              ledgerContext.liveLedger()::get);
      final EbFoldingBlockSink.CertVerifier liveCertVerifier =
          ledgerCertVerifier == null
              ? EbFoldingBlockSink.CertVerifier.NOT_WIRED
              : ledgerCertVerifier;
      if (ledgerCertVerifier != null && ledgerStateTracker != null) {
        // Belt and braces alongside the synchronous, in-fold warming WS89 added inside
        // ledgerCertVerifier (LeiosBootWiring#ledgerCertVerifier's setEpochBoundaryObserver): this
        // 30s wall-clock loop (BootServices#startMemoryReportLoop) catches the one case the
        // boundary hook cannot — the current epoch before this tracker has crossed its first
        // boundary. It is no longer the only thing standing between a fast refold and a starved
        // cache.
        final LedgerStateTracker warmTracker = ledgerStateTracker;
        certCommitteeWarmer.set(() -> ledgerCertVerifier.warm(warmTracker.currentEpoch()));
      }
      shadowCertVerifier = ledgerCertVerifier;
      if (ledgerCertVerifier != null) {
        seatEvidenceBook = new com.zw3rk.bean.node.leios.LeiosSeatEvidenceBook();
        ledgerCertVerifier.setSeatEvidenceBook(seatEvidenceBook);
      }
      certObservationReport.set(certObservation);
      if (liveCertVerifier == EbFoldingBlockSink.CertVerifier.NOT_WIRED
          && EbFoldingBlockSink.liveCertEnforce()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 Leios cert: no ledger committee to verify certificates against, and certificate"
                + " enforcement is on: every followed CertRB will be refused"
                + " (-Dcardano.bean.leios.cert.enforce=false observes only)");
      }
      utxoFoldSink.setCertVerifier(liveCertVerifier);
      utxoFoldSink.setCertObservation(certObservation);
      utxoFoldSink.setCertEnforce(EbFoldingBlockSink.liveCertEnforce());
      utxoFoldSink.setCertEnforceGate(certEnforceGate);
      // F5: upstream blockMatchesHeader — header bit == body certificate, certificate XOR txs.
      utxoFoldSink.setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce());
      // F5: the five verdict counters as bean_leios_cert_*_total (they were status-line only).
      registerCertMetrics(certObservation);
      utxoFoldSink.setClosureDivergence(closureDivergence);
      // Armed by FinishStage once the boot replays are done: the replay drives this very sink and
      // must never stall on a historical CertRB (ZD54).
      utxoFoldSink.deferClosureStallUntilLive(liveClosureStallMillis);
      utxoFoldSink.setClosureRepairQueue(closureRepair);
      utxoFoldSink.setClosurePrefetcher(closurePrefetchPool);
      // The concession banner reports the journaled campaign (per-source outcomes + elapsed)
      // instead of a bare attempt count — the 2026-08-30 forensic requirement.
      utxoFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
      // rc-2026w44: the N2C LocalChainSync server calls a CertRB's closure missing only once this
      // fold has finished the block. Everything up to the point the fold resumes at is finished.
      CertRbFoldProgress certRbFoldProgress = localServices.certRbFoldProgress();
      certRbFoldProgress.resumedAt(foldResumeSlot(snapshotUtxo, utxoFoldSink, chainDb));
      // After the seed: a realign below it (NodeFollower, REALIGN_TO_TIP) lowers it again.
      utxoFoldSink.setFoldObserver(certRbFoldProgress);
      foldedUtxoSink = utxoFoldSink;
      if (ledgerStateTracker != null) {
        EbFoldingBlockSink sigmaFoldSink =
            new EbFoldingBlockSink(
                ledgerStateTracker,
                ebClosure,
                parentAnnouncement,
                10_000,
                closureFetcher,
                ebGate,
                durableSettledFrontier,
                parkFallback); // SAME instance as the UTxO sink — shared, reconnect-surviving
        // state
        sigmaFoldSink.setCertVerifier(liveCertVerifier);
        sigmaFoldSink.setCertObservation(certObservation); // one verdict, counted once
        sigmaFoldSink.setCertEnforce(EbFoldingBlockSink.liveCertEnforce());
        sigmaFoldSink.setCertEnforceGate(certEnforceGate); // SAME gate: armed once, for all three
        sigmaFoldSink.setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce());
        sigmaFoldSink.setClosureDivergence(closureDivergence); // and the SAME fault record
        // Stall ONLY on the UTxO fold. Both sinks share the budget VERDICT but read heldClosure()
        // straight from the store, which the budget cannot intercept. A 120s stall on BOTH let
        // LeiosClosureRepair's background sweep deposit the closure while the UTxO sink conceded
        // body-only, so σ then folded WITH it — the split LeiosSharedClosureBudget exists to
        // prevent. σ stays at 0: it reads the closure once the UTxO stall lands it.
        sigmaFoldSink.setClosureRepairQueue(closureRepair);
        sigmaFoldSink.setClosurePrefetcher(closurePrefetchPool);
        // SAME journal: σ concedes the same shared campaign, so it reports the same forensics.
        sigmaFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
        foldedLedgerStateSink = sigmaFoldSink;
      }
      if (governanceTracker != null) {
        // L-GOV: the third fold that must see a certified EB's transactions. Constructed
        // identically to the σ sink — SAME gate (memoized, so it reports one verdict per
        // certified EB, not three), SAME shared fetch budget (keyed by the certified EB, not by
        // the sink, so this does not buy a third fetch campaign), SAME frontier, SAME divergence
        // record (deduplicated per (certifying RB hash, kind), so it does not triple-count) and
        // SAME park-fallback tracker. It deliberately does NOT set a closure stall: for the same
        // reason σ does not, the UTxO fold is the one that holds, and this sink reads whatever
        // the hold landed in the store.
        EbFoldingBlockSink governanceFoldSink =
            new EbFoldingBlockSink(
                governanceTracker,
                ebClosure,
                parentAnnouncement,
                10_000,
                closureFetcher,
                ebGate,
                durableSettledFrontier,
                parkFallback);
        governanceFoldSink.setClosureDivergence(closureDivergence);
        governanceFoldSink.setCertVerifier(liveCertVerifier);
        governanceFoldSink.setCertObservation(certObservation);
        governanceFoldSink.setCertEnforce(EbFoldingBlockSink.liveCertEnforce());
        governanceFoldSink.setCertEnforceGate(certEnforceGate);
        governanceFoldSink.setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce());
        governanceFoldSink.setClosureRepairQueue(closureRepair);
        governanceFoldSink.setClosurePrefetcher(closurePrefetchPool);
        governanceFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
        foldedGovernanceSink = governanceFoldSink;
      }
    }
    return new FoldSinks(
        closureDivergence,
        closureFetchJournal,
        closurePrefetchPool,
        closureRepair,
        closureSources,
        offerBook,
        concreteEbGate,
        demoLeiosStoreRef,
        ebClosure,
        foldedGovernanceSink,
        foldedLedgerStateSink,
        foldedUtxoSink,
        leiosProducerRef,
        multiForkSink,
        parentAnnouncement,
        seatEvidenceBook,
        shadowCertVerifier);
  }

  /**
   * The slot the certified-EB fold resumes at, for {@link CertRbFoldProgress}: the UTxO overlay's
   * point, else the fold sink's own applied point, else the chain store's tip (a node with no UTxO
   * overlay folds what it stores, so what it stored before this boot is history), else nothing.
   */
  static long foldResumeSlot(LiveUtxo overlay, BlockSink fold, ChainDb chainDb) {
    if (overlay != null && overlay.currentPoint() != null) {
      return overlay.currentPoint().slot();
    }
    java.util.Optional<LedgerPoint> applied = fold.appliedPoint();
    if (applied.isPresent()) {
      return applied.get().slot();
    }
    return chainDb == null
        ? Long.MIN_VALUE
        : chainDb.tip().map(tip -> tip.slotNo()).orElse(Long.MIN_VALUE);
  }

  /**
   * The announcement of a stored block's PARENT, read from that block's header in {@code chainDb}
   * (empty when not stored, not Dijkstra, or not announcing). The certified-EB folds use it when a
   * CertRB's announcing parent did not pass through their own registry (a resume right at a cert
   * block). WS95: the settled pair resolves the same way.
   */
  static java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
      parentAnnouncement(ChainDb chainDb) {
    return hash ->
        chainDb
            .get(hash)
            .flatMap(
                b -> {
                  try {
                    BlockHeader bh = BlockHeader.decode(b.header());
                    if (!bh.isDijkstra()) {
                      return java.util.Optional.empty();
                    }
                    var praosHeader =
                        com.zw3rk.bean.consensus.PraosHeader.decode(bh.rawHeader());
                    return praosHeader
                        .leiosAnnouncement()
                        .map(
                            ann -> {
                              var r =
                                  new com.zw3rk.bean.cbor.CborReader(
                                      java.lang.foreign.MemorySegment.ofArray(ann));
                              r.readArrayHeader();
                              return new EbFoldingBlockSink.Announced(
                                  b.slotNo(), CborSegments.bytes(r.readByteString()));
                            });
                  } catch (RuntimeException undecodable) {
                    return java.util.Optional.empty();
                  }
                });
  }
}
