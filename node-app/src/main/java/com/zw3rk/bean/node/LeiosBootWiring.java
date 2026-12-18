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

import static com.zw3rk.bean.node.FullNodeMain.ANNOUNCE_CLOSURE_DEFER_PROPERTY;
import static com.zw3rk.bean.node.FullNodeMain.VOTE_VALIDATE_PROP;
import static com.zw3rk.bean.node.FullNodeMain.announceClosureDeferMillis;
import static com.zw3rk.bean.node.FullNodeMain.followEpochSchedule;
import static com.zw3rk.bean.node.FullNodeMain.voteValidateMode;

import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosCommitteeRefresher;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import com.zw3rk.bean.node.leios.LeiosPoolCredentials;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosVoteClosureCheck;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.LedgerHandle;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Leios boot wiring for {@link FullNodeMain}: Leios parameter and schedule resolution, the producer
 * service, the ledger certificate verifier and its committee distributions, the committee
 * refresher, the EB transaction observers, vote-time closure validation, and the demo wire.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged.
 */
final class LeiosBootWiring {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private LeiosBootWiring() {}

  /**
   * Boot stage: vote-time EB closure validation, wired onto the producer through Gate B's memo-free
   * entry point. Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void wireVoteClosureCheck(
      LeiosProducerService leiosProducer, LeiosEbValidatingGate concreteEbGate) {
    // Vote-time closure validation (prototype-2026w35: validate before voting). Default
    // MONITOR — measures what ENFORCE would have refused, strictly AFTER the vote has already
    // left (LeiosVoteClosureCheck's class doc carries the participation guarantee); ENFORCE is
    // owner-gated via -Dcardano.bean.leios.vote.validate=enforce; "off" leaves the producer
    // entirely unwired. Reuses Gate B's OWN phase-1 rules through its memo-free entry point
    // (validateForVote never touches foldMemo — see that method's javadoc), so this is never a
    // second, differently-tuned validator. Requires both a live producer and the concrete Gate
    // B instance — i.e. a Leios wire — never the gate itself is handed to the producer.
    LeiosVoteClosureCheck.Mode resolvedVoteValidateMode =
        voteValidateMode(System.getProperty(VOTE_VALIDATE_PROP));
    if (leiosProducer != null && concreteEbGate != null && resolvedVoteValidateMode != null) {
      final LeiosEbValidatingGate voteGate = concreteEbGate;
      final LeiosVoteClosureCheck.Mode mode = resolvedVoteValidateMode;
      leiosProducer.setVoteClosureCheck(
          new LeiosVoteClosureCheck() {
            @Override
            public Mode mode() {
              return mode;
            }

            @Override
            public LedgerHandle announcerLedger() {
              return voteGate.liveBaseForVote();
            }

            @Override
            public LedgerHandle announcerLedgerAt(long announceSlot, byte[] rbHash) {
              return voteGate.exactBaseForVote(announceSlot, rbHash);
            }

            @Override
            public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
              return check(announceSlot, ebHash, closure, null);
            }

            @Override
            public Outcome check(
                long announceSlot,
                byte[] ebHash,
                List<byte[]> closure,
                LedgerHandle announcerLedger) {
              EbFoldingBlockSink.Verdict verdict =
                  voteGate.validateForVote(announceSlot, ebHash, closure, announcerLedger);
              return verdict.decision() == EbFoldingBlockSink.Verdict.Decision.FOLD
                  ? Outcome.VALID_OUTCOME
                  // Carry Gate B's measurement through verbatim — the failing entry's index and
                  // the spent-vs-never-seen classification of the missing inputs, which is what
                  // tells a bean-side false-reject from a genuinely invalid closure.
                  : Outcome.invalid(verdict.reason(), verdict.detail());
            }

            @Override
            public long lastCacheHits() {
              return voteGate.consumeVoteCacheHits();
            }
          });
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🗳 vote-validate: vote-time EB closure check %s",
              mode == LeiosVoteClosureCheck.Mode.ENFORCE
                  ? "ENFORCE — withholds a vote on an invalid closure (owner-gated, post-soak)"
                  : "MONITOR — measures what ENFORCE would refuse (default; never gates a"
                      + " vote)"));
    }
  }

  /**
   * Boot stage: the EB tx-body observers — the #193 durable sidecar persist and the vote-ledger
   * closure-arrival tap — attached to both populate points. Extracted verbatim from {@link
   * FullNodeMain#run}.
   */
  static void wireEbTxObservers(
      EbTxStore ebTxStore,
      com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger,
      LeiosRelayStore demoLeiosStore,
      LeiosProducerService leiosProducer) {
    // #193 (RCA #189): persist every observed EB's tx bodies durably at their POPULATE point —
    // the
    // demo EB fetch (LeiosRelayStore.putTxs, line ~167 of LeiosEbFollower) and the CIP fetch
    // (LeiosProducerService.sink().ebFetched) — so a from-genesis restart's boot re-fold replays
    // EB-carried delegations regardless of RB-adoption fold timing. The EB layer is fetched on a
    // DEDICATED connection, so an EB routinely lands in memory AFTER its RB was already adopted
    // RB-only; the resolve-at-fold-time persist (ebTxsForSlot wrap) therefore missed those EBs,
    // leaving eb-txs.dat empty despite thousands of live folds. Observing at the populate point
    // captures every fetched EB. First-writer-wins per (slot, EB hash); a persist error is
    // swallowed so it
    // can
    // never wedge the fetch loop. Inert when the sidecar is off (ebTxStore == null / non-Leios).
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ebPersist =
        ebTxStore == null
            ? null
            : (slot, ebHash, txs) -> {
              try {
                if (!txs.isEmpty()) {
                  // check + append in one synchronized step: depositors are concurrent now
                  ebTxStore.putIfAbsent(slot, ebHash, txs);
                }
              } catch (RuntimeException persistFailed) {
                // WS81 item 3: a storage failure is node-wide wherever it occurs (upstream
                // Node/RethrowPolicy.hs:55-90) — also on a peer's leios-fetch-client thread. Any
                // other failure keeps the #193 rule: it never wedges the fetch loop.
                com.zw3rk.bean.network.mux.NodeFatal.failIfNodeWide(
                    "Leios EB tx-body persist", persistFailed);
                LOG.log(
                    System.Logger.Level.WARNING,
                    "⚠️ #193 EB tx-body persist failed at slot " + slot + ": " + persistFailed);
              }
            };
    // Vote-ledger closure-arrival tap: putTxs is the single populate point EVERY acquired
    // closure passes (standing pulls, ladder rungs, the targeted CertRB fetch, self-forged
    // mirrors — and the CIP sink via the producer's observer), so stamping the row's
    // closure_at_slot here covers all paths; the WHICH-path attribution rides the puller's
    // AcquisitionListener separately. Defensive: accounting must never wedge the fetch loop.
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ledgerTap =
        voteLedger == null
            ? null
            : (slot, ebHash, txs) -> {
              try {
                voteLedger.onClosureLanded(slot);
              } catch (RuntimeException accountingFailed) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    "🗳 vote-ledger closure tap failed at slot " + slot + ": " + accountingFailed);
              }
            };
    final com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver persistTap = ebPersist;
    final com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver closureTap = ledgerTap;
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ebObserver =
        closureTap == null
            ? persistTap
            : persistTap == null
                ? closureTap
                : (slot, ebHash, txs) -> {
                  closureTap.onEbTxs(slot, ebHash, txs);
                  persistTap.onEbTxs(slot, ebHash, txs);
                };
    if (ebObserver != null) {
      if (demoLeiosStore != null) {
        demoLeiosStore.setEbTxObserver(ebObserver);
      }
      if (leiosProducer != null) {
        leiosProducer.setEbTxObserver(ebObserver);
      }
    }
  }

  /**
   * The one {@link LeiosPrototype} → {@link WireGeneration} mapping. {@link LeiosPrototype#NONE}
   * speaks {@link WireGeneration#W36}. {@link LeiosPrototype#W42} speaks {@link
   * WireGeneration#W42}, which shares the rc-2026w41 tag tables. {@link LeiosPrototype#W49}
   * speaks {@link WireGeneration#W49}, the frozen {@code leios-main} shapes on the same tags.
   * The protocols package does not read {@link LeiosPrototype}.
   */
  static WireGeneration wireOf(LeiosPrototype prototype) {
    if (prototype != null && prototype.atLeast(LeiosPrototype.W49)) {
      return WireGeneration.W49;
    }
    if (prototype != null && prototype.atLeast(LeiosPrototype.W42)) {
      return WireGeneration.W42;
    }
    return WireGeneration.W36;
  }

  /**
   * {@code maxEndorserBlockTxsSize} at {@code slot}'s epoch when {@code wire} is past W36,
   * otherwise {@code null}. A null bound is what a W36 follower already passed. A later generation
   * with a null bound fetches no EB body.
   */
  static java.util.function.LongUnaryOperator maxEbTxBytesAt(
      WireGeneration wire,
      java.util.function.LongFunction<LeiosParams> paramsForEpoch,
      com.zw3rk.bean.consensus.runtime.EpochSchedule epochs) {
    if (wire == null
        || !wire.atLeast(WireGeneration.W41)
        || paramsForEpoch == null
        || epochs == null) {
      return null;
    }
    return slot -> paramsForEpoch.apply(epochs.epochOf(slot)).sizeEbTx();
  }

  /**
   * One throwaway closure fetch on the armed generation, with that generation's closure bound. The
   * CertRB backstop sweep and the boot-replay fetcher both call this, so neither stays on the W36
   * {@code BlockRequest} table after W42 is armed. W36 (and an unarmed node) still stores the body
   * with no bound, which is the fetch those callers made before.
   */
  /**
   * consensus#2513 (rc-2026w50): an offer book presenting every ring source as a closure
   * offerer of {@code point}, for use with the book-aware sweep on CERTIFIED fetches (the
   * CertRB backstop, the repair sweep, the boot replay). A certificate already in the chain
   * proves the EB exists, so asking the ring for it is never the blind dial offer-only exists to
   * suppress — yet the live book has no entry when the announcement predates this session or
   * arrived only over chain-sync, and the sweep would dial nothing. {@code LeiosClosureSources}
   * has no certified exemption yet (that fix belongs to network-protocols); until it grows one,
   * the certified dials synthesize this book. Bounded to the one point.
   */
  static com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook certifiedOfferBook(
      com.zw3rk.bean.network.protocols.leios.demo.DemoPoint point,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources sources) {
    com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook book =
        new com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook(1);
    for (com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource source : sources.all()) {
      book.recordClosure(point, source);
    }
    return book;
  }

  static com.zw3rk.bean.network.protocols.leios.demo.ClosureFetchOutcome fetchClosureAt(
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource source,
      com.zw3rk.bean.network.protocols.leios.demo.DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      java.util.function.LongFunction<LeiosParams> paramsForEpoch,
      EpochSchedule epochs) {
    WireGeneration wire = wireOf(LeiosPrototype.active());
    return com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.fetchClosureOutcome(
        source.host(),
        source.port(),
        source.magic(),
        point,
        store,
        replyTimeoutNanos,
        wire,
        maxEbTxBytesAt(wire, paramsForEpoch, epochs));
  }

  /**
   * Boot stage: the --leios-wire demo layer — the offer graph, the dedicated EB fetch, the
   * notify-only ring intakes and the inbound serve. Extracted verbatim from {@link
   * FullNodeMain#run}.
   */
  static void startDemoLeiosWire(
      LeiosRelayStore demoLeiosStore,
      LeiosProducerService leiosProducer,
      com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources,
      com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook,
      NetworkTarget target,
      RelayServer relay,
      int listenPort,
      AtomicBoolean running,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxBytesAt) {
    if (demoLeiosStore != null) {
      java.util.Objects.requireNonNull(wire, "wire");
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 --leios-wire demo: diffusing forged EBs over the demo wire (mux 18/19), generation "
              + wire);
      // rc-2026w44 egress tiers: measure closure pulls by connection and connection age first.
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 closure pulls: "
              + com.zw3rk.bean.network.protocols.leios.demo.ClosurePullTimers.PROPERTY
              + "="
              + com.zw3rk.bean.network.protocols.leios.demo.ClosurePullTimers
                  .installFromProperty()
              + " (default false: one ⏱️ closure-pull line per pull, by connection and its age)");
      // ANNOUNCEMENT-TRIGGERED ACQUISITION (the no-offer hole fix): the dedicated EB-fetch
      // thread owns its LeiosClosurePuller for its whole lifetime and never returns it — so a
      // handle is captured here, published once the follow loop constructs it (pullerReady),
      // and read (never written) from the announcement-intake path below. A reconnect rebuilds
      // the puller with the SAME sources/store/running, so a stale reference here would only
      // ever point at an equally-valid puller — never null after the first publish.
      final java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller>
          closurePullerRef = new java.util.concurrent.atomic.AtomicReference<>();

      // THE OFFER GRAPH (default OFF). Armed, bean subscribes to the LeiosNotify stream of every
      // ring peer instead of just the one it fetches on, records who offered what in a bounded
      // book, leads each in-window wave with those peers, and dials a closure-offerer the moment
      // it volunteers. Unarmed, the book is null and the gate is the pass-through, so every path
      // below is exactly what it was: same wave composition, same LADDER_<n> labels, same
      // putVotes deposits, same announce+0 first dial.
      final boolean offerIntakeArmed =
          Boolean.getBoolean(
              com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferIntake.INTAKE_PROPERTY);
      // The shared book arrives from FoldSinkStage (built there so the CertRB-backstop sweep
      // and the closure-prefetch dial consult the SAME instance the intake links below write
      // and the EB-fetch follow reads). Null when the intake is off — every path below is then
      // exactly what it was before the offer graph existed.
      // MANDATORY with intake, inert without it: N links carry the SAME network votes, and every
      // putVotes batch is re-broadcast to every downstream subscriber. See LeiosVoteDedupGate.
      final com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate voteDedupGate =
          offerIntakeArmed
              ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate(
                  Integer.getInteger(
                      "cardano.bean.leios.vote.dedup.size",
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate
                          .DEFAULT_CAPACITY))
              : com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate.DISABLED;
      // rc-2026w44 egress tiers: closure pulls for a closure a ring peer OFFERED reuse that peer's
      // long-lived intake connection (past upstream's 887 s stranger lock) instead of a fresh
      // dial. Needs the intake (the links ARE its connections); reuseLinks=false is the override.
      final com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchLinks fetchLinks =
          offerIntakeArmed
                  && com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchLinks.reuseEnabled()
              ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchLinks()
              : null;
      com.zw3rk.bean.network.protocols.leios.demo.ClosurePullTimers pullTimers =
          com.zw3rk.bean.network.protocols.leios.demo.ClosurePullTimers.active();
      if (pullTimers != null && fetchLinks != null) {
        pullTimers.setStatus(fetchLinks::status); // the link counters ride the 5-min summary
      }
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 closure pulls: "
              + com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchLinks.REUSE_PROPERTY
              + "="
              + com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchLinks.reuseEnabled()
              + (fetchLinks != null
                  ? " — a closure a ring peer offered is pulled over that peer's intake link"
                  : offerIntakeArmed
                      ? " — every closure pull dials fresh (override)"
                      : " — every closure pull dials fresh (needs the offer intake)"));
      // BF-5: the per-datum copy cap (hedge gate) and the node-wide fetch byte budget in force.
      LOG.log(System.Logger.Level.INFO, "🌿 " + demoLeiosStore.fetchAdmission().status());
      final long announceClosureDeferMillis =
          announceClosureDeferMillis(
              System.getProperty(ANNOUNCE_CLOSURE_DEFER_PROPERTY), offerIntakeArmed);
      if (offerBook != null) {
        // Every journalled dial is stamped dial=OFFERED|UNOFFERED (its provenance, not a failure
        // policy), so the un-offered fallback's yield is read off the record instead of assumed
        // (acceptance predicate: EB_ABSENT collapses on OFFERED dials, survives on UNOFFERED).
        closureFetchJournal.setOfferProvenance(offerBook::hasOffered);
      }
      if (leiosProducer != null) {
        leiosProducer.setDemoWireGeneration(wire);
        leiosProducer.setOfferBook(offerBook); // status-line gauge; null ⇒ fragment omitted
        leiosProducer.setVoteDedupGate(voteDedupGate); // ditto: DISABLED renders seen=0 dropped=0
        leiosProducer.setAnnouncedClosureAcquirer(
            point -> {
              var puller = closurePullerRef.get();
              if (puller != null) {
                // An announcement is not a consumed offer: the EB may not exist at any peer yet.
                // The defer keeps this first dial off the measured dead zone (0.3-12.8% SERVED at
                // announce+0..1s vs 76-91% at +2..4s). 0 unless the offer graph is armed to cover
                // that window with something better than a guess — see announceClosureDeferMillis.
                puller.escalateAfter(point, announceClosureDeferMillis);
              }
            });
      }
      // EB1 (#131): fetch the live EB layer on a DEDICATED connection to the target relay — the
      // relay withholds LeiosNotify on the chain-syncing link (testnet-wire.md), so the EB layer
      // must dial its own. Populates demoLeiosStore ⇒ EbFoldingBlockSink folds each RB's EB tx
      // bodies into the UTxO (closing the from-genesis EB-gap), decoupled from --leios-produce.
      // The shared loop reconnects with backoff and stops with the node (running::get).
      //
      // LeiosNotify pipelining (default 64 outstanding requests per peer; 1 = the pre-pipelining
      // loop): the depth every notify consumer below keeps outstanding, logged once; above 1, a
      // once-a-minute per-link line reports outstanding requests, replies, votes and receive-loop
      // busy share.
      // This covers the offer-intake links as well as the standing fetch, so it stays outside the
      // peerless guard.
      com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyWindow.logEffectiveDepthOnce();
      if (com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyWindow.configuredDepth()
          > 1) {
        com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyPipelineStats.shared()
            .startReporter(running::get);
      }
      // Peerless (magic-only, no upstream): no standing connection — there is nothing to dial (a
      // null host would NPE the dial, a loopback would self-dial). Our own forged EBs are still
      // served inbound; only the fetch half is skipped.
      if (!target.isPeerless()) {
        Thread.ofVirtual()
            .name("leios-eb-fetch")
            // WS78: node-wide: the follow reconnects on a RuntimeException; anything else halts
            // (NodeFatal).
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(
                () ->
                    com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.follow(
                        target.host(),
                        target.port(),
                        target.magic(),
                        // The standing notify link stays on --target; only the throwaway closure
                        // ladder fans out — in-window rungs RACE every source at once, salvage
                        // rungs rotate one per rung (see LeiosClosureSources).
                        closureSources,
                        demoLeiosStore,
                        running::get,
                        // Vote-ledger path attribution: OFFER / LADDER_n / ladder give-up per EB
                        // (the ledger implements the puller's AcquisitionListener; NONE when off).
                        voteLedger != null
                            ? voteLedger
                            : com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller
                                .AcquisitionListener.NONE,
                        // SELF-DIAGNOSING FETCH: the same journal the targeted CertRB backstop
                        // sweep reports into (above) — now the in-window ladder's dials are ALSO
                        // forensic (source, outcome, elapsed) instead of only the backstop's.
                        closureFetchJournal,
                        closurePullerRef::set,
                        // OFF unless -Dcardano.bean.leios.offer.intake=true (book null, gate
                        // DISABLED) — byte-identical to the pre-offer-graph follow.
                        new com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                            .OfferGraph(offerBook, voteDedupGate, fetchLinks),
                        wire,
                        maxEbTxBytesAt));
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 --leios-wire demo: fetching the EB layer on a dedicated connection to "
                + target.host()
                + ":"
                + target.port());
      } else {
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 --leios-wire demo: peerless (magic "
                + target.magic()
                + ") — no standing EB-layer connection, serving our own EBs only");
      }
      if (offerBook != null) {
        // IN-DEGREE > 1. The standing link already consumes --target's offers; every OTHER ring
        // peer gets a notify-only intake, so an EB held anywhere in the ring reaches the book
        // instead of being invisible until a blind rung happens to guess that peer.
        // Peerless: no standing link (its host is null and would NPE the source) — every
        // closure source below is then a ring peer, none skipped as already-subscribed.
        com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource standing =
            target.isPeerless()
                ? null
                : new com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource(
                    target.host(), target.port(), target.magic());
        int intakes = 0;
        for (com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource source :
            closureSources.all()) {
          if (source.equals(standing)) {
            continue; // already subscribed, on the standing link
          }
          final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource intakeSource =
              source;
          Thread.ofVirtual()
              .name("leios-offer-intake-" + intakeSource.host() + ":" + intakeSource.port())
              // WS78: node-wide: the intake redials on a RuntimeException; anything else halts.
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .start(
                  () ->
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferIntake.run(
                          intakeSource,
                          demoLeiosStore,
                          offerBook,
                          voteDedupGate,
                          running::get,
                          wire,
                          fetchLinks));
          intakes++;
        }
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 Leios offer intake ARMED: notify-only subscriptions to "
                + intakes
                + " ring peer(s) beside the standing link; announcement defer "
                + announceClosureDeferMillis
                + " ms");
        if (intakes == 0) {
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 Leios offer intake is armed but every closure source IS --target — there is"
                  + " nobody else to subscribe to, so the offer book can only ever hold what the"
                  + " standing link already sees. Name independent peers with"
                  + " -Dcardano.bean.leios.closure.peers=host:port,...");
        }
      }
      // EB3 (#131): also serve the demo Leios layer (mux 18/19) to INBOUND peers on the --listen
      // path, so peers dialing us pull our forged EBs — announce (BlockOffer) + body/txs. The
      // producer mirrors each forged EB into demoLeiosStore (mirrorForgedEbToDemo); the outbound
      // follow only loopback-serves, so without this the network can't fetch our EBs. leiosStore
      // is volatile (read live per connection), so attaching it after relay.start() is safe.
      if (relay != null) {
        relay.leiosRelay(demoLeiosStore, wire);
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 --leios-wire demo: serving the EB layer to inbound peers on :" + listenPort);
      }
    }
  }

  /** The slot length assumed when no shelley genesis was supplied: one second, as on every net. */
  static final long DEFAULT_SLOT_LENGTH_MILLIS = 1000;

  /** The S_RB assumed when no shelley genesis was supplied — the deployed magic-164 value. */
  static final long DEFAULT_MAX_RB_BODY_SIZE = 90_000;

  /**
   * The Leios parameters this run uses.
   *
   * <p>Under {@code prototype-2026w36} they come from the network's {@code dijkstra-genesis.json},
   * with the three period lengths converted from MILLISECONDS to slot counts against the shelley
   * genesis {@code slotLength} (see {@link LeiosParams#fromDijkstraGenesis}). Under {@code
   * prototype-2026w35} there is nothing to read — that generation states none of these on chain or
   * in genesis, upstream hardcodes them, and so does bean.
   *
   * <p>A w36 genesis on a network whose slot length bean cannot represent is a hard failure, not a
   * fallback: reading a millisecond figure as a slot count, or guessing the slot length, silently
   * mis-times every vote window and certifies nothing. (bean models {@code slotLength} as whole
   * seconds, which every Cardano network uses.)
   */
  static LeiosParams resolveLeiosParams(
      LeiosPrototype prototype,
      Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis,
      long slotLengthMs,
      long maxRankingBlockBodySize) {
    if (!prototype.atLeast(LeiosPrototype.W42)
        || dijkstraGenesis.map(g -> g.leios().isEmpty()).orElse(true)) {
      return devnetLeiosParams();
    }
    if (slotLengthMs <= 0) {
      throw new IllegalStateException(
          "prototype-2026w36 states the Leios periods in milliseconds and bean holds them in"
              + " slots, but the shelley genesis slotLength is "
              + slotLengthMs
              + " ms — refusing to guess a conversion that would mis-time every vote window");
    }
    return dijkstraGenesis.get().leiosParams(slotLengthMs, maxRankingBlockBodySize);
  }

  /**
   * L-GOVPARAM: the per-epoch governed-parameter schedule, or {@code null} where nothing is
   * governed ({@code prototype-2026w35}, or a genesis stating no Leios parameters) — exactly the
   * cases {@link #resolveLeiosParams} answers with the compiled values.
   *
   * <p>The schedule is built for {@code prototype}, so under rc-2026w41 a genesis {@code
   * maxEndorserBlockReferencesSize} above 600,000 throws here and the node does not start, and an
   * enacted update above it is refused ({@code guardLeiosWireLimit}; see {@link
   * com.zw3rk.bean.node.leios.LeiosParamsSchedule}).
   */
  static com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosScheduleFor(
      LeiosPrototype prototype,
      Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis,
      long slotLengthMs,
      long maxRankingBlockBodySize) {
    if (!prototype.atLeast(LeiosPrototype.W42)
        || dijkstraGenesis.map(g -> g.leios().isEmpty()).orElse(true)) {
      return null;
    }
    return new com.zw3rk.bean.node.leios.LeiosParamsSchedule(
        dijkstraGenesis.get().leios().get(), slotLengthMs, maxRankingBlockBodySize, prototype);
  }

  /**
   * The compiled {@code prototype-2026w35} Leios parameters: L_hdr=1, L_vote=4, L_diff=40 slots,
   * S_RB=90 000 B, S_EB=65 536 B, S_EB-tx=12 MB, σ_c=1/1, τ=3/4. Upstream hardcodes the same
   * quantities for that generation ({@code LeiosDemoTypes.hs}), so there is nothing to read from
   * genesis; from w36 they are governed and {@link #resolveLeiosParams} reads them.
   */
  static LeiosParams devnetLeiosParams() {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);
  }

  static LeiosProducerService buildLeiosProducerService(
      LedgerStateTracker tracker,
      List<Path> poolKeysDirs,
      String network,
      Mempool mempool,
      EpochSchedule epochs,
      long leiosMaxKeyAgeEpochs,
      java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch,
      // S4c (fold-l0): null-safe LiveLedger supplier for the BLS-key join below (the epoch poll
      // at the top of this method moves in S4d).
      java.util.function.Supplier<LiveLedger> live) {
    if (tracker == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 --leios-produce: no ledger-state tracker (no stake distribution) — Leios production"
              + " disabled");
      return null;
    }
    try {
      // S4d (fold-l0 §1.1: LeiosBootWiring:615 → tip().epoch()).
      long epoch = tipEpoch(live, tracker);
      // L-CERT-SEATS: the committee candidate set, not nesPd — every registered pool, zero
      // stake included (see LedgerState#leiosCommitteeDistributionForEpoch).
      Optional<PoolDistribution> pd = tracker.leiosCommitteeDistributionForEpoch(epoch);
      if (pd.isEmpty() || pd.get().pools().isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 --leios-produce: no active pool stake at epoch %d — Leios production disabled",
                epoch));
        return null;
      }
      // This bean's own pool ids — the cold-key Blake2b-224 hashes of each --pool-keys dir.
      List<Path> keyDirs =
          poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
      // prototype-2026w32: each pool's own BLS voting key lives beside its other credentials.
      // Absent ⇒ that pool is a non-voting producer, exactly as a stock node started without
      // --shelley-bls-key. PRESENT but unloadable is a configuration error, and it must NOT
      // degrade to non-voting: see LeiosPoolCredentials for why the two failures are kept apart.
      final LeiosPoolCredentials credentials;
      try {
        credentials =
            LeiosPoolCredentials.load(
                keyDirs,
                dir -> Blake2b.hash224(PoolKeys.loadFrom(dir).coldVerificationKey()),
                System.err::println);
      } catch (java.io.IOException badLeiosKey) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 --leios-produce: Leios production disabled — " + badLeiosKey.getMessage());
        return null;
      }
      // A failed leios_key join means the committee cannot be keyed, so there is nothing safe to
      // vote under (BEAN-ADR-20260817-10). Fail closed.
      Optional<LeiosBlsStakeDistribution> w32Input =
          leiosW32Distribution(tracker, pd.get(), epoch, leiosMaxKeyAgeEpochs, live);
      if (w32Input.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 --leios-produce: Leios production disabled — the leios_key join failed, so the"
                + " committee cannot be keyed and this node must not vote");
        return null;
      }
      // The committee is bound to the epoch its distribution was read for (`epoch`, above) and to
      // the SAME slot→epoch schedule the follow and forge paths use — so a vote or a certificate is
      // only ever produced for a slot inside that epoch. Without the binding a leader slot won just
      // past a boundary, before the 15-second refresher poll fires, gets the PREVIOUS epoch's
      // certificate and forges a block every peer rejects.
      LeiosProducerService producer =
          LeiosProducerService.build(
                  epoch,
                  epochs::epochOf,
                  w32Input.get(),
                  credentials.operatorSecretsByPoolIdHex(),
                  credentials.localPoolIds(),
                  // C3: seat with the size captured on the mark. τ stays epoch E's
                  // (seatingParamsFor).
                  LeiosProducerService.seatingParamsFor(leiosParamsForEpoch, epoch),
                  mempool,
                  new LeiosProducerStore())
              .orElse(null);
      if (producer != null) {
        producer.setParamsSource(leiosParamsForEpoch);
      }
      return producer;
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 --leios-produce: Leios production disabled (build failed): " + e);
      return null;
    }
  }

  /**
   * {@code maxKeyAgeEpochs} for this network, derived from the KES genesis constants exactly as
   * cardano-ledger#6047 derives it — it is not a governed protocol parameter. Without a Shelley
   * genesis there is nothing to derive it from, and the answer is "no expiry": a Leios voting key
   * that never expires costs at worst a stale seat, while a guessed bound could expire a key the
   * network still honours and silently un-key our own pools.
   */
  static long leiosMaxKeyAgeEpochs(Optional<ShelleyGenesis> shelleyGenesis) {
    return shelleyGenesis
        .map(
            g ->
                LeiosVotingKeys.maxKeyAgeEpochs(
                    g.maxKesEvolutions(), g.slotsPerKesPeriod(), g.epochLength()))
        .orElse(Long.MAX_VALUE);
  }

  /**
   * L-CERT / L-CERTFOLLOW: the certificate verifier every node uses. It builds each epoch's
   * committee from {@code tracker} with the producer's seating code, but from the keys frozen in
   * the {@code set} snapshot (C2) and the committee size of the epoch before (C3) — see {@link
   * LeiosLedgerCertVerifier}. {@code null} with no tracker or no resolvable epoch schedule; the
   * caller then wires {@link EbFoldingBlockSink.CertVerifier#NOT_WIRED}.
   */
  static LeiosLedgerCertVerifier ledgerCertVerifier(
      LedgerStateTracker tracker,
      boolean fromGenesisSeedPresent,
      Optional<ShelleyGenesis> shelleyGenesis,
      String network,
      java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch,
      // S4c (fold-l0): null-safe LiveLedger supplier for the BLS-key joins below.
      java.util.function.Supplier<LiveLedger> live) {
    if (tracker == null) {
      return null;
    }
    final EpochSchedule epochs;
    try {
      epochs = followEpochSchedule(fromGenesisSeedPresent, shelleyGenesis, network);
    } catch (RuntimeException noSchedule) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios cert: no epoch schedule, certificates stay UNVERIFIABLE: " + noSchedule);
      return null;
    }
    long maxKeyAge = leiosMaxKeyAgeEpochs(shelleyGenesis);
    final com.zw3rk.bean.node.leios.LeiosCertJournal journal =
        com.zw3rk.bean.node.leios.LeiosCertJournal.fromProperty();
    LeiosLedgerCertVerifier verifier =
        new LeiosLedgerCertVerifier(
            epochs::epochOf,
            LeiosLedgerCertVerifier.fromLedger(
                tracker::currentEpoch,
                epoch -> {
                  // Under the tracker's fold monitor: the status loop warms the cache off the
                  // follow thread, and the join reads several ledger maps that must describe one
                  // state. L-CERT-SEATS: the committee candidate set, not nesPd — every registered
                  // pool, zero stake included (see LedgerState#leiosCommitteeDistributionForEpoch).
                  synchronized (tracker) {
                    Optional<PoolDistribution> pd =
                        tracker
                            .leiosCommitteeDistributionForEpoch(epoch)
                            .filter(d -> !d.pools().isEmpty());
                    // WS72 diagnostic (default off): journal the candidate set.
                    if (journal != null && pd.isPresent()) {
                      journalCandidates(journal, tracker, pd.get(), epoch, maxKeyAge, live);
                    }
                    return pd.flatMap(
                        d -> leiosCertCommitteeDistribution(tracker, d, epoch, maxKeyAge, live));
                  }
                },
                leiosParamsForEpoch,
                com.zw3rk.bean.ledger.conway.LeiosPrototype.active()),
            // The W49 LeiosCertTooEarly gate reads the certifying epoch's minCertificationGap.
            leiosParamsForEpoch);
    // WS89: leiosCommitteeDistributionForEpoch(E) answers only while the ledger is IN E-1
    // (preview, the mark) or E itself (the set) — once the fold moves past E that epoch's
    // committee is gone for good, not merely stale. The periodic 30s warmer
    // (BootServices#startMemoryReportLoop, via certCommitteeWarmer) cannot be relied on alone: a
    // from-genesis refold reading the local chain store can cross dozens of epochs in under two
    // minutes (reports/WS86.md §6 measured it directly — every certificate of a 51-epoch replay
    // came back UNVERIFIABLE except the one epoch at the tip, where the fold idled long enough for
    // the wall-clock loop to catch up). Warm synchronously at every boundary THIS tracker crosses,
    // in-fold, under the fold's own lock — the one point that cannot race the fold because it runs
    // ON the fold, once per epoch, however fast the fold moves (LedgerStateTracker#advanceEpochTo).
    tracker.setEpochBoundaryObserver((enteredEpoch, slot, update) -> verifier.warm(enteredEpoch));
    return verifier;
  }

  /**
   * WS72 diagnostic (default off): record the pools the certificate committee for {@code epoch} is
   * NOT built from — registered in the {@code set} snapshot's frozen pool set but with no delegated
   * stake, so absent from {@code pd} — each with the key {@link #leiosCertCommitteeDistribution}
   * would give it ({@code leios_pubkey ‖ leios_possessionproof}). Upstream seats every pool of that
   * set ({@code leiosCandidates (ssStakePoolsSnapShot msSnapShot)}, cardano-ledger {@code d93c6546}
   * {@code SnapShots.hs}). Never throws: a failure only costs the record.
   */
  private static void journalCandidates(
      com.zw3rk.bean.node.leios.LeiosCertJournal journal,
      LedgerStateTracker tracker,
      PoolDistribution pd,
      long epoch,
      long maxKeyAge,
      // S4c (fold-l0 §1.1: LeiosBootWiring:786 → atTip().readCore): null-safe supplier.
      java.util.function.Supplier<LiveLedger> live) {
    try {
      // S4c: the BLS-key join's store reads serve the adopted tip (same state, M1).
      LedgerState ledger = tipLedgerState(live, tracker);
      var set = ledger.stakeSnapshots().map(s -> s.set()).orElse(null);
      java.util.Map<String, byte[]> frozen = set == null ? null : set.poolVrfs();
      java.util.Set<String> seated = new java.util.HashSet<>();
      for (PoolDistribution.PoolStake p : pd.pools()) {
        seated.add(java.util.HexFormat.of().formatHex(p.poolId()));
      }
      long den = Math.max(1, pd.totalActiveStake());
      List<PoolDistribution.PoolStake> unseated = new java.util.ArrayList<>();
      if (frozen != null) {
        for (java.util.Map.Entry<String, byte[]> e : new java.util.TreeMap<>(frozen).entrySet()) {
          if (!seated.contains(e.getKey())) {
            unseated.add(
                new PoolDistribution.PoolStake(
                    java.util.HexFormat.of().parseHex(e.getKey()), e.getValue(), 0, den, 0));
          }
        }
      }
      List<com.zw3rk.bean.node.leios.LeiosCertJournal.Candidate> unseatedKeys =
          new java.util.ArrayList<>();
      for (var entry :
          LeiosBlsStakeLoader.join(
                  new PoolDistribution(unseated, pd.totalActiveStake()),
                  LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, maxKeyAge),
                  LeiosVotingKeys.NONE,
                  -1)
              .entries()) {
        byte[] key = null;
        if (entry.hasRegisteredKey()) {
          key = new byte[entry.blsPublicKey().length + entry.blsPossessionProof().length];
          System.arraycopy(entry.blsPublicKey(), 0, key, 0, entry.blsPublicKey().length);
          System.arraycopy(
              entry.blsPossessionProof(),
              0,
              key,
              entry.blsPublicKey().length,
              entry.blsPossessionProof().length);
        }
        unseatedKeys.add(
            new com.zw3rk.bean.node.leios.LeiosCertJournal.Candidate(entry.poolId(), 0, key));
      }
      List<com.zw3rk.bean.node.leios.LeiosCertJournal.Candidate> unregistered =
          new java.util.ArrayList<>();
      if (set != null && frozen != null) {
        for (java.util.Map.Entry<String, Long> e :
            new java.util.TreeMap<>(set.stakeByPool()).entrySet()) {
          if (!frozen.containsKey(e.getKey())) {
            unregistered.add(
                new com.zw3rk.bean.node.leios.LeiosCertJournal.Candidate(
                    java.util.HexFormat.of().parseHex(e.getKey()), e.getValue(), null));
          }
        }
      }
      journal.candidates(
          epoch,
          frozen == null ? -1 : frozen.size(),
          pd.pools().size(),
          unseatedKeys,
          unregistered);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "🌿 Leios cert journal: candidates not recorded: " + e);
    }
  }

  /**
   * S4c (fold-l0): the tip's ledger state through the LiveLedger when bound, else the tracker's
   * — the same live state either way.
   *
   * <p>Confinement contract (Fable R1): the returned reference must be used exactly as {@code
   * tracker.ledgerState()} was — under the caller's held tracker monitor, never retained past
   * it. Both call sites satisfy this: the journal join runs inside the status loop's {@code
   * synchronized (tracker)} hold, and the committee join synchronizes internally. The {@code
   * readCore(identity)} shape therefore names the same object today's direct read names, under
   * the same hold; {@link com.zw3rk.bean.consensus.ledger.LedgerView}'s must-not-retain rule
   * holds because the reference never escapes the held monitor. The reentrant nesting this
   * creates (tracker → atTip capture → tracker, plus the governance monitor and the UTxO pin)
   * cannot invert: atTip takes no ordering lock (M1), the tracker hold is reentrant on this
   * thread, and neither leaf lock ever takes the tracker. A capture that outruns retention
   * falls back to the tracker (today's {@code historyPinStale} rule).
   */
  static LedgerState tipLedgerState(
      java.util.function.Supplier<LiveLedger> live, LedgerStateTracker tracker) {
    LiveLedger ledger = live == null ? null : live.get();
    if (ledger != null) {
      try (LedgerView view = ledger.atTip()) {
        // Finding 1 (L0 S4 review): the tip names N-1 while the tracker sits at N between SIGMA
        // and TIP_PUBLISH. Then readCore takes the past-point arm and would return a view whose
        // pin is already released, pairing N-1 keys with the tracker's block-N distribution.
        // Serve through the LiveLedger only when the view names the tracker's applied point;
        // otherwise read the tracker, exactly as today.
        boolean atApplied;
        synchronized (tracker) {
          atApplied = tracker.appliedPoint().map(view.point()::equals).orElse(false);
        }
        if (atApplied) {
          return view.readCore(java.util.function.Function.identity());
        }
      } catch (LiveLedger.StateUnavailable evicted) {
        // Fall through to the tracker read, exactly as today.
      }
    }
    synchronized (tracker) {
      return tracker.ledgerState();
    }
  }

  /**
   * S4d (fold-l0 §1.1: LeiosBootWiring:615, :949 → {@code tip().epoch()}): the adopted tip's
   * epoch while a LiveLedger is bound, else the tracker's live epoch — the same value
   * between adoptions. Epoch-granular; lock-free with no ordering lock (M1).
   */
  private static long tipEpoch(
      java.util.function.Supplier<LiveLedger> live, LedgerStateTracker tracker) {
    LiveLedger ledger = live == null ? null : live.get();
    if (ledger != null) {
      return ledger.tip().epoch();
    }
    return tracker.ledgerState().currentEpoch();
  }

  /**
   * The Leios committee input — for certificate observation AND for the producer's vote committee
   * (VOTE-COMMITTEE-LIVE-KEYS): the epoch distribution joined with the keys frozen in the {@code
   * set} snapshot (C2, {@link LeiosLedgerCertVerifier#frozenKeyLookup}) and nothing else — no
   * dedicated tag-19 keys, which upstream's {@code spssBlsKey}-only seating does not read either
   * (R2), and which no network produces ({@code ConwayTx.MAX_CERTIFICATE_TAG}).
   *
   * <p>Upstream has one committee, {@code ssStakeSet.ssLeiosCommittee}, used to cast votes, to
   * tally them and to check certificates; see {@link #leiosW32Distribution}.
   *
   * <p>Joined under the tracker's fold monitor: the join reads the {@code set} snapshot, the
   * registration stamps and (for a snapshot older than L-PPFREEZE) the live parameters, which must
   * all describe one state; the status loop and the committee refresher call in off the follow
   * thread.
   */
  static Optional<LeiosBlsStakeDistribution> leiosCertCommitteeDistribution(
      LedgerStateTracker tracker,
      PoolDistribution pd,
      long epoch,
      long maxKeyAge,
      // S4c (fold-l0 §1.1: LeiosBootWiring:869 → atTip().readCore): null-safe supplier.
      java.util.function.Supplier<LiveLedger> live) {
    try {
      synchronized (tracker) {
        // S4c: the frozen-key lookup serves the adopted tip (same state, same monitor, M1).
        LedgerState ledger = tipLedgerState(live, tracker);
        return Optional.of(
            LeiosBlsStakeLoader.join(
                pd,
                LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, maxKeyAge),
                // R2: frozen keys ONLY, as upstream seats from spssBlsKey alone.
                LeiosVotingKeys.NONE,
                -1));
      }
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios committee: could not join frozen leios_keys with the stake distribution: " + e);
      return Optional.empty();
    }
  }

  /**
   * The producer's VOTE committee input: exactly the certificate committee's ({@link
   * #leiosCertCommitteeDistribution}), because upstream has only one. {@code getLeiosCommittee}
   * reads {@code esSnapshots.ssStakeSet.ssLeiosCommittee} to find the seats a node's keys hold
   * ({@code LeiosVoting.goVote} → {@code getLeiosSeatId}), to tally incoming votes ({@code
   * NodeKernel.newLeiosVoteState}) and to check a certificate ({@code Forker.applyBlock}) —
   * ouroboros-consensus {@code 27fa649f}. So each seat holds the {@code leios_key} frozen into the
   * {@code set} snapshot, honoured while {@code epoch < registeredIn + maxKeyAge}.
   *
   * <p>VOTE-COMMITTEE-LIVE-KEYS: this used to join the LIVE registration map ({@code
   * currentPoolParametersOf}, plus the tag-19 map). A key registered, rotated or removed in epoch
   * {@code N} is seated by the network from {@code N+2}, but bean seated it at the first refresh
   * after the registration — {@code N+1}, or {@code N} itself after a restart — and never expired a
   * legacy-slot key. In that window bean signed its own votes with a key the network does not hold,
   * and verified incoming votes against it.
   *
   * <p>Seats are ordered by the <b>relative</b> stake σ ({@code individualPoolStake} out of {@code
   * nesPd}); each entry also carries the absolute stake for the quorum weight, and the result
   * carries {@code pd.totalActiveStake()}, the ledger's own quorum denominator ({@link
   * LeiosBlsStakeDistribution}).
   *
   * @return the joined distribution, or {@link Optional#empty()} when the join <b>failed</b>. A
   *     failure is deliberately <em>not</em> flattened to an empty list: it means the committee
   *     cannot be keyed, so the caller must treat it as "do not vote" rather than as an empty
   *     committee ({@code BEAN-ADR-20260817-10}).
   */
  static Optional<LeiosBlsStakeDistribution> leiosW32Distribution(
      LedgerStateTracker tracker,
      PoolDistribution pd,
      long distributionEpoch,
      long leiosMaxKeyAgeEpochs,
      // S4c (fold-l0): null-safe LiveLedger supplier, threaded from the verifier/producer wiring.
      java.util.function.Supplier<LiveLedger> live) {
    return leiosCertCommitteeDistribution(tracker, pd, distributionEpoch, leiosMaxKeyAgeEpochs, live);
  }

  /**
   * #116 committee freeze fix: a virtual thread that keeps the {@link LeiosProducerService}'s
   * committee in step with the live tip stake. It polls the tracker's current epoch and, when the
   * epoch advances and a non-empty per-epoch distribution is available, re-selects the committee
   * from it ({@link LeiosProducerService#refreshCommittee}). On a from-genesis node the tracker
   * boots at epoch 0 (committee = the bootstrap pool only); as the follow catches up to the tip the
   * committee is refreshed so it reflects the real stake — without this it stays size 1 forever.
   * Defensive: a refresh failure is logged and skipped, never propagated (Leios must not stop the
   * node).
   *
   * <p>The decision logic — which epochs count as handled, what a failed {@code leios_key} join
   * means, and the {@code BEAN-ADR-20260817-10} bounded retry after which bean stops voting rather
   * than continue on a stale w32 seat table — lives in {@link LeiosCommitteeRefresher}, where tests
   * drive it directly. This method is only the poll loop.
   */
  static void startLeiosCommitteeRefresher(
      LedgerStateTracker tracker,
      LeiosProducerService producer,
      java.util.function.BooleanSupplier running,
      long leiosMaxKeyAgeEpochs,
      // S4c (fold-l0): null-safe LiveLedger supplier for the committee join (the epoch poll
      // itself moves in S4d).
      java.util.function.Supplier<LiveLedger> live) {
    LeiosCommitteeRefresher refresher = new LeiosCommitteeRefresher(producer);
    Thread.ofVirtual()
        .name("leios-committee-refresh")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  // S4d (fold-l0 §1.1: LeiosBootWiring:949 → tip().epoch()).
                  long epoch = tipEpoch(live, tracker);
                  if (refresher.pending(epoch)) {
                    // L-CERT-SEATS: the committee candidate set, not nesPd — every registered
                    // pool, zero stake included (see
                    // LedgerState#leiosCommitteeDistributionForEpoch).
                    Optional<PoolDistribution> pd =
                        tracker.leiosCommitteeDistributionForEpoch(epoch);
                    if (pd.isPresent() && !pd.get().pools().isEmpty()) {
                      PoolDistribution dist = pd.get();
                      refresher.onEpoch(
                          epoch,
                          () ->
                              leiosW32Distribution(
                                  tracker, dist, epoch, leiosMaxKeyAgeEpochs, live));
                    }
                  }
                } catch (RuntimeException e) {
                  LOG.log(System.Logger.Level.WARNING, "🌿 Leios committee refresh skipped: " + e);
                }
                try {
                  Thread.sleep(15_000); // re-check ~ every 15s; epoch boundaries are far rarer
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            });
  }
}
