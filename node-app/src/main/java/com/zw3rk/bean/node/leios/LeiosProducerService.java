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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.PhaseMarks;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.EbPhaseTimers;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosLateVoteGate;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.VotePathTimers;
import com.zw3rk.bean.node.forge.BoundaryWait;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.storage.LedgerHandle;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The <b>live producer-side Leios service</b> (M9 T2 → live wiring, reworked to the respin wire —
 * {@code lode/research/leios/respin-wire-2026-07.md}): owns the collaborators that turn a forging
 * bean into a full Leios participant — EB forge, committee vote, vote tallying, and on-chain
 * certificate embedding — and exposes the hooks {@link FullNodeMain}'s forge path needs: {@link
 * #onForgeTick(long)} (forge + publish an EB, then try any due respin votes) and {@link
 * #certifyFor} (the {@link com.zw3rk.bean.consensus.ForgeLoop.LeiosCertifySource} one-shot
 * certify decision).
 *
 * <p><b>The respin vote flow.</b> A vote binds the <b>announcing RB header hash</b>, not a slot/EB
 * pair. The adoption path reports every adopted 12-field Dijkstra header carrying an EB
 * announcement via {@link #onRbAnnouncement}; a per-RB {@link RbContext} (with its {@link
 * LeiosVoteTally}) is created under the committee in force at observation. On each producer tick
 * ({@link #onForgeTick} → {@code tryVoteRespin}) this bean casts its committee pools' votes for the
 * announcing RB iff ALL hold ({@code LeiosVoting.hs}):
 *
 * <ol>
 *   <li>bean's <b>currently selected tip IS the announcing RB</b> ({@link
 *       #setSelectedTipSupplier});
 *   <li>the clock is inside the vote window the governed keys 40/41 set, {@code [onset + 3·key40,
 *       onset + 3·key40 + key41]} in wall-clock milliseconds from the announcing slot's onset
 *       ({@link #withinVoteWindow}; {@code [announce+3, announce+7]} in slots on the live
 *       parameters);
 *   <li>the announced EB's <b>closure is held</b> (its tx bodies were fetched — the CIP sink
 *       retention or the demo-wire relay store);
 *   <li>at most once per (pool, announcing RB).
 * </ol>
 *
 * Each cast vote is offered to the local tally and diffused over the demo wire ({@link
 * #enableDemoWire}); received votes ({@link #onDemoVotes}, fed by the relay store's vote observer)
 * are verified against the seat's pool-id-derived key over the 34-byte {@code 0x5820‖rbHash}
 * preimage and tallied. At τ=3/4 of committee weight the tally assembles the real {@code
 * [signers_bitfield, 48B aggregate]} {@code LeiosCert}, which {@link #certifyFor} hands the forge
 * under the one-shot rule (parent announced ∧ gap > {@link LeiosParams#minCertificationGap()} ∧
 * closure held ∧ cert assembled). When {@link LeiosPrototype#active()} is at least {@link
 * LeiosPrototype#W42} the gap test is {@code >=} and the certifying slot must fall in the
 * announcing parent's epoch. That follows the armed generation, not the demo wire.
 *
 * <p><b>Concurrency.</b> The follow/adoption virtual threads call {@link #sink()} callbacks, {@link
 * #onRbAnnouncement} and {@link #onDemoVotes}; the vote pulse calls {@link #onVoteTick}; the forge
 * platform thread calls {@link #onForgeTick}/{@link #certifyFor}; and the committee refresher calls
 * {@link #refreshCommittee} — all concurrently. Bulk state is confined to thread-safe maps ({@code
 * byRbHash}'s {@code ConcurrentHashMap}; {@code announceSlotByEbHash} and {@code ebTxsByHash} in
 * the bound-preserving {@link BoundedEbMap}).
 *
 * <p><b>Every vote reaches the tally through ONE sequence.</b> Peer votes and this bean's own votes
 * are both deposited into the {@link LeiosRelayStore}'s append-only notification log, and the log's
 * single ordered delivery is what applies them here — peers through {@link #onDemoVotes}, our own
 * through {@code applyOwnVotes}. That is not bookkeeping: {@link LeiosVoteTally} is order-dependent
 * (the first accepted claimed seat owns the certificate bit and a later vote from the same signer
 * is deduplicated away), so a local order that differs from the published order makes this bean
 * assemble a certificate the nodes that saw the published order reject.
 *
 * <p>The one ordering guarantee the local tally NEEDS is that guarantee, and nothing stronger. A
 * delivery may be run by another publisher's thread, so an own vote can enter the tally a moment
 * after {@link #onForgeTick} returns; {@link #certifyFor} then sees no certificate yet and forges a
 * plain RB. That is the fail-closed direction, it costs at most one certification opportunity, and
 * in practice it cannot even arise: the vote window is {@code [announce+3, announce+7]} on the live
 * parameters (it follows keys 40/41, {@link #withinVoteWindow}) while certification needs {@code
 * gap > }{@link LeiosParams#minCertificationGap()} ({@code 10} under prototype-2026w35, governed
 * from prototype-2026w36; {@code >=} when W42 is armed), so the vote window still closes before the
 * first slot that could carry its certificate.
 *
 * <p>The <b>committee-generation lifecycle</b> is what the rest of it turns on, and it has exactly
 * one rule: every mutable field of an {@link RbContext} — its tally, its ready certificate and its
 * local-vote guard — belongs to exactly one monotonically increasing committee generation, and no
 * operation may consume or publish it under another generation. {@link #committeeLifecycle}
 * serializes replacing the committee against every such operation, and each {@link RbContext}
 * replaces its whole generation-owned state under its own monitor. Lock order is {@code
 * committeeLifecycle} → {@code RbContext} monitor, never the reverse.
 */
public final class LeiosProducerService {

  private static final System.Logger LOG = System.getLogger(LeiosProducerService.class.getName());

  /**
   * The live committee state — the epoch committee, each member's public key (indexed by voter_id),
   * this bean's own committee pools, and their per-pool voting loops — held behind one {@code
   * volatile} reference so {@link #refreshCommittee} can swap in a freshly-selected committee as
   * the tracker's stake distribution advances across epochs. This is the boot-epoch-0 freeze fix
   * (#116): a from-genesis node boots at epoch 0 (committee = the bootstrap pool only); the live
   * follow then refreshes it per epoch so the committee reflects the real tip stake. Readers
   * snapshot the reference once <b>under {@link #committeeLifecycle}</b>, so a concurrent swap can
   * neither tear the snapshot nor land between a reader's decision and its effect.
   */
  private volatile CommitteeState committeeState;

  /**
   * Absolute slot → epoch, the other half of THE INVARIANT stated on {@link CommitteeState}: a vote
   * may be cast, and a certificate returned, only for a slot whose epoch is the one the committee
   * in force was derived for.
   *
   * <p>Supplied by the caller rather than reconstructed from a network name, and deliberately so:
   * the follow and forge paths already agree on ONE schedule ({@code
   * FullNodeMain.followEpochSchedule} → {@code EpochSchedule.epochOf}), and a second, independently
   * built one is exactly the follow/forge skew that put every epoch boundary in the wrong place on
   * the 2026-08-07 magic-164 respin. A Leios committee bound to a different boundary from the chain
   * it votes on would reproduce that class of failure with the seat table instead of η.
   */
  private final java.util.function.LongUnaryOperator slotToEpoch;

  /**
   * The committee <b>lifecycle</b> lock: it serializes replacing {@link #committeeState} against
   * every operation that consumes or publishes per-RB state stamped with a generation.
   *
   * <p><b>WRITE</b> covers one indivisible act: compare the candidate against the committee in
   * force, assign its generation, install it, and advance EVERY live {@link RbContext} onto it.
   * Rebinding is eager and belongs here — doing it lazily (only when a vote happened to arrive) is
   * the root of both the stale-certificate defect and the backwards-rebind defect.
   *
   * <p><b>READ</b> covers context registration ({@link #onRbAnnouncement}, so a refresh cannot miss
   * a context inserted concurrently), peer-vote intake ({@link #onDemoVotes}), the own-vote cast
   * ({@link #tryVoteRespin}) and the certify decision ({@link #certifyFor}). Held, each reader's
   * {@code committeeState} snapshot is stable for the whole operation, so the operation is
   * linearizable against refreshes.
   *
   * <p><b>PEER-vote intake locks per vote, never around a batch.</b> The lock is FAIR, so a waiting
   * refresh blocks new readers, and a whole remote {@code MsgLeiosVotes} batch behind one hold
   * would stall an epoch boundary for a peer-chosen number of BLS pairings. {@link #tryVoteRespin}
   * is the deliberate exception: it holds ONE read lock from seat selection through publication,
   * because a vote names its seat by index and the committee that assigned the index must still be
   * the one in force when the bytes leave. Its span is bounded by THIS bean's own pools, not by a
   * peer.
   *
   * <p><b>LOCK ORDER — and the {@code LeiosRelayStore} monitor appears in NEITHER path:</b>
   *
   * <pre>
   *   casting:   this lock (read) → {@link RbContext} monitor  (reserving a local vote)
   *                              → lock-free notification-log append
   *                              → OUR OWN batch's ordered delivery, and no other
   *                              → release this lock
   *                              → the rest of the notification log's drain, unlocked
   *   ordered delivery, possibly on another publisher's thread:
   *              this lock (read) → {@link RbContext} monitor
   *   refresh:   this lock (write) → {@link RbContext} monitor
   * </pre>
   *
   * <p>Nothing inside {@code RbContext} takes this lock, and nothing takes the store monitor while
   * holding this one or the reverse: {@code LeiosRelayStore.putVotes} publishes by a lock-free
   * append to an append-only log. While the store monitor WAS on this path, publishing under the
   * read lock closed a three-way cycle (caster: {read lock} → store monitor; follow thread: {store
   * monitor} → read lock, queued behind the refresh) that wedged voting permanently. Removing the
   * edge — rather than moving the publication out of the read lock, which put superseded seats on
   * the wire — is what makes both properties hold at once.
   *
   * <p>The delivery runs on whichever thread owns the log's single drainer, which UNCONTENDED is
   * the publishing thread itself: it re-acquires this lock reentrantly, and a reentrant READ
   * acquisition succeeds even with a writer queued, so it cannot self-deadlock. On another
   * publisher's thread it is a fresh acquisition that may wait for a queued refresh — it holds
   * nothing while it waits, so nothing waits on it.
   *
   * <p><b>Only our OWN batch is delivered under the hold</b> ({@code
   * LeiosRelayStore.publishOwnVotes}), and the rest of the drain runs after it is released. Being
   * elected drainer otherwise hands the caster every peer delivery already due, and a peer decides
   * how much that is — the hold would be bounded by remote traffic instead of by this bean's pools,
   * and a queued refresh would wait for all of it. Fairness does not help: a fair writer cannot
   * preempt an existing reader, and the reentrant read acquisitions the deliveries make step past
   * it. So a refresh now waits for our own batch and nothing more.
   *
   * <p>One consequence, accepted: with the drain outside the hold, a refresh can land between our
   * batch's publication and the delivery of a batch AHEAD of ours in the log, so our own votes are
   * then dropped from our own tally by {@code applyOwnIfCurrent} and re-cast at the next tick under
   * the new generation. The bytes already published stay valid — they named the seat the committee
   * in force assigned. That is the same outcome the design already accepted whenever another
   * publisher owns the drain; the ordinary case (our batch is the only pending work) still applies
   * it synchronously, inside the hold.
   *
   * <p>One consequence for the record: a delivery runs on some publisher's thread, so if a vote
   * observer reached ANOTHER {@code LeiosProducerService} it would acquire that instance's
   * lifecycle lock while this thread may hold this one — and two such producers publishing at each
   * other, both with a refresh queued, would deadlock (a fair lock blocks a NEW reader behind a
   * queued writer). Production has exactly one producer per node and {@code FullNodeMain} wires the
   * observer to its own {@link #onDemoVotes}, so no such edge exists; a multi-producer harness must
   * not introduce one.
   */
  private final java.util.concurrent.locks.ReentrantReadWriteLock committeeLifecycle =
      new java.util.concurrent.locks.ReentrantReadWriteLock(true);

  /**
   * Entry tickets for {@link #refreshCommittee}, taken BEFORE the candidate is built.
   *
   * <p>The candidate is built outside the write lock, so two refreshes can overlap and the one that
   * STARTED first can be the one that finishes last. Comparing its candidate against the committee
   * in force then detects only that they DIFFER, never which input is fresher — so the slow earlier
   * refresh installs its already-superseded committee as the newest generation and eagerly rebinds
   * every live context onto obsolete seats. The ticket makes the source orderable: the entry order
   * of the calls, which for the one production caller ({@code LeiosCommitteeRefresher}, one polling
   * thread) is exactly epoch order.
   *
   * <p>Contract for any other caller: do not start a refresh for an older source after starting one
   * for a newer source. That is what the ticket assumes and it is all it can assume — the
   * distribution itself carries no epoch.
   */
  private final AtomicLong refreshEntry = new AtomicLong();

  /**
   * The newest entry ticket whose OUTCOME has been CONSIDERED under the write lock — swap, no-op
   * and FAILURE alike. A no-op equally proves the state in force already matches that input, and a
   * failed derivation is equally a statement about that input, so all three move the watermark and
   * all three shut out a refresh that started earlier. Guarded by {@link #committeeLifecycle}'s
   * write lock.
   */
  private long newestRefreshConsidered;

  /**
   * The verification key stored for a <b>keyless</b> w32 seat: 96 zero bytes, which is not a valid
   * compressed G2 point. {@link LeiosVoteTally} has no absent-key concept and its {@code
   * List.copyOf} rejects {@code null}, so the seat needs a placeholder; a non-point fails every
   * verification cleanly (bean's {@code validG2} rejects it and {@code verifyDemoVote} returns
   * false without throwing) and can never collide with a real registered key.
   */
  private static final byte[] KEYLESS_SEAT_KEY = LeiosVoteTally.keylessSeatKey(); // HC65: one def

  /**
   * This bean's operator BLS signing scalars by pool-id hex, retained so {@link #refreshCommittee}
   * can rebuild local pools at an epoch boundary without re-reading key files.
   */
  private volatile Map<String, List<BigInteger>> w32Operators = Map.of();

  /**
   * Why bean is currently suspended from casting votes, or {@code null} while it votes normally.
   *
   * <h2>Cause 1 — a stale committee ({@code BEAN-ADR-20260817-10}, the epoch-boundary half)</h2>
   *
   * <p>The boot path expresses "do not vote" by never building this service at all. A running
   * producer cannot be un-built, so {@link LeiosCommitteeRefresher} expresses the same outcome
   * here: when the {@code leios_key} join has failed for too many consecutive epoch-boundary
   * refreshes the committee in force is knowably stale, and a stale committee is a <em>superseded
   * seat table</em> — seats are ordered by descending stake and stake moves at every boundary, so a
   * vote naming its seat by index alone resolves to the wrong key. Not voting is recoverable;
   * voting wrongly is not.
   *
   * <p>This cause is scoped to <b>casting</b> ({@link #tryVoteRespin}) and nothing else. EB forge,
   * serve and fetch are not seat-dependent. Certificate assembly is self-protecting <em>against
   * this cause</em>: the ledger's stake numbers are still right, only bean's derivation of them is
   * stale, so a peer vote carrying the network's seat index fails verification against this
   * committee's key at that index and quorum is never reached — while under an unchanged seat table
   * the committee is still correct and the cert is legitimate.
   *
   * <h2>Cause 2 — an UNOBTAINABLE certified closure ({@link #closureGapSuspension})</h2>
   *
   * <p>A certified EB whose closure bean could never obtain applies body-only, so bean's UTxO/σ is
   * knowably incomplete for that EB's transactions. That reaches the same superseded seat table
   * from the ledger side instead of the committee side — measured live, one such closure carried
   * two stake deregistrations, so two pools kept a ~1.01e12 delegator the network had removed and
   * bean's seat indices shifted by two. A producer that knowably lacks certified state is voting
   * against a wrong ledger.
   *
   * <p>Cause 2 additionally suspends <b>certificate embedding</b> ({@link #certifyFor}), because
   * the self-protection argument above does <em>not</em> carry over: this cause corrupts the stake
   * numbers themselves, and the τ quorum test is weighed against them. Signature verification
   * cannot catch a weight error, so bean could assemble and put on chain a certificate that is
   * under-weight under the true distribution. Cause 2 is therefore checked directly rather than
   * through this latch, so cause 1 keeps its narrower, deliberately-argued scope.
   */
  private final java.util.concurrent.atomic.AtomicReference<String> votingSuspendedReason =
      new java.util.concurrent.atomic.AtomicReference<>();

  /**
   * The certified-EB closure fault record written by the fold sinks ({@code EbFoldingBlockSink}) —
   * the SAME instance both of them share, wired at startup; {@code null} when no Leios fold path is
   * built.
   *
   * <p>It rides this status line for the same reason {@link #votingSuspendedReason} does: a fault
   * reported only by a one-shot stderr banner is invisible on a live node. The measured case ran
   * for 32 epochs and 2,120 dropped closures inside a 4.4 GB log before anyone saw it. A counter on
   * a line printed every cycle cannot scroll past.
   */
  private volatile LeiosClosureDivergence closureDivergence;

  // The outstanding closure repairs, so a diverged ledger that is being worked on says so on the
  // one line an operator actually reads. Optional: null on a node with no repair queue wired.
  private volatile LeiosClosureRepair closureRepair;

  /**
   * This bean's pool ids (cold-key hashes); retained so a refresh re-derives its committee pools.
   */
  private final List<byte[]> localPoolIds;

  private final LeiosParams params;

  /**
   * L-GOVPARAM: the Leios parameters in force per EPOCH — the boot {@link #params} until a governed
   * change is enacted ({@link LeiosParamsSchedule}). Every per-slot / per-committee use reads
   * through {@link #paramsAt} or this, never {@link #params} directly.
   */
  private volatile java.util.function.LongFunction<LeiosParams> paramsForEpoch;

  /**
   * The mempool whose enacted protocol major tags a vote-time closure check. Retained so the vote
   * path can read {@link Mempool#enactedProtocolMajor()} rather than the Dijkstra-pinned effective
   * major.
   */
  private final Mempool mempool;

  /** Per-pool EB forge driver (one shared mempool ⇒ one notifier is enough). */
  private final LeiosProducerNotifier notifier;

  /**
   * Producer store: announces our EBs, serves their bodies, diffuses our votes (the relay state).
   */
  private final LeiosProducerStore store;

  /**
   * Optional demo-wire store (magic-164 prototype). When {@link #enableDemoWire} is called, each
   * forged EB is mirrored here as a {@link DemoLeiosFetch.Block} so the 2-protocol demo responders
   * (DemoLeiosNotify mux 18 / DemoLeiosFetch mux 19) can diffuse it to a prototype peer (#116).
   * Null ⇒ the demo wire is off (the CIP {@link #store} is the only diffusion path). Volatile: the
   * forge thread reads it, the wiring thread sets it once at start-up.
   */
  private volatile LeiosRelayStore demoStore;

  /**
   * Single daemon thread that runs the durable EB-tx observation of the forge's own demo-store
   * mirror, in submission order, so the forge append never waits for that disk write.
   */
  private final java.util.concurrent.ExecutorService demoObserverExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          Thread.ofPlatform()
              .name("leios-demo-mirror-observer")
              .daemon(true)
              .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
              .factory());

  /** Observations submitted to {@link #demoObserverExecutor} and not yet finished. */
  private final java.util.concurrent.atomic.AtomicInteger demoObserverPending =
      new java.util.concurrent.atomic.AtomicInteger();

  /** Submissions that found earlier observations still queued (disk falling behind the forge). */
  private final java.util.concurrent.atomic.AtomicLong demoObserverBacklogSeen =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * The runner handed to the demo store: queues onto {@link #demoObserverExecutor}, noting (and
   * logging) a non-empty queue at submit. After {@link #drainDemoObserver} the executor refuses
   * work; the observation then runs on the caller, so a late forge never loses its persist.
   */
  private final java.util.concurrent.Executor demoObserverRunner =
      task -> {
        if (demoObserverPending.get() > 0) {
          long seen = demoObserverBacklogSeen.incrementAndGet();
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 demo-mirror observer queue non-empty at submit (pending="
                  + demoObserverPending.get()
                  + ", times="
                  + seen
                  + "): the eb-txs sidecar is falling behind the forge");
        }
        demoObserverPending.incrementAndGet();
        Runnable counted =
            () -> {
              try {
                task.run();
              } finally {
                demoObserverPending.decrementAndGet();
              }
            };
        try {
          demoObserverExecutor.execute(counted);
        } catch (java.util.concurrent.RejectedExecutionException drained) {
          counted.run();
        }
      };

  /** Times a mirror submission found the observer queue non-empty (diagnostics and tests). */
  long demoObserverBacklogSeen() {
    return demoObserverBacklogSeen.get();
  }

  /** The runner the forge mirror uses (tests). */
  java.util.concurrent.Executor demoObserverRunnerForTest() {
    return demoObserverRunner;
  }

  /**
   * Shutdown step: stop accepting queued observations and wait up to {@code timeoutMillis} for
   * those already queued (the forged EB's closure persist into the eb-txs sidecar). It must run
   * BEFORE the sidecar closes, or a queued put would hit a closed store and be dropped.
   *
   * @return whether the queue drained within the timeout
   */
  public boolean drainDemoObserver(long timeoutMillis) {
    demoObserverExecutor.shutdown();
    try {
      boolean drained =
          demoObserverExecutor.awaitTermination(
              timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
      if (!drained) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 demo-mirror observer did not drain within " + timeoutMillis + " ms");
      }
      return drained;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * The LeiosNotify generation the demo wire speaks ({@link #setDemoWireGeneration}). Under {@link
   * WireGeneration#W41} this producer publishes its own announcing headers into {@link #demoStore}
   * ({@link #announceForgedBlock}), which a W41 subscriber must see before any offer. The EB
   * reference cap follows {@link #forgeGeneration()}: the demo wire, or {@link WireGeneration#W42}
   * when that generation is armed and the demo wire is behind it. W36 by default, and unarmed: the
   * store then gets no announcement and the forge reads no reference bound, as before.
   */
  private volatile WireGeneration demoWire = WireGeneration.W36;

  /** Per-announcing-RB respin context (tally + cert). Created at most once per RB hash. */
  private final ConcurrentHashMap<HashKey, RbContext> byRbHash = new ConcurrentHashMap<>();

  /**
   * Bean's currently selected tip header hash — the respin vote gate ("vote only when the selected
   * tip IS the announcing RB"). Wired once at start-up to the ChainDb tip; empty (the default)
   * means the tip is unknown and no vote is cast.
   */
  private volatile java.util.function.Supplier<Optional<byte[]>> selectedTipHash = Optional::empty;

  /**
   * WS93 — the network evidence about a committee, which the certificate this node embeds is
   * restricted to ({@link LeiosVoteTally#certificate(LeiosSeatEvidence)}).
   */
  @FunctionalInterface
  public interface SeatEvidenceSource {
    /**
     * The evidence about the committee for {@code epoch} whose seat keys are {@code committeeKeys},
     * or empty when there is none (then this node certifies nothing).
     */
    Optional<LeiosSeatEvidence> evidenceFor(long epoch, List<byte[]> committeeKeys);
  }

  /**
   * WS93: the evidence source, or {@code null} (unwired: the bean-local {@link
   * LeiosVoteTally#certificate()}, the composition every unit test of this class uses). A node that
   * embeds certificates wires it ({@code ProductionStage}).
   */
  private volatile SeatEvidenceSource seatEvidence;

  /**
   * {@code -Dcardano.bean.leios.certShadow} (default true): count what a certificate over every
   * collected vote would have been, verified like a network certificate, and never embed it. The
   * work runs on {@link LeiosCertShadow}'s own thread; the forge pays one enqueue.
   */
  public static final boolean CERT_SHADOW =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.leios.certShadow"));

  /** The shadow, or {@code null} (unwired or {@link #CERT_SHADOW} off). */
  private volatile LeiosCertShadow certShadow;

  /**
   * The full-vote certificate opt-in (default {@code proven}: today's behaviour). See {@link
   * LeiosCertEmbed}. Read from the system properties once; tests replace it.
   */
  private volatile LeiosCertEmbed certEmbed =
      LeiosCertEmbed.fromProperties(System::getProperty);

  /** The judge of a full-vote certificate (the ledger committee of the parent's epoch), or null. */
  private volatile com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier fullCertVerifier;

  /** Runs the full-vote assemble+verify under the forge budget; one thread, daemon. */
  private final java.util.concurrent.ExecutorService fullEmbedExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "leios-cert-embed");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER);
            return t;
          });

  /** Replace the embed policy (boot wiring and tests). */
  public void setCertEmbed(LeiosCertEmbed embed) {
    this.certEmbed = embed == null ? LeiosCertEmbed.proven() : embed;
    this.certEmbed.register();
  }

  public LeiosCertEmbed certEmbed() {
    return certEmbed;
  }

  /**
   * The verifier a full-vote certificate must pass before it is embedded: the SAME check a peer
   * applies, against the ledger committee of the parent's epoch. {@code null} detaches it, and the
   * full path then always falls back to a plain RB.
   */
  public void setFullCertVerifier(com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier v) {
    this.fullCertVerifier = v;
  }

  /**
   * F5: the judge a proven-bits certificate must pass before it is embedded, when certificate
   * enforcement is on.
   *
   * <p>Review R2-1: the judge must not block the forge. Building an epoch's committee takes the
   * {@code LedgerStateTracker} monitor, and a forge thread waiting on it inside the embed budget
   * cannot be freed by {@code cancel(true)}. So the production judge answers only from a committee
   * that is already built ({@link #verifyIfWarm}); on a miss the forge embeds nothing for that slot
   * and the committee is built off the forge thread ({@link #warm}).
   */
  public interface EmbedSelfCheck {
    /** The verdict, or empty when the judge's committee is not built yet (it must not block). */
    Optional<com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict> verifyIfWarm(
        byte[] cert, byte[] parentHash, long parentSlot);

    /** Build the committee {@code parentSlot}'s CertRB is judged against. May block. */
    default void warm(long parentSlot) {}

    /** A judge that always answers (tests, and judges with nothing to warm). */
    static EmbedSelfCheck of(com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier v) {
      return (cert, parentHash, parentSlot) -> Optional.of(v.verify(cert, parentHash, parentSlot));
    }
  }

  /**
   * F5: the production self-check over the ledger verifier the fold sinks use: {@link
   * LeiosLedgerCertVerifier#verifyShadowIfWarm}, warmed by {@link
   * LeiosLedgerCertVerifier#warmForParentSlot}. With no ledger verifier the sinks refuse every
   * CertRB ({@code NOT_WIRED}), so the judge refuses every certificate.
   */
  public static EmbedSelfCheck ledgerSelfCheck(LeiosLedgerCertVerifier verifier) {
    if (verifier == null) {
      return EmbedSelfCheck.of(com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier.NOT_WIRED);
    }
    return new EmbedSelfCheck() {
      @Override
      public Optional<com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict> verifyIfWarm(
          byte[] cert, byte[] parentHash, long parentSlot) {
        return verifier.verifyShadowIfWarm(cert, parentHash, parentSlot);
      }

      @Override
      public void warm(long parentSlot) {
        verifier.warmForParentSlot(parentSlot);
      }
    };
  }

  /**
   * F5: the judge a proven-bits certificate must pass before it is embedded, when certificate
   * enforcement is on: the same ledger-committee check this node's fold sinks apply when it adopts
   * the block it forges. Without it a CertRB this node would itself refuse could be forged, linked
   * into the chain store, and then refused by {@code adoptLocal}, leaving the store ahead of the
   * ledger. {@code null} (the default, and observe-only nodes) embeds as before.
   */
  private volatile EmbedSelfCheck embedSelfCheck;

  /** F5: see {@link #embedSelfCheck}. {@code null} detaches the check. */
  public void setEmbedSelfCheck(com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier v) {
    this.embedSelfCheck = v == null ? null : EmbedSelfCheck.of(v);
  }

  /** F5: as {@link #setEmbedSelfCheck}, with a judge that never blocks on a cold committee. */
  public void setEmbedSelfCheckIfWarm(EmbedSelfCheck check) {
    this.embedSelfCheck = check;
  }

  /**
   * Where self-check refusals are counted, by reason: the node's shared {@link
   * LeiosCertObservation} in production, so they ride the leios-cert status line and metrics.
   */
  private volatile LeiosCertObservation selfCheckRecord = new LeiosCertObservation();

  public void setCertObservation(LeiosCertObservation observation) {
    if (observation != null) {
      this.selfCheckRecord = observation;
    }
  }

  /** Proven-bits certificates refused by {@link #embedSelfCheck} (a plain RB was forged). */
  public long embedSelfRefusedCount() {
    return selfCheckRecord.selfCheckRefusedCount();
  }

  public long embedSelfRefusedCount(LeiosCertObservation.SelfCheckRefusal reason) {
    return selfCheckRecord.selfCheckRefusedCount(reason);
  }

  /** The self-check's own thread: it never queues behind a full-vote embed job. */
  private final java.util.concurrent.ExecutorService selfCheckExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "leios-cert-selfcheck");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER);
            return t;
          });

  /** Builds a cold committee off the forge thread; at most one build in flight. */
  private final java.util.concurrent.ExecutorService selfCheckWarmer =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "leios-cert-selfcheck-warm");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER);
            return t;
          });

  private final java.util.concurrent.atomic.AtomicBoolean selfCheckWarming =
      new java.util.concurrent.atomic.AtomicBoolean();

  private void warmAsync(EmbedSelfCheck check, long parentSlot) {
    if (!selfCheckWarming.compareAndSet(false, true)) {
      return;
    }
    try {
      selfCheckWarmer.execute(
          () -> {
            try {
              check.warm(parentSlot);
            } catch (RuntimeException e) {
              LOG.log(System.Logger.Level.WARNING, "🏅 cert-embed: committee warm failed: " + e);
            } finally {
              selfCheckWarming.set(false);
            }
          });
    } catch (RuntimeException rejected) {
      selfCheckWarming.set(false);
    }
  }

  /**
   * F5: why the proven-bits certificate {@code cert} must not be embedded, or {@code null} when it
   * verifies VALID (or no check is wired). Runs on its own thread under the embed budget and never
   * waits for a committee to be built; any doubt (INVALID, UNVERIFIABLE, a cold committee, over
   * budget, a throw) refuses, so the forge falls back to a plain RB rather than a block this node
   * would refuse at adoption.
   */
  private String embedSelfRefusal(long slot, byte[] cert, byte[] parentHash, long parentSlot) {
    final EmbedSelfCheck v = embedSelfCheck;
    if (v == null) {
      return null;
    }
    final long budget = certEmbed.budgetMs();
    java.util.concurrent.Future<Optional<com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict>> job =
        selfCheckExecutor.submit(() -> v.verifyIfWarm(cert, parentHash, parentSlot));
    LeiosCertObservation.SelfCheckRefusal why;
    try {
      Optional<com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict> verdict =
          job.get(budget, java.util.concurrent.TimeUnit.MILLISECONDS);
      if (verdict.isEmpty()) {
        why = LeiosCertObservation.SelfCheckRefusal.COLD_COMMITTEE;
        warmAsync(v, parentSlot);
      } else {
        why =
            switch (verdict.get()) {
              case VALID -> null;
              case INVALID -> LeiosCertObservation.SelfCheckRefusal.INVALID;
              case UNVERIFIABLE -> LeiosCertObservation.SelfCheckRefusal.UNVERIFIABLE;
            };
      }
    } catch (java.util.concurrent.TimeoutException te) {
      job.cancel(true);
      why = LeiosCertObservation.SelfCheckRefusal.BUDGET;
    } catch (java.util.concurrent.ExecutionException ee) {
      why = LeiosCertObservation.SelfCheckRefusal.ERROR;
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      job.cancel(true);
      why = LeiosCertObservation.SelfCheckRefusal.ERROR;
    }
    if (why == null) {
      return null;
    }
    selfCheckRecord.selfCheckRefused(why);
    LOG.log(
        System.Logger.Level.WARNING,
        "🏅 cert-embed: slot="
            + slot
            + " the proven certificate over RB "
            + shortHex(parentHash)
            + " does not pass this node's own certificate check ("
            + why.label()
            + "); forging a plain RB instead of a CertRB this node would refuse");
    return why.label();
  }

  /** The last led slot the shadow evaluated; a re-forge of the same slot is not recounted. */
  private final AtomicLong lastShadowSlot = new AtomicLong(Long.MIN_VALUE);

  /** The shadow's summary line cadence: every 5 minutes (it rides the pulse thread only). */
  static final long SHADOW_LOG_EVERY_MILLIS = 300_000;

  private long lastShadowLogMillis;

  /** Attach the cert shadow ({@code null} detaches). Ignored when the property turns it off. */
  public void setCertShadow(LeiosCertShadow shadow) {
    this.certShadow = CERT_SHADOW ? shadow : null;
    if (certShadow != null) {
      certShadow.register();
    }
  }

  /** E35: the adaptive EB cap's input tracker, or {@code null} (off). Observation only. */
  private volatile LeiosEbAdaptiveTracker ebAdaptive;

  /** Attach the E35 tracker ({@code null} detaches). It never changes a decision or a byte. */
  public void setEbAdaptive(LeiosEbAdaptiveTracker tracker) {
    this.ebAdaptive = tracker;
  }

  /** E35: this node forged the block {@code hash} (any RB); a child of ours proves nothing. */
  public void noteForgedBlock(byte[] hash, long slot) {
    LeiosEbAdaptiveTracker adaptive = ebAdaptive;
    if (adaptive != null) {
      adaptive.noteForged(hash, slot);
    }
  }

  /** E35: a VALID certificate for {@code announcerHash} was seen in the RB at {@code slot}. */
  public void onNetworkCertificate(
      byte[] announcerHash, long certifyingSlot, byte[] certifyingHash) {
    LeiosEbAdaptiveTracker adaptive = ebAdaptive;
    if (adaptive != null) {
      adaptive.noteCertified(announcerHash, certifyingSlot, certifyingHash);
    }
  }

  /** The E35 window arithmetic: the vote deadline and certification gap in force per slot. */
  public LeiosEbAdaptiveTracker.Window ebAdaptiveWindow() {
    return new LeiosEbAdaptiveTracker.Window() {
      @Override
      public long deadlineSlot(long announceSlot) {
        // The governed window, as the cast gate: the EB's own (acquisition-pinned) timing when
        // its context is known, else the announcing epoch's.
        RbContext ctx = contextAtSlot(announceSlot);
        return ctx != null ? voteDeadlineSlot(ctx) : voteDeadlineSlot(announceSlot, null);
      }

      @Override
      public long certificationGap(long announceSlot) {
        return paramsAt(announceSlot).minCertificationGap();
      }

      @Override
      public boolean mayCertify(long announceSlot, long childSlot) {
        long gap = childSlot - announceSlot;
        long min = paramsAt(announceSlot).minCertificationGap();
        // The same rule as certifyFor: inclusive under W42, strict before; W42 also keeps the
        // certifying block in the announcing RB's epoch.
        if (w42CertRules()) {
          return gap >= min
              && slotToEpoch.applyAsLong(childSlot) == slotToEpoch.applyAsLong(announceSlot);
        }
        return gap > min;
      }
    };
  }

  /**
   * The E35 size probe for an EB that is not ours: the transactions and closure bytes of the
   * closure this node holds for the announcing RB's EB. Empty while it is not held.
   */
  public Optional<LeiosEbAdaptiveTracker.Size> ebAdaptiveSize(byte[] rbHash) {
    RbContext ctx = byRbHash.get(HashKey.wrap(rbHash));
    if (ctx == null) {
      return Optional.empty();
    }
    // Size only: the demo store's closureSize does no reference hashing (txsFor does), so this is
    // cheap enough for the vote pulse.
    List<byte[]> closure = ebTxsByHash.get(ctx.ebHash);
    if (closure == null) {
      LeiosRelayStore ds = this.demoStore;
      Optional<long[]> sized = ds == null ? Optional.empty() : ds.closureSize(ctx.announceSlot, ctx.ebHash);
      return sized.map(s -> new LeiosEbAdaptiveTracker.Size((int) s[0], s[1]));
    }
    long bytes = 0;
    for (byte[] tx : closure) {
      bytes += tx.length;
    }
    return Optional.of(new LeiosEbAdaptiveTracker.Size(closure.size(), bytes));
  }

  /**
   * w44 adaptive endorsements ({@code LeiosVoteState.queryVoters}): bean's own accepted voters of
   * the announcing RB, pool id hex to weight (share of total stake). Empty when the RB is unknown
   * or has no votes.
   */
  public Map<String, Double> ebVoterWeights(byte[] rbHash) {
    RbContext ctx = byRbHash.get(HashKey.wrap(rbHash));
    return ctx == null ? Map.of() : ctx.voterWeights();
  }

  /** w44 adaptive endorsements: whether the block {@code rbHash} announced an EB. */
  public boolean announcesEb(byte[] rbHash) {
    return byRbHash.containsKey(HashKey.wrap(rbHash));
  }

  /** w44 adaptive endorsements: {@code minCertificationGap} in force at {@code slot}, in slots. */
  public long minCertificationGapAt(long slot) {
    return paramsAt(slot).minCertificationGap();
  }

  /**
   * w44 adaptive endorsements: the quorum threshold τ in force at {@code slot}, or empty while no
   * committee is seated (upstream {@code leiosCommitteeOfTip} is then {@code Nothing}).
   */
  public java.util.OptionalDouble quorumThresholdAt(long slot) {
    if (committeeState.committee().size() == 0) {
      return java.util.OptionalDouble.empty();
    }
    LeiosParams p = paramsAt(slot);
    return java.util.OptionalDouble.of((double) p.tauNum() / (double) p.tauDen());
  }

  /** w44 adaptive endorsements: told of the signers of every VALID network certificate. */
  private volatile java.util.function.BiConsumer<byte[], Map<String, Double>> certSignersSink;

  /** Attach the certificate-signer sink ({@code null} detaches). Observation only. */
  public void setCertSignersSink(java.util.function.BiConsumer<byte[], Map<String, Double>> sink) {
    this.certSignersSink = sink;
  }

  /** A VALID network certificate for {@code announcerHash} named these signers (pool to weight). */
  public void onNetworkCertificateSigners(byte[] announcerHash, Map<String, Double> signers) {
    java.util.function.BiConsumer<byte[], Map<String, Double>> sink = certSignersSink;
    if (sink != null) {
      sink.accept(announcerHash, signers);
    }
  }

  /** The E35 tally probe: the announcing RB's signed-weight fraction and tau. */
  public Optional<LeiosEbAdaptiveTracker.Tally> ebAdaptiveTally(byte[] rbHash) {
    RbContext ctx = byRbHash.get(HashKey.wrap(rbHash));
    if (ctx == null) {
      return Optional.empty();
    }
    TallyStat s = ctx.tallyStat();
    return Optional.of(
        new LeiosEbAdaptiveTracker.Tally(
            s.signers(), s.fraction(), (double) ctx.tauNum / (double) ctx.tauDen));
  }

  /**
   * How many EBs the two retention maps below keep, newest-first. Both are fed by <b>remote</b>
   * input (peer announcements, peers' RB headers, fetched EB closures) and had no removal site at
   * all: honest traffic leaked one permanent entry per adopted RB, and on the CIP fetch path each
   * entry carries the EB's whole tx closure, so an always-on producer exhausted its heap in days —
   * a hostile peer, minting distinct 32-byte hashes at message rate, in hours
   * (BEAN-AR-20260818-08).
   *
   * <p><b>Bounded by count, not by slot age.</b> {@code byRbHash} prunes on {@code announceSlot},
   * but on these maps that slot is <em>peer-declared</em>, so a far-future value would never
   * expire. The bound therefore mirrors {@code LeiosDualLedgerState.CERTIFIED_EB_RETENTION}:
   * insertion ordered, oldest evicted first, one constant far above the protocol's own window. 1024
   * is also above {@link #CONTEXT_RETENTION_SLOTS} worth of one-EB-per-slot honest traffic, so the
   * announcing-RB context that consults a closure is always pruned before the closure it needs —
   * the count bound can never be the binding constraint on an honest net.
   */
  static final int EB_RETENTION = 1024;

  /**
   * BEAN-AR-20260818-17 — the <b>byte</b> ceiling on retained EB tx closures, the second half of
   * the bound above.
   *
   * <p>A count bound alone is not a memory bound when the counted thing is unbounded in size. Each
   * {@link #ebTxsByHash} entry is a whole EB closure, sized by the peer: up to the mux per-message
   * ceiling per fetched EB, {@value #EB_RETENTION} of them retained. That product is orders of
   * magnitude above the producers' {@code -Xmx3g}, and every input is remote — so the count bound
   * that closed the honest leak (BEAN-AR-20260818-08) still leaves a per-entry amplifier on the
   * CIP-wire follow path.
   *
   * <p>128 MiB caps the retained closure arena at a few percent of that heap while holding several
   * worst-case closures — far more than the announce→certify gap ({@link
   * com.zw3rk.bean.consensus.leios.LeiosParams#minCertificationGap()} slots) needs to resolve
   * a CertRB's own EB. Exceeding it evicts oldest-first, which degrades exactly like never having
   * fetched the closure: the fold takes the loud body-only fallback rather than the node exhausting
   * its heap.
   */
  static final long EB_RETENTION_BYTES = 128L << 20;

  /**
   * Insertion-ordered map of at most {@link #EB_RETENTION} EB hashes: a put makes its key the
   * newest and, once the bound is reached, evicts the oldest. Re-putting an existing key refreshes
   * its recency — the same remove-then-put {@code LeiosDualLedgerState.certify} performs on its
   * winner — so an EB announced by a peer and then re-announced by its adopted RB is not evicted
   * for the age of its first sighting.
   *
   * <p><b>Bounded by count AND by bytes</b> (BEAN-AR-20260818-17). A {@code weigher} of {@code
   * null} means the values are constant-size (the announce-slot map) and the count bound is the
   * whole bound; a weigher makes the total retained weight a second eviction trigger, evaluated on
   * the same oldest-first order. The newest entry is never evicted by the byte budget — a single
   * closure larger than the whole budget is retained alone rather than dropped on arrival, so the
   * budget can never turn into "retain nothing".
   *
   * <p>Synchronized rather than a {@code ConcurrentHashMap}: the bound and the insertion order are
   * one invariant, and the follow, forge and pulse threads all write. Every operation is O(1)
   * amortized over a map of at most {@value #EB_RETENTION} entries, on paths that already hash and
   * decode CBOR.
   */
  /**
   * A map key for fixed raw hashes with split ownership: {@link #of} clones for map storage (the
   * map retains the key); {@link #wrap} borrows for {@code get}/{@code containsKey} probes (never
   * retained). Saves the defensive copy — and the cached-hash recompute — {@code BytesKey.of} makes
   * on every lookup.
   */
  private static final class HashKey {
    private final byte[] bytes;
    private final int hash;

    private HashKey(byte[] bytes) {
      this.bytes = bytes;
      this.hash = Arrays.hashCode(bytes);
    }

    /** An owned key for map storage: the bytes are copied. */
    static HashKey of(byte[] key) {
      return new HashKey(key.clone());
    }

    /** A borrowed probe for lookups: the bytes must not be mutated during the call. */
    static HashKey wrap(byte[] key) {
      return new HashKey(key);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof HashKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  static final class BoundedEbMap<V> {

    private final Map<HashKey, V> entries = new java.util.LinkedHashMap<>();
    private final Map<HashKey, Long> weights = new java.util.HashMap<>();
    private final java.util.function.ToLongFunction<V> weigher;
    private final long maxBytes;
    private long totalBytes;

    /** Count-bounded only — for constant-size values. */
    BoundedEbMap() {
      this(null, Long.MAX_VALUE);
    }

    /** Count- and byte-bounded: {@code weigher} sizes one value, {@code maxBytes} the total. */
    BoundedEbMap(java.util.function.ToLongFunction<V> weigher, long maxBytes) {
      this.weigher = weigher;
      this.maxBytes = maxBytes;
    }

    /** Binary key (an EB hash): no hex formatting on the put path. */
    synchronized void put(byte[] key, V value) {
      put(HashKey.of(key), value);
    }

    synchronized void put(String key, V value) {
      put(HashKey.of(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)), value);
    }

    /**
     * Put {@code value.get()} unless {@code key} is present. The supplier runs OUTSIDE this map's
     * monitor (it may read the chain tip, and a thread holding a chain lock may be waiting on this
     * map), so two racing callers may both compute; the first put wins.
     */
    void putIfAbsent(byte[] key, java.util.function.Supplier<V> value) {
      if (containsKey(key)) {
        return;
      }
      V computed = value.get();
      synchronized (this) {
        if (!entries.containsKey(HashKey.wrap(key))) {
          put(HashKey.of(key), computed);
        }
      }
    }

    private void put(HashKey key, V value) {
      forget(key); // re-insert: a repeat put counts as newest, not as its first sighting
      entries.put(key, value);
      if (weigher != null) {
        long weight = Math.max(0L, weigher.applyAsLong(value));
        weights.put(key, weight);
        totalBytes += weight;
      }
      java.util.Iterator<HashKey> oldest = entries.keySet().iterator();
      // Never evict the entry just put (it is the last in insertion order), so an oversized closure
      // is retained alone instead of making the map permanently empty.
      while (entries.size() > 1
          && (entries.size() > EB_RETENTION || totalBytes > maxBytes)
          && oldest.hasNext()) {
        HashKey evicted = oldest.next();
        oldest.remove();
        Long weight = weights.remove(evicted);
        if (weight != null) {
          totalBytes -= weight;
        }
      }
    }

    private void forget(HashKey key) {
      if (entries.remove(key) != null) {
        Long weight = weights.remove(key);
        if (weight != null) {
          totalBytes -= weight;
        }
      }
    }

    /** Binary key (an EB hash): no hex formatting on the read path. */
    synchronized V get(byte[] key) {
      return entries.get(HashKey.wrap(key));
    }

    synchronized V get(String key) {
      return entries.get(HashKey.wrap(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** Binary key (an EB hash): no hex formatting on the read path. */
    synchronized boolean containsKey(byte[] key) {
      return entries.containsKey(HashKey.wrap(key));
    }

    synchronized boolean containsKey(String key) {
      return entries.containsKey(
          HashKey.wrap(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    synchronized int size() {
      return entries.size();
    }

    /** The total retained weight (0 when no weigher was supplied). */
    synchronized long bytes() {
      return totalBytes;
    }
  }

  /** The retained weight of one EB closure: the sum of its transaction bodies' lengths. */
  private static long closureBytes(List<byte[]> txs) {
    long total = 0;
    for (byte[] tx : txs) {
      total += tx == null ? 0 : tx.length;
    }
    return total;
  }

  /**
   * EB hash → announce slot, learned from peers' announcements (the fetch sink lacks the slot).
   * Bounded by {@link #EB_RETENTION}: the slot is peer-declared, so nothing about it can be trusted
   * to expire an entry.
   */
  private final BoundedEbMap<Long> announceSlotByEbHash = new BoundedEbMap<>();

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): the referenced transaction bodies of each
   * fetched EB, retained (NOT discarded) so the RB-adoption path can fold an EB's carried spends
   * into the producer's UTxO — without this the producer's live UTxO is incomplete on a Leios net
   * and forges double-spends (the {@code from-genesis-utxo-eb-gap} defect). Keyed both by EB hash
   * keyed by EB <b>hash</b> — the EB's identity. (P1: an announce-slot-keyed twin used to back the
   * fold resolver, but the slot is not an identity — two EBs can share it — so a CertRB could be
   * served the wrong EB's transactions. {@link #ebTxsFor} resolves by hash and cross-checks the
   * announce slot.) The fold-at-adoption wiring in the follow-sink composition is coordinated with
   * {@code fix/leios-mempool-drain} (see the milestone plan, B3.4b). The captured lists are
   * immutable; the byte[] bodies are shared references (freshly decoded by the fetch layer, never
   * mutated).
   *
   * <p>Bounded by {@link #EB_RETENTION}, newest-first. This is the expensive half of the leak —
   * each entry carries a whole EB's referenced tx bodies — and its input is entirely remote.
   */
  private final BoundedEbMap<List<byte[]>> ebTxsByHash =
      new BoundedEbMap<>(LeiosProducerService::closureBytes, EB_RETENTION_BYTES);

  /**
   * #193 (RCA #189): notified with each fetched EB's (announce slot, EB hash, tx bodies) so an
   * owner persists them durably at observe-time, independent of RB-adoption fold timing. Volatile:
   * set once at wiring time, read by follow threads in {@link #sink}. Defaults to the no-op.
   */
  private volatile EbTxSlotObserver ebTxObserver = EbTxSlotObserver.NONE;

  /** Counters for the live log (visible in the devnet gate). */
  private final AtomicLong ebsForged = new AtomicLong();

  /**
   * Peer EBs whose tx closure bean acquired — the {@code EBs … received} status gauge. Incremented
   * by the CIP-wire sink ({@link #sink()}'s {@code ebFetched}) AND by demo-wire closure deposits
   * into the relay store ({@link #countingDemoObserver}; the path magic-164 actually runs). Before
   * the 2026-07-17 EB-fetch RCA only the CIP path counted, so the line read {@code received=0}
   * forever on a demo-wire net while closures demonstrably flowed — a false "fetch is dead".
   */
  private final AtomicLong ebsReceived = new AtomicLong();

  /** Announce slots already counted into {@link #ebsReceived} via the demo wire (dedup). */
  private final NavigableSet<Long> demoClosureCountedSlots = new ConcurrentSkipListSet<>();

  /**
   * CON2-2 bound on the two announce-slot dedup sets below. 8,192 slots is far above any
   * announce→certify working set the dedup needs (a vote window is a handful of slots), while
   * keeping a multi-week producer's footprint flat. Slots increase monotonically, so evicting the
   * smallest slot first is oldest-first: losing a very old entry can at worst double-count one
   * gauge tick on a pathological re-announce, never break voting.
   */
  static final int MAX_TRACKED_ANNOUNCE_SLOTS = 8_192;

  /**
   * Record {@code slot} in a dedup set, evicting the oldest (smallest) slots first when the CON2-2
   * bound is exceeded. Returns whether {@code slot} was newly added (the {@link Set#add} contract),
   * so call sites keep their exact counting semantics.
   */
  private static boolean trackAnnounceSlot(NavigableSet<Long> slots, long slot) {
    boolean added = slots.add(slot);
    // R5-S2-09: slots increase monotonically, so pollFirst() evicts the oldest slot in O(log n)
    // instead of scanning the whole set for the minimum per eviction.
    int over = slots.size() - MAX_TRACKED_ANNOUNCE_SLOTS;
    for (int i = 0; i < over; i++) {
      if (slots.pollFirst() == null) {
        break;
      }
    }
    return added;
  }

  /**
   * Announce slots of EBs bean forged itself and mirrored into the demo store ({@link
   * #mirrorForgedEbToDemo}) — their {@code putTxs} must not count as "received". Bounded by {@link
   * #MAX_TRACKED_ANNOUNCE_SLOTS} (CON2-2), oldest slots evicted first.
   */
  private final NavigableSet<Long> selfForgedAnnounceSlots = new ConcurrentSkipListSet<>();

  private final AtomicLong votesCast = new AtomicLong();

  private final AtomicLong votesReceived = new AtomicLong();

  private final AtomicLong certsFinalized = new AtomicLong();

  /** WP17-instr: certify decisions consulted at forge time (one per v2 forge with a parent). */
  private final AtomicLong certifyDecisions = new AtomicLong();

  private final AtomicLong lastCountedCertifySlot = new AtomicLong(Long.MIN_VALUE);

  /** WP17-instr: certify decisions that EMBEDDED a cert (the on-chain-cert proof, when >0). */
  private final AtomicLong certifyEmbeds = new AtomicLong();

  /**
   * Leader slots declined because a plain RB would have ended an open EB. Incremented only when the
   * forge asks {@link #declineKillingPlainRb} and that answer is yes, so a decision that is still
   * going to embed, or a parent that did not announce, does not count.
   */
  private final AtomicLong killingChildSkips = new AtomicLong();

  /** The certify decision just taken on this thread, so the forge veto reads the same one. */
  private final ThreadLocal<OpenEbVeto> openEbVeto = new ThreadLocal<>();

  /** WP17-instr: the most recent certify SKIP reason — which of the four gates blocked. */
  private volatile String lastCertifySkipReason = "none-yet";

  /** WP5: announcing RBs observed (RbContexts created) — the vote pipeline's intake gauge. */
  private final AtomicLong rbAnnounced = new AtomicLong();

  /** WP5 per-gate skip counters, classified once per announcing RB at vote-deadline passage. */
  private final AtomicLong skipTipNotAnnouncer = new AtomicLong();

  private final AtomicLong skipNoClosure = new AtomicLong();

  private final AtomicLong skipWindowMissed = new AtomicLong();

  /** WP8: windows where every earlier gate passed but bean held NO local committee seat. */
  private final AtomicLong skipNoLocalSeat = new AtomicLong();

  /**
   * WP14: announcing RBs whose vote window was ALREADY long past when classified — catch-up /
   * backlog re-observations that were never actionable. Counted separately so the per-gate counters
   * above stay truthful (live: a restart's catch-up put 1327 unactionable historical RBs into
   * tip-not-announcer, drowning the fresh-miss signal and exhausting the first-3 diagnostics on RBs
   * whose windows had closed 70,000 slots earlier).
   */
  private final AtomicLong skipExpiredBacklog = new AtomicLong();

  /** WP8: received votes naming an announcing RB bean never observed (the receipt blind spot). */
  private final AtomicLong votesForUnknownRb = new AtomicLong();

  /**
   * consensus#2584 (rc-2026w50): received votes claiming a committee seat that does not exist
   * ({@code seat < 0 || seat >= committeeSize}) — rejected on arrival, before any tally,
   * buffering or certificate assembly.
   */
  private final AtomicLong votesOutOfRangeSeat = new AtomicLong();

  /** WP8: pulse liveness — the wall-clock millis of the last vote-pulse tick (0 = never). */
  private volatile long lastPulseTickMillis;

  /**
   * The per-EB vote-ledger accounting seam ({@link LeiosVoteAccounting}) — observability only,
   * never a voting input. Volatile: set once at wiring, read by the follow/pulse/forge threads;
   * defaults to the no-op so an unwired producer is unaffected.
   */
  private volatile LeiosVoteAccounting voteAccounting = LeiosVoteAccounting.NONE;

  /**
   * The vote-time closure check ({@link LeiosVoteClosureCheck}), or {@code null} when unwired (the
   * default — voting is then entirely unaffected by this class's existence). Volatile: set once at
   * wiring, read by the vote-pulse/forge threads.
   *
   * <p><b>MONITOR must be provably unable to reduce participation.</b> Every caller of this field
   * that can affect casting lives in {@link #closureCheckOnce} and its callers; see {@link
   * #sweepMissedWindows} for where MONITOR is invoked — strictly after {@code ctx.votedLocally} is
   * already {@code true}, i.e. after the vote has left. ENFORCE is invoked earlier, in {@link
   * #tryVoteRespin}, and is owner-gated.
   */
  private volatile LeiosVoteClosureCheck voteClosureCheck;

  /**
   * Announcement-triggered closure acquisition (the no-offer hole fix — a 2026-08 live-producer
   * vote audit's largest recoverable bucket: ~13 rows per 2.5h where the network voted and bean
   * missed because NO acquisition ever started). {@code null} (the default) leaves acquisition
   * entirely offer/CertRB-backstop-driven, exactly as before this field existed. When set, a fresh
   * announcement whose closure the store does not yet hold escalates the puller's throwaway ladder
   * immediately from {@link #onRbAnnouncement} — see there for the freshness gate that keeps a
   * catch-up replay from dialing thousands of dead ladders. Volatile: set once at wiring, read by
   * the announcement-intake path.
   */
  private volatile java.util.function.Consumer<DemoPoint> announcedClosureAcquirer;

  /** How many vote-time closure checks have run (across all RBs, all outcomes). */
  private final AtomicLong voteChecksRun = new AtomicLong();
  // Announcer-state readiness (the exact point the announcing RB was folded at). A pulse that finds
  // the state not yet there does not check and caches nothing; these say how often that happens.
  private final AtomicLong announcerNotReadyRbs = new AtomicLong(); // RBs that needed >= 1 retry
  private final AtomicLong announcerNotReadyPulses = new AtomicLong(); // pulses that found no state
  private final AtomicLong announcerReadyAfterWait = new AtomicLong(); // waited, then obtained
  private final AtomicLong announcerWaitMillisTotal = new AtomicLong();
  private final AtomicLong announcerWaitMillisMax = new AtomicLong();
  private final AtomicLong announcerNeverReady = new AtomicLong(); // window closed without it

  /** How many vote-time closure checks found the closure INVALID. */
  private final AtomicLong voteChecksInvalid = new AtomicLong();

  /** ZD81: runs the MONITOR closure checks off the vote-pulse thread. */
  private final MonitorCheckWorker monitorCheckWorker =
      new MonitorCheckWorker(MonitorCheckWorker.DEFAULT_QUEUE);

  /**
   * Kill switch for the ENFORCE pre-window closure check ({@link #maybePrecheckClosure}). Default
   * {@code true}: the same check on the same inputs, run before the vote window opens, so the vote
   * at window open reads the cached verdict instead of validating on the path. {@code false}
   * restores the inline check at window time exactly.
   */
  public static final String VOTE_CLOSURE_PRECHECK_PROPERTY =
      "cardano.bean.leios.voteClosurePrecheck";

  /** Read once at construction from {@link #VOTE_CLOSURE_PRECHECK_PROPERTY}. */
  private final boolean voteClosurePrecheck =
      Boolean.parseBoolean(System.getProperty(VOTE_CLOSURE_PRECHECK_PROPERTY, "true"));

  /** Pre-window checks that may wait behind the running one; the tip has one context at a time. */
  private static final int PRECHECK_QUEUE = 8;

  /**
   * Runs the ENFORCE pre-window closure checks off the vote-pulse thread, at most one per context.
   * A full queue drops the pre-check; the window then checks inline, as without the pre-check.
   */
  private final MonitorCheckWorker precheckWorker =
      new MonitorCheckWorker(PRECHECK_QUEUE, "leios-vote-closure-precheck");

  /**
   * How long the vote path waits, at window time, for a pre-window check still in flight. The
   * remaining part of a running check is never longer than the whole check the inline path would
   * run instead, and giving up costs a pulse period ({@value #VOTE_PULSE_MILLIS} ms); the bound
   * only stops a hung checker from holding the pulse. On expiry the vote decides again next tick.
   */
  static final long PRECHECK_AWAIT_MILLIS = 1_000;

  /** How many vote-time closure checks could not obtain the closure to check at all. */
  private final AtomicLong voteChecksUnavailable = new AtomicLong();

  /** Total microseconds spent in vote-time closure checks (for the status line's average). */
  private final AtomicLong voteCheckMicrosTotal = new AtomicLong();

  /** The vote-pulse sweep's last swept slot (sweep once per slot, not per poll). */
  private final AtomicLong lastSweptSlot = new AtomicLong(Long.MIN_VALUE);

  /**
   * Injectable clock for the CON7-2 post-closure vote-window recheck (tests pin it); when null the
   * recheck falls back to {@link #lastVotePulseSlot}.
   */
  private volatile java.util.function.LongSupplier voteClock;

  /**
   * The slot of the most recent vote-pulse tick (CON7-2): the pulse and the forge tick both funnel
   * through {@link #onVoteTick}, so this is the freshest slot the service itself observed.
   */
  private final AtomicLong lastVotePulseSlot = new AtomicLong(-1L);

  /** Idempotence guard for {@link #startVotePulse}. */
  private final java.util.concurrent.atomic.AtomicBoolean votePulseStarted =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * How long an announcing-RB context is retained past its announce slot before pruning (slots).
   * Long past the vote window AND any plausible one-shot certification (the announcer must still be
   * bean's tip to certify); keeps {@code byRbHash} bounded on a long-running producer.
   */
  private static final long CONTEXT_RETENTION_SLOTS = 600;

  /**
   * Sign own votes ahead of the window and wake at its first instant ({@value
   * LeiosVotePresigner#PROPERTY}, default on; see {@link LeiosVotePresigner} for the measurement).
   * Off restores sign-at-the-window on the pulse exactly.
   */
  private volatile boolean votePresign = LeiosVotePresigner.enabledByProperty();

  /** The vote wake's spin window before its target, in ms (as the forge's, #71). */
  static final String VOTE_SPIN_PRE_PROPERTY = "bean.leios.vote.spinPreBoundaryMs";

  /** How far before voteFrom the wake releases own votes, in ms (default 0: never before). */
  static final String VOTE_LEAD_PROPERTY = "bean.leios.vote.leadMs";

  /** The largest accepted {@value #VOTE_LEAD_PROPERTY}. */
  static final long MAX_VOTE_LEAD_MILLIS = 50;

  /** How long past its target an armed wake keeps the pulse off its RB (then the pulse casts). */
  static final long WAKE_GRACE_MILLIS = 250;

  /**
   * {@value #VOTE_SPIN_PRE_PROPERTY}, default the forge's 15 ms (clears macOS's ~12 ms), clamped
   * to [0, 50] ms: it is a busy-spin of one core per RB, so a typo must not cost a second of CPU.
   */
  private volatile long voteSpinPreMillis =
      Math.max(
          0L,
          Math.min(
              50L,
              Long.getLong(
                  VOTE_SPIN_PRE_PROPERTY, BoundaryWait.DEFAULT_SPIN_PRE_BOUNDARY_MILLIS)));

  /** {@value #VOTE_LEAD_PROPERTY}, clamped to [0, {@value #MAX_VOTE_LEAD_MILLIS}]. */
  private volatile long voteLeadMillis = clampVoteLeadMillis(Long.getLong(VOTE_LEAD_PROPERTY, 0L));

  /** Clamp a configured lead to [0, {@value #MAX_VOTE_LEAD_MILLIS}] ms. */
  static long clampVoteLeadMillis(long millis) {
    return Math.max(0L, Math.min(MAX_VOTE_LEAD_MILLIS, millis));
  }

  /** Set the wake's spin window and lead at runtime (tests/ops); the lead is clamped. */
  void setVoteWakeTiming(long spinPreMillis, long leadMillis) {
    this.voteSpinPreMillis = Math.max(0L, spinPreMillis);
    this.voteLeadMillis = clampVoteLeadMillis(leadMillis);
  }

  /**
   * Cast at once when a closure lands inside its window ({@link #castOnClosureArrival}); {@code
   * -Dbean.leios.vote.castOnClosure=false} leaves such a closure to the next pulse tick, as before.
   */
  static final String CAST_ON_CLOSURE_PROPERTY = "bean.leios.vote.castOnClosure";

  /** Read once at construction from {@value #CAST_ON_CLOSURE_PROPERTY} (default true). */
  private volatile boolean castOnClosure =
      Boolean.parseBoolean(System.getProperty(CAST_ON_CLOSURE_PROPERTY, "true"));

  /** How long the closure trigger waits for its parallel signing before signing inline. */
  static final long CLOSURE_SIGN_WAIT_MILLIS = 100;

  /**
   * The single platform thread cast-on-closure decisions run on ({@code leios-vote-on-closure}),
   * started with the vote pulse and stopped with it; {@code null} before (no trigger).
   */
  private volatile java.util.concurrent.Executor closureCastExecutor;

  /** Test seam: run cast-on-closure decisions on {@code executor} (production: the pulse's). */
  void setClosureCastExecutor(java.util.concurrent.Executor executor) {
    this.closureCastExecutor = executor;
  }

  /** Casts started by a closure that landed inside its window. */
  private final AtomicLong closureTriggeredCasts = new AtomicLong();

  /** Arm/disarm cast-on-closure at runtime (tests/ops). */
  void setCastOnClosure(boolean enabled) {
    this.castOnClosure = enabled;
  }

  /** Casts started by a closure arrival (tests/ops). */
  long closureTriggeredCasts() {
    return closureTriggeredCasts.get();
  }

  /** Created on first use, so a service that never pre-signs starts no threads. */
  private LeiosVotePresigner presigner;

  /** The pulse's wall-clock slot source, for the window wake; {@code null} until the pulse runs. */
  private volatile java.util.function.LongSupplier voteWakeSlot;

  /** Casts that published pre-signed votes. */
  private final AtomicLong presignCasts = new AtomicLong();

  /** Pre-signatures discarded at the window (committee generation or message changed). */
  private final AtomicLong presignDiscarded = new AtomicLong();

  /**
   * EB hash → the wall-clock millis its closure was first deposited ({@link #noteClosureAcquired}),
   * so {@code seen2closure} reports the arrival, not the later moment a vote gate looked.
   */
  private final BoundedEbMap<Long> closureAcquiredMillis = new BoundedEbMap<>();

  /** Arm/disarm pre-signing at runtime (tests/ops). */
  void setVotePresign(boolean enabled) {
    this.votePresign = enabled;
  }

  /** Test seam: the pre-signer (signing executor, wake scheduler) instead of the default one. */
  synchronized void setVotePresigner(LeiosVotePresigner p) {
    this.presigner = java.util.Objects.requireNonNull(p, "presigner");
  }

  /** Test seam: the slot the window wake casts at (production: the vote pulse's slot clock). */
  void setVoteWakeSlot(java.util.function.LongSupplier slot) {
    this.voteWakeSlot = slot;
  }

  /** Casts that published pre-signed votes (tests/ops). */
  long presignCasts() {
    return presignCasts.get();
  }

  /** Pre-signatures discarded at the window (tests/ops). */
  long presignDiscarded() {
    return presignDiscarded.get();
  }

  /** Set when the pulse stops: no vote follows, so nothing is pre-signed or woken again. */
  private boolean presignerClosed;

  /** The pre-signer, created on first use; {@code null} once the vote pulse has stopped. */
  private synchronized LeiosVotePresigner presigner() {
    if (presignerClosed) {
      return null;
    }
    if (presigner == null) {
      presigner = new LeiosVotePresigner();
    }
    return presigner;
  }

  private synchronized void closePresigner() {
    presignerClosed = true;
    if (presigner != null) {
      presigner.close();
    }
  }

  /** Vote-pulse poll period — well under the 1-second live slot length. */
  static final long VOTE_PULSE_MILLIS = 250;

  /** Land this far AFTER a slot boundary — never before it, since voting early is not permitted. */
  private static final long PULSE_BOUNDARY_EPSILON_MILLIS = 5;

  /** Floor, so a boundary that is now or already past cannot turn the pulse into a busy loop. */
  private static final long MIN_PULSE_SLEEP_MILLIS = 5;

  /**
   * How long the vote pulse should sleep given {@code millisToBoundary} until the next slot starts.
   *
   * <p>A certificate freezes the instant a node's verified weight first crosses tau, so inclusion
   * is a sub-second arrival race. The vote window opens ON a slot boundary ({@code announce+3}),
   * but a flat {@value #VOTE_PULSE_MILLIS} ms sleep evaluates the gate at an arbitrary phase — a
   * uniform 0-{@value #VOTE_PULSE_MILLIS} ms delay, mean ~125 ms, given away on every vote.
   * Measured cast offsets bear that out: p50 149 ms, essentially all quantization rather than
   * network or closure cost.
   *
   * <p>The sleep is still capped at the old cadence, so behaviour away from a boundary is unchanged
   * and the pulse can never become slower; only the last hop before a boundary is shortened to land
   * just after it.
   */
  static long pulseSleepMillis(long millisToBoundary) {
    if (millisToBoundary <= 0) {
      return MIN_PULSE_SLEEP_MILLIS; // boundary is now or past: re-evaluate promptly
    }
    long aligned = millisToBoundary + PULSE_BOUNDARY_EPSILON_MILLIS;
    return Math.max(MIN_PULSE_SLEEP_MILLIS, Math.min(VOTE_PULSE_MILLIS, aligned));
  }

  /**
   * WP14: a missed window classified more than this many slots after its deadline is catch-up
   * backlog (never actionable), not a fresh gate miss. ~12× the 5-slot vote window.
   */
  static final long FRESH_SKIP_HORIZON_SLOTS = 60;

  /**
   * Publish this bean's own votes as ONE batch per vote instead of one batch for all of them
   * ({@code -Dcardano.bean.leios.vote.splitBatches}). Default OFF — today's behaviour
   * byte-for-byte.
   *
   * <p><b>Why the experiment exists.</b> On 2026-09-01 this bean's six seats signed at 78.4 / 54.1
   * / 32.4 / 27.0 / 18.9 / 16.2 percent of epoch-103 certificates — strictly monotone in the order
   * the votes are cast (rank correlation −1.0 over 141 batches, every one of them complete and in
   * the same order). It is position, not stake: the cast order is not weight order, and the seat
   * with the MOST stake of the six sits second and signs 24 points below the seat ahead of it.
   *
   * <p><b>What it is expected to show — and the honest prediction is "nothing".</b> Every per-batch
   * cap has been ruled out: {@code LeiosRelayStore.publishOwnVotes} appends the whole list
   * atomically with no bound, six votes are ~840 bytes against a 131072-byte relay carry budget,
   * and neither {@code LeiosVoteTally.offer} nor {@code EbCertifier.offer} refuses a post-quorum
   * vote. What DOES close is {@code certificate()}, which finalizes when quorum is reached, so a
   * vote verified after that moment is simply absent. Splitting the batch does not get any vote
   * verified earlier — it adds message overhead — so it should NOT move the gradient. It is worth
   * running precisely because it is cheap and falsifiable: if the gradient flattens, the cause is
   * per-batch handling somewhere not yet found, and every conclusion above is wrong.
   */
  private volatile boolean splitVoteBatches =
      Boolean.getBoolean("cardano.bean.leios.vote.splitBatches");

  /**
   * Decline a leader slot whose plain RB would end an open EB
   * ({@code -Dcardano.bean.leios.forge.declinePlainRb}). Default OFF, which matches upstream:
   * {@code decideLeiosCertify} in ouroboros-consensus {@code NodeKernel/Forge.hs} returns
   * {@code Nothing} when no certificate is ready, and the forge then builds a plain RB (which may
   * announce its own EB). ON restores the commit-817aafd66 policy: with the parent announced and
   * its closure held, give up the slot rather than end the EB. Live evidence (darwin-2
   * {@code led-slot-outcomes-leios.csv}, reason {@code forge_veto}, 2026-10-27): that policy
   * declined 74 of 127 leader slots from 05:00 to 12:55Z, and 163 of 174 from 12:55Z under a tx
   * flood.
   */
  private volatile boolean declinePlainRb =
      Boolean.getBoolean("cardano.bean.leios.forge.declinePlainRb");

  /** Set the open-EB decline at runtime (tests/ops). */
  void setDeclinePlainRb(boolean enabled) {
    this.declinePlainRb = enabled;
  }

  /** Arm/disarm the batch-split experiment at runtime (tests/ops). */
  void setSplitVoteBatches(boolean enabled) {
    this.splitVoteBatches = enabled;
  }

  /** The override property of the reachable-quorum EB gate (default ON, like upstream). */
  public static final String EB_REQUIRES_REACHABLE_QUORUM_PROPERTY =
      "cardano.bean.leios.forge.ebRequiresReachableQuorum";

  /**
   * No EB while the committee cannot reach a quorum (rc-2026w45, ouroboros-consensus {@code
   * 1f2984cc}). Default ON, as upstream; {@code
   * -Dcardano.bean.leios.forge.ebRequiresReachableQuorum=false} is the explicit override that
   * announces EBs whenever there is overflow, as before w45.
   */
  private volatile boolean ebRequiresReachableQuorum =
      !"false".equalsIgnoreCase(System.getProperty(EB_REQUIRES_REACHABLE_QUORUM_PROPERTY));

  /** Announcements the reachable-quorum gate held back (an overflow that would have announced). */
  private final AtomicLong ebsHeldNoQuorum = new AtomicLong();

  /** The epoch the gate last logged for, so it speaks once per epoch. */
  private final AtomicLong ebQuorumGateLoggedEpoch = new AtomicLong(Long.MIN_VALUE);

  /** 0 while the last gate evaluation found the quorum unreachable, 1 otherwise. */
  private volatile int ebQuorumReachableGauge = 1;

  /** Set the reachable-quorum gate at runtime (tests/ops). */
  void setEbRequiresReachableQuorum(boolean enabled) {
    this.ebRequiresReachableQuorum = enabled;
  }

  /** EB announcements the reachable-quorum gate held back since boot. */
  public long ebsHeldNoReachableQuorum() {
    return ebsHeldNoQuorum.get();
  }

  /**
   * Whether the keyed seats of {@code state} hold at least the quorum threshold {@code
   * tauNum/tauDen} of the total active stake: upstream's {@code leiosQuorumPossible}
   * (ouroboros-consensus {@code 1f2984cc}, {@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:891-899}):
   * {@code sum [seatWeight seat | seat <- seats, SJust _ <- [seatVKey seat]] >= quorumThreshold}.
   * A keyed seat is one holding a usable {@code leios_key} (anything but {@link
   * #KEYLESS_SEAT_KEY}); the weight is the seat's share of the total active stake, so the test is
   * the exact integer comparison {@code keyedStake * tauDen >= tauNum * total} (non-strict, as
   * upstream's {@code >=}). A committee with no seat reaches nothing. A total of 0 cannot be
   * judged and counts as reachable (never holds an EB back on no evidence).
   */
  static boolean keyedSeatsReachQuorum(CommitteeState state, long tauNum, long tauDen) {
    LeiosCommittee committee = state.committee();
    long total = committee.totalActiveStake();
    if (total <= 0) {
      return true;
    }
    BigInteger keyed = BigInteger.ZERO;
    for (LeiosCommittee.Member m : committee.members()) {
      if (!Arrays.equals(state.committeeKeys().get(m.voterId()), KEYLESS_SEAT_KEY)) {
        keyed = keyed.add(BigInteger.valueOf(m.stake()));
      }
    }
    return keyed.multiply(BigInteger.valueOf(tauDen))
            .compareTo(BigInteger.valueOf(tauNum).multiply(BigInteger.valueOf(total)))
        >= 0;
  }

  /**
   * Whether the reachable-quorum gate forbids an EB at {@code slot}: the committee derived for the
   * slot's epoch cannot reach τ with its keyed seats. A committee that is not (yet) the slot
   * epoch's (the refresher polls) is not judged: the gate holds only on evidence.
   */
  private boolean quorumUnreachableAt(long slot) {
    if (!ebRequiresReachableQuorum) {
      return false;
    }
    CommitteeState state = committeeState;
    if (!state.validForEpoch(slotToEpoch.applyAsLong(slot))) {
      return false;
    }
    LeiosParams p = paramsAt(slot);
    boolean reachable = keyedSeatsReachQuorum(state, p.tauNum(), p.tauDen());
    ebQuorumReachableGauge = reachable ? 1 : 0;
    return !reachable;
  }

  /**
   * w45a: the bytes the mempool reserves for one endorser block at {@code slot}: upstream's {@code
   * ebCapacityTxMeasure} / {@code mempoolEbReservation} ({@code
   * Shelley/Ledger/Mempool.hs:1010-1012}), i.e. {@code sizeEbTx} while a quorum is reachable and 0
   * (Praos sizing) when the keyed seats cannot reach it. Side-effect free (unlike the forge gate,
   * no metric moves). A committee not yet derived for the slot's epoch is not judged: the
   * reservation stands, as at boot.
   */
  public long mempoolEbReservationAt(long slot) {
    LeiosParams p = paramsAt(slot);
    if (ebRequiresReachableQuorum) {
      CommitteeState state = committeeState;
      if (state.validForEpoch(slotToEpoch.applyAsLong(slot))
          && !keyedSeatsReachQuorum(state, p.tauNum(), p.tauDen())) {
        return 0L;
      }
    }
    return p.sizeEbTx();
  }

  /** w45a: the governed ranking-block size at {@code slot}. */
  public long rankingBlockBytesAt(long slot) {
    return paramsAt(slot).sizeRb();
  }

  private volatile Runnable committeeChangeListener = () -> {};

  /** w45a: called after every committee refresh (epoch boundary), outside the committee lock. */
  public void setCommitteeChangeListener(Runnable listener) {
    this.committeeChangeListener = java.util.Objects.requireNonNull(listener);
  }

  /** Count the held announcement and say so once per epoch. */
  private void noteEbHeldNoQuorum(long slot, int overflowTxs) {
    ebsHeldNoQuorum.incrementAndGet();
    long epoch = slotToEpoch.applyAsLong(slot);
    if (ebQuorumGateLoggedEpoch.getAndSet(epoch) != epoch) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios: no EB in epoch {0}: the keyed committee seats hold less than the quorum"
              + " threshold, so no EB could certify (rc-2026w45 leiosQuorumPossible; first at"
              + " slot {1}, {2} overflow txs stay in the mempool). Override:"
              + " -D{3}=false",
          epoch,
          slot,
          overflowTxs,
          EB_REQUIRES_REACHABLE_QUORUM_PROPERTY);
    }
  }

  /**
   * The offer counters (W43-OPS-2) as Prometheus text: offers sent to peers and offers withheld by
   * the minimum offer lead, read from the demo relay store (zero when the demo wire is off).
   */
  String offerMetricsText() {
    LeiosRelayStore ds = this.demoStore;
    return "# HELP bean_leios_offers_sent_total Leios EB body and closure offers sent to peers\n"
        + "# TYPE bean_leios_offers_sent_total counter\n"
        + "bean_leios_offers_sent_total "
        + (ds == null ? 0 : ds.offersSent())
        + "\n"
        + "# HELP bean_leios_offers_held_by_lead_total Leios EB offers withheld because the block"
        + " is less than the minimum offer lead above the immutable tip\n"
        + "# TYPE bean_leios_offers_held_by_lead_total counter\n"
        + "bean_leios_offers_held_by_lead_total "
        + (ds == null ? 0 : ds.offersHeldByLead())
        + "\n";
  }

  /** Export the gate's counter and gauge, and the offer counters, on {@code /metrics}. */
  public com.zw3rk.bean.node.perf.MetricsSections.Registration registerQuorumGateMetrics() {
    var offers =
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register("leios-offers", this::offerMetricsText);
    var gate = registerQuorumGateSection();
    return () -> {
      offers.close();
      gate.close();
    };
  }

  private com.zw3rk.bean.node.perf.MetricsSections.Registration registerQuorumGateSection() {
    return com.zw3rk.bean.node.perf.MetricsSections.shared()
        .register(
            "leios-eb-quorum-gate",
            () ->
                "# HELP bean_leios_eb_held_no_quorum_total EB announcements held back because the"
                    + " keyed committee seats cannot reach the quorum threshold\n"
                    + "# TYPE bean_leios_eb_held_no_quorum_total counter\n"
                    + "bean_leios_eb_held_no_quorum_total "
                    + ebsHeldNoQuorum.get()
                    + "\n"
                    + "# HELP bean_leios_eb_quorum_reachable 1 when the keyed committee seats"
                    + " reach the quorum threshold at the last EB decision, else 0\n"
                    + "# TYPE bean_leios_eb_quorum_reachable gauge\n"
                    + "bean_leios_eb_quorum_reachable "
                    + ebQuorumReachableGauge
                    + "\n");
  }

  /**
   * Per-seat count of this bean's own votes that reached its own tally BEFORE / AFTER its own
   * certificate for that RB was finalized. A vote in the "after" bucket is valid, correctly signed,
   * and absent from the certificate — the loss the batch-position gradient describes, measured on
   * the one node we can observe rather than inferred from a peer's bitfield.
   */
  private final Map<Integer, AtomicLong> ownVotesBeforeOwnCert = new ConcurrentHashMap<>();

  private final Map<Integer, AtomicLong> ownVotesAfterOwnCert = new ConcurrentHashMap<>();

  /** Producer-side vote egress for the status line; empty when the demo store is absent. */
  private String egressStatusFragment() {
    LeiosRelayStore store = this.demoStore;
    return store == null ? "vote-egress: n/a" : store.egressStatus();
  }

  /**
   * The offer book, when multi-peer offer intake is armed — read only for the status line.
   *
   * <p>This is the direct health metric of the intake: it is how much positive (point, peer)
   * provenance the notify-only links actually delivered. It degrades visibly when they wedge, and
   * without it a starved intake is indistinguishable from a healthy one, because the ladder's blind
   * fallback keeps working either way.
   */
  private volatile com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook;

  /**
   * The vote-dedup gate, for the status line.
   *
   * <p>The gate exists because the notify-only intake links subscribe to ~13 peers, so without it
   * every vote batch would be re-broadcast to every downstream subscriber once per link. That is
   * the amplification the gate prevents — and until now nothing rendered its counters anywhere:
   * {@code status()} was called only from tests, so {@code vote-dedup:} never once reached the log.
   * The gate was therefore working invisibly, and "the counter never printed" was mistaken for
   * possible evidence that it was not firing. An instrument nobody can read is not an instrument.
   */
  private volatile com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate voteDedup;

  /** Attach the offer book for the status line ({@code null} omits the fragment). */
  public void setOfferBook(
      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook) {
    this.offerBook = offerBook;
  }

  /** Attach the vote-dedup gate for the status line ({@code null} omits the fragment). */
  public void setVoteDedupGate(
      com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate gate) {
    this.voteDedup = gate;
  }

  /** Per-seat own-vote placement relative to our own certificate close, for the status line. */
  String ownVotePlacement() {
    java.util.TreeSet<Integer> seats = new java.util.TreeSet<>();
    seats.addAll(ownVotesBeforeOwnCert.keySet());
    seats.addAll(ownVotesAfterOwnCert.keySet());
    if (seats.isEmpty()) {
      return "none-yet";
    }
    StringBuilder sb = new StringBuilder();
    for (int seat : seats) {
      long before = ownVotesBeforeOwnCert.getOrDefault(seat, new AtomicLong()).get();
      long after = ownVotesAfterOwnCert.getOrDefault(seat, new AtomicLong()).get();
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(seat).append(':').append(before).append('/').append(before + after);
    }
    return sb.toString();
  }

  /** WP14: the periodic 🌿 status cadence — the line used to print only on committee refresh. */
  static final long STATUS_LOG_EVERY_MILLIS = 60_000;

  /** Wall-clock millis of the last periodic status line (0 = not yet armed). Pulse-thread only. */
  private long lastStatusLogMillis;

  /** This bean's own pool: its id and its derived BLS voting secret key. */
  // Package-private (not private) purely as a test seam: the w32 committee's seat ORDER and
  // per-seat
  // KEY are the two things that rework changes, and they are not observable through the public
  // surface. Mirrors the existing LeiosCommittee.select(..., SeatOrder) seam.
  record LocalPool(byte[] poolId, BigInteger votingSecretKey) {}

  /**
   * One epoch's committee snapshot: the selected {@link LeiosCommittee}, the public key of each
   * member (indexed by voter_id — the pool-id-derived demo scheme, the seat order the respin cert
   * bitfield names), and this bean's own pools that are on the committee. Immutable — a {@link
   * #refreshCommittee} builds a whole new instance and swaps the {@code volatile} reference, so a
   * reader either sees the entire old or entire new committee, never a torn mix.
   *
   * <p><b>{@code generation} is the identity every piece of per-RB state is stamped with.</b> It
   * starts at 0 and increments by exactly one per EFFECTIVE replacement, so two snapshots can be
   * ORDERED and not merely told apart. Object identity cannot do that, and the difference is not
   * academic: a delayed thread holding a pre-refresh snapshot handed it to a context, identity said
   * "different", and the context was dragged BACKWARDS onto the superseded committee — discarding
   * the tally the current committee had already built. A number that only ever grows makes "older"
   * a decidable question at every consumer.
   *
   * <p>The generation is deliberately NOT part of {@link #sameEffectiveState}: no vote depends on
   * it, and folding it into the comparison would make every rebuilt snapshot look different and
   * churn the committee on every poll.
   *
   * <p><b>{@code sourceEpoch} is the epoch this committee was DERIVED FOR</b>, and it carries THE
   * INVARIANT of this class: <b>a node may cast a vote or return a certificate only when {@code
   * committeeState.sourceEpoch == slotToEpoch(operationSlot)}.</b> A generation orders two
   * committees against each other but says nothing about which slots they are valid for, and that
   * gap is a live defect: {@link LeiosCommitteeRefresher} is driven by a 15-second poll, so for up
   * to a poll interval after an epoch boundary the committee "in force" is the PREVIOUS epoch's.
   * Winning a slot in the new epoch during that window used to hand the forge the old epoch's
   * certificate — which every peer validates against the NEW epoch's committee and rejects, losing
   * the leader slot. The lifecycle lock reports that sequence as perfectly linearizable, which is
   * exactly why the generation alone cannot catch it.
   *
   * <p>Like the generation, {@code sourceEpoch} is deliberately NOT part of {@link
   * #sameEffectiveState}: no vote depends on it, and folding it in would make every boundary an
   * "effective change" that discards in-flight tallies for a committee that did not move.
   */
  record CommitteeState(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      List<LocalPool> localPools,
      long sourceEpoch,
      long firstEpoch,
      long generation,
      byte[] committeeFingerprint) {
    CommitteeState {
      committeeFingerprint = committeeFingerprint.clone();
    }

    /**
     * The epochs this committee CONTENT is valid for run from {@code firstEpoch} (the epoch it was
     * first installed for) to {@code sourceEpoch} (the epoch it was last re-derived for). A
     * byte-identical re-derivation relabels {@code sourceEpoch} and keeps {@code firstEpoch}, so a
     * certificate for a parent of an earlier epoch in that range still verifies at a peer.
     */
    boolean validForEpoch(long epoch) {
      return firstEpoch <= epoch && epoch <= sourceEpoch;
    }

    /** The same committee, stamped with the generation {@link #refreshCommittee} installs it as. */
    CommitteeState withGeneration(long generation) {
      return new CommitteeState(
          committee,
          committeeKeys,
          localPools,
          sourceEpoch,
          firstEpoch,
          generation,
          committeeFingerprint);
    }

    /**
     * The same committee and the SAME generation, re-labelled for the epoch it has now been
     * re-derived for. The relabel path: an epoch boundary that produces a byte-identical committee
     * is not an effective change (nothing a vote depends on moved), but leaving the old epoch label
     * on it would keep {@link #certifyFor} and the vote cast refusing every slot in the new epoch.
     */
    CommitteeState withSourceEpoch(long sourceEpoch) {
      return new CommitteeState(
          committee,
          committeeKeys,
          localPools,
          sourceEpoch,
          firstEpoch,
          generation,
          committeeFingerprint);
    }

    /**
     * This bean's local (seated, keyed) pool with that id, or empty if it holds no votable seat.
     */
    Optional<LocalPool> localPool(byte[] poolId) {
      for (LocalPool pool : localPools) {
        if (Arrays.equals(pool.poolId(), poolId)) {
          return Optional.of(pool);
        }
      }
      return Optional.empty();
    }
  }

  /**
   * Whether two committee snapshots are the same in every way a vote depends on — the test {@link
   * #refreshCommittee} uses to decide "nothing to swap".
   *
   * <p>Comparing {@code committee().members()} alone is NOT sufficient, and the shortfall is
   * consensus-critical. A {@link LeiosCommittee.Member} is only {@code (poolId, stake, voterId)},
   * so three things move underneath an unchanged seat table:
   *
   * <ul>
   *   <li><b>Seat keys.</b> A pool re-registering with a different — or absent — {@code leios_key}
   *       keeps its stake and its seat. This is the live failure: BEAN1/2/4/5 lost their key to a
   *       metadata-only re-registration, and a members-only comparison would have kept signing and
   *       verifying with a key no longer on chain.
   *   <li><b>This bean's own signing keys.</b> {@code localPools} is what decides which of our
   *       pools may vote at all; a seat going keyless must remove it.
   *   <li><b>The quorum denominator.</b> {@link LeiosVoteTally} divides by {@code totalActiveStake}
   *       for the exact τ comparison, and stake OUTSIDE the seated set moves it without touching
   *       any member. Signer stake 300 clears τ=3/4 against 400 and fails against 401, so a stale
   *       denominator can certify what the network rejects.
   * </ul>
   *
   * <p>Byte arrays are compared by CONTENT: {@code byte[]} has reference equality, so the record's
   * generated {@code equals} would report every rebuilt snapshot as different and defeat the no-op.
   */
  private static boolean sameEffectiveState(CommitteeState a, CommitteeState b) {
    LeiosCommittee ca = a.committee();
    LeiosCommittee cb = b.committee();
    if (!ca.members().equals(cb.members())
        || ca.totalActiveStake() != cb.totalActiveStake()
        || ca.committeeStake() != cb.committeeStake()) {
      return false;
    }
    if (a.committeeKeys().size() != b.committeeKeys().size()) {
      return false;
    }
    for (int i = 0; i < a.committeeKeys().size(); i++) {
      if (!Arrays.equals(a.committeeKeys().get(i), b.committeeKeys().get(i))) {
        return false;
      }
    }
    if (a.localPools().size() != b.localPools().size()) {
      return false;
    }
    for (int i = 0; i < a.localPools().size(); i++) {
      LocalPool pa = a.localPools().get(i);
      LocalPool pb = b.localPools().get(i);
      if (!Arrays.equals(pa.poolId(), pb.poolId())
          || !java.util.Objects.equals(pa.votingSecretKey(), pb.votingSecretKey())) {
        return false;
      }
    }
    return true;
  }

  /**
   * WP16-instr: a per-RB tally snapshot for the status line + the why-not-quorum breakdown. {@code
   * resolved} is the count of votes that reached a signature check on this tally — the denominator
   * the unrecoverable / invalid counts are rates OF, without which those two are bare
   * numbers on the 🌿 line and "3 invalid" reads the same at 4 votes and at 4000.
   */
  private record TallyStat(
      int signers, int resolved, int unrecoverable, int invalid, double fraction) {}

  /**
   * A certificate together with the committee generation it was aggregated under.
   *
   * <p>The generation is deliberate redundancy — the {@link GenerationTally} that holds it already
   * knows its own generation. Carrying it ON the certificate makes the association auditable at the
   * one place it is consumed ({@link #certifyFor}), where the cost of getting it wrong is a block
   * every peer rejects and the cost of the extra field is eight bytes.
   */
  private record ReadyCertificate(long generation, byte[] encoded) {}

  /**
   * Everything an {@link RbContext} owns that belongs to ONE committee generation: the committee
   * snapshot itself, the tally collecting that generation's votes, the set of this bean's pools
   * that have already cast under it, and the certificate (if any) aggregated from it.
   *
   * <p>They are one object because they are one fact. Held as four separate fields they drifted
   * apart — a certificate outlived the tally that produced it, a local-vote guard outlived the seat
   * numbering it was about — and each drift is a defect this type exists to make unrepresentable.
   * Advancing a generation REPLACES the whole record; no field is ever nulled in place, so no
   * reader can observe a half-swapped generation.
   *
   * <p>Mutable in two places by design: {@code tally} is driven in place ({@link
   * LeiosVoteTally#offer}) and {@code localVoted} is added to. Both are confined to the owning
   * {@link RbContext}'s monitor.
   */
  private record GenerationTally(
      CommitteeState state,
      LeiosVoteTally tally,
      Set<String> localVoted,
      ReadyCertificate certificate) {

    /** A fresh, empty generation bound to {@code state}. */
    static GenerationTally freshFor(CommitteeState state, byte[] rbHash, long tauNum, long tauDen) {
      // The fingerprint is computed once per committee build, not once per RB tally.
      return new GenerationTally(
          state,
          new LeiosVoteTally(
              state.committee(),
              state.committeeKeys(),
              rbHash,
              tauNum,
              tauDen,
              state.committeeFingerprint()),
          new java.util.HashSet<>(),
          null);
    }

    /** The same generation, now carrying its assembled certificate. */
    GenerationTally withCertificate(byte[] encoded) {
      return new GenerationTally(
          state, tally, localVoted, new ReadyCertificate(state.generation(), encoded));
    }

    /**
     * The same generation re-labelled onto {@code state} — the SAME committee, the same generation,
     * only a new {@code sourceEpoch}. The tally, the local-vote guard and the certificate are
     * carried over UNTOUCHED: the committee bytes, keys, weights and denominator are identical, so
     * every one of them is still exactly as valid as it was a moment ago and rebuilding them would
     * be pure churn. What must not survive is the old epoch label INSIDE a live context, which
     * would make the context internally contradictory — its committee re-derived for epoch E+1
     * while the state it names still says E.
     */
    GenerationTally relabelled(CommitteeState state) {
      return new GenerationTally(state, tally, localVoted, certificate);
    }
  }

  /**
   * One announcing RB's respin voting context: the announcing RB header hash (the vote binding),
   * its slot, the announced EB, and the generation-owned voting state ({@link GenerationTally}).
   *
   * <p><b>THE INVARIANT.</b> Every mutable field of an {@code RbContext} — its tally, its ready
   * certificate, and its local-vote guard — belongs to exactly ONE monotonically increasing
   * committee generation, and no operation may consume or publish it under another generation. All
   * three live inside {@link #gen}, which is replaced whole under this object's monitor; that is
   * what makes the invariant hold by construction rather than by discipline.
   *
   * <p><b>LOCK ORDER: {@code committeeLifecycle} → this monitor, NEVER the reverse.</b> Every entry
   * point that reaches a context already holds the lifecycle read lock (or, for the refresh, the
   * write lock), and nothing inside this class acquires the lifecycle lock. Inverting the order
   * would let a refresh waiting on the write lock sit behind a context monitor held by a thread
   * waiting on the read lock. The {@code LeiosRelayStore} monitor is in neither path — a vote is
   * published by a lock-free append, so no thread ever holds a store lock and a lifecycle lock at
   * the same time, in either order.
   *
   * <p><b>An own vote is TWO operations against this monitor, deliberately:</b> {@link
   * #reserveOwnIfFirst} (under the read lock that chose the seat, and that the bytes are published
   * under) and {@link #applyOwnIfCurrent} (as the published batch's ORDERED DELIVERY). The tally is
   * order-dependent, so our own vote has to enter it at the position the batch was published at,
   * not at the position it was signed at.
   *
   * <p>The window-observational fields below are deliberately OUTSIDE the generation: they describe
   * what the vote gate saw during this RB's window, which is a property of the RB, not of whichever
   * committee happened to be in force. Resetting them on a reseat would silently re-open windows
   * the sweep had already classified.
   */
  static final class RbContext {
    final long announceSlot;
    final byte[] rbHash;
    final byte[] ebHash;
    final long tauNum;
    final long tauDen;

    /**
     * The generation-owned state. NEVER null, and never partially replaced: {@link #advanceTo}
     * swaps in a complete new one. Guarded by this object's monitor — including the read in {@link
     * #certificateFor}, which used to be two unguarded reads of a {@code volatile} field and became
     * a forge-path NPE the moment certificates started being cleared.
     */
    private GenerationTally gen;

    // WP5/WP8 observability: what the vote gate saw during this RB's window, so a missed window
    // is classified ONCE at deadline passage (tip-not-announcer / no-closure / window-missed /
    // no-local-seat) and the live 🌿 status is never blind. Volatile flags written by the
    // pulse/forge threads; the classification itself is a compare-and-set so concurrent sweeps
    // never double-count. NOT generation-scoped — see the class comment.
    volatile boolean sawTipMatchInWindow;
    volatile boolean sawClosureInWindow;
    volatile boolean noLocalSeatObserved;
    volatile boolean votedLocally;
    final java.util.concurrent.atomic.AtomicBoolean classified =
        new java.util.concurrent.atomic.AtomicBoolean();

    // Vote-time closure check state (also window-observational, not generation-scoped — same
    // reasoning as the block above). closureCheckStarted is true only while a check is in flight,
    // so the vote pulse and the forge thread never run two checks at once and a caller never
    // blocks. Below W42 the published outcome is kept for the rest of the RB. Under W42 it is
    // reused only while the enacted protocol major has the same parity as closureCheckMajor, which
    // is the major captured when that check started. The major and the outcome are published
    // together under this object's monitor. closureInvalidObserved is the ENFORCE-path signal the
    // sweep classifies "closure-invalid" from; MONITOR never sets it, and a later ENFORCE re-check
    // that is VALID clears it.
    final java.util.concurrent.atomic.AtomicBoolean closureCheckStarted =
        new java.util.concurrent.atomic.AtomicBoolean();
    volatile LeiosVoteClosureCheck.Outcome closureCheckOutcome;
    volatile int closureCheckMajor;
    volatile boolean closureInvalidObserved;

    /** ZD81: a MONITOR check for this context is queued or running on the monitor worker. */
    final java.util.concurrent.atomic.AtomicBoolean monitorCheckQueued =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** An ENFORCE pre-window check was handed to the pre-check worker (at most once). */
    final java.util.concurrent.atomic.AtomicBoolean precheckSubmitted =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** Released when the pre-window check finished or was dropped; awaited only if submitted. */
    final java.util.concurrent.CountDownLatch precheckDone =
        new java.util.concurrent.CountDownLatch(1);

    /**
     * Selected-fork ledger from the first in-window tick while the tip was this announcing RB. The
     * handle is immutable, so the post-deadline check revalidates that UTxO. Null until that tick,
     * when the check supplies no snapshot, and again once this context is pruned.
     *
     * <p>Holding it does not pin store state. {@link LedgerHandle} keeps an immutable overlay chain
     * and one shared {@code SettledStore} reference ({@code head} / {@code settled}; {@code
     * settled()} returns that same backing). It has no {@code close} and no refcount. LSM reads are
     * lock-free and the only lock is the store's single-writer directory lock, so a handle does not
     * keep a run file open; compaction still drops superseded runs. The overlay diffs stay
     * reachable only while this field does. {@code byRbHash} is the only long-lived owner; {@link
     * #sweepMissedWindows} nulls the field when it prunes the context.
     *
     * <p>LEI35-1: capturing this handle through {@link LeiosVoteClosureCheck#announcerLedger()}
     * also pins the announcer's protocol parameters and governance state beside it in the check
     * (the gate's {@code AnnouncerLedger}), so the delayed {@link #closureCheckOnce} closure check
     * judges the announcing RB's rules rather than the moved tip's. Handles the gate never pinned
     * fall back to the live suppliers.
     */
    volatile LedgerHandle voteLedger;

    /** Wall-clock millis of the first in-window pulse that found no announcer state; 0 if none. */
    volatile long announcerWaitStartMillis;

    /** Set once the window closed with the announcer state never available (counted once). */
    /**
     * Sticky: the selected tip left this announcer while the exact state was still awaited. Taken
     * during the wait (each sweep tick), not at classification time, when the tip may have moved
     * for unrelated reasons long after.
     */
    volatile boolean tipMovedWhileAwaitingState;

    final java.util.concurrent.atomic.AtomicBoolean announcerNeverReadyCounted =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** BF-6: the vote gate asked the durable closure store for this EB once already. */
    final java.util.concurrent.atomic.AtomicBoolean storedClosureAsked =
        new java.util.concurrent.atomic.AtomicBoolean();

    // P1 cast decomposition. A cast that lands late can be late for three unrelated reasons, and
    // the single "now" on the cast line cannot tell them apart: we may have LEARNED of the RB late,
    // we may have learned in time but waited on the EB closure, or both may have been ready and the
    // pulse simply had not run yet. Measured offsets from window open were p50 149ms but p90
    // 2062ms, so the median and the tail are almost certainly different causes. Stamped once each,
    // first-writer-wins; 0 means "not yet".
    volatile long announceSeenMillis;
    volatile long closureHeldMillis;

    /**
     * This RB's own votes signed ahead of the window ({@link LeiosVotePresigner}), or {@code null}.
     * Taken at most once, by the cast that has passed every check; not generation-scoped, because
     * the cast itself compares the generation the signatures were made under.
     */
    final java.util.concurrent.atomic.AtomicReference<
            java.util.concurrent.CompletableFuture<LeiosVotePresigner.Signed>>
        presigned = new java.util.concurrent.atomic.AtomicReference<>();

    /** Pre-signing (and the window wake) was started for this RB; at most once. */
    final java.util.concurrent.atomic.AtomicBoolean presignStarted =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** The wall instant the armed window wake targets; 0 = no wake armed. */
    volatile long wakeTargetMillis;

    /** The armed wake has run its decision (or given up); the pulse decides this RB again. */
    volatile boolean wakeDone;

    /** Held by the one cast decision running for this RB ({@code tryVoteRespin}). */
    final java.util.concurrent.locks.ReentrantLock castDecision =
        new java.util.concurrent.locks.ReentrantLock();

    /** A closure arrival inside the window already triggered a cast for this RB (at most once). */
    final java.util.concurrent.atomic.AtomicBoolean closureTriggered =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The governed vote timing this EB was acquired under ({@link #voteTimingFor}): read from the
     * tip's parameters when its closure arrived, as upstream arms its vote timer on {@code
     * AcquiredEbTxs}. {@code null} until the closure is known to be acquired; first writer wins.
     */
    volatile LeiosVoteTiming acquiredVoteTiming;

    RbContext(
        long announceSlot,
        byte[] rbHash,
        byte[] ebHash,
        CommitteeState state,
        long tauNum,
        long tauDen,
        SeatEvidenceSource seatEvidence) {
      this.announceSlot = announceSlot;
      this.rbHash = rbHash;
      this.ebHash = ebHash;
      this.tauNum = tauNum;
      this.tauDen = tauDen;
      this.seatEvidence = seatEvidence;
      this.gen = GenerationTally.freshFor(state, rbHash, tauNum, tauDen);
    }

    /** WS93: the network evidence the certificate is restricted to; {@code null} = bean-local. */
    private final SeatEvidenceSource seatEvidence;

    /** The committee generation this context's tally, certificate and vote guard belong to. */
    synchronized long generation() {
      return gen.state().generation();
    }

    /** The epoch the committee this context's state names was derived for. */
    synchronized long sourceEpoch() {
      return gen.state().sourceEpoch();
    }

    /**
     * This context's committee fingerprint, precomputed when the state was built — the evidence and
     * tally cache checks read this instead of re-hashing the keys.
     */
    private synchronized byte[] committeeHash() {
      return gen.state().committeeFingerprint();
    }

    /**
     * Re-label this context's generation-owned state onto {@code current} — the SAME committee and
     * the SAME generation, re-derived for a new epoch. Nothing is rebuilt: see {@link
     * GenerationTally#relabelled}.
     *
     * <p>A generation mismatch is a no-op rather than a relabel. The relabel is only ever issued
     * for a committee that compared EQUAL to the one in force, so a context on a different
     * generation is not describing that committee at all, and forcing it onto one would be the
     * backwards rebind {@link #advanceTo} exists to refuse.
     */
    synchronized void relabelEpoch(CommitteeState current) {
      if (current.generation() == gen.state().generation()) {
        gen = gen.relabelled(current);
      }
    }

    /**
     * WP15 introspection: this RB's tally weight fraction (0.0–1.0), read under the context monitor
     * (the same one the offers mutate under) so the periodic status never tears a mid-mutation
     * tally read.
     */
    synchronized double tallyFraction() {
      return gen.tally().signedWeightFraction();
    }

    /** Accepted-vote count, read under the monitor (the test seam's coarse tally probe). */
    synchronized int tallySigners() {
      return gen.tally().collectedCount();
    }

    /** Whether a certificate is assembled for the generation this context currently holds. */
    synchronized boolean hasCertificate() {
      return gen.certificate() != null;
    }

    /** w44 adaptive endorsements: the accepted signers' weights, read under the monitor. */
    synchronized Map<String, Double> voterWeights() {
      return gen.tally().signerWeights();
    }

    /** WP16-instr: a torn-free snapshot of this RB's tally counters (read under the monitor). */
    synchronized TallyStat tallyStat() {
      LeiosVoteTally tally = gen.tally();
      return new TallyStat(
          tally.collectedCount(),
          tally.resolvedCount(),
          tally.unrecoverableCount(),
          tally.invalidCount(),
          tally.signedWeightFraction());
    }

    /**
     * Move this context onto {@code current}, MONOTONICALLY. Returns whether the caller may go on
     * to use this context under {@code current}: {@code false} for a superseded snapshot (its vote
     * must NOT be processed — neither against the old state it names nor against the newer tally it
     * does not belong to), {@code true} for the generation already held and for a newer one.
     *
     * <p><b>On an advance the whole generation is discarded</b>, under this monitor:
     *
     * <ul>
     *   <li>the tally, because it counted seats and weights of a committee that no longer exists;
     *   <li>any assembled certificate, because a peer validates it against the CURRENT committee
     *       and rejects the block that carries it — not certifying costs one opportunity,
     *       certifying wrongly costs every node that fetches the block;
     *   <li>the local-vote guard, because after a reseat this bean's earlier vote names a seat that
     *       now belongs to another pool, so it is not a vote in the new tally at all. Casting again
     *       is not equivocation: the BLS preimage is {@code 0x5820‖rbHash} alone, so the second
     *       vote carries the SAME signature and differs only in the unsigned {@code voter_id}; a
     *       peer dedups by recovered signer identity and can count the pool at most once.
     * </ul>
     *
     * <p>The lifecycle write lock already makes a backwards call unreachable from production code.
     * The guard stays because it states the invariant where it is enforced, and defends the next
     * caller that has not read the lock comment.
     */
    synchronized boolean advanceTo(CommitteeState current) {
      long held = gen.state().generation();
      if (current.generation() < held) {
        return false; // superseded snapshot — never consume or publish this context under it
      }
      if (current.generation() > held) {
        gen = GenerationTally.freshFor(current, rbHash, tauNum, tauDen);
      }
      return true;
    }

    /**
     * Offer a PEER vote to the generation {@code current} names and, on quorum, store the
     * generation-tagged certificate. Returns {@code true} iff this offer is the one that
     * <em>newly</em> finalized that certificate; a superseded {@code current} is rejected outright
     * by {@link #advanceTo} and the vote is not counted anywhere.
     */
    synchronized boolean offer(DemoLeiosNotify.Vote vote, CommitteeState current) {
      return offerJudged(vote, current).newQuorum();
    }

    /**
     * {@link #offer}, also saying whether the tally proved the vote's signature invalid for its
     * seat ({@link LeiosVoteTally.Judgement#INVALID_SIGNATURE}), which frees that seat of the demo
     * relay for one more vote. A superseded {@code current} judges nothing.
     */
    synchronized Offered offerJudged(DemoLeiosNotify.Vote vote, CommitteeState current) {
      if (!advanceTo(current)) {
        return Offered.NOT_JUDGED;
      }
      LeiosVoteTally.Judgement judged =
          gen.tally().judge(vote.rbHash(), vote.voterId(), vote.signature());
      boolean accepted = judged == LeiosVoteTally.Judgement.ACCEPTED;
      return new Offered(
          finalizeIfQuorum(accepted),
          judged == LeiosVoteTally.Judgement.INVALID_SIGNATURE,
          accepted);
    }

    /**
     * What {@link #offerJudged} did: a newly finalized certificate; a disproven signature; a vote
     * the tally fully verified and counted.
     */
    record Offered(boolean newQuorum, boolean invalidSignature, boolean accepted) {
      static final Offered NOT_JUDGED = new Offered(false, false, false);
    }

    /**
     * RESERVE one of THIS bean's own votes for {@code poolIdHex} — at most once per (pool, RB,
     * generation) — and sign it. <b>The tally is not touched.</b>
     *
     * <p>This is the first half of the own-vote split. The tally is ORDER-DEPENDENT (the first
     * accepted claimed seat owns the certificate bit), so this bean's own vote must enter it at the
     * position the batch carrying it was PUBLISHED at, not at the position it was signed at —
     * otherwise a peer batch published in between is tallied here in the opposite order from every
     * node that received both, and the certificate this bean assembles is one its peers reject. The
     * application is {@link #applyOwnIfCurrent}, run as the published batch's ordered delivery.
     *
     * <p>The guard lives here, inside the monitor, and not at the call site: consulted before the
     * offer it made every repair inside the rebind dead code, so after a reseat bean dropped its
     * own vote silently and could miss a quorum its own signature would have carried.
     *
     * <p>{@code sign} is invoked only when a vote will actually be cast — a BLS signature per pulse
     * tick for a pool that has already voted is pure waste — and under the monitor, so the vote it
     * produces cannot be built for one generation and offered into another.
     *
     * <p>The pool is marked HERE, on the reservation, and not on the tally's acceptance: the
     * reservation is what stops the next tick casting again before this one is applied, and by then
     * the bytes are on the wire, so re-casting could only re-diffuse the identical vote (the BLS
     * preimage is {@code 0x5820‖rbHash} alone — same signature, same seat, same bytes). Every way
     * the tally can refuse one of OUR votes is permanent for the generation anyway (the seat is
     * already claimed, or the signer is already counted), so nothing is lost by letting the mark
     * stand; a reseat clears the whole guard with the generation.
     */
    synchronized OwnVote reserveOwnIfFirst(
        CommitteeState current,
        String poolIdHex,
        java.util.function.Supplier<DemoLeiosNotify.Vote> sign) {
      if (!advanceTo(current) || gen.localVoted().contains(poolIdHex)) {
        return OwnVote.NOT_CAST;
      }
      DemoLeiosNotify.Vote vote = sign.get();
      gen.localVoted().add(poolIdHex);
      return new OwnVote(vote, gen.state().generation());
    }

    /**
     * APPLY a reserved own vote to the tally, at the published batch's position — the second half
     * of the split. Returns whether {@code reservedGeneration} is still the generation this context
     * holds, and whether this application newly finalized a certificate.
     *
     * <p>A generation mismatch DROPS the vote. The bytes are already on the wire and are perfectly
     * good there — they were published under the committee that assigned their seat — but this
     * context's tally now belongs to a committee that seats the pool elsewhere, so admitting them
     * would credit a signer at a seat the network no longer assigns. The reservation's mark went
     * with the old generation's state, so the next tick casts again under the new one, which is
     * what {@link #advanceTo} clears the guard for.
     */
    synchronized OwnApply applyOwnIfCurrent(DemoLeiosNotify.Vote vote, long reservedGeneration) {
      if (gen.state().generation() != reservedGeneration) {
        return OwnApply.SUPERSEDED;
      }
      // BATCH-POSITION instrumentation. The certificate is finalized the moment the tally reaches
      // quorum (finalizeIfQuorum), and every vote applied after that is absent from it — the only
      // surviving explanation for our seats' signing rate being strictly monotone in cast position
      // (78.4/54.1/32.4/27.0/18.9/16.2, rank correlation −1.0 over 141 complete batches). Report
      // whether this bean's OWN vote reached its own tally after its own certificate had already
      // closed; the caller records it per seat. That is the mechanism reproduced locally, on the
      // one node we can observe. RbContext is static, so the counters live on the service.
      boolean afterCert = gen.certificate() != null;
      boolean quorum = gen.tally().offerOwn(vote.rbHash(), vote.voterId(), vote.signature());
      return new OwnApply(true, finalizeIfQuorum(quorum), afterCert);
    }

    /**
     * A reserved own vote: {@code cast == null} ⇒ nothing was reserved; {@code generation} is the
     * committee generation whose seat table stamped it.
     */
    record OwnVote(DemoLeiosNotify.Vote cast, long generation) {
      static final OwnVote NOT_CAST = new OwnVote(null, -1L);
    }

    /**
     * The outcome of applying a reserved own vote: whether its generation is still the one in force
     * (a {@code false} disowns the batch), and whether it newly finalized a certificate.
     *
     * @param afterCert this vote reached the tally AFTER the certificate had already been
     *     finalized, so it cannot appear in that certificate's bitfield however valid it is.
     */
    record OwnApply(boolean current, boolean newQuorum, boolean afterCert) {
      static final OwnApply SUPERSEDED = new OwnApply(false, false, false);
    }

    /**
     * Assemble + stash this generation's certificate if {@code accepted} just took the tally to
     * quorum. Called under the monitor; returns whether the certificate was NEWLY finalized.
     */
    private boolean finalizeIfQuorum(boolean accepted) {
      if (!accepted || gen.certificate() != null || !gen.tally().hasQuorum()) {
        return false;
      }
      // WS93: with the evidence source wired, only bits network-adopted certificates prove — the
      // own bit sits at this node's LOCAL seat and is network-valid only where proven.
      Optional<LeiosCert> assembled =
          seatEvidence == null
              ? gen.tally().certificate()
              : seatEvidence
                  .evidenceFor(gen.state().sourceEpoch(), gen.state().committeeKeys())
                  .flatMap(gen.tally()::certificate);
      if (assembled.isEmpty()) {
        return false; // the tally declined to stand behind its own bitfield — fail closed
      }
      gen = gen.withCertificate(assembled.get().encode());
      return true;
    }

    /**
     * What the cert shadow takes from one RB's tally under this monitor: a small copy of the
     * accepted entries, the committee's local seats, and how long the monitor was held. The BLS
     * aggregation happens later, outside it.
     */
    record ShadowInput(
        LeiosVoteTally.FullSnapshot snapshot, java.util.Set<Integer> localSeats, long holdNanos) {}

    /**
     * SHADOW: snapshot the votes the unrestricted certificate would aggregate. Holds the monitor
     * for stake arithmetic and a map copy only. Null when the generation has no tally.
     */
    synchronized ShadowInput shadowInput() {
      long t0 = System.nanoTime();
      GenerationTally held = this.gen;
      if (held == null || held.tally() == null) {
        return null;
      }
      LeiosVoteTally.FullSnapshot snap = held.tally().fullSnapshot();
      java.util.Set<Integer> local = new java.util.TreeSet<>();
      for (LeiosCommittee.Member m : held.state().committee().members()) {
        if (held.state().localPool(m.poolId()).isPresent()) {
          local.add(m.voterId());
        }
      }
      return new ShadowInput(snap, local, System.nanoTime() - t0);
    }

    /** The full-vote snapshot for an opt-in embed, plus the signed-stake fraction at that instant. */
    record FullEmbedInput(LeiosVoteTally.FullSnapshot snapshot, double signedFraction) {}

    /**
     * The full-vote snapshot, only while this context still holds {@code currentGeneration}. A copy
     * under the monitor; the BLS aggregation and the verification run later, outside it.
     */
    synchronized FullEmbedInput fullEmbedInput(long currentGeneration) {
      GenerationTally held = this.gen;
      if (held == null
          || held.tally() == null
          || held.state().generation() != currentGeneration) {
        return null;
      }
      return new FullEmbedInput(held.tally().fullSnapshot(), held.tally().signedWeightFraction());
    }

    /**
     * Whether a certificate for {@code currentGeneration} is ready or its tally has reached quorum
     * (so one can be assembled, proven or full-vote, by the slot). Read-only: unlike {@link
     * #certificateFor} it never retries the assembly, so it is safe to ask ahead of the slot.
     */
    synchronized boolean certificateLikely(long currentGeneration) {
      GenerationTally held = this.gen;
      if (held == null || held.state().generation() != currentGeneration) {
        return false;
      }
      return held.certificate() != null || (held.tally() != null && held.tally().hasQuorum());
    }

    /**
     * The certificate to embed at {@code currentGeneration}, or empty.
     *
     * <p>ONE read of {@link #gen} under the monitor, then a clone of THAT reference. The previous
     * shape read the field twice outside any monitor — a null check and then a {@code clone()} — so
     * the forge could pass the check and dereference null on the very next line. That is an NPE on
     * the block-production path, which loses a leader slot, and it is exactly the failure a
     * certificate-clearing rebind makes live.
     *
     * <p>All three generations must agree — the context's, the caller's and the certificate's own.
     * The third is redundant given the first two; it is checked anyway because it is the only one
     * that speaks about the bytes actually being handed to the forge.
     */
    synchronized Optional<byte[]> certificateFor(long currentGeneration) {
      GenerationTally held = this.gen;
      ReadyCertificate ready = held.certificate();
      if (ready == null && held.tally() != null && held.tally().hasQuorum()) {
        // CON4-2: quorum arrived while the evidence CertRB was still volatile, so the finalize
        // on the vote path declined to assemble; the immutable tip may have advanced since.
        // Retry assembly now that the evidence may have settled, before reporting no certificate.
        finalizeIfQuorum(true);
        held = this.gen;
        ready = held.certificate();
      }
      if (ready == null
          || held.state().generation() != currentGeneration
          || ready.generation() != currentGeneration) {
        return Optional.empty();
      }
      return Optional.of(ready.encoded().clone());
    }
  }

  private LeiosProducerService(
      CommitteeState initialState,
      java.util.function.LongUnaryOperator slotToEpoch,
      List<byte[]> localPoolIds,
      LeiosParams params,
      Mempool mempool,
      LeiosProducerStore store) {
    LOG.log(
        System.Logger.Level.INFO,
        "leios forge: cardano.bean.leios.forge.declinePlainRb={0} (default false: forge the plain"
            + " RB like upstream)",
        declinePlainRb);
    LOG.log(
        System.Logger.Level.INFO,
        "leios forge: cardano.bean.leios.certShadow={0} (default true: count the full-vote"
            + " certificate off the forge thread, never embed it)",
        CERT_SHADOW);
    LOG.log(
        System.Logger.Level.INFO,
        "leios forge: {0} (default certEmbed=proven: embed only the WS93-proven bits)",
        certEmbed.bootLine());
    LOG.log(
        System.Logger.Level.INFO,
        "leios vote path: {0}={1} (default false: split announce-to-vote time into fetch,"
            + " validate, window wait, sign and emit; one vote-path line per EB)",
        VotePathTimers.PROPERTY,
        VotePathTimers.propertyOn());
    if (VotePathTimers.propertyOn()) {
      setVotePathTimers(new VotePathTimers());
    }
    LOG.log(
        System.Logger.Level.INFO,
        "leios EB phases: {0}={1} (default false: one eb-phases line per announced EB splitting"
            + " build, store, first offer, per-peer fetch serving and last tx served)",
        EbPhaseTimers.PROPERTY,
        EbPhaseTimers.propertyOn());
    if (EbPhaseTimers.propertyOn()) {
      EbPhaseMetrics.installAndRegister();
    }
    this.committeeState = initialState;
    this.slotToEpoch = java.util.Objects.requireNonNull(slotToEpoch, "slotToEpoch");
    this.localPoolIds = deepCopyIds(localPoolIds);
    this.params = params;
    this.paramsForEpoch = epoch -> params;
    this.store = store;
    this.mempool = java.util.Objects.requireNonNull(mempool, "mempool");
    this.notifier = new LeiosProducerNotifier(mempool, store, params.sizeEbTx());
  }

  /**
   * Defensive deep copy of a list of id byte arrays (so a caller cannot mutate our retained ids).
   */
  private static List<byte[]> deepCopyIds(List<byte[]> ids) {
    List<byte[]> out = new ArrayList<>(ids.size());
    for (byte[] id : ids) {
      out.add(id.clone());
    }
    return List.copyOf(out);
  }

  /**
   * Parameters that seat the committee of {@code epoch} (C3).
   *
   * <p>Upstream stores {@code ppLeiosCommitteeSize} on the mark and {@code mkSetSnapShot} seats
   * epoch {@code msEpochNo + 1} with that size. Dijkstra SNAP runs after enactment, so the size
   * captured with the mark is the size in force in {@code epoch - 1}. τ and every other field stay
   * those in force in {@code epoch} ({@code getCurrentThreshold}). W35 does not read {@code
   * committeeSize}, so a size-only difference does not move a W35 seat.
   *
   * <p>When the size is unchanged this returns {@code paramsFor.apply(epoch)} itself. A stable
   * network therefore seats on the same object it did before the split. Epoch 0 has no previous
   * mark; it seats with its own size.
   *
   * <p>The vote committee (boot and refresh) and the certificate committee both call this, so the
   * two cannot pick different sizes.
   */
  public static LeiosParams seatingParamsFor(
      java.util.function.LongFunction<LeiosParams> paramsFor, long epoch) {
    java.util.Objects.requireNonNull(paramsFor, "paramsFor");
    return seatingParamsFor(paramsFor.apply(epoch), paramsFor.apply(Math.max(0L, epoch - 1L)));
  }

  /**
   * {@link #seatingParamsFor(java.util.function.LongFunction, long)} over already-resolved
   * parameters: the in-force parameters and the parameters that captured the committee size. A
   * caller that already holds both (for its own null checks) evaluates each schedule lookup once.
   */
  public static LeiosParams seatingParamsFor(LeiosParams inForce, LeiosParams captured) {
    java.util.Objects.requireNonNull(inForce, "inForce");
    java.util.Objects.requireNonNull(captured, "captured");
    long capturedSize = captured.committeeSize();
    if (inForce.committeeSize() == capturedSize) {
      return inForce;
    }
    // Every value as in force, the governed periods 40/41/42 exact (rebuilding from the rounded
    // slot counts would turn key 41 = 3800 ms into 4000).
    return inForce.withCommitteeSize(capturedSize);
  }

  /**
   * Build the live producer service from the active pool stake distribution joined with each pool's
   * registered {@code leios_key} ({@link LeiosBlsStakeLoader#join}), plus this bean's own pools and
   * their operator BLS signing keys. Returns empty when the join carried nothing or no local pool
   * holds a keyed seat — Leios production then stays off (the node still forges plain Dijkstra
   * RBs).
   *
   * <p><b>The epoch is REQUIRED, and there is no "unknown epoch" sentinel.</b> A committee only
   * means anything relative to the epoch its stake distribution was read for, and the caller always
   * knows it: {@code FullNodeMain} reads the tracker's current epoch and fetches THAT epoch's
   * distribution on the next line. Admitting a sentinel would let a producer boot with a committee
   * that matches no slot's epoch — either voting for every slot or for none, both silently.
   *
   * @param sourceEpoch the epoch {@code w32Distribution} was read for — THE INVARIANT's left-hand
   *     side (see {@link CommitteeState})
   * @param slotToEpoch absolute slot → epoch, which MUST be the same schedule the follow and forge
   *     paths use ({@code FullNodeMain.followEpochSchedule} → {@code EpochSchedule::epochOf})
   * @param w32Distribution the joined distribution <b>and the ledger's total active stake</b>;
   *     empty entries mean the join failed, and this refuses to build rather than voting under a
   *     committee it cannot verify (BEAN-ADR-20260817-10)
   * @param operatorSecretsByPoolIdHex this bean's operator BLS signing scalars, keyed by pool-id
   *     hex — a pool absent from this map cannot vote
   * @param localPoolIds this bean's pool ids (cold-key Blake2b-224 hashes)
   * @param params the Linear Leios parameters in force
   * @param mempool the shared mempool the EB is forged from
   * @param store the shared producer store (announce/serve/diffuse)
   */
  public static Optional<LeiosProducerService> build(
      long sourceEpoch,
      java.util.function.LongUnaryOperator slotToEpoch,
      LeiosBlsStakeDistribution w32Distribution,
      Map<String, List<BigInteger>> operatorSecretsByPoolIdHex,
      List<byte[]> localPoolIds,
      LeiosParams params,
      Mempool mempool,
      LeiosProducerStore store) {
    if (w32Distribution.isEmpty() || localPoolIds.isEmpty()) {
      return Optional.empty();
    }
    Optional<CommitteeState> initial =
        buildCommitteeState(
            sourceEpoch,
            w32Distribution,
            operatorSecretsByPoolIdHex,
            localPoolIds,
            params,
            LeiosPrototype.active());
    if (initial.isEmpty()) {
      return Optional.empty();
    }
    LeiosProducerService svc =
        new LeiosProducerService(initial.get(), slotToEpoch, localPoolIds, params, mempool, store);
    svc.w32Operators = Map.copyOf(operatorSecretsByPoolIdHex);
    logCommittee("Leios producer", initial.get(), params);
    return Optional.of(svc);
  }

  /**
   * Build one epoch's {@link CommitteeState} from the joined w32 distribution and this bean's pool
   * ids. Factored out of {@link #build} so the same construction backs {@link #refreshCommittee}.
   *
   * <p>There is exactly one committee semantics: {@code prototype-2026w32}. Seats come from {@link
   * LeiosSeatCommittee} (descending σ, truncated at σ_c) and each seat holds the pool's registered,
   * PoP-verified {@code leios_key}. The superseded pre-respin rule — ascending-weight order with
   * keys re-derived from the pool id — is gone, along with the property that selected it: against a
   * w32 network it moved every seat and resolved every vote to the wrong key, which cost sixteen
   * days of votes that nothing could verify.
   *
   * <p>Returns empty for an empty distribution, which is the fail-closed case
   * (BEAN-ADR-20260817-10) — no committee at all, and the caller must not vote. {@link
   * LeiosBlsStakeLoader#join} emits one entry per distribution pool, so an empty list here means
   * the join itself failed.
   */
  static Optional<CommitteeState> buildCommitteeState(
      long sourceEpoch,
      LeiosBlsStakeDistribution w32Distribution,
      Map<String, List<BigInteger>> operatorSecretsByPoolIdHex,
      List<byte[]> localPoolIds) {
    return buildCommitteeState(
        sourceEpoch,
        w32Distribution,
        operatorSecretsByPoolIdHex,
        localPoolIds,
        W35_COVERAGE_PARAMS,
        LeiosPrototype.NONE);
  }

  /**
   * {@link #buildCommitteeState(long, LeiosBlsStakeDistribution, Map, List)} under an explicit
   * prototype generation. The generation chooses the committee CUTOFF — 99 %-stake coverage under
   * {@code prototype-2026w35}, {@code min(leiosCommitteeSize, n)} by count under {@code
   * prototype-2026w36} — and with it how each seat is keyed: below W49 the seat is keyed iff its
   * registered proof of possession verifies under the generation's tag; under W49 no proof is
   * verified at seating (it was checked at registration) and the seat carries the compressed form
   * of the registered 192-byte key. A different cutoff means a different membership, hence
   * different seat INDICES, and a vote carries only an index: picking the wrong rule resolves every
   * incoming vote to the wrong key. See {@link LeiosSeatCommittee#select(List, LeiosParams,
   * LeiosPrototype)}.
   */
  static Optional<CommitteeState> buildCommitteeState(
      long sourceEpoch,
      LeiosBlsStakeDistribution w32Distribution,
      Map<String, List<BigInteger>> operatorSecretsByPoolIdHex,
      List<byte[]> localPoolIds,
      LeiosParams params,
      LeiosPrototype prototype) {
    if (w32Distribution.isEmpty()) {
      return Optional.empty();
    }
    return buildW32CommitteeState(
        sourceEpoch, w32Distribution, operatorSecretsByPoolIdHex, localPoolIds, params, prototype);
  }

  /**
   * The parameters the four-argument {@link #buildCommitteeState(long, LeiosBlsStakeDistribution,
   * Map, List)} overload passes: {@code prototype-2026w35} bounds the committee by stake coverage
   * and consults no governed size, so every field but the generation is inert there.
   */
  private static final LeiosParams W35_COVERAGE_PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  /**
   * Build one epoch's {@link CommitteeState} under {@code prototype-2026w32} semantics.
   *
   * <p>Two things change versus the legacy path, and only two:
   *
   * <ol>
   *   <li><b>Which pools sit where.</b> {@link LeiosSeatCommittee} selects by descending σ and
   *       truncates at σ_c = 99/100, keeping keyless seats in place. The resulting order is carried
   *       verbatim into a {@link LeiosCommittee} via {@link LeiosCommittee#ofSeats}, so tallying,
   *       quorum arithmetic and certificate assembly are the same proven code as before.
   *   <li><b>Which key each seat holds.</b> The pool's registered, PoP-verified {@code leios_key}
   *       instead of {@code demoVoteSecretKeyFromPoolId}.
   * </ol>
   *
   * <p><b>Keyless seats.</b> A seat whose registration is absent or whose proof of possession fails
   * is real and occupies its index, but can never vote. {@link LeiosVoteTally} has no notion of an
   * absent key and its {@code List.copyOf} would reject a {@code null}, so such a seat carries
   * {@link #KEYLESS_SEAT_KEY} — 96 zero bytes, which is not a valid G2 point and therefore fails
   * every verification cleanly rather than throwing. That keeps the seat's index (the whole point)
   * without inventing a key that could ever match.
   *
   * <p><b>Local pools fail closed.</b> bean votes for one of its own pools only when all three
   * hold: the pool has a keyed seat, an operator signing key was loaded for it, and that key's
   * verification key <em>equals the one registered on-chain</em>. A mismatch means the operator's
   * file and the chain disagree; signing anyway would emit votes nobody can verify, so the pool is
   * skipped and the reason logged.
   */
  private static Optional<CommitteeState> buildW32CommitteeState(
      long sourceEpoch,
      LeiosBlsStakeDistribution w32Distribution,
      Map<String, List<BigInteger>> operatorSecretsByPoolIdHex,
      List<byte[]> localPoolIds,
      LeiosParams params,
      LeiosPrototype prototype) {
    LeiosSeatCommittee seatCommittee =
        LeiosSeatCommittee.select(w32Distribution.entries(), params, prototype);
    if (seatCommittee.size() == 0) {
      return Optional.empty();
    }
    // Absolute stake per pool, for the quorum weights the downstream tally already uses. The w32
    // committee weights σ and bean's Σstake ≥ τ·total are the same predicate (σ = stake/total), so
    // the quorum arithmetic is deliberately left untouched.
    Map<BytesKey, Long> stakeByPool =
        java.util.HashMap.newHashMap(w32Distribution.entries().size());
    for (LeiosBlsStake p : w32Distribution.entries()) {
      stakeByPool.put(BytesKey.of(p.poolId()), p.stake());
    }
    // The quorum denominator is the LEDGER's total, carried in alongside the entries — never Σ over
    // the entries. distributionOf sums the total over every pool (StakeSnapshots.java:135) and only
    // then drops the pools with no VRF key at the freeze (:141), so Σ(listed) is strictly smaller
    // whenever anything was filtered out, and a small denominator inflates bean's signed fraction:
    // it certifies quorums the network does not see, and every peer rejects the block that carries
    // the certificate. See LeiosBlsStakeDistribution for why σ cannot supply it either.
    long totalActiveStake = w32Distribution.totalActiveStake();

    List<LeiosCommittee.Member> members = new ArrayList<>(seatCommittee.size());
    List<byte[]> committeeKeys = new ArrayList<>(seatCommittee.size());
    long committeeStake = 0;
    for (int seat = 0; seat < seatCommittee.size(); seat++) {
      LeiosSeatCommittee.Seat s = seatCommittee.seats().get(seat);
      long stake = stakeByPool.getOrDefault(BytesKey.of(s.poolId()), 0L);
      committeeStake = Math.addExact(committeeStake, stake);
      members.add(new LeiosCommittee.Member(s.poolId(), stake, seat));
      committeeKeys.add(s.keyed() ? s.verificationKey() : KEYLESS_SEAT_KEY.clone());
    }
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(List.copyOf(members), totalActiveStake, committeeStake);

    List<LocalPool> locals = new ArrayList<>();
    for (byte[] poolId : localPoolIds) {
      String hex = HexFormat.of().formatHex(poolId);
      // O(1) seat lookup on the committee table plus one indexed keyed check — the linear
      // keyedSeatIdForPool scan and the second scan for the keyless warning below, in one probe.
      int seated = committee.voterIdOrMinusOne(poolId);
      OptionalInt seat =
          seated >= 0 && seatCommittee.seats().get(seated).keyed()
              ? OptionalInt.of(seated)
              : OptionalInt.empty();
      if (seat.isEmpty()) {
        // "Not seated" and "seated but KEYLESS" are the same to the vote path — neither can vote —
        // but they are very different to an operator, and collapsing them is what let the 2026-08
        // Musashi outage run for sixteen days. A metadata-only re-registration dropped leios_key
        // from all 19 bean pools (a registration REPLACES pool params; it is not a patch), so every
        // seat went keyless. Not seated is ordinary: most pools are not on the committee. Seated
        // while holding a local signing key for that very pool is an OPERATOR ERROR, and the only
        // downstream symptom is a slowly-climbing orphan rate, because unverifiable votes look
        // exactly like votes to this node.
        if (seated >= 0 && operatorSecretsByPoolIdHex.containsKey(hex)) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "🌿 Leios w32: ⚠ pool %s holds seat %d but that seat is KEYLESS — the"
                      + " snapshot seating this epoch holds no usable leios_key for it, so it"
                      + " CANNOT cast a verifiable vote even though this node holds its BLS"
                      + " signing key. If the pool was registered WITH its leios_key in the"
                      + " last two epochs, wait: the network seats a key two epoch boundaries"
                      + " after its registration, and registering again does not speed that up."
                      + " Otherwise re-register the pool WITH its leios_key (a registration"
                      + " replaces every pool parameter; omitting the field removes it).",
                  hex, seated));
        }
        continue; // not seated, or seated keyless — either way it cannot vote
      }
      List<BigInteger> candidates = operatorSecretsByPoolIdHex.get(hex);
      if (candidates == null || candidates.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios w32: pool %s holds keyed seat %d but no operator BLS signing key was"
                    + " loaded — not voting for it",
                hex, seat.getAsInt()));
        continue;
      }
      // w38: a pool may hold SEVERAL keys (the rotation pair). The seat is keyed by whichever
      // verification key the pool has registered on-chain right now, so pick the candidate that
      // matches it rather than assuming the first on disk is current — that assumption is what
      // made a key rotation a guaranteed blackout for the pool. Signing with a non-matching key is
      // still refused: the votes would be unverifiable, which is worse than silence.
      byte[] registered = seatCommittee.seats().get(seat.getAsInt()).verificationKey();
      BigInteger secret = null;
      for (BigInteger candidate : candidates) {
        if (Arrays.equals(BlsVote.publicKey(candidate), registered)) {
          secret = candidate;
          break;
        }
      }
      if (secret == null) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios w32: pool %s holds %d operator BLS key(s), NONE matching its on-chain"
                    + " leios_key — not voting for it (votes would be unverifiable). If the key was"
                    + " just rotated, keep the previous key alongside the new one in %s so the pool"
                    + " votes across the boundary.",
                hex, candidates.size(), LeiosOperatorBlsKey.FILE_NAME));
        continue;
      }
      locals.add(new LocalPool(poolId.clone(), secret));
    }
    // Generation 0: a freshly BUILT candidate has no place in the ordering yet. refreshCommittee
    // stamps the real generation at the moment it installs one (under the write lock), which is the
    // only place that knows what the predecessor was.
    return Optional.of(
        new CommitteeState(
            committee,
            List.copyOf(committeeKeys),
            List.copyOf(locals),
            sourceEpoch,
            sourceEpoch,
            0L,
            LeiosSeatEvidence.fingerprint(committeeKeys)));
  }

  /**
   * Refresh the committee from a newly-observed stake distribution (the boot-epoch-0 freeze fix,
   * #116). Re-selects the committee + re-derives this bean's committee pools, and atomically swaps
   * the {@code volatile} committee state when the membership actually changed. Returns {@code true}
   * iff the committee was replaced — a no-op (returning {@code false}) when the distribution yields
   * the identical committee (so a per-epoch poll that re-observes the same stake does not churn).
   *
   * <p><b>The swap and the rebinding of every live context are ONE act</b>, under {@link
   * #committeeLifecycle}'s write lock: assign the next generation, install the state, and advance
   * every {@link RbContext} onto it. This is the eager half of the lifecycle. Rebinding used to
   * happen lazily, from the vote path only, which meant a refresh in a quiet moment left an
   * assembled certificate cached under a committee that no longer existed — and {@link #certifyFor}
   * embedded it into a block every peer then rejected.
   *
   * <p>The candidate is built OUTSIDE the lock (it is pure, and it runs a BLS possession proof per
   * pool); the write lock covers only the freshness check, the comparison, the stamp, the install
   * and the rebinding. Two concurrent refreshes therefore both build and then serialize — and the
   * one that STARTED first can be the one that finishes last, which is why serializing is not
   * enough. Comparing a late candidate against the winner detects that they differ; it cannot say
   * which input is fresher. An {@link #refreshEntry entry ticket} supplies that ordering, and a
   * candidate from a refresh that started before one already considered is DROPPED (returning
   * {@code false}) rather than installed as the newest generation.
   *
   * <p><b>A successful refresh also lifts a suspension</b> imposed by an earlier failed one — on
   * the swap path AND on the no-op path, see {@link #applyRefresh}. It lifts one only when it is
   * itself the FRESHEST refresh considered: an older success that lifted a newer refresh's
   * suspension would report a recovery for an epoch the node has already moved past, and epoch
   * binding then refuses every current-epoch slot anyway — voting is reported resumed while not a
   * single vote can be cast. Suspending in one place and resuming in another was the original bug;
   * both halves belong to whoever knows how the refresh turned out, and {@link
   * LeiosCommitteeRefresher}'s own {@link #resumeVoting} stays idempotent with this because only
   * the call that actually lifts a suspension reports one.
   *
   * <p><b>Failure is ordered by the same ticket.</b> An empty distribution suspends voting, and
   * that decision is taken under the same watermark as a candidate's: it claims the watermark, so a
   * slower earlier refresh cannot install over it, and it is itself DROPPED when a newer refresh
   * has already been considered, so a stale join failure cannot silence a node whose seat table is
   * current.
   *
   * <p><b>And the transition is applied where the ticket is claimed</b>, not afterwards. Ordering
   * the DECISIONS buys nothing while the side effects they imply run after the lock is released:
   * two refreshes then claim their tickets in one order and change the voting state in the other,
   * so an older success lifts a newer failure's suspension, or an older failure re-suspends a node
   * a newer success has recovered. Epoch binding makes both fail closed, and both LIE on the one
   * line BEAN-ADR-20260817-10 exists to make trustworthy. {@link #applyRefresh} holds the write
   * lock across the transition; {@link #reportRefresh} then does the I/O with no lock held.
   *
   * <p><b>{@code sourceEpoch} travels with the distribution.</b> It is the epoch the distribution
   * was read for, and it is what makes THE INVARIANT (see {@link CommitteeState}) checkable at the
   * vote and certify points. {@link LeiosCommitteeRefresher#onEpoch} already has it — its whole
   * decision is keyed on it — so nothing has to be re-derived here.
   *
   * @param sourceEpoch the epoch {@code w32Distribution} was read for
   * @return whether the committee was EFFECTIVELY replaced. A pure epoch relabel (same committee,
   *     new epoch) installs a re-labelled state but returns {@code false}: nothing a vote depends
   *     on changed, and reporting it as a change would print a "committee refreshed" line per
   *     boundary on a stable network.
   */
  public boolean refreshCommittee(long sourceEpoch, LeiosBlsStakeDistribution w32Distribution) {
    return refreshCommittee(sourceEpoch, w32Distribution, refreshEntry.incrementAndGet());
  }

  /**
   * {@link #refreshCommittee(long, LeiosBlsStakeDistribution)} with its entry ticket supplied.
   * Package-private purely as a test seam: the ticket is the freshness ordering, and handing it
   * over is the only way to exercise a slow refresh deterministically instead of racing one.
   */
  boolean refreshCommittee(
      long sourceEpoch, LeiosBlsStakeDistribution w32Distribution, long entryTicket) {
    return reportRefresh(applyRefresh(sourceEpoch, w32Distribution, entryTicket));
  }

  /**
   * What one refresh decided, carried from {@link #applyRefresh} to {@link #reportRefresh}.
   *
   * @param superseded the refresh started before one already considered, so it changes nothing
   * @param emptyDistribution the {@code leios_key} join produced nothing, so no committee could be
   *     derived from it
   * @param installed the state an EFFECTIVE swap installed, or {@code null} for a no-op
   * @param suspensionImposed this refresh is the one that stopped voting
   * @param suspensionLifted this refresh is the one that resumed voting
   */
  record RefreshDecision(
      boolean superseded,
      boolean emptyDistribution,
      CommitteeState installed,
      boolean suspensionImposed,
      boolean suspensionLifted) {}

  /**
   * The DECIDING half of a refresh, and <b>every externally visible thing it does</b>: build the
   * candidate, take the freshness decision, install what that decision allows, and apply the
   * voting-state transition it implies — the last three under one hold of {@link
   * #committeeLifecycle}'s write lock. Returns what it did, for {@link #reportRefresh} to turn into
   * the operator-facing lines.
   *
   * <p><b>Why the transition is in here.</b> Claiming the ordering ticket under the lock orders the
   * DECISIONS; it orders nothing else while the side effect runs after the release. Two refreshes
   * then claim their tickets in one order and change the voting state in the opposite one — see the
   * two directions on {@link #refreshCommittee(long, LeiosBlsStakeDistribution)}. {@link
   * #suspendVoting} and {@link #resumeVoting} are single compare-and-set operations on one
   * reference, so holding the write lock over them costs no I/O and no blocking; the LOGGING is
   * what must stay outside it.
   *
   * <p>Package-private as a test seam. The split is exactly the instant the write lock is released,
   * which is the only point at which an older refresh can be paused deterministically while a newer
   * one runs to completion — the interleaving that the ordering exists to survive.
   */
  RefreshDecision applyRefresh(
      long sourceEpoch, LeiosBlsStakeDistribution w32Distribution, long entryTicket) {
    Optional<CommitteeState> next =
        buildCommitteeState(
            sourceEpoch,
            w32Distribution,
            w32Operators,
            localPoolIds,
            // C3: size from the mark (epoch-1). τ and the other fields stay epoch E's.
            seatingParamsFor(paramsForEpoch, sourceEpoch),
            LeiosPrototype.active());
    CommitteeState installed = null;
    boolean suspensionImposed = false;
    boolean suspensionLifted = false;
    boolean superseded;
    // The FRESHNESS decision covers the FAILURE as well as the success, it is taken here for both,
    // and the voting-state transition each one implies is applied here too. An empty candidate used
    // to return before this lock, so its ticket left the watermark untouched and took no part in
    // the ordering at all; the transitions then outlived the lock as well, so even a correctly
    // ordered pair of decisions could be applied backwards. Either way a slower EARLIER refresh
    // ends up lifting the suspension a newer one had just imposed. Epoch binding makes that fail
    // closed rather than vote wrongly, but the node has announced a recovery while it cannot cast a
    // single current-epoch vote — a false operator signal on the one line BEAN-ADR-20260817-10
    // exists to make trustworthy.
    committeeLifecycle.writeLock().lock();
    try {
      if (entryTicket < newestRefreshConsidered) {
        // FRESHNESS, not difference. This refresh started before one that has already been
        // considered, so whatever it produced — a candidate, or nothing — was read from an older
        // source. Installing a candidate would make an epoch-old seat table the NEWEST generation
        // and eagerly rebind every live context onto seats the network has abandoned, and the
        // comparison below can only tell A from B, never say which came first.
        superseded = true;
      } else {
        superseded = false;
        newestRefreshConsidered = entryTicket;
        if (next.isEmpty()) {
          // FAIL CLOSED (BEAN-ADR-20260817-10). Under w32-only semantics an empty distribution is
          // not "no stake yet": #build refuses to construct a producer from one, so a live service
          // always came from a NON-empty distribution, and LeiosBlsStakeLoader.join emits one entry
          // per pool. An empty list here therefore means the join failed and the committee cannot
          // be re-derived. Keep the committee rather than wiping it — a torn-down committee helps
          // nobody — but STOP VOTING and say so.
          suspensionImposed =
              underRefreshOrderingLock("suspendVoting")
                  && suspendVoting(
                      "committee refresh got an empty distribution (leios_key join failed)");
        } else {
          installed = considerCandidate(this.committeeState, next.get());
          // A successful refresh LIFTS a suspension an earlier failed one imposed — on the swap
          // path AND on the effective-no-op path. A re-derivation that happens to produce the
          // identical committee proves exactly what the suspension was waiting for, so requiring
          // the distribution to ALSO change before recovering would leave a node silent for as long
          // as the stake stayed stable. Idempotent with LeiosCommitteeRefresher's own resumeVoting:
          // whichever call actually lifts it is the one that reports it.
          suspensionLifted = underRefreshOrderingLock("resumeVoting") && resumeVoting();
        }
      }
    } finally {
      committeeLifecycle.writeLock().unlock();
    }
    if (!superseded) {
      try {
        committeeChangeListener.run();
      } catch (RuntimeException listenerFailed) {
        LOG.log(System.Logger.Level.WARNING, "committee change listener failed", listenerFailed);
      }
    }
    return new RefreshDecision(
        superseded, next.isEmpty(), installed, suspensionImposed, suspensionLifted);
  }

  /**
   * Run {@code body} holding the ordering write lock — the positive half of {@link
   * #underRefreshOrderingLock}'s own regression, so that guard is pinned as gating on LOCK
   * OWNERSHIP rather than on some accident that would refuse the correct path too. Test-only: no
   * production caller, and it grants nothing a caller could not already do by refreshing.
   */
  boolean withOrderingWriteLockForTest(java.util.function.BooleanSupplier body) {
    committeeLifecycle.writeLock().lock();
    try {
      return body.getAsBoolean();
    } finally {
      committeeLifecycle.writeLock().unlock();
    }
  }

  /**
   * Assert that a refresh's voting-state transition is being applied while THIS thread still holds
   * the ordering write lock — the invariant that makes the transition ordered, not merely decided
   * under order.
   *
   * <p>Ordering the DECISION is not the same as ordering what the decision DOES, and that gap is
   * the whole of the finding this guard closes: the freshness ticket was already claimed under this
   * lock, yet the suspend/resume it implied still escaped past the unlock, so a correctly ordered
   * pair of decisions could be applied backwards. Moving the calls inside the lock fixed it — but
   * nothing in the code SAID so, and a later edit that decides here, unlocks, then transitions
   * before returning would reopen it silently with every regression still green. A reviewer
   * demonstrated exactly that mutation.
   *
   * <p>So the invariant is enforced where it is relied upon rather than only tested around. It
   * THROWS rather than {@code assert}s: assertions are disabled by default in production, and an
   * unordered transition is precisely the fault that only appears under real concurrency.
   */
  boolean underRefreshOrderingLock(String transition) {
    if (!committeeLifecycle.isWriteLockedByCurrentThread()) {
      throw new IllegalStateException(
          "Leios refresh applied "
              + transition
              + " without holding the ordering write lock — a voting transition must be applied"
              + " where its freshness ticket is claimed, or an older refresh can overwrite a newer"
              + " one's state (BEAN-ADR-20260817-10).");
    }
    return true;
  }

  /**
   * The REPORTING half of a refresh: turn {@link RefreshDecision} into the operator-facing lines
   * and into {@link #refreshCommittee}'s {@code boolean}.
   *
   * <p>Logging is I/O and belongs outside a FAIR write lock that every voter is queued behind, so
   * this half runs with no lock held at all.
   *
   * @return the contract of {@link #refreshCommittee}: whether the committee was EFFECTIVELY
   *     replaced
   */
  boolean reportRefresh(RefreshDecision decision) {
    if (decision.superseded()) {
      LOG.log(
          System.Logger.Level.WARNING,
          decision.emptyDistribution()
              ? "🌿 Leios: dropping an EMPTY committee refresh that started before one already"
                  + " considered — the join it failed was reading a source the node has already"
                  + " moved past, so suspending on it would silence a node whose seat table is"
                  + " current."
              : "🌿 Leios: dropping a committee refresh whose candidate was built before one"
                  + " already applied — installing it would make a superseded seat table the"
                  + " newest generation.");
      return false;
    }
    if (decision.emptyDistribution()) {
      // Continuing to vote under a committee bean can no longer re-derive is the stale-seat-table
      // defect BEAN-ADR-20260817-10 exists to prevent, and returning a quiet `false` let a caller
      // read it as a benign "nothing changed". The stop itself has already happened, under the same
      // lock that claimed this refresh's place in the ordering; only the line is emitted here, and
      // only by whichever call actually made the transition.
      if (decision.suspensionImposed()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 Leios: committee refresh received an EMPTY distribution — the leios_key join"
                + " produced nothing, so the seat table cannot be re-derived. Keeping the current"
                + " committee but NOT VOTING until a refresh succeeds (BEAN-ADR-20260817-10).");
      }
      return false;
    }
    if (decision.suspensionLifted()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios: a committee refresh SUCCEEDED — the seat table can be re-derived again, so"
              + " voting RESUMES (BEAN-ADR-20260817-10).");
    }
    if (decision.installed() == null) {
      return false; // nothing a vote depends on changed — no swap, no churn
    }
    logCommittee(
        "Leios committee refreshed",
        decision.installed(),
        paramsForEpoch.apply(decision.installed().sourceEpoch()));
    return true;
  }

  /**
   * Compare {@code candidate} against the committee in force, and on an effective change stamp it,
   * install it and advance EVERY live context onto it. Returns the state installed by an EFFECTIVE
   * change, or {@code null} for a no-op (which still installs a re-labelled state when only the
   * epoch moved — see below). <b>Called with {@link #committeeLifecycle}'s write lock held</b> —
   * the swap, the relabel and the rebinding are each one indivisible act.
   *
   * <p><b>Three outcomes, not two.</b>
   *
   * <ol>
   *   <li><b>Nothing moved at all</b> — same committee, same epoch. Keep the existing object
   *       untouched.
   *   <li><b>Only the epoch moved</b> — the boundary re-derived a byte-identical committee, which
   *       is the ordinary case on a stable network. Install a state carrying the NEW epoch and
   *       re-label every live context onto it, but PRESERVE the generation and everything stamped
   *       with it: the seats, keys, weights and denominator are identical, so the tallies, the
   *       assembled certificates and the local-vote guards are all exactly as valid as they were a
   *       moment ago and discarding them is needless churn — on a vote window that straddles the
   *       boundary it would throw away votes already counted and make bean sign a duplicate.
   *       Leaving the OLD epoch label inside a live context is not an option either: the context
   *       would be internally contradictory, and every operation in the new epoch would be refused
   *       by a committee that is in fact correct.
   *   <li><b>The committee itself moved</b> — advance the generation and replace every context, the
   *       existing behaviour, unchanged.
   * </ol>
   */
  private CommitteeState considerCandidate(CommitteeState current, CommitteeState candidate) {
    if (sameEffectiveState(current, candidate)) {
      if (current.sourceEpoch() == candidate.sourceEpoch()) {
        // A no-op is still a SUCCESSFUL re-derivation: the join worked and the committee it
        // produced matches the one in force. Keep the EXISTING object — and therefore its
        // generation — so no context is disturbed and no in-flight tally is thrown away.
        return null;
      }
      // Same committee, NEW epoch: re-label rather than replace. The generation is deliberately
      // carried over, so this is not an ordering event and no context is advanced.
      CommitteeState relabelled = current.withSourceEpoch(candidate.sourceEpoch());
      this.committeeState = relabelled;
      for (RbContext ctx : byRbHash.values()) {
        ctx.relabelEpoch(relabelled);
      }
      return null; // nothing a VOTE depends on changed — the caller must not report a swap
    }
    // Math.incrementExact, not ++: a wrapped generation would make an older committee compare as
    // newer and re-open every ordering defect at once. Fail closed instead — at one refresh per
    // epoch this is unreachable, and an unreachable throw is cheaper than a silent wrap.
    CommitteeState installed = candidate.withGeneration(Math.incrementExact(current.generation()));
    this.committeeState = installed;
    // EAGER rebinding: every live context moves to the new generation NOW, discarding the tally,
    // certificate and local-vote guard that belonged to the superseded one. Under the write lock,
    // so no reader can be mid-decision against the state being replaced, and no context can be
    // registered (onRbAnnouncement holds the read lock) and then missed.
    for (RbContext ctx : byRbHash.values()) {
      ctx.advanceTo(installed);
    }
    return installed;
  }

  /**
   * Enable demo-wire (magic-164 prototype) diffusion of this producer's forged EBs: returns the
   * {@link LeiosRelayStore} the demo responders serve from, into which each subsequently-forged EB
   * is mirrored ({@link #onForgeTick}). Call once at wiring time. The returned store is shared —
   * the caller passes it to the {@code NodeFollower} demo responders (DemoLeiosNotify 18 /
   * DemoLeiosFetch 19). Idempotent: a second call returns the same store.
   */
  public synchronized LeiosRelayStore enableDemoWire() {
    if (demoStore == null) {
      demoStore = new LeiosRelayStore();
      // Count demo-wire closure deposits into the `EBs received` gauge from the start (the store's
      // observer may be re-set later by setEbTxObserver, which re-installs the counting wrapper).
      demoStore.setEbTxObserver(countingDemoObserver(this.ebTxObserver));
    }
    return demoStore;
  }

  /**
   * Select the LeiosNotify generation of the demo wire; {@link WireGeneration#W36} until called.
   * Call once at wiring, with the generation the demo responders speak. Under {@link
   * WireGeneration#W41} the EB forge also bounds the reference list ({@link #announceOverflow}).
   */
  public void setDemoWireGeneration(WireGeneration wire) {
    this.demoWire = java.util.Objects.requireNonNull(wire, "wire");
  }

  /**
   * The generation {@link #setDemoWireGeneration} last installed. {@link WireGeneration#W36} until
   * then.
   */
  public WireGeneration demoWireGeneration() {
    return demoWire;
  }

  /**
   * The generation {@link #prepareOverflow} forges under. The demo responders keep {@link
   * #demoWire}. A CIP-wire producer does not speak the demo tags, but with {@link
   * LeiosPrototype#W42} armed it still forges inside {@code maxEndorserBlockReferencesSize}: w42
   * refuses a larger EB ({@code LeiosEbTooBig}, ouroboros-consensus {@code 840e789b}, {@code
   * PolyPraos.hs:700-711}).
   */
  private WireGeneration forgeGeneration() {
    WireGeneration armed =
        LeiosPrototype.active().atLeast(LeiosPrototype.W42)
            ? WireGeneration.W42
            : WireGeneration.W36;
    return demoWire.atLeast(armed) ? demoWire : armed;
  }

  /** W42 certification ({@code gap >= min}, no cross-epoch cert) follows the armed generation. */
  private boolean w42CertRules() {
    return LeiosPrototype.active().atLeast(LeiosPrototype.W42);
  }

  /**
   * rc-2026w41: publish the announcing header of a block this node just forged into the demo store,
   * so every W41 subscriber is sent the announcement, then the offers of this EB, which {@link
   * #prepareOverflow} deposited before the header existed. Upstream's forge does the same in that
   * order: the announcement, then the body, then the closure ({@code onForgedLeiosEb},
   * ouroboros-consensus {@code 5cc95f4c}, {@code LeiosDemoLogic.hs:2385-2447}), and a peer offers
   * only what it announced on that connection ({@code NodeToNode.hs:886-895}).
   *
   * <p>The message carries the header as {@code MsgLeiosBlockAnnouncement} does, {@code [eraIdx,
   * #6.24(header)]} ({@code encodeNodeToNode} of the header, {@code NodeToNode.hs:1070-1077,
   * 1089-1090} at {@code 5cc95f4c}). Does nothing under {@link WireGeneration#W36}, without the
   * demo wire, or for a block whose header announces no EB. Never throws: the forge must not depend
   * on it.
   *
   * @param rawBlock the forged block, the bare {@code cardanoBlock} arm
   * @return whether an announcement was published
   */
  public boolean announceForgedBlock(byte[] rawBlock) {
    return announceForgedBlock(rawBlock, null);
  }

  /**
   * As {@link #announceForgedBlock(byte[])}, with the forged RB's header hash: the announcement is
   * also remembered for replay on a backhaul reconnect, and only while that RB is still on our
   * chain ({@link LeiosRelayStore#setReplayRbOnChain}).
   */
  public boolean announceForgedBlock(byte[] rawBlock, byte[] rbHash) {
    LeiosRelayStore ds = this.demoStore;
    if (ds == null || !demoWire.atLeast(WireGeneration.W41)) {
      return false;
    }
    try {
      com.zw3rk.bean.network.protocols.blockfetch.BlockView view =
          com.zw3rk.bean.network.protocols.blockfetch.BlockView.decode(rawBlock);
      if (!view.isDijkstra()) {
        return false;
      }
      byte[] header = view.headerCbor();
      Optional<byte[]> field =
          com.zw3rk.bean.consensus.PraosHeader.decode(header).leiosAnnouncement();
      if (field.isEmpty()) {
        return false; // a plain RB announces nothing
      }
      com.zw3rk.bean.cbor.CborReader r =
          new com.zw3rk.bean.cbor.CborReader(
              java.lang.foreign.MemorySegment.ofArray(field.get()));
      r.readArrayHeader(); // [announced_eb(hash32), announced_eb_size(uint32)]
      byte[] ebHash = com.zw3rk.bean.cbor.CborSegments.bytes(r.readByteString());
      long ebSize = r.readUInt();
      byte[] eraTagged =
          new com.zw3rk.bean.cbor.CborWriter()
              .writeArrayHeader(2)
              .writeUInt(com.zw3rk.bean.network.protocols.chainsync.BlockHeader.DIJKSTRA_ERA)
              .writeTag(24)
              .writeBytes(header)
              .toByteArray();
      EbPhaseTimers phaseTimers = EbPhaseTimers.active(); // default-off
      if (phaseTimers != null) {
        phaseTimers.announced(ebHash);
      }
      return ds.putOwnAnnouncement(
          new DemoLeiosNotify.BlockAnnouncement(
              new DemoLeiosNotify.Announcement(ebHash, ebSize), eraTagged),
          rbHash);
    } catch (RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 could not publish this node's Leios announcement on LeiosNotify: " + failed);
      return false;
    }
  }

  /**
   * Attach the durable EB-tx observer (#193). Called once at wiring time; each subsequently fetched
   * EB (CIP wire) notifies it with the EB's announce slot + its referenced tx bodies, so the owner
   * persists them at observe-time. Also forwards it to the demo-wire store when that is enabled, so
   * demo-fetched EBs are persisted at their populate point too.
   */
  public synchronized void setEbTxObserver(EbTxSlotObserver observer) {
    this.ebTxObserver = observer == null ? EbTxSlotObserver.NONE : observer;
    if (demoStore != null) {
      // Wrap with the received-EB counting observer (2026-07-17 RCA): a demo-wire closure deposit
      // IS a received EB; forwarding the raw observer here silently un-wired the status gauge.
      demoStore.setEbTxObserver(countingDemoObserver(this.ebTxObserver));
    }
  }

  /**
   * Compose the demo store's EB-tx observer: count the closure into the {@code EBs … received}
   * status gauge (once per announce slot; self-forged mirrors excluded), then forward to {@code
   * next} (the #193 durable persist). The demo-wire relay-store deposit is the single choke point
   * every peer-fetched closure passes — the standing {@code LeiosEbFollower} follow AND the WP9
   * targeted cert-block fetch — so counting here keeps the gauge truthful on a demo-wire net.
   */
  private EbTxSlotObserver countingDemoObserver(EbTxSlotObserver next) {
    return (slot, ebHash, txs) -> {
      if (!selfForgedAnnounceSlots.contains(slot)
          && trackAnnounceSlot(demoClosureCountedSlots, slot)) {
        ebsReceived.incrementAndGet();
      }
      noteClosureAcquired(slot, ebHash); // upstream reads the vote timing at AcquiredEbTxs
      onClosureVisible(ebHash); // deposited already: a closure inside its window casts now
      next.onEbTxs(slot, ebHash, txs);
    };
  }

  /**
   * L-GOVPARAM: install the per-epoch parameter source (production: {@link
   * LeiosParamsSchedule#paramsFor}). The next committee refresh and every later announcement use
   * it; a committee already in force keeps the parameters it was selected under.
   */
  public void setParamsSource(java.util.function.LongFunction<LeiosParams> source) {
    this.paramsForEpoch = java.util.Objects.requireNonNull(source, "source");
    LeiosVoteWindowWatch watch = voteWindowWatch;
    watch.register();
    LOG.log(
        watch.overridden() ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        watch.describe());
    closureLatency.register();
  }

  /** Vote-path timers (see {@link VotePathTimers}); {@code null} = off, the default. */
  private volatile VotePathTimers votePathTimers;

  /** Slot to wall-clock start in epoch milliseconds, for the window-open stamp; null = unknown. */
  private volatile java.util.function.LongUnaryOperator slotStartMillis;

  /** Install (or, with {@code null}, remove) the vote-path timers, also process-wide for fetch. */
  void setVotePathTimers(VotePathTimers timers) {
    this.votePathTimers = timers;
    VotePathTimers.install(timers);
  }

  /** Wire the slot-start clock the vote-path timers use to date the vote-window open. */
  public void setSlotStartMillis(java.util.function.LongUnaryOperator slotStart) {
    this.slotStartMillis = slotStart;
  }

  /**
   * Hand the demo store the window in which an rc-2026w49 receiver takes votes for the RB {@code
   * rbHash} announced at {@code rbSlot}, so it can count the peer votes it relays outside it (count
   * first: {@link LeiosRelayStore#noteVoteReceiveWindow}). The receiver judges by the governed
   * parameters, never bean's vote-window override: {@code voteFrom = onset + 3·key40} and {@code
   * voteUntil = voteFrom + key41 + L_diff}. A no-op without the demo wire or the slot clock; a
   * failure only leaves the window unknown, never fails the adoption path.
   */
  private void noteRelayReceiveWindow(byte[] rbHash, long rbSlot) {
    LeiosRelayStore ds = demoStore;
    java.util.function.LongUnaryOperator start = slotStartMillis;
    if (ds == null || start == null) {
      return;
    }
    try {
      long onset = start.applyAsLong(rbSlot);
      if (onset <= 0L) {
        return; // unknown onset (see setSlotStartMillis)
      }
      LeiosParams p = paramsAt(rbSlot);
      LeiosVoteTiming governed = p.voteTiming();
      long diffusionMs = Math.multiplyExact(p.lDiff(), p.slotLengthMs());
      long from = governed.opensAtMillis(onset);
      long until = Math.addExact(governed.deadlineMillis(onset), diffusionMs);
      ds.noteVoteReceiveWindow(rbHash, from, until);
    } catch (RuntimeException unknown) {
      // counting only: the relayed votes for this RB are then counted as of unknown timing
    }
  }

  /** The wall-clock instant {@code ctx}'s vote window opens; 0 = unknown. */
  private long windowOpenWall(RbContext ctx) {
    long announceSlot = ctx.announceSlot;
    java.util.function.LongUnaryOperator clock = slotStartMillis;
    if (clock == null) {
      return 0L;
    }
    try {
      long onset = clock.applyAsLong(announceSlot);
      return onset == 0L ? 0L : voteTimingFor(ctx).opensAtMillis(onset);
    } catch (RuntimeException unknown) {
      return 0L; // a diagnostic never throws into the vote path: readyBeforeWindow reads n/a
    }
  }

  /**
   * Vote-path timers: the vote batch was handed to the relay store. ENFORCE (or no check) has
   * validated before this point, so the line is final; under MONITOR the validation runs after the
   * window and the sweep finishes the line.
   */
  private void votePathVoted(RbContext ctx, long emitStartNanos) {
    VotePathTimers t = votePathTimers;
    if (t == null) {
      return;
    }
    t.emitted(ctx.rbHash, System.nanoTime() - emitStartNanos);
    LeiosVoteClosureCheck check = voteClosureCheck;
    if (check == null || check.mode() == LeiosVoteClosureCheck.Mode.ENFORCE) {
      t.finish(ctx.rbHash, "voted");
    }
  }

  /**
   * Vote-path timers: a window ended without our vote, for {@code reason}. The closure size is read
   * from the same store {@code 🧩 closure held} reads: a window declined before the vote pulse saw
   * the closure (tip-not-announcer) may still hold it, and an unheld one renders as unknown.
   */
  private void votePathDeclined(RbContext ctx, String reason) {
    VotePathTimers t = votePathTimers;
    if (t != null) {
      List<byte[]> closure = heldClosureBytes(ctx);
      int txs = VotePathTimers.UNKNOWN_SIZE;
      long bytes = VotePathTimers.UNKNOWN_SIZE;
      if (closure != null) {
        txs = closure.size();
        bytes = 0;
        for (byte[] tx : closure) {
          bytes += tx.length;
        }
      }
      t.declined(
          ctx.rbHash, ctx.ebHash, txs, bytes, ctx.announceSeenMillis, windowOpenWall(ctx), reason);
    }
  }

  /** W43-2: default-off closure-latency timers (see {@link LeiosClosureLatency}). */
  private final LeiosClosureLatency closureLatency = new LeiosClosureLatency();

  /** Package-private seam: the closure-latency timers. */
  LeiosClosureLatency closureLatency() {
    return closureLatency;
  }

  /**
   * The vote-window override ({@value LeiosVoteWindowWatch#OPENS_PROPERTY}, {@value
   * LeiosVoteWindowWatch#WINDOW_PROPERTY}; both unset by default, so the governed window is voted
   * by) and its once-per-epoch report when it differs from the governed one.
   */
  private volatile LeiosVoteWindowWatch voteWindowWatch =
      LeiosVoteWindowWatch.fromSystemProperties();

  /** Test seam: replace the vote-window override (production reads the system properties). */
  void setVoteWindowWatch(LeiosVoteWindowWatch watch) {
    this.voteWindowWatch = java.util.Objects.requireNonNull(watch, "watch");
  }

  /**
   * The wall clock the vote window is judged by, in epoch milliseconds, or {@code null}: then a
   * decision is judged at the onset of the slot it is made in ({@link
   * LeiosVoteTiming#withinAtSlotOnset}). Production installs it with {@link #setSlotStartMillis}'s
   * slot clock ({@link #setVoteWallClock}); the window is then compared as instants, as upstream.
   */
  private volatile java.util.function.LongSupplier voteWallClock;

  /** The selected tip's slot, or {@code -1} when unknown ({@link #setSelectedTipSlotSupplier}). */
  private volatile java.util.function.LongSupplier selectedTipSlot = () -> -1L;

  /**
   * EB hash → the governed vote timing in force at the tip when its closure arrived (first arrival
   * wins). Upstream arms each EB's vote timer when the closure is acquired ({@code AcquiredEbTxs})
   * and reads the timing from {@code ChainDB.getCurrentLedger} at that moment ({@code
   * LeiosVoting.hs:179-196}), so an EB announced by the first block of an epoch whose closure was
   * already here while the tip was the last block of the previous epoch keeps the previous epoch's
   * keys 40/41. Count-bounded like the other EB-keyed maps.
   */
  private final BoundedEbMap<LeiosVoteTiming> acquiredVoteTiming = new BoundedEbMap<>();

  /** Install the wall clock the vote window is judged by ({@code null}: slot-onset judging). */
  public void setVoteWallClock(java.util.function.LongSupplier wallMillis) {
    this.voteWallClock = wallMillis;
  }

  /** Wire the selected tip's slot ({@code -1} = unknown); the acquisition timing reads it. */
  public void setSelectedTipSlotSupplier(java.util.function.LongSupplier tipSlot) {
    this.selectedTipSlot = tipSlot == null ? () -> -1L : tipSlot;
  }

  /**
   * The governed vote timing in force at the selected tip, or in {@code fallbackSlot}'s epoch when
   * the tip is unknown: {@code getLeiosVoteTiming (ledgerState tip)}. The tip ledger's parameters
   * are those of the tip block's epoch (enactment happens at the boundary into it).
   */
  private LeiosVoteTiming governedTimingAtTip(long fallbackSlot) {
    long tip;
    try {
      tip = selectedTipSlot.getAsLong();
    } catch (RuntimeException unknown) {
      tip = -1L;
    }
    return paramsAt(tip >= 0 ? tip : fallbackSlot).voteTiming();
  }

  /**
   * The closure of the EB {@code ebHash} announced at {@code announceSlot} has arrived: record the
   * timing at the tip now, once. Called on every arrival path (the CIP sink, the relay-store
   * deposit) and, as a backstop, the first time a vote gate finds the closure held.
   */
  void noteClosureAcquired(long announceSlot, byte[] ebHash) {
    if (ebHash == null) {
      return;
    }
    closureAcquiredMillis.putIfAbsent(ebHash, System::currentTimeMillis);
    acquiredVoteTiming.putIfAbsent(ebHash, () -> governedTimingAtTip(announceSlot));
  }

  /** BF-6: the restart re-emission of stored acquisitions, or {@code null} when not wired. */
  private volatile LeiosRestartReemit restartReemit;

  /**
   * BF-6: install the source of pre-restart acquisitions ({@code null} uninstalls). The first vote
   * tick after this re-emits each one whose window is still open ({@link LeiosRestartReemit}).
   */
  public synchronized void setStoredAcquisitionSource(LeiosRestartReemit.Source source) {
    LeiosRestartReemit current = restartReemit;
    installRestartReemit(source, current == null ? null : current.lookup());
  }

  /**
   * BF-6: install the durable closure lookup for the lazy path ({@code null} uninstalls): an
   * announcing RB registered, or voted on, while its closure is not held in memory is looked up in
   * the store and deposited when it still hashes to its EB ({@link LeiosRestartReemit#lazyReemit}).
   */
  public synchronized void setStoredClosureLookup(LeiosRestartReemit.ClosureLookup lookup) {
    LeiosRestartReemit current = restartReemit;
    installRestartReemit(current == null ? null : current.source(), lookup);
  }

  private void installRestartReemit(
      LeiosRestartReemit.Source source, LeiosRestartReemit.ClosureLookup lookup) {
    this.restartReemit =
        source == null && lookup == null ? null : new LeiosRestartReemit(this, source, lookup);
  }

  /**
   * BF-6 lazy path for {@code (announceSlot, ebHash)}: only while the window is fresh by the vote
   * pulse's clock (the same gate the announcement-triggered acquisition uses, so a catch-up replay
   * reads nothing) and the closure is not already held.
   */
  private void lazyReemitIfFresh(byte[] rbHash, long announceSlot, byte[] ebHash) {
    LeiosRestartReemit reemit = restartReemit;
    if (reemit == null) {
      return;
    }
    long sweptSlot = lastSweptSlot.get();
    if (sweptSlot != Long.MIN_VALUE
        && sweptSlot <= voteDeadlineSlot(announceSlot, ebHash)
        && !closureHeldFor(announceSlot, ebHash)) {
      reemit.lazyReemit(rbHash, announceSlot, ebHash);
    }
  }

  /** BF-6: the installed re-emission, or {@code null} (counters for the log and tests). */
  public LeiosRestartReemit restartReemit() {
    return restartReemit;
  }

  /**
   * BF-6: make a stored, re-hash-verified closure held, as the CIP sink does on a live arrival
   * (timing pinned first, then the closure visible), without re-persisting it. Returns {@code
   * false} when the closure is already held, which leaves it untouched.
   */
  boolean depositStoredClosure(long announceSlot, byte[] ebHash, List<byte[]> closure) {
    if (closureHeldFor(announceSlot, ebHash)) {
      return false;
    }
    announceSlotByEbHash.put(ebHash.clone(), announceSlot);
    noteClosureAcquired(announceSlot, ebHash);
    ebTxsByHash.put(ebHash.clone(), List.copyOf(closure));
    return true;
  }

  /**
   * When {@code ctx}'s closure became held: its first deposit ({@link #closureAcquiredMillis}), no
   * earlier than the RB was seen (a closure that was here first is held for this RB from the moment
   * the RB is known), and {@code now} when no arrival path recorded it.
   *
   * <p>Before this, the stamp was the moment the vote pulse first LOOKED at a held closure, which
   * is the window open: on 2026-12-09 a closure verified +476 ms into the slot logged {@code
   * waitMs=2977}, so {@code seen2closure} blamed the fetch for what was the wait for the window.
   */
  private long closureHeldSince(RbContext ctx, long now) {
    Long acquired = closureAcquiredMillis.get(ctx.ebHash);
    if (acquired == null) {
      return now;
    }
    return Math.min(now, Math.max(acquired, ctx.announceSeenMillis));
  }

  /**
   * The governed vote timing for {@code ctx} (before any override): the timing recorded when its
   * closure was acquired, pinned on the context; until then the timing in force in the announcing
   * slot's epoch, which is what it will be unless the tip crosses an epoch boundary that changed
   * keys 40/41 before the closure arrives.
   */
  LeiosVoteTiming governedVoteTiming(RbContext ctx) {
    LeiosVoteTiming pinned = ctx.acquiredVoteTiming;
    if (pinned != null) {
      return pinned;
    }
    LeiosVoteTiming acquired = acquiredVoteTiming.get(ctx.ebHash);
    if (acquired != null) {
      ctx.acquiredVoteTiming = acquired;
      return acquired;
    }
    return paramsAt(ctx.announceSlot).voteTiming();
  }

  /** The vote timing {@code ctx} is voted by: the governed one unless the override pins it. */
  LeiosVoteTiming voteTimingFor(RbContext ctx) {
    return voteWindowWatch.effective(governedVoteTiming(ctx));
  }

  /**
   * As {@link #voteTimingFor} where no context exists yet (the announcement intake, the E35
   * tracker): the acquisition timing if the closure is already here, else the announcing epoch's.
   */
  private LeiosVoteTiming voteTimingAt(long announceSlot, byte[] ebHash) {
    LeiosVoteTiming acquired = ebHash == null ? null : acquiredVoteTiming.get(ebHash);
    return voteWindowWatch.effective(
        acquired != null ? acquired : paramsAt(announceSlot).voteTiming());
  }

  /**
   * The live context announced at {@code announceSlot}, or {@code null} when there is none or more
   * than one (an equivocating slot: then no single EB's timing speaks for the slot).
   */
  private RbContext contextAtSlot(long announceSlot) {
    RbContext found = null;
    for (RbContext ctx : byRbHash.values()) {
      if (ctx.announceSlot == announceSlot) {
        if (found != null) {
          return null;
        }
        found = ctx;
      }
    }
    return found;
  }

  /** The last slot whose onset is not past {@code ctx}'s vote deadline (sweeps, diagnostics). */
  long voteDeadlineSlot(RbContext ctx) {
    return voteTimingFor(ctx).deadlineSlot(ctx.announceSlot, slotLengthAt(ctx.announceSlot));
  }

  /**
   * As {@link #voteDeadlineSlot(RbContext)} by announce slot and EB hash ({@code null}: unknown).
   */
  public long voteDeadlineSlot(long announceSlot, byte[] ebHash) {
    return voteTimingAt(announceSlot, ebHash)
        .deadlineSlot(announceSlot, slotLengthAt(announceSlot));
  }

  private long slotLengthAt(long slot) {
    return paramsAt(slot).slotLengthMs();
  }

  /**
   * Whether a vote for {@code ctx} may be cast now, judged at the slot {@code nowSlot}: with a wall
   * clock wired, {@code opensAt <= now <= deadline} on the instants ({@code LeiosVoting.hs}: the
   * timer fires at {@code voteAt}, {@code now > deadline} is TooLate); without one, at the onset of
   * {@code nowSlot}. On the live parameters (1000/4000 ms) both open at {@code announce+3} and both
   * accept a decision at the onset of {@code announce+7}; the instant rule refuses one later inside
   * that slot (upstream's deadline is onset + 7 s), which the fixed rc-2026w43 slot window bean
   * used before accepted.
   */
  boolean withinVoteWindow(RbContext ctx, long nowSlot) {
    LeiosVoteTiming timing = voteTimingFor(ctx);
    java.util.function.LongSupplier wall = voteWallClock;
    java.util.function.LongUnaryOperator start = slotStartMillis;
    if (wall != null && start != null) {
      long onset;
      try {
        onset = start.applyAsLong(ctx.announceSlot);
      } catch (RuntimeException unknown) {
        onset = 0L;
      }
      if (onset > 0) {
        return timing.within(onset, wall.getAsLong());
      }
    }
    return timing.withinAtSlotOnset(ctx.announceSlot, nowSlot, slotLengthAt(ctx.announceSlot));
  }

  /** The Leios parameters in force at {@code slot} — those of its epoch (L-GOVPARAM). */
  LeiosParams paramsAt(long slot) {
    return paramsForEpoch.apply(slotToEpoch.applyAsLong(slot));
  }

  /**
   * The bytes the EB reference list may take at {@code slot} (the W41+ references capacity of the
   * {@code maxEndorserBlockReferencesSize} in force, clamped to the wire ceiling), or 0 when the
   * forge generation reads no such bound (W36).
   */
  public long ebReferencesCapacityAt(long slot) {
    return forgeGeneration().atLeast(WireGeneration.W41)
        ? com.zw3rk.bean.consensus.leios.EbForge.w41ReferencesCapacity(paramsAt(slot).sizeEb())
        : 0L;
  }

  /**
   * Whether the forge's EB closure serves the W42 block-inclusion form ({@link
   * LeiosProducerNotifier#closureBytes}), so the EB caps can count the bytes the references charge.
   */
  public boolean forgeServesBlockInclusion() {
    return forgeGeneration().atLeast(WireGeneration.W42);
  }

  /** The EB transaction-bytes limit (sizeEbTx) in force at {@code slot}'s epoch. */
  public long sizeEbTxAt(long slot) {
    return paramsAt(slot).sizeEbTx();
  }

  /**
   * DIJKSTRA-REFSCRIPT-CAPS: the governed {@code maxRefScriptSizePerEndorserBlock} (update key 48)
   * per EPOCH; {@link Long#MAX_VALUE} (no cap) until a source is installed, which is the case
   * wherever nothing is governed ({@code prototype-2026w35}, no Leios genesis parameters).
   */
  private volatile java.util.function.LongUnaryOperator ebRefScriptCapForEpoch =
      epoch -> Long.MAX_VALUE;

  /** Install the per-epoch EB reference-script cap (production: {@link LeiosParamsSchedule}). */
  public void setEbRefScriptCapSource(java.util.function.LongUnaryOperator source) {
    this.ebRefScriptCapForEpoch = java.util.Objects.requireNonNull(source, "source");
  }

  /**
   * The EB reference-script cap in force at {@code slot}, in bytes: what the forge's EB overflow
   * share may resolve ({@code ProducerWiring.retainWithinEbRefScriptBudget}).
   */
  public long ebRefScriptCapAt(long slot) {
    return ebRefScriptCapForEpoch.applyAsLong(slotToEpoch.applyAsLong(slot));
  }

  /**
   * LEI30-1: the governed {@code maxEndorserBlockExecutionUnits} (update key 47) per EPOCH; {@link
   * Long#MAX_VALUE} (no budget) until sources are installed, which is the case wherever nothing is
   * governed.
   */
  private volatile java.util.function.LongUnaryOperator ebExUnitsMemForEpoch =
      epoch -> Long.MAX_VALUE;

  private volatile java.util.function.LongUnaryOperator ebExUnitsStepsForEpoch =
      epoch -> Long.MAX_VALUE;

  /** Install the per-epoch EB execution-unit budgets (production: {@link LeiosParamsSchedule}). */
  public void setEbExUnitsSources(
      java.util.function.LongUnaryOperator memForEpoch,
      java.util.function.LongUnaryOperator stepsForEpoch) {
    this.ebExUnitsMemForEpoch = java.util.Objects.requireNonNull(memForEpoch, "memForEpoch");
    this.ebExUnitsStepsForEpoch = java.util.Objects.requireNonNull(stepsForEpoch, "stepsForEpoch");
  }

  /** The EB execution-unit memory budget in force at {@code slot}. */
  public long ebExUnitsMemAt(long slot) {
    return ebExUnitsMemForEpoch.applyAsLong(slotToEpoch.applyAsLong(slot));
  }

  /** The EB execution-unit steps budget in force at {@code slot}. */
  public long ebExUnitsStepsAt(long slot) {
    return ebExUnitsStepsForEpoch.applyAsLong(slotToEpoch.applyAsLong(slot));
  }

  /** Current committee size (members covering σ_c of stake). Reflects the latest refresh. */
  public int committeeSize() {
    return committeeState.committee().size();
  }

  /**
   * The live committee's <b>quorum denominator</b> — the whole distribution's total active stake,
   * which {@link LeiosVoteTally} divides by for the exact τ comparison.
   *
   * <p>Exposed because it is <em>not recoverable</em> from anything else this class publishes. It
   * counts stake held by pools that hold no seat — pools truncated out at σ_c, and pools the ledger
   * dropped from the distribution entirely — so summing {@code committee().members()} (or {@link
   * #committeeStake()}) understates it by exactly the amount that decides borderline quorums.
   * Without this accessor a test can only observe the denominator through a quorum verdict, which
   * cannot distinguish "denominator wrong" from "tally wrong".
   */
  public long committeeTotalActiveStake() {
    return committeeState.committee().totalActiveStake();
  }

  /** The seated pools' cumulative stake — the quorum NUMERATOR's ceiling, not its denominator. */
  public long committeeStake() {
    return committeeState.committee().committeeStake();
  }

  /** How many of this bean's own pools currently sit on the committee (and so can vote). */
  public int localCommitteeCount() {
    return committeeState.localPools().size();
  }

  /** Whether {@code poolId} is on the current committee. */
  public boolean committeeContains(byte[] poolId) {
    return committeeState.committee().voterId(poolId).isPresent();
  }

  /**
   * Stop casting votes until {@link #resumeVoting} — {@code BEAN-ADR-20260817-10}. See {@link
   * #votingSuspendedReason} for what is and is not suspended.
   *
   * @param reason the operator-facing reason, carried on the {@link #status()} line
   * @return {@code true} iff this call is the one that suspended voting, so the caller logs the
   *     transition exactly once however often it re-asserts it
   */
  public boolean suspendVoting(String reason) {
    return votingSuspendedReason.compareAndSet(null, reason);
  }

  /**
   * Resume casting votes. The counterpart of {@link #suspendVoting}: a later successful committee
   * refresh means the seat table is current again, so bean must vote again with no restart.
   *
   * <p><b>A closure gap is not lifted here.</b> The latch is shared by two causes, and every caller
   * of this method knows only about the committee one — a successful refresh proves the seat table
   * can be re-derived and says nothing whatever about a closure bean never obtained. Lifting on it
   * would resume voting from the same incomplete ledger at the next epoch boundary: the fail-open
   * this change closes, moved one level up. So while a gap holds, the reason is re-stated as the
   * gap (the committee cause, if that is what was latched, HAS cleared) and no recovery is
   * reported.
   *
   * @return {@code true} iff voting had been suspended AND is now lifted (so the caller logs the
   *     recovery exactly once)
   */
  public boolean resumeVoting() {
    String gap = unobtainableClosureGap();
    if (gap != null) {
      votingSuspendedReason.set(gap);
      return false;
    }
    return votingSuspendedReason.getAndSet(null) != null;
  }

  /** Whether vote casting is currently suspended ({@link #suspendVoting}). */
  public boolean votingSuspended() {
    return votingSuspendedReason.get() != null;
  }

  /**
   * Wire the shared certified-EB closure fault record onto the periodic status line ({@link
   * #closureDivergence}) and onto the vote/certify gates ({@link #closureGapSuspension}). Set once
   * at startup, before the pulse starts.
   */
  public void setClosureDivergence(LeiosClosureDivergence divergence) {
    this.closureDivergence = divergence;
  }

  /** Wire the closure repair queue onto the periodic status line. */
  public void setClosureRepair(LeiosClosureRepair repair) {
    this.closureRepair = repair;
  }

  /**
   * The vote/certify gate for an <b>UNOBTAINABLE</b> certified closure: the reason bean must not
   * act on its Leios state, or {@code null} when no gap is recorded. Latches the reason onto {@link
   * #votingSuspendedReason} (so the operator sees it on the status line) and announces the
   * transition once.
   *
   * <p><b>Derived, not remembered.</b> The count only ever rises — {@link LeiosClosureDivergence}
   * has no un-record — so re-deriving this on every gate costs one atomic read and buys two things
   * a one-shot latch cannot. It cannot be lost: whatever clears the shared latch, the next vote or
   * certify decision re-establishes the refusal before it acts, so no vote can slip through a
   * window opened by the other cause's recovery. And a producer that never reaches the vote path
   * still reports the gap the first time it is asked to certify.
   *
   * <p><b>What lifts it: a rebuild of the ledger, and nothing less.</b> Unlike the committee cause,
   * which heals the moment a join succeeds, an unobtainable closure leaves <em>no in-process
   * evidence that could ever prove the state is correct again</em>, and the taint provably grows
   * rather than decays (2,118 of the 2,120 measured events were {@code input not found in UTxO},
   * the cascade from earlier missing outputs). A lift condition that cannot be evidenced must not
   * be invented, so no timer and no epoch boundary clears this; a restart, which re-derives the
   * ledger from a snapshot or genesis, does.
   *
   * <p><b>2026-08-26 — the rebuild no longer waits for a human.</b> Every conceded closure is now
   * queued in {@link LeiosClosureRepair}, which keeps re-fetching it across every closure source.
   * The first one that comes back writes {@link LeiosRefoldMarker}, so the next boot rebuilds from
   * genesis over the LOCAL chain store and this suspension lifts with it. The lift condition is
   * unchanged — still a real rebuild, never a timer — but reaching it is now automatic. Before
   * this, the 2026-08-25 divergence sat suspended for a full day until an operator noticed. The
   * liveness price is bounded and local: bean keeps following, serving, and forging plain RBs, and
   * gives up only the Leios artefacts that are computed from the state it knows is wrong.
   */
  private String closureGapSuspension() {
    String gap = unobtainableClosureGap();
    if (gap != null && suspendVoting(gap)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios: a certified EB closure was UNOBTAINABLE (%s) — the certifying RB applied"
                  + " BODY-ONLY, so the local UTxO/σ does not describe the chain for that EB and"
                  + " the seat order derived from σ may already be superseded. bean is NOT VOTING"
                  + " and NOT CERTIFYING until the ledger is rebuilt (there is no refold path"
                  + " in-process); following, serving and plain-RB forging continue.",
              gap));
    }
    return gap;
  }

  /** The reason text for an UNOBTAINABLE closure gap, or {@code null} when none is recorded. */
  private String unobtainableClosureGap() {
    LeiosClosureDivergence closures = this.closureDivergence;
    if (closures == null) {
      return null; // no Leios fold path wired — nothing can have been missed
    }
    long gaps = closures.count(LeiosClosureDivergence.Kind.UNOBTAINABLE);
    if (gaps == 0) {
      return null;
    }
    // The COUNT is the authority, not the latched first occurrence: `record` increments the counter
    // before it compare-and-sets the first, so reading `first` alone would miss the very event that
    // opened the gap if a gate ran between the two.
    return closures
        .first(LeiosClosureDivergence.Kind.UNOBTAINABLE)
        .map(
            f ->
                "certified EB closure UNOBTAINABLE x"
                    + gaps
                    + ", first at slot "
                    + f.certifySlot()
                    + " (rb "
                    + f.certRbHash()
                    + ", eb "
                    + f.ebHash()
                    + ")")
        .orElse("certified EB closure UNOBTAINABLE x" + gaps);
  }

  /** One-line committee summary, shared by build + refresh logging. */
  private static void logCommittee(String label, CommitteeState state, LeiosParams params) {
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 %s: epoch %d, generation %d, committee size %d (σ_c=%d/%d, τ=%d/%d), %d local"
                + " committee pool(s), S_EB-tx=%d B",
            label,
            state.sourceEpoch(),
            state.generation(),
            state.committee().size(),
            params.sigmaCNum(),
            params.sigmaCDen(),
            params.tauNum(),
            params.tauDen(),
            state.localPools().size(),
            params.sizeEbTx()));
    // Republish our seats to the vote trace. Seats ROTATE at every boundary, so a hand-maintained
    // allow-list goes stale silently — and a union across epochs is worse than an incomplete one,
    // because a seat we used to hold now belongs to another pool and its votes get mixed into our
    // data. Doing it here means the trace follows a boundary with no flag edit and no redeploy.
    java.util.Set<Integer> ownSeats = new java.util.HashSet<>();
    for (LocalPool p : state.localPools()) {
      state.committee().voterId(p.poolId()).ifPresent(ownSeats::add);
    }
    com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteTrace.registerOwnSeats(ownSeats);
    // WP12: the FULL seat map, once per refresh — voter_ids are positional, so any divergence
    // from the network's committee (an unseated pool shifts every seat above it and no vote
    // verifies in either direction) must be directly diagnosable from the log, seat by seat.
    StringBuilder seats = new StringBuilder("🌿 committee seats:");
    for (LeiosCommittee.Member m : state.committee().members()) {
      seats
          .append(' ')
          .append(m.voterId())
          .append(':')
          .append(java.util.HexFormat.of().formatHex(m.poolId()).substring(0, 12))
          .append('/')
          .append(m.stake());
    }
    LOG.log(System.Logger.Level.INFO, seats);
  }

  /** The shared producer store — pass to the responder bundle so peers can pull our Leios layer. */
  public LeiosProducerStore store() {
    return store;
  }

  /**
   * B3.4b: the referenced transaction bodies of the fetched EB with the given hash, if fetched —
   * for folding its EB-carried spends into the producer UTxO at RB adoption. Empty if the EB was
   * never fetched (or arrived with no prior announcement, so its slot — and thus its election id —
   * is unknown). The returned list is immutable; its byte[] bodies must not be mutated.
   */
  public Optional<List<byte[]>> ebTxsForEbHash(byte[] ebHash) {
    return Optional.ofNullable(ebTxsByHash.get(ebHash));
  }

  /**
   * How many EB announce slots are retained right now — bounded by {@link #EB_RETENTION}. The
   * retention bound is not observable through the service's behavioural surface, and "the map does
   * not grow without limit" is exactly the property that regressed, so it gets its own gauge.
   */
  int retainedEbAnnounceSlots() {
    return announceSlotByEbHash.size();
  }

  /** How many fetched EB tx closures are retained right now — bounded by {@link #EB_RETENTION}. */
  int retainedEbClosures() {
    return ebTxsByHash.size();
  }

  /**
   * How many closure BYTES are retained right now — bounded by {@link #EB_RETENTION_BYTES}
   * (BEAN-AR-20260818-17). The count gauge above cannot see the amplifier: 1024 retained entries is
   * a fixed number of unbounded-size closures.
   */
  long retainedEbClosureBytes() {
    return ebTxsByHash.bytes();
  }

  /**
   * P1 ({@code lode/plan/leios-fork-recovery.md}) — the closure of EXACTLY the EB {@code ebHash}
   * announced at {@code announceSlot}, the {@code EbFoldingBlockSink.ClosureResolver} the fold
   * consults. Resolution is by <b>hash</b> (the identity); the announce slot is NOT cross-checked,
   * because the recorded slot is overwritable peer input. The announce slot alone is not an
   * identity — two EBs can share it — and serving the wrong one made Gate B validate, and the fold
   * apply, transactions the CertRB never certified.
   */
  public Optional<List<byte[]>> ebTxsFor(long announceSlot, byte[] ebHash) {
    if (ebHash == null) {
      return Optional.empty();
    }
    List<byte[]> txs = ebTxsByHash.get(ebHash);
    if (txs == null) {
      return Optional.empty();
    }
    // The hash is the identity: identical hash means identical EB content. The recorded announce
    // slot is mutable peer input (a later announcement overwrites it), so it must not veto a held
    // closure — doing so made the fold apply the certifying block body-only.
    return Optional.of(txs);
  }

  /**
   * The consumer sink: feed peers' EBs into the voting loop + aggregator and peers' votes into the
   * matching aggregator. Layer it onto each follow connection via {@code LeiosFollow.start}.
   */
  public LeiosFollowSink sink() {
    return new LeiosFollowSink() {
      @Override
      public void announced(LeiosAnnounce.BlockAnnouncement announcement) {
        // Remember the EB's announce slot — the fetch callback below lacks it but the election id +
        // the equivocation window are slot-relative.
        announceSlotByEbHash.put(announcement.ebHash(), announcement.slot());
      }

      @Override
      public void ebFetched(EndorserBlock eb, List<byte[]> referencedTxs) {
        byte[] ebId = eb.id();
        Long slot = announceSlotByEbHash.get(ebId);
        if (slot == null) {
          // No announcement (slot unknown) ⇒ we cannot derive the election id consistently; skip.
          // (LeiosBlockNotify.BlockOffer also carries the slot; LeiosFollow drives announce first.)
          return;
        }
        ebsReceived.incrementAndGet();
        // B3.4b: RETAIN the fetched EB's referenced tx bodies (they were previously discarded —
        // used
        // only for voting) so the RB-adoption path can fold this EB's carried spends into the
        // producer UTxO. Keyed by EB hash + announce slot; the list is snapshotted immutable.
        List<byte[]> captured = List.copyOf(referencedTxs);
        // Upstream reads the vote timing at AcquiredEbTxs: pin it before the closure becomes
        // visible, so no cast gate can see the closure held without its acquisition timing.
        noteClosureAcquired(slot, ebId);
        ebTxsByHash.put(ebId, captured);
        onClosureVisible(ebId); // visible now: a closure inside its window casts now
        // #193: persist this EB's tx bodies durably at observe-time, keyed by its announce slot, so
        // a
        // from-genesis restart replays its EB-carried certs (independent of RB-adoption fold
        // timing).
        ebTxObserver.onEbTxs(slot, ebId, captured);
      }

      @Override
      public void voteReceived(LeiosVote vote) {
        // Pre-respin CIP-wire votes: counted for observability but never tallied — the live respin
        // votes are [rbHash, voterId, sig48] demo-wire messages delivered via onDemoVotes.
        votesReceived.incrementAndGet();
      }
    };
  }

  /**
   * On a forge tick for {@code slot}: first pulse the existing voting contexts ({@link
   * #onVoteTick}, which drives {@link #tryVoteRespin}), then forge an EB from the live mempool and
   * publish/announce it, recording its announce slot and mirroring it to the demo store. A vote for
   * our own EB is not cast here: it must wait for our announcing RB to be adopted (see {@link
   * #onRbAnnouncement}), which establishes the EB's voting context through the announcing-RB
   * observation path. Returns the forged EB, or empty when the mempool is empty.
   */
  public Optional<EndorserBlock> onForgeTick(long slot) {
    // Also run the vote gate on the forge tick (the dedicated startVotePulse thread is the primary
    // pulse — WP5: a forge-only pulse fires far too rarely on a minority-forger net).
    onVoteTick(slot);

    Optional<EndorserBlock> forged = notifier.onForgeTick(slot);
    forged.ifPresent(
        eb -> {
          ebsForged.incrementAndGet();
          byte[] ebId = eb.id();
          announceSlotByEbHash.put(ebId, slot);
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🌿 forged Leios EB %s at slot %d: %d tx ref(s), %d B",
                  shortHex(ebId), slot, eb.referenceCount(), eb.totalTxBytes()));
          // #116: when the demo wire is on (magic-164), mirror the forged EB into the demo store so
          // a prototype peer can pull it over DemoLeiosNotify(18)/DemoLeiosFetch(19). A vote for
          // our own EB must wait for OUR announcing RB to be adopted (onRbAnnouncement) — bean does
          // not announce yet (pre-#115), so no self-vote is attempted here.
          mirrorForgedEbToDemo(eb, slot);
        });
    return forged;
  }

  /**
   * Install bean's selected-tip source (the ChainDb tip header hash) — the respin vote gate reads
   * it on each producer tick. Call once at wiring; {@code null} restores the unknown-tip default
   * (no votes are cast then).
   */
  public void setSelectedTipSupplier(java.util.function.Supplier<Optional<byte[]>> tipHash) {
    this.selectedTipHash = tipHash == null ? Optional::empty : tipHash;
  }

  /**
   * WS93: restrict every certificate this node assembles to the bits {@code source}'s network
   * evidence proves. Call once at wiring, before any announcement; contexts created earlier keep
   * the source they were created with.
   */
  public void setSeatEvidenceSource(SeatEvidenceSource source) {
    this.seatEvidence = source;
  }

  /**
   * Attach the per-EB vote-ledger accounting observer ({@code null} restores the no-op). Call once
   * at wiring, BEFORE the follow starts, so every announcement intake is ledgered.
   */
  public void setVoteAccounting(LeiosVoteAccounting accounting) {
    this.voteAccounting = accounting == null ? LeiosVoteAccounting.NONE : accounting;
  }

  /**
   * Attach the vote-time closure check ({@code null} restores the default — unwired, no effect on
   * voting at all). Call once at wiring. See {@link #voteClosureCheck}'s javadoc for the MONITOR
   * participation guarantee.
   */
  public void setVoteClosureCheck(LeiosVoteClosureCheck check) {
    this.voteClosureCheck = check;
  }

  /**
   * Install the clock the CON7-2 post-closure recheck reads (tests pin it past the deadline to
   * prove the vote is withheld). Package-private: production leaves it null and the recheck falls
   * back to the freshest pulse slot.
   */
  void setVoteClock(java.util.function.LongSupplier clock) {
    this.voteClock = clock;
  }

  /**
   * Attach the announcement-triggered closure acquirer ({@code null} restores the unwired default —
   * acquisition stays entirely offer/CertRB-backstop-driven). Call once at wiring; see {@link
   * #announcedClosureAcquirer}'s javadoc for what this closes.
   */
  public void setAnnouncedClosureAcquirer(java.util.function.Consumer<DemoPoint> acquirer) {
    this.announcedClosureAcquirer = acquirer;
  }

  /**
   * An adopted 12-field Dijkstra header carried an EB announcement: register the announcing RB's
   * respin voting context (at most once per RB hash) under the committee currently in force, and
   * remember the EB's announce slot for the closure-retention path. Called from the adoption path
   * (every adopted header whose {@code leios_announcement} is present); idempotent on re-delivery.
   */
  public void onRbAnnouncement(byte[] rbHash, long rbSlot, byte[] announcedEbHash) {
    // BF-6 lazy path, before registration and outside every lock: a closure that survived a
    // restart in the durable store is held again before the acquisition trigger below asks.
    // Only on the first observation of the RB (re-deliveries are frequent and need nothing).
    if (!byRbHash.containsKey(HashKey.wrap(rbHash))) {
      lazyReemitIfFresh(rbHash, rbSlot, announcedEbHash);
    }
    announceSlotByEbHash.put(announcedEbHash, rbSlot);
    noteRelayReceiveWindow(rbHash, rbSlot);
    LeiosEbAdaptiveTracker adaptive = ebAdaptive;
    if (adaptive != null) {
      adaptive.noteAnnounced(rbHash, rbSlot, announcedEbHash);
    }
    // Registration is a READ-side lifecycle operation: under the lock, the state this context is
    // born under is the state a concurrent refresh would have to replace, so the refresh either
    // runs first (and this context is born on the new generation) or second (and finds this context
    // in the map to advance). Without the lock a context could be inserted after the refresh read
    // the map and before it installed the new state — born stale, and never rebound.
    committeeLifecycle.readLock().lock();
    try {
      CommitteeState state = committeeState;
      byRbHash.computeIfAbsent(
          HashKey.of(rbHash),
          k -> {
            rbAnnounced.incrementAndGet();
            // Vote-ledger intake: exactly once per announcing RB (this lambda runs only on the
            // first observation), so every announced EB opens its accounting row.
            voteAccounting.onAnnouncement(rbHash, announcedEbHash, rbSlot);
            // Announcement-triggered closure acquisition (the no-offer hole fix): nothing else
            // starts acquisition from the announcement itself — a demo-wire offer or the CertRB
            // fold backstop are the only other triggers, and when the standing EB link misses the
            // offer, no in-window acquisition ever runs. Gated on FRESHNESS via lastSweptSlot
            // (never the wall clock): a catch-up replay announces the whole chain in minutes, so
            // an ungated trigger would dial thousands of dead ladders for windows long closed.
            // lastSweptSlot at MIN_VALUE (no vote pulse has ever run) must mean NO trigger.
            java.util.function.Consumer<DemoPoint> acquirer = announcedClosureAcquirer;
            long sweptSlot = lastSweptSlot.get();
            if (acquirer != null
                && sweptSlot != Long.MIN_VALUE
                && sweptSlot <= voteDeadlineSlot(rbSlot, announcedEbHash)
                && !closureHeldFor(rbSlot, announcedEbHash)) {
              acquirer.accept(new DemoPoint(rbSlot, announcedEbHash.clone()));
            }
            LeiosIngestProbe.registered(rbHash, rbSlot);
            return stampSeen(
                new RbContext(
                    rbSlot,
                    rbHash.clone(),
                    announcedEbHash.clone(),
                    state,
                    paramsAt(rbSlot).tauNum(), // L-GOVPARAM: τ in force in the RB's epoch
                    paramsAt(rbSlot).tauDen(),
                    seatEvidence));
          });
    } finally {
      committeeLifecycle.readLock().unlock();
    }
  }

  /**
   * One record per announced EB the moment its closure becomes held, naming the EB and its size.
   *
   * <p>The wait alone cannot be attributed: 2.7 s on a 3-transaction closure is a fetch-path or
   * scheduling problem, the same wait on a 4000-transaction closure is bulk transfer. Carrying
   * {@code txs} and {@code bytes} lets the wait distribution be cut by closure size, which is what
   * separates those two stories. An empty closure is recorded as 0 rather than omitted — it is the
   * most informative case of all, since a long wait with nothing to transfer rules out bandwidth.
   */
  static String closureHeldRecord(
      byte[] rbHash, byte[] ebHash, long announceSlot, int txs, long bytes, long waitMillis) {
    return "🧩 closure held rb="
        + shortHex(rbHash)
        + " eb="
        + shortHex(ebHash)
        + " announce="
        + announceSlot
        + " txs="
        + txs
        + " bytes="
        + bytes
        + " waitMs="
        + waitMillis;
  }

  /** Stamp the moment this RB became known to us — the first term of the cast decomposition. */
  private static RbContext stampSeen(RbContext ctx) {
    ctx.announceSeenMillis = System.currentTimeMillis();
    return ctx;
  }

  /**
   * Decompose a cast into the two internal delays that can make it late.
   *
   * <p>A late cast has three unrelated possible causes and the single timestamp on the cast line
   * cannot separate them: we may have LEARNED of the announcing RB late, we may have learned in
   * time and then waited on its EB closure, or both may have been ready and the pulse had simply
   * not run yet. {@code seen2closure} isolates the fetch wait and {@code seen2cast} the total from
   * first knowledge; the absolute offset into the vote window is recoverable offline from the
   * cast's {@code t=} and the announce slot, so it is deliberately not recomputed here — this class
   * has no slot clock, and deriving one from the slot number alone carries up to a full slot of
   * error.
   *
   * <p>A large {@code seen2closure} is a closure-fetch problem; a small one against a large {@code
   * seen2cast} is pulse quantization. {@code ?} means the stamp was never taken.
   */
  static String castDecomposition(
      long announceSeenMillis, long closureHeldMillis, long castMillis) {
    return " seen2closure="
        + (announceSeenMillis == 0 || closureHeldMillis == 0
            ? "?"
            : Long.toString(closureHeldMillis - announceSeenMillis))
        + " seen2cast="
        + (announceSeenMillis == 0 ? "?" : Long.toString(castMillis - announceSeenMillis));
  }

  /**
   * The committee state currently in force. Package-private purely as a test seam: its generation
   * is the lifecycle's ordering key and nothing public exposes it.
   */
  CommitteeState currentCommitteeState() {
    return committeeState;
  }

  /**
   * The live respin context for an announcing RB, or {@code null}. Package-private purely as a test
   * seam: the per-RB lifecycle is not observable through the public surface.
   */
  RbContext contextFor(byte[] rbHash) {
    return byRbHash.get(HashKey.wrap(rbHash));
  }

  /**
   * How many threads are queued on {@link #committeeLifecycle}. Package-private purely as a test
   * seam, and it exists to make a lifecycle test DETERMINISTIC rather than timed: a refresh that
   * cannot proceed is queued (a fair writer enqueues the moment a reader holds the lock), and a
   * refresh that can proceed acquires without ever enqueueing — so "has the refresh been shut out?"
   * is answerable exactly, with no sleep and no timing window.
   */
  int lifecycleQueueLength() {
    return committeeLifecycle.getQueueLength();
  }

  /**
   * This thread's reentrant READ holds on {@link #committeeLifecycle}. Package-private purely as a
   * test seam, and it is the only way to assert the publication rule DIRECTLY: a vote observer runs
   * on the publishing thread, so a non-zero hold count there means the committee that chose the
   * seat is provably still the one in force. Asserting it through a refresh race instead only
   * proves that the refresh did not happen to win, which a narrowed lock scope passes.
   */
  int lifecycleReadHoldCount() {
    return committeeLifecycle.getReadHoldCount();
  }

  /** The recheck's fallback clock. Package-private purely as a test seam (AD49). */
  long lastVotePulseSlotForTest() {
    return lastVotePulseSlot.get();
  }

  /**
   * The per-slot vote pulse (WP5): run the respin vote gate against {@code now} AND sweep every
   * live announcing-RB context whose vote deadline has passed, classifying a missed window ONCE —
   * tip-not-announcer / announced-but-no-closure / closure-but-window-missed — into the 🌿 status
   * counters, then pruning stale contexts. Called every ~{@value #VOTE_PULSE_MILLIS} ms by {@link
   * #startVotePulse} (and on each forge tick); idempotent within a slot for the sweep half.
   */
  public void onVoteTick(long now) {
    // CON7-2: the recheck's fallback clock — the freshest pulse slot. AD49: monotone, so a
    // delayed concurrent tick cannot regress it (a regressed clock lets a TooLate vote through).
    lastVotePulseSlot.accumulateAndGet(now, Math::max);
    // BF-6: once, before the first gate run, re-emit the acquisitions a restart forgot.
    LeiosRestartReemit reemit = restartReemit;
    if (reemit != null) {
      reemit.runOnce(now);
    }
    tryVoteRespin(now);
    long previous = lastSweptSlot.getAndAccumulate(now, Math::max);
    if (now > previous) {
      sweepMissedWindows(now);
    }
    // Vote-ledger: the slot tick AFTER the sweep, so a same-tick miss classification (the sweep
    // fires at window close, exactly when the ledger finalizes) reaches the row before its write.
    voteAccounting.onSlot(now);
    LeiosEbAdaptiveTracker adaptive = ebAdaptive;
    if (adaptive != null) {
      try { // observation only: it must never stop the status, tally or summary lines after it
        adaptive.tick(now);
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "📐 eb-adaptive: tick failed (continuing): " + e);
      }
    }
  }

  /**
   * Start the dedicated <b>vote pulse</b> — a virtual thread driving {@link #onVoteTick} with the
   * wall-clock slot every {@value #VOTE_PULSE_MILLIS} ms until {@code running} goes false. This is
   * the WP5 root-cause fix: the only prior pulse was the FORGE tick, which fires only when bean
   * itself forges — on a net where bean forges a small minority of blocks, the {@code [announce+3,
   * announce+7]} window essentially never coincided with a forge, so no vote was ever cast. The
   * upstream voter is likewise slot-clock-driven, independent of forging ({@code LeiosVoting.hs}).
   * Idempotent (a second call is a no-op); defensive — a tick failure is logged and never stops the
   * pulse.
   */
  public void startVotePulse(
      java.util.function.LongSupplier currentSlot, java.util.function.BooleanSupplier running) {
    // No boundary source: keep the historic flat cadence exactly.
    startVotePulse(currentSlot, running, () -> VOTE_PULSE_MILLIS);
  }

  /**
   * As above, with {@code millisToNextSlotBoundary} so the pulse can land just after a slot starts
   * instead of at an arbitrary phase. See {@link #pulseSleepMillis}.
   */
  public void startVotePulse(
      java.util.function.LongSupplier currentSlot,
      java.util.function.BooleanSupplier running,
      java.util.function.LongSupplier millisToNextSlotBoundary) {
    if (!votePulseStarted.compareAndSet(false, true)) {
      return; // already pulsing
    }
    if (voteWakeSlot == null) {
      voteWakeSlot = currentSlot; // the window wake casts on the pulse's own slot clock
    }
    if (closureCastExecutor == null) {
      closureCastExecutor =
          java.util.concurrent.Executors.newSingleThreadExecutor(
              Thread.ofPlatform()
                  .daemon()
                  .name("leios-vote-on-closure")
                  .uncaughtExceptionHandler(NodeFatal.HANDLER)
                  .factory());
    }
    Thread.ofVirtual()
        .name("leios-vote-pulse")
        // WS78: node-wide: a pulse's exception is logged and the pulse goes on; an Error halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              try {
                while (running.getAsBoolean()) {
                  try {
                    lastPulseTickMillis = System.currentTimeMillis(); // WP8: liveness gauge
                    long slot = currentSlot.getAsLong();
                    if (slot >= 0) {
                      onVoteTick(slot);
                    }
                    // WP14: the 🌿 status used to print ONLY on a committee refresh (once per
                    // epoch), so the per-gate skip counters were invisible between refreshes —
                    // repeatedly costing live debugging time. Print it periodically off the pulse.
                    if (statusLogDue(lastPulseTickMillis)) {
                      LOG.log(System.Logger.Level.INFO, "🌿 leios status (periodic) — " + status());
                      // WP16-instr: the per-RB tally dump — so an operator can grep an on-chain
                      // cert's announcer hash and see whether bean tallies it, and at what %.
                      LOG.log(System.Logger.Level.INFO, tallyDump());
                      // The vote-ledger's headline metric + miss breakdown ride the same cadence.
                      String voteSummary = voteAccounting.summaryLine();
                      if (!voteSummary.isEmpty()) {
                        LOG.log(System.Logger.Level.INFO, voteSummary);
                      }
                      LeiosEbAdaptiveTracker adaptiveNow = ebAdaptive;
                      if (adaptiveNow != null) {
                        adaptiveNow.summaryDue(lastPulseTickMillis)
                            .ifPresent(line -> LOG.log(System.Logger.Level.INFO, line));
                        adaptiveNow
                            .networkSummaryDue(lastPulseTickMillis)
                            .ifPresent(line -> LOG.log(System.Logger.Level.INFO, line));
                      }
                      LeiosCertShadow shadowNow = certShadow;
                      if (shadowNow != null
                          && lastPulseTickMillis - lastShadowLogMillis >= SHADOW_LOG_EVERY_MILLIS) {
                        lastShadowLogMillis = lastPulseTickMillis;
                        LOG.log(System.Logger.Level.INFO, shadowNow.summaryLine());
                      }
                    }
                  } catch (Throwable t) {
                    // WP8: NOTHING may kill the pulse silently — a dead pulse froze all voting on
                    // the live node while every other counter kept moving. Log and keep pulsing.
                    // WS78: an Error is not survivable here (it is node-wide): the thread's
                    // NodeFatal handler halts the node instead, loudly.
                    if (t instanceof Error fatal) {
                      throw fatal;
                    }
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "🗳 vote pulse tick failed (continuing): " + t);
                  }
                  try {
                    long boundary;
                    try {
                      boundary = millisToNextSlotBoundary.getAsLong();
                    } catch (RuntimeException noClock) {
                      boundary = VOTE_PULSE_MILLIS; // never let the clock stop the pulse
                    }
                    Thread.sleep(pulseSleepMillis(boundary));
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                }
                LOG.log(
                    System.Logger.Level.WARNING,
                    "🗳 vote pulse STOPPED (producer no longer running)");
              } finally {
                // The pulse is the last voting driver — once it exits (stop OR interrupt), no
                // further vote is possible, so flush the vote ledger's open windows as SHUTDOWN.
                voteAccounting.onShutdown();
                monitorCheckWorker.close(); // ZD81: no further MONITOR checks can matter
                precheckWorker.close(); // no further vote can read a pre-window verdict
                closePresigner(); // nor use a pre-signature, nor be woken at a window
                if (closureCastExecutor instanceof java.util.concurrent.ExecutorService caster) {
                  caster.shutdownNow(); // nor be cast on a closure's arrival
                }
                LeiosEbAdaptiveTracker adaptiveStop = ebAdaptive;
                if (adaptiveStop != null) {
                  adaptiveStop.controller().flush(); // the last queued state write reaches disk
                  adaptiveStop.flushNetwork();
                }
              }
            });
  }

  /**
   * Classify (once) every context whose vote window has closed without a local vote, and prune
   * contexts older than {@link #CONTEXT_RETENTION_SLOTS}. Priority mirrors the gate order: the tip
   * never being the announcer masks everything else; then a closure that never arrived in-window —
   * still absent now ⇒ <b>no-closure</b>, present now (it landed late) or seen only in-window
   * without a cast ⇒ <b>window-missed</b>.
   */
  private void sweepMissedWindows(long now) {
    byRbHash
        .values()
        .forEach(
            ctx -> {
              long deadline = voteDeadlineSlot(ctx);
              if (now <= deadline
                  && ctx.voteLedger == null
                  && ctx.announcerWaitStartMillis != 0
                  && !ctx.tipMovedWhileAwaitingState
                  && tipMovedOffAnnouncer(ctx)) {
                ctx.tipMovedWhileAwaitingState = true;
              }
              // MONITOR ONLY, and only once the window has already closed on a vote WE cast: this
              // measures what ENFORCE would have refused, strictly after the vote has left, so it
              // can never delay or suppress it. ENFORCE runs earlier, inside tryVoteRespin. A
              // captured ctx.voteLedger is the announcer snapshot. No snapshot means the EB was
              // seen only after the tip moved: closureCheckOnce records NOT JUDGED and does not
              // fall back to the moved tip.
              LeiosVoteClosureCheck check = voteClosureCheck;
              if (check != null
                  && check.mode() == LeiosVoteClosureCheck.Mode.MONITOR
                  && now > deadline
                  && ctx.votedLocally) {
                submitMonitorCheck(ctx);
              }
              if (now > deadline
                  && ctx.voteLedger == null
                  && ctx.announcerWaitStartMillis != 0
                  && ctx.announcerNeverReadyCounted.compareAndSet(false, true)) {
                announcerNeverReady.incrementAndGet();
                // MONITOR casts without the state, so "no vote" would be false for a voted context.
                boolean noVote =
                    ctx.voteLedger == null
                        && (!ctx.votedLocally
                            || (check != null
                                && check.mode() == LeiosVoteClosureCheck.Mode.ENFORCE));
                LOG.log(
                    noVote ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
                    String.format(
                        "🗳 no-announcer-state: the ledger state at the announcing RB never became"
                            + " available in the vote window, no closure check%s: rb=%s"
                            + " announceSlot=%d voted=%b waitMs=%d",
                        noVote ? ", no vote" : "",
                        shortHex(ctx.rbHash),
                        ctx.announceSlot,
                        ctx.votedLocally,
                        System.currentTimeMillis() - ctx.announcerWaitStartMillis));
              }
              if (now > deadline
                  && !ctx.votedLocally
                  && ctx.classified.compareAndSet(false, true)) {
                if (now - deadline > FRESH_SKIP_HORIZON_SLOTS) {
                  // WP14: the window was long past when this context was first classifiable —
                  // a catch-up/backlog re-observation, never actionable. Kept OUT of the per-gate
                  // counters (which they drowned live) and off the first-3 diagnostics budget.
                  skipExpiredBacklog.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "expired-backlog");
                } else if (ctx.voteLedger == null
                    && ctx.announcerWaitStartMillis != 0
                    && !ctx.noLocalSeatObserved) {
                  if (ctx.tipMovedWhileAwaitingState) {
                    // The chain moved past before the announcer folded: a legitimate non-vote
                    // (ChainTipDoesNotAnnounce), not a state fault and not votable.
                    skipWindowMissed.incrementAndGet();
                    voteAccounting.onMissClassified(ctx.rbHash, "window-missed-tip-moved");
                  } else {
                    // The exact announcer state never arrived: not a refusal, not an INVALID.
                    voteAccounting.onMissClassified(ctx.rbHash, "no-announcer-state");
                  }
                } else if (ctx.closureInvalidObserved) {
                  // ENFORCE refused this window before the seat gate ever ran — name that gate,
                  // never mislabel it as no-local-seat.
                  voteAccounting.onMissClassified(ctx.rbHash, "closure-invalid");
                } else if (ctx.noLocalSeatObserved) {
                  // WP8: every earlier gate passed — name the REAL gate, never mislabel it as a
                  // tip miss.
                  skipNoLocalSeat.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "no-local-seat");
                  votePathDeclined(ctx, "no-local-seat");
                } else if (!ctx.sawTipMatchInWindow) {
                  long n = skipTipNotAnnouncer.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "tip-not-announcer");
                  votePathDeclined(ctx, "tip-not-announcer");
                  if (n <= 3) {
                    // WP8 diagnostics: the first few FRESH misses carry enough to pinpoint a live
                    // freeze (which RB, when, and what the tip was at classification).
                    LOG.log(
                        System.Logger.Level.WARNING,
                        String.format(
                            "🗳 skip[tip-not-announcer #%d]: rb=%s announceSlot=%d now=%d tip=%s",
                            n,
                            shortHex(ctx.rbHash),
                            ctx.announceSlot,
                            now,
                            selectedTipHash
                                .get()
                                .map(LeiosProducerService::shortHex)
                                .orElse("unknown")));
                  }
                } else if (!ctx.sawClosureInWindow && !closureHeld(ctx)) {
                  skipNoClosure.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "no-closure");
                  votePathDeclined(ctx, "no-closure");
                } else if (!ctx.sawClosureInWindow && tipMovedOffAnnouncer(ctx)) {
                  // Observability-only label refinement (the 🌿 counter is IDENTICAL): the tip
                  // matched in-window but the chain moved past the announcer before closure+tip
                  // ever aligned — the upstream LeiosVoting.hs ChainTipDoesNotAnnounce shape, a
                  // legitimate enumerated non-vote the ledger accounts as CHAIN_MOVED_PAST.
                  skipWindowMissed.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "window-missed-tip-moved");
                  votePathDeclined(ctx, "window-missed-tip-moved");
                } else {
                  skipWindowMissed.incrementAndGet();
                  voteAccounting.onMissClassified(ctx.rbHash, "window-missed");
                  votePathDeclined(ctx, "window-missed");
                }
                // Vote-ledger: this rb's network tally at deadline passage — rides NO_CLOSURE
                // rows so a network-wide diffusion failure self-documents (observability only).
                TallyStat tallyAtDeadline = ctx.tallyStat();
                voteAccounting.onTallyAtDeadline(
                    ctx.rbHash, tallyAtDeadline.fraction(), tallyAtDeadline.signers());
              }
            });
    // voteLedger's only long-lived owner is this map. Null the field as the context leaves,
    // so the immutable overlay chain becomes unreachable with the prune rather than waiting
    // on whatever still holds the RbContext. The handle pins no LSM run (see the field).
    byRbHash
        .entrySet()
        .removeIf(
            e -> {
              RbContext ctx = e.getValue();
              boolean drop = now > ctx.announceSlot + CONTEXT_RETENTION_SLOTS;
              if (drop) {
                ctx.voteLedger = null;
              }
              return drop;
            });
  }

  /**
   * Whether bean's selected tip is no longer this announcer at classification time — the sweep's
   * moved-past discriminator for the accounting label ONLY (never a voting decision). An unknown
   * tip conservatively counts as "not moved", so ambiguity never excludes a window from the votable
   * denominator.
   */
  private boolean tipMovedOffAnnouncer(RbContext ctx) {
    return selectedTipHash.get().map(t -> !java.util.Arrays.equals(t, ctx.rbHash)).orElse(false);
  }

  /** WP5 gauges (also on the 🌿 status line): announcing RBs whose context was created. */
  public long rbAnnouncementsObserved() {
    return rbAnnounced.get();
  }

  /** Windows missed because the selected tip was never the announcing RB in-window. */
  public long voteSkipTipNotAnnouncer() {
    return skipTipNotAnnouncer.get();
  }

  /** Windows missed because the announced EB's closure never arrived (still absent). */
  public long voteSkipNoClosure() {
    return skipNoClosure.get();
  }

  /** Windows where the gates aligned too late (e.g. the closure landed after the deadline). */
  public long voteSkipWindowMissed() {
    return skipWindowMissed.get();
  }

  /** consensus#2584: votes rejected on arrival for claiming a non-existent committee seat. */
  public long votesOutOfRangeSeat() {
    return votesOutOfRangeSeat.get();
  }

  /** Windows where every earlier gate passed but bean held no seat on the current committee. */
  public long voteSkipNoLocalSeat() {
    return skipNoLocalSeat.get();
  }

  /** WP14: unactionable catch-up/backlog windows (already long past when first classifiable). */
  public long voteSkipExpiredBacklog() {
    return skipExpiredBacklog.get();
  }

  /**
   * Respin votes received off the wire (the demo relay store's vote observer): each is verified
   * against its seat's pool-id-derived key over the 34-byte {@code 0x5820‖rbHash} preimage and
   * tallied on the matching announcing-RB context. A vote for an RB we have not seen announce is
   * dropped (traced by count only) — never fatal, the upstream receipt rule.
   */
  public void onDemoVotes(List<DemoLeiosNotify.Vote> votes) {
    for (DemoLeiosNotify.Vote vote : votes) {
      votesReceived.incrementAndGet();
      RbContext ctx = byRbHash.get(HashKey.wrap(vote.rbHash()));
      if (ctx == null) {
        votesForUnknownRb.incrementAndGet();
        // Vote-ledger: a follow gap worth an RCA row — peers vote on an RB bean never saw.
        voteAccounting.onUnknownRbVote(vote.rbHash());
        // The sampled sighting line (off by default): the per-minute unknown-rb counter carries no
        // hash, so neither prior investigation could join a sighting to a real RB. Guarded at the
        // call site because vote.rbHash() clones and committeeState is a volatile read.
        if (LeiosIngestProbe.samplingUnknownRbVotes()) {
          LeiosIngestProbe.unknownRb(
              vote.rbHash(), vote.voterId(), committeeState.committee(), lastSweptSlot.get());
        }
        continue;
      }
      // consensus#2584 (rc-2026w50): a vote claiming a non-existent committee seat is rejected
      // HERE, on arrival — before the tally, any buffering, or certificate assembly. The tally
      // applies the same bound (LeiosVoteTally.judge), but arrival is the producer's contract:
      // an out-of-range seat must cost no pairing and enter no queue. committeeState is the
      // committee offerJudged judges under (advanceTo installs it or drops the vote), so the
      // bound below is the tally's bound, checked one layer earlier.
      int committeeSize = committeeState.committee().size();
      if (vote.voterId() < 0 || vote.voterId() >= committeeSize) {
        votesOutOfRangeSeat.incrementAndGet();
        continue;
      }
      // PER VOTE, not per batch (see committeeLifecycle): each offer runs at least one BLS pairing
      // and a whole MsgLeiosVotes batch behind one read lock would hold an epoch boundary off for
      // the length of the batch. WP8: verify against the committee in force at THIS vote.
      boolean quorum;
      // E35: for a vote on an announcing RB the tracker follows (ours, and with the network
      // estimator on any fresh one), note the arrival when the tally accepted it (the signer
      // count grew). Read-only on the tally; other RBs pay one map lookup.
      LeiosEbAdaptiveTracker adaptive = ebAdaptive;
      boolean ownRb = adaptive != null && adaptive.follows(vote.rbHash());
      int signersBefore = ownRb ? ctx.tallyStat().signers() : 0;
      long arrivalMillis = ownRb ? System.currentTimeMillis() : 0L;
      RbContext.Offered offered;
      committeeLifecycle.readLock().lock();
      try {
        offered = ctx.offerJudged(vote, committeeState);
      } finally {
        committeeLifecycle.readLock().unlock();
      }
      quorum = offered.newQuorum();
      if (offered.invalidSignature() || offered.accepted()) {
        // Owner 2026-11-22, "per seat, first valid wins": the relay holds this seat for the first
        // vote it relayed; a proven-invalid one frees the seat for ONE more vote, and a vote the
        // tally verified and counted is relayed even when a forgery took its seat ("relay
        // tally-accepted votes too"). Outside the lifecycle lock; takes the relay filter's monitor
        // and, to publish, the store's votePublication leaf.
        LeiosRelayStore ds = this.demoStore;
        if (ds != null) {
          if (offered.invalidSignature()) {
            ds.voteProvenInvalid(vote.rbHash(), vote.voterId(), vote.signature());
          } else {
            ds.voteProvenValid(vote);
          }
        }
      }
      if (ownRb && ctx.tallyStat().signers() > signersBefore) {
        adaptive.noteVote(vote.rbHash(), arrivalMillis);
      }
      if (quorum) {
        long n = certsFinalized.incrementAndGet();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌿 Leios quorum cert #%d ready for RB %s (peer vote completed quorum, announce"
                    + " slot %d)",
                n, shortHex(vote.rbHash()), ctx.announceSlot));
      }
    }
  }

  /**
   * BF-4 ({@link LeiosLateVoteGate.Deadlines}): upstream's receive deadline {@code voteUntil} for a
   * peer vote on announcing RB {@code rbHash}, in epoch milliseconds — the announcing slot's onset
   * plus {@code 3·key40 + key41 + key42} ({@link LeiosParams#voteUntilOffsetMs}), never earlier
   * than this node's own (possibly overridden) cast deadline plus {@code key42}, so an override
   * cannot make an honest vote late. {@link LeiosLateVoteGate#UNKNOWN_DEADLINE} without a context
   * for the RB or without the wall clock: such a vote takes the pre-BF-4 path. Cheap: a map lookup
   * and the parameters of one epoch; no lock.
   */
  public long peerVoteDeadlineMillis(byte[] rbHash) {
    java.util.function.LongUnaryOperator start = slotStartMillis;
    if (rbHash == null || start == null || voteWallClock == null) {
      return LeiosLateVoteGate.UNKNOWN_DEADLINE;
    }
    RbContext ctx = byRbHash.get(HashKey.wrap(rbHash));
    if (ctx == null) {
      return LeiosLateVoteGate.UNKNOWN_DEADLINE;
    }
    try {
      long onset = start.applyAsLong(ctx.announceSlot);
      if (onset <= 0) {
        return LeiosLateVoteGate.UNKNOWN_DEADLINE;
      }
      LeiosParams p = paramsAt(ctx.announceSlot);
      long offset =
          Math.max(
              p.voteUntilOffsetMs(),
              Math.addExact(voteTimingFor(ctx).deadlineOffsetMs(), p.diffusionPeriodMs()));
      return Math.addExact(onset, offset);
    } catch (RuntimeException unplaceable) {
      return LeiosLateVoteGate.UNKNOWN_DEADLINE;
    }
  }

  /**
   * BF-4 ({@link LeiosLateVoteGate.Signatures}): check a LATE peer vote's signature under its
   * claimed seat's key only — upstream's {@code validateLeiosVote}: one pairing, no recovery scan,
   * no tally, no committee lock (the committee in force is a volatile snapshot). {@code
   * UNVERIFIABLE} (no pairing) when the RB has no context, the committee in force is not valid for
   * the RB's epoch (an epoch boundary: the seat table may have moved), or the seat is out of range
   * or keyless — a vote this node cannot judge is dropped, never penalized.
   */
  public LeiosLateVoteGate.Verdict verifyLatePeerVote(DemoLeiosNotify.Vote vote) {
    CommitteeState inForce = committeeState;
    RbContext ctx = vote == null ? null : byRbHash.get(HashKey.wrap(vote.rbHash()));
    if (ctx == null
        || inForce == null
        || !inForce.validForEpoch(slotToEpoch.applyAsLong(ctx.announceSlot))) {
      return LeiosLateVoteGate.Verdict.UNVERIFIABLE;
    }
    List<byte[]> keys = inForce.committeeKeys();
    int seat = vote.voterId();
    if (seat < 0 || seat >= keys.size() || LeiosVoteTally.isKeylessSeatKey(keys.get(seat))) {
      return LeiosLateVoteGate.Verdict.UNVERIFIABLE;
    }
    return BlsVote.verifyDemoVote(
            keys.get(seat), LeiosVoteTally.signableMessage(vote.rbHash()), vote.signature())
        ? LeiosLateVoteGate.Verdict.VALID
        : LeiosLateVoteGate.Verdict.INVALID;
  }

  /**
   * The {@code ForgeLoop.LeiosAnnounceSource} — forge + publish the EB carrying the mempool
   * <b>overflow</b> the RB-body packing left behind ({@code NodeKernel.hs:885-931}: {@code rbTxs =
   * take rbCap; ebTxs = the disjoint remainder}, same snapshot, mempool order) and return the
   * header field 11 announcement {@code [announced_eb(hash32), announced_eb_size(uint32)]}. No
   * overflow ⇒ empty (nil announcement, no EB — the upstream {@code mkAndStoreEb} rule). The EB +
   * its closure are persisted into the producer store AND the demo relay store BEFORE this returns
   * (i.e. before the announcing header is finalised + diffused), so a peer that fetches the header
   * can pull the closure in the same round-trip. The announced hash is the wire EB-body hash
   * ({@code Blake2b256} over the fixed-width demo encoding) and the announced size is the upstream
   * STRUCTURED {@code leiosEbBytesSize} formula — not the wire-body byte length.
   *
   * <p>Under the rc-2026w41 wire ({@link #setDemoWireGeneration}) the EB holds the longest prefix
   * whose reference list fits the reference capacity of {@code maxEndorserBlockReferencesSize} in
   * force at {@code slot}, clamped to 600,000 bytes ({@code leiosEndorserBlockCapacity},
   * ouroboros-consensus {@code 5cc95f4c}, {@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:846-871};
   * see {@link com.zw3rk.bean.consensus.leios.EbForge#forge(WireGeneration, List, long, long,
   * boolean)}), so a W41 peer's {@code LeiosEbTooBig} header check and its 600 kB fetch limit
   * accept it.
   */
  public Optional<byte[]> announceOverflow(long slot, List<Mempool.Tx> overflow) {
    Optional<PreparedAnnouncement> prepared = prepareOverflow(slot, overflow);
    prepared.ifPresent(
        p -> {
          p.publish().accept(PhaseMarks.NONE);
          notifier.commit(p.ebId());
        });
    return prepared.map(PreparedAnnouncement::encoded);
  }

  /**
   * Live forge source: reserve an EB non-destructively and return callbacks tied to the RB append.
   * The mempool certification sink remains the only destructive removal point.
   *
   * <p>The EB is published to the producer store and mirrored to the demo store only in the commit
   * callback, i.e. after the announcing RB appended and before its header leaves the node. An
   * aborted reservation (the append lost a race, so the slot is re-forged on a new tip) therefore
   * leaves no EB, no block offer and no announce-slot entry behind.
   */
  public Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveOverflowAnnouncement(long slot, List<Mempool.Tx> overflow) {
    return reserveOverflowAnnouncement(slot, overflow, null);
  }

  /**
   * As above, using {@code prepared} (from {@link #prepareEbAhead}) when it is provably the EB a
   * fresh build would produce now; otherwise (or when null) builds fresh, exactly as without it.
   */
  public Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveOverflowAnnouncement(long slot, List<Mempool.Tx> overflow, PreparedEb preparedEb) {
    return prepareOverflow(slot, overflow, preparedEb)
        .map(
            prepared ->
                new com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement(
                    prepared.encoded(),
                    () -> {
                      // Default-off phase timers: one forge-eb-commit line per commit (async sink).
                      final ForgePhaseTimers.Phases ph =
                          ForgePhaseTimers.start(
                              ForgePhaseTimers.COMMIT_TAG,
                              ForgePhaseTimers.COMMIT_FIELDS,
                              slot,
                              ForgePhaseTimers.enabled() ? ForgePhaseTimers.asyncSink() : null);
                      try {
                        try {
                          prepared.publish().accept(ph);
                        } catch (Throwable publishFailed) {
                          // The RB has appended: the reservation must still commit, whatever the
                          // publish threw (an Error included, E14 b). A failed publish is logged
                          // loudly; peers fetching this EB will not find its closure.
                          LOG.log(
                              System.Logger.Level.ERROR,
                              "🌿 publishing the announced EB failed after the RB appended",
                              publishFailed);
                        }
                        ph.mark("preNotifier");
                        // Sampled before the (possibly blocking) call: names who held the monitor
                        // when the wait began. Null with the timers off.
                        final String holder =
                            ph == ForgePhaseTimers.NOOP ? null : notifier.currentHolder();
                        notifier.commit(prepared.ebId());
                        if (ph != ForgePhaseTimers.NOOP
                            && ph.msOf("notifierWait") > ForgePhaseTimers.HOLDER_REPORT_MS) {
                          ph.note("notifierHolder", holder == null ? "unlabelled" : holder);
                        }
                      } finally {
                        ph.finish();
                      }
                    },
                    () -> notifier.abort(prepared.ebId())));
  }

  /**
   * The EB a CERTIFYING RB on {@code parentHash} announces at {@code slot}, reserved exactly as
   * {@link #reserveOverflowAnnouncement(long, List, PreparedEb)} reserves a plain RB's.
   *
   * <p>Upstream forges an RB that both certifies the parent's EB and announces a fresh one: the
   * body carries only the certificate, and the new EB takes the mempool rebased onto the certified
   * closure (ouroboros-consensus leios-prototype eb760ad93, NodeKernel/Forge.hs:794-836). {@code
   * overflowOnto} is that rebased EB share (the forge body build with no RB body); this method
   * supplies the certified closure, decoded. A closure that is not held or does not decode
   * announces nothing — the RB still certifies, as it did before this path existed.
   */
  public Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveCertifyingAnnouncement(
          long slot,
          byte[] parentHash,
          java.util.function.Function<List<Mempool.Tx>, List<Mempool.Tx>> overflowOnto) {
    return reserveCertifyingAnnouncement(slot, parentHash, overflowOnto, () -> false);
  }

  /**
   * The certify decision of {@link #certifyFor(long, byte[], long, String)} asked AHEAD of the
   * slot, for the certifying pre-build: null when an RB at {@code slot} on {@code parentHash} is
   * likely to certify it, else the first gate that says it will not. The gates are certifyFor's, in
   * its order: closure gap, announcer, the governed gap, the W42 same-epoch rule, closure held, the
   * certificate, the committee epoch. Only the certificate gate is weaker: it asks whether one is
   * ready or its tally has quorum (so the proven or the full-vote path can embed one at the slot).
   *
   * <p>It decides nothing (the slot still runs {@code certifyFor}; a wrong guess costs an unused
   * pre-build) and changes no decision state: no counter, no certify-decision line, no assembly
   * retry, no open-EB veto, no voting suspension (the closure-gap gate reads the divergence count
   * without {@code suspendVoting}). The one shared effect is the closure-held check itself, the
   * same {@code LeiosRelayStore.txsFor} the slot runs: on a closure that does not match its EB it
   * logs the same reference-mismatch WARNING the slot will log, one lead earlier; on a matching one
   * it caches the verified closure, so the slot's own check is a lookup.
   */
  public String certifyAheadReason(long slot, byte[] parentHash, long parentSlot) {
    if (parentHash == null) {
      return "no-parent";
    }
    if (unobtainableClosureGap() != null) {
      return "closure-gap";
    }
    committeeLifecycle.readLock().lock();
    try {
      CommitteeState inForce = committeeState;
      RbContext ctx = byRbHash.get(HashKey.wrap(parentHash));
      if (ctx == null) {
        return "parent-not-announcer";
      }
      long gap = slot - parentSlot;
      long minCertificationGap = paramsAt(slot).minCertificationGap();
      boolean w42Cert = w42CertRules();
      if (!(w42Cert ? gap >= minCertificationGap : gap > minCertificationGap)) {
        return (w42Cert ? "gap<" : "gap<=") + minCertificationGap;
      }
      if (w42Cert && slotToEpoch.applyAsLong(slot) != slotToEpoch.applyAsLong(parentSlot)) {
        return "cross-epoch";
      }
      if (!closureHeld(ctx)) {
        return "no-closure";
      }
      if (!ctx.certificateLikely(inForce.generation())) {
        return "no-quorum";
      }
      // #2558 parity: certifyFor embeds only when the held closure also applies.
      if (voteClosureCheck != null && !closureAppliesForCertify(ctx)) {
        return "closure-invalid";
      }
      if (!inForce.validForEpoch(slotToEpoch.applyAsLong(parentSlot))) {
        return "committee-epoch";
      }
      return null;
    } finally {
      committeeLifecycle.readLock().unlock();
    }
  }

  /**
   * The certified closure of {@code parentHash} decoded ahead of the slot, with what the decode
   * depended on, so {@link #reserveCertifyingAnnouncement(long, byte[], PreparedClosure,
   * java.util.function.Function, java.util.function.BooleanSupplier)} can reuse it when nothing
   * moved. Holds no reservation.
   */
  public record PreparedClosure(
      byte[] parentHash,
      List<byte[]> heldBytes,
      int major,
      LeiosPrototype generation,
      List<Mempool.Tx> decoded) {}

  /** Decode the held closure of {@code parentHash} now; null when not held or not decodable. */
  public PreparedClosure prepareCertifyingClosure(byte[] parentHash) {
    RbContext ctx = parentHash == null ? null : byRbHash.get(HashKey.wrap(parentHash));
    List<byte[]> closure = ctx == null ? null : heldClosureBytes(ctx);
    if (closure == null) {
      return null;
    }
    int major = mempool == null ? 0 : mempool.enactedProtocolMajor();
    LeiosPrototype generation = LeiosPrototype.active();
    List<Mempool.Tx> decoded = new ArrayList<>(closure.size());
    try {
      for (byte[] entry : closure) {
        decoded.add(closureEntryTx(entry, major, generation));
      }
    } catch (RuntimeException undecodable) {
      return null; // the slot-time path decodes again and logs which entry failed
    }
    return new PreparedClosure(
        parentHash.clone(), List.copyOf(closure), major, generation, List.copyOf(decoded));
  }

  /**
   * Whether {@code prepared} decoded exactly {@code held} under {@code major} and {@code
   * generation}: the same entries (by reference, else by content), in the same order.
   */
  public static boolean preparedMatches(
      PreparedClosure prepared,
      byte[] parentHash,
      List<byte[]> held,
      int major,
      LeiosPrototype generation) {
    if (prepared == null
        || !java.util.Arrays.equals(prepared.parentHash(), parentHash)
        || prepared.major() != major
        || prepared.generation() != generation
        || prepared.heldBytes().size() != held.size()) {
      return false;
    }
    for (int i = 0; i < held.size(); i++) {
      byte[] a = prepared.heldBytes().get(i);
      byte[] b = held.get(i);
      if (a != b && !java.util.Arrays.equals(a, b)) {
        return false;
      }
    }
    return true;
  }

  /**
   * As below, decoding the closure at the slot (no pre-built one).
   *
   * <p>{@code budgetCut}, read after {@code overflowOnto} ran, says whether the build gave its EB
   * up because the certifying EB budget was spent (the summary line then says so).
   */
  public Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveCertifyingAnnouncement(
          long slot,
          byte[] parentHash,
          java.util.function.Function<List<Mempool.Tx>, List<Mempool.Tx>> overflowOnto,
          java.util.function.BooleanSupplier budgetCut) {
    return reserveCertifyingAnnouncement(slot, parentHash, null, overflowOnto, budgetCut);
  }

  /**
   * As above, reusing {@code prepared} (the certifying pre-build's decode, may be null) when it
   * decoded exactly the closure held now; then {@code overflowOnto} receives {@code
   * prepared.decoded()} itself, so the caller can recognise its pre-built share by identity.
   * Otherwise the closure is decoded here, as without a pre-build. Either way the EB is reserved
   * here, at the slot, under the notifier monitor: a pre-build never reserves.
   */
  public Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveCertifyingAnnouncement(
          long slot,
          byte[] parentHash,
          PreparedClosure prepared,
          java.util.function.Function<List<Mempool.Tx>, List<Mempool.Tx>> overflowOnto,
          java.util.function.BooleanSupplier budgetCut) {
    RbContext ctx = parentHash == null ? null : byRbHash.get(HashKey.wrap(parentHash));
    List<byte[]> closure = ctx == null ? null : heldClosureBytes(ctx);
    String parent = parentHash == null ? "-" : shortHex(parentHash);
    if (closure == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🏅 certify+announce: slot=%d parent=%s: certified closure not held, no EB announced",
              slot, parent));
      return Optional.empty();
    }
    int major = mempool == null ? 0 : mempool.enactedProtocolMajor();
    if (preparedMatches(prepared, parentHash, closure, major, LeiosPrototype.active())) {
      return reserveCertifyingShare(
          slot, parent, prepared.decoded(), overflowOnto, budgetCut, " (closure pre-decoded)");
    }
    List<Mempool.Tx> decoded = new ArrayList<>(closure.size());
    for (int i = 0; i < closure.size(); i++) {
      try {
        decoded.add(closureEntryTx(closure.get(i), major, LeiosPrototype.active()));
      } catch (RuntimeException undecodable) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🏅 certify+announce: slot=%d parent=%s: closure entry %d/%d does not decode (%s),"
                    + " no EB announced",
                slot, parent, i, closure.size(), undecodable));
        return Optional.empty();
      }
    }
    return reserveCertifyingShare(slot, parent, decoded, overflowOnto, budgetCut, "");
  }

  private Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement>
      reserveCertifyingShare(
          long slot,
          String parent,
          List<Mempool.Tx> decoded,
          java.util.function.Function<List<Mempool.Tx>, List<Mempool.Tx>> overflowOnto,
          java.util.function.BooleanSupplier budgetCut,
          String note) {
    List<Mempool.Tx> overflow = overflowOnto.apply(decoded);
    final boolean cut = budgetCut.getAsBoolean();
    Optional<com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnouncement> reserved =
        reserveOverflowAnnouncement(slot, overflow, null);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🏅 certify+announce: slot=%d parent=%s closure=%d candidates=%s → %s%s",
            slot,
            parent,
            decoded.size(),
            cut ? "budget-cut" : Integer.toString(overflow.size()),
            reserved.isPresent() ? "EB announced" : cut ? "no EB (budget cut)" : "no EB",
            note));
    return reserved;
  }

  /**
   * One held closure entry as a {@link Mempool.Tx}, in the form the store holds it. From W42 an
   * entry is the block-inclusion form {@code [body, witness_set, auxiliary_data/nil, is_valid]}
   * ({@link com.zw3rk.bean.cbor.TxEnvelope#blockInclusionOf}: bean's own EBs, and the fetched
   * closures peers serve), the shape {@link
   * com.zw3rk.bean.ledger.dijkstra.DijkstraTx#decodeClosureEntry} reads for Gate B. Its parts
   * are decoded as the 3-element Dijkstra standalone envelope, and its {@code is_valid} is kept: a
   * {@code false} entry consumes its collateral only. A 3-element entry, and every entry below W42,
   * is a mempool envelope and decodes as one.
   */
  static Mempool.Tx closureEntryTx(byte[] entry, int major, LeiosPrototype generation) {
    if (!generation.atLeast(LeiosPrototype.W42)
        || (entry.length > 0 && (entry[0] & 0xFF) == 0x83)) {
      return Mempool.Tx.decode(entry, major);
    }
    com.zw3rk.bean.cbor.TxEnvelope.Parts parts =
        com.zw3rk.bean.ledger.conway.ConwayBlockBody.openBlockTransaction(entry);
    Mempool.Tx tx =
        Mempool.Tx.decode(
            com.zw3rk.bean.cbor.TxEnvelope.dijkstra(
                parts.body(), parts.witnessSet(), parts.auxiliaryData()),
            major);
    if (parts.valid()) {
      return tx;
    }
    return new Mempool.Tx(
        tx.transaction(),
        tx.witnessSet(),
        tx.rawBody(),
        tx.rawWitnessSet(),
        tx.rawAuxiliaryData(),
        tx.standalone(),
        false,
        tx.size(),
        tx.withdrawalRule(),
        tx.levels());
  }

  /** Transactions currently held by live EB reservations (test and diagnostics). */
  int reservedTransactionCount() {
    return notifier.reservedTransactionCount();
  }

  /** Identity token of the current EB reservation view (changes when a reservation changes). */
  public Object reservationViewToken() {
    return notifier.reservationViewToken();
  }

  /** Lock-free production-RB exclusion for transactions reserved by an EB announcement. */
  public boolean isTransactionReserved(byte[] txId, long slot) {
    return notifier.isTransactionReserved(txId, slot);
  }

  private record PreparedAnnouncement(
      byte[] encoded, byte[] ebId, java.util.function.Consumer<PhaseMarks> publish) {
    PreparedAnnouncement {
      encoded = encoded.clone();
      ebId = ebId.clone();
    }
  }

  private Optional<PreparedAnnouncement> prepareOverflow(long slot, List<Mempool.Tx> overflow) {
    return prepareOverflow(slot, overflow, null);
  }

  private Optional<PreparedAnnouncement> prepareOverflow(
      long slot, List<Mempool.Tx> overflow, PreparedEb prepared) {
    if (overflow.isEmpty()) {
      return Optional.empty(); // nothing beyond the RB body — no EB, nil announcement
    }
    if (quorumUnreachableAt(slot)) {
      noteEbHeldNoQuorum(slot, overflow.size()); // upstream: ebCap zero, no EB, nil announcement
      return Optional.empty();
    }
    // Default-off phase timers (one forge-eb-phases line per reservation, via an async sink).
    final ForgePhaseTimers.Phases phases =
        ForgePhaseTimers.start(
            ForgePhaseTimers.EB_TAG,
            ForgePhaseTimers.EB_FIELDS,
            slot,
            ForgePhaseTimers.enabled() ? ForgePhaseTimers.asyncSink() : null);
    try {
      return prepareOverflowTimed(slot, overflow, prepared, phases);
    } finally {
      phases.finish();
    }
  }

  /** The EB-forge parameters in force at {@code slot}; both build paths read exactly these. */
  record EbParams(
      long expirySlot,
      long sizeEbTx,
      WireGeneration generation,
      long sizeEb,
      long exMem,
      long exSteps) {}

  EbParams ebParamsAt(long slot) {
    // rc-2026w41: the reference list also stays within maxEndorserBlockReferencesSize (S_EB) in
    // force at the slot, clamped to the 600 kB wire ceiling (EbForge.forge). W36 reads no S_EB.
    // LEI30-1: the EB also stays within the maxEndorserBlockExecutionUnits (key 47) in force in
    // the slot's epoch (ungoverned: MAX_VALUE, no budget).
    // w44 adaptive endorsements: every capacity component this EB is cut against, scaled by the
    // controller's factor for this slot, read once per slot so the pre-build and the forge agree
    // (exactly 1 unless the upstream controller applies; ForgeEbCapacityScale.factorAt).
    // The reference-script cap is scaled where the body build reads it (ProducerWiring).
    LeiosParams inForce = paramsAt(slot);
    double factor = com.zw3rk.bean.node.forge.ForgeEbCapacityScale.factorAt(slot);
    return new EbParams(
        inForce.reservationExpirySlot(slot),
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scale(factor, inForce.sizeEbTx()),
        forgeGeneration(),
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scaleReferencesParameter(
            factor, inForce.sizeEb()),
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scale(factor, ebExUnitsMemAt(slot)),
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scale(factor, ebExUnitsStepsAt(slot)));
  }

  /**
   * An EB built ahead of its slot (item 2 of the forge precompute plan): the unreserved selection,
   * the demo block, the announced hash and size and the encoded announcement, all pure functions of
   * the overflow list and the parameters at the slot. Nothing is reserved or published; {@link
   * #reserveOverflowAnnouncement(long, List, PreparedEb)} uses it only if it can prove a fresh
   * build would produce the same EB.
   */
  public static final class PreparedEb {
    private final List<Mempool.Tx> overflow;
    private final LeiosProducerNotifier.PreparedCore core;
    private final EbParams params;
    private final DemoLeiosFetch.Block demoBlock;
    private final byte[] announcedHash;
    private final long announcedSize;
    private final byte[] announcement;

    /** Nanoseconds spent building this EB ahead (EB phase timers); 0 with the timers off. */
    long buildNanos;

    private PreparedEb(
        List<Mempool.Tx> overflow,
        LeiosProducerNotifier.PreparedCore core,
        EbParams params,
        DemoLeiosFetch.Block demoBlock,
        byte[] announcedHash,
        long announcedSize,
        byte[] announcement) {
      this.overflow = overflow;
      this.core = core;
      this.params = params;
      this.demoBlock = demoBlock;
      this.announcedHash = announcedHash;
      this.announcedSize = announcedSize;
      this.announcement = announcement;
    }

    /** The encoded {@code [announced_eb, announced_eb_size]} a use of this EB announces. */
    public byte[] announcement() {
      return announcement.clone();
    }

    public byte[] announcedHash() {
      return announcedHash.clone();
    }

    public long announcedSize() {
      return announcedSize;
    }

    /** The EB's id (the reservation key). */
    public byte[] ebId() {
      return core.eb().id();
    }
  }

  /**
   * Build the EB for {@code overflow} at {@code slot} without reserving anything, or empty when
   * there is nothing to announce or the preparation failed (a failure here is only a later miss:
   * the slot-time build repeats the work and surfaces it as today). Safe off the forge thread: it
   * takes no lock and touches no shared state.
   */
  public Optional<PreparedEb> prepareEbAhead(long slot, List<Mempool.Tx> overflow) {
    if (overflow.isEmpty() || quorumUnreachableAt(slot)) {
      return Optional.empty(); // a held EB is counted at the slot-time decision, not here
    }
    final long buildStart = EbPhaseTimers.active() == null ? 0 : System.nanoTime();
    try {
      EbParams p = ebParamsAt(slot);
      Optional<LeiosProducerNotifier.PreparedCore> core =
          notifier.prepareUnreserved(
              slot,
              overflow,
              p.expirySlot(),
              p.sizeEbTx(),
              p.generation(),
              p.sizeEb(),
              p.exMem(),
              p.exSteps());
      if (core.isEmpty()) {
        return Optional.empty();
      }
      DemoLeiosFetch.Block demoBlock = toDemoBlock(core.get().eb());
      byte[] hash = demoBlock.computeEbHash();
      long size = DemoLeiosFetch.announcedEbSize(demoBlock.references());
      PreparedEb built =
          new PreparedEb(
              overflow, core.get(), p, demoBlock, hash, size, encodeAnnouncement(hash, size));
      if (buildStart != 0) {
        built.buildNanos = System.nanoTime() - buildStart;
      }
      return Optional.of(built);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 EB pre-build for slot " + slot + " failed; the slot builds it fresh: " + e);
      return Optional.empty();
    }
  }

  private static byte[] encodeAnnouncement(byte[] announcedHash, long announcedSize) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeBytes(announcedHash)
        .writeUInt(announcedSize)
        .toByteArray();
  }

  private Optional<PreparedAnnouncement> prepareOverflowTimed(
      long slot, List<Mempool.Tx> overflow, PreparedEb prepared, ForgePhaseTimers.Phases ph) {
    final long buildStart = EbPhaseTimers.active() == null ? 0 : System.nanoTime();
    final EbParams p = ebParamsAt(slot);
    ph.mark("ebPrep");
    if (prepared != null) {
      String miss = null;
      if (prepared.overflow != overflow) {
        miss = "overflow"; // not built from the list this forge consumes
      } else if (!p.equals(prepared.params)) {
        miss = "limits";
      } else {
        LeiosProducerNotifier.Reserved reserved =
            notifier.reservePrepared(
                slot,
                prepared.core,
                p.expirySlot(),
                p.sizeEbTx(),
                p.generation(),
                p.sizeEb(),
                p.exMem(),
                p.exSteps());
        if (reserved.eb().isPresent()) {
          ph.note("ebPrepared", "hit");
          try {
            return Optional.of(
                announce(
                    slot,
                    reserved.eb().get(),
                    prepared.demoBlock,
                    prepared.announcedHash,
                    prepared.announcedSize,
                    prepared.announcement,
                    buildNanosSince(buildStart, prepared.buildNanos)));
          } catch (RuntimeException | Error failedAnnounce) {
            // As on the fresh path: no ForgeLoop finally owns the reservation yet, so release it.
            notifier.abort(reserved.eb().get().eb().id());
            throw failedAnnounce;
          }
        }
        miss = reserved.missReason();
      }
      ph.note("ebPrepared", "miss(" + miss + ")");
    } else if (ForgeBodyPrebuild.ebPrebuildConfigured()) {
      ph.note("ebPrepared", "miss(none)");
    }
    Optional<LeiosProducerNotifier.UnpublishedEb> forged =
        notifier.forgeUnpublished(
            slot,
            overflow,
            p.expirySlot(),
            p.sizeEbTx(),
            p.generation(),
            p.sizeEb(),
            p.exMem(),
            p.exSteps());
    if (forged.isEmpty()) {
      return Optional.empty(); // relaxed mempool / every candidate over budget — no announcement
    }
    LeiosProducerNotifier.UnpublishedEb unpublished = forged.get();
    EndorserBlock eb = unpublished.eb();
    try {
      // The DEMO wire hash IS the announced hash: Blake2b256 over the fixed-word32 EB-body bytes
      // (hashLeiosEb upstream); the EB + closure is mirrored into the demo store at publish time so
      // inbound peers can pull it the moment the announcing header lands.
      ph.mark("ebTail"); // the Optional unwrap and eb accessor between notifier and demo block
      DemoLeiosFetch.Block demoBlock = toDemoBlock(eb);
      ph.mark("ebDemoBlock");
      byte[] announcedHash = demoBlock.computeEbHash();
      ph.mark("ebHash");
      long announcedSize = DemoLeiosFetch.announcedEbSize(demoBlock.references());
      ph.mark("ebAnnouncedSize");
      byte[] announcement = encodeAnnouncement(announcedHash, announcedSize);
      return Optional.of(
          announce(
              slot,
              unpublished,
              demoBlock,
              announcedHash,
              announcedSize,
              announcement,
              buildNanosSince(buildStart, 0)));
    } catch (RuntimeException | Error failedPreparation) {
      // forgeUnpublished already reserved this exact EB. Before the transactional handle is
      // returned, no ForgeLoop finally block owns it yet, so every later construction failure must
      // release it here while preserving the original failure.
      notifier.abort(eb.id());
      throw failedPreparation;
    }
  }

  /** EB-phase build time: a prebuilt EB's ahead time plus this call's; 0 with the timers off. */
  private static long buildNanosSince(long buildStart, long aheadNanos) {
    return buildStart == 0 ? 0 : aheadNanos + (System.nanoTime() - buildStart);
  }

  /** The announcement handle of a reserved EB: the log line and the publish-on-append callback. */
  private PreparedAnnouncement announce(
      long slot,
      LeiosProducerNotifier.UnpublishedEb unpublished,
      DemoLeiosFetch.Block demoBlock,
      byte[] announcedHash,
      long announcedSize,
      byte[] announcement,
      long buildNanos) {
    EndorserBlock eb = unpublished.eb();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 announcing Leios EB %s at slot %d: %d tx ref(s), announced size %d B",
            shortHex(announcedHash), slot, eb.referenceCount(), announcedSize));
    java.util.function.Consumer<PhaseMarks> publish =
        marks -> {
          // Only the attempt whose RB appended gets here: count, store, offer and mirror once.
          final EbPhaseTimers phaseTimers = EbPhaseTimers.active(); // default-off
          final long storeStart = phaseTimers == null ? 0 : System.nanoTime();
          notifier.publish(slot, unpublished, marks);
          final long publishNanos = phaseTimers == null ? 0 : System.nanoTime() - storeStart;
          ebsForged.incrementAndGet();
          announceSlotByEbHash.put(announcedHash, slot);
          com.zw3rk.bean.node.forge.ForgeEbSizeRange sizeRange =
              com.zw3rk.bean.node.forge.ForgeEbSizeRange.shared();
          com.zw3rk.bean.node.forge.ForgeEbComposition composition =
              com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
          if (sizeRange != null || composition != null) {
            // What was really announced (after select/forge skips and the EB caps): the sweep's
            // analysis joins the drawn limit to this, not to the pre-select sum.
            String compositionText = "";
            if (composition != null) {
              var applied = composition.appliedAt(slot);
              var policy = composition.policyAt(slot);
              int announcedTxs = eb.referenceCount();
              // The cap's bound, unless select/forge kept fewer than the cap let through.
              String bound =
                  applied == null
                      ? "unknown"
                      : (announcedTxs < applied.keptTxs()
                          ? com.zw3rk.bean.node.forge.ForgeEbComposition.Bound.SELECT.label()
                          : applied.bound().label());
              compositionText =
                  com.zw3rk.bean.node.forge.ForgeEbComposition.logFields(
                      composition.targetAt(slot),
                      composition.targetBytesAt(slot),
                      policy == null ? "n/a" : policy.label(),
                      announcedTxs,
                      eb.totalTxBytes(),
                      bound);
            }
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "📏 eb-announced: slot=%d eb=%s drawnLimit=%d txs=%d closureBytes=%d"
                        + " announcedSize=%d%s",
                    slot,
                    shortHex(announcedHash),
                    // A joint point's byte target is that EB's drawn limit (no range is drawn).
                    composition != null && composition.targetBytesAt(slot) > 0
                        ? composition.targetBytesAt(slot)
                        : sizeRange == null ? 0L : sizeRange.drawnAt(slot),
                    eb.referenceCount(),
                    eb.totalTxBytes(),
                    announcedSize,
                    compositionText));
          }
          LeiosEbAdaptiveTracker adaptive = ebAdaptive;
          if (adaptive != null) {
            adaptive.noteOwnEb(announcedHash, eb.referenceCount(), eb.totalTxBytes(), slot);
          }
          marks.mark("ebBookkeeping");
          final long mirrorStart = phaseTimers == null ? 0 : System.nanoTime();
          mirrorForgedEbToDemo(eb, slot, demoBlock, announcedHash, marks);
          if (phaseTimers != null) {
            phaseTimers.published(
                announcedHash,
                eb.referenceCount(),
                eb.totalTxBytes(),
                buildNanos,
                publishNanos + (System.nanoTime() - mirrorStart));
          }
        };
    return new PreparedAnnouncement(announcement, eb.id(), publish);
  }

  /**
   * The {@code ForgeLoop.LeiosCertifySource} — the respin <b>one-shot certify</b> decision for a v2
   * Dijkstra forge extending {@code parentHash} at {@code slot}: the encoded {@code
   * [signers_bitfield, aggregate]} cert iff (a) the parent IS an announcing RB we observed, (b)
   * {@code slot − parentSlot > } {@link LeiosParams#minCertificationGap()}, (c) the announced EB's
   * closure is held, (d) the τ-weight cert is assembled <b>under the committee generation in
   * force</b>, and (e) that committee was derived <b>for the epoch {@code parentSlot} (the
   * announcing parent) falls in</b>, the committee a peer verifying the certificate uses; else
   * empty (⇒ a nil cert slot, a plain RB). When {@link LeiosPrototype#active()} is at least {@link
   * LeiosPrototype#W42} the gap test in (b) is {@code >=}, and the certifying slot must fall in the
   * announcing parent's epoch; a crossing is skipped as {@code cross-epoch}. The demo wire does not
   * select this. A CIP-wire producer with W42 armed still refuses the cross-epoch certificate.
   *
   * <p>Those two W42 forge rules are upstream's (ouroboros-consensus {@code 840e789b}): {@code
   * decideLeiosCertify} skips while {@code currentSlot - ebSlot < minGap} ({@code
   * NodeKernel/Forge.hs:344}), and ticking into a new epoch clears the announcement ({@code
   * PolyPraos.hs:584-585}), so the first ranking block of an epoch carries no certificate. W36 and
   * W41 keep the strict gap and may certify across that boundary. The header validator is not
   * changed here.
   *
   * <p><b>(e) is THE INVARIANT</b> (see {@link CommitteeState}), and it is what the generation
   * cannot express. {@code LeiosCommitteeRefresher} is driven by a 15-second poll of the tracker's
   * epoch, so for up to a whole poll interval after an epoch boundary the committee "in force" is
   * the PREVIOUS epoch's, and nothing about that state is inconsistent. Win a leader slot in the
   * new epoch inside that window and the old epoch's certificate goes into the block with {@code
   * leios_certified=true}; peers validate it against the NEW epoch's committee, reject the block,
   * and the leader slot is lost. The lifecycle lock reports the whole sequence as perfectly
   * linearizable — which is precisely why a generation check cannot catch it.
   *
   * <p><b>Linearizable at the DECISION point, and only there.</b> The read lock pins the committee
   * generation across the whole decision, so the certificate returned was aggregated under the
   * committee still in force when the decision was taken. It cannot extend further: {@code
   * ForgeLoop} keeps these bytes and assembles the body afterwards, so a refresh landing in between
   * still yields a block carrying the previous committee's certificate.
   *
   * <p><b>Why that residue is left open.</b> The decision-to-assembly gap is straight-line code
   * with no lock, no I/O and no mempool snapshot (a certifying RB carries an empty tx list, so the
   * body supplier is not even consulted) — nanoseconds, and dwarfed by the assembly-to-validation
   * path (body hash, header, KES signature, store, diffusion, transit, peer validation:
   * milliseconds at least), which no lease could close either. A closeable lease would mean holding
   * a FAIR read lock across block assembly and giving {@code ForgeLoop} a new late-drop path; it
   * buys the narrowest of the windows and complicates the forge protocol to do it. The
   * refresher-lag window, which was roughly ten orders of magnitude wider, is closed by (e) rather
   * than by a lease — and (e) closes it for a refresh that has not happened at all, which no lock
   * can.
   *
   * <p>What (e) still cannot see is a committee whose epoch label is right and whose CONTENT is
   * stale: if the refresher never runs, the boot committee keeps epoch E's label forever and (e)
   * simply refuses every slot outside epoch E. That fails CLOSED (no certificate, a plain RB),
   * which is the safe direction, and the bounded-retry suspension of {@code BEAN-ADR-20260817-10}
   * is what makes the operator aware of it.
   */
  public Optional<byte[]> certifyFor(long slot, byte[] parentHash, long parentSlot) {
    return certifyFor(slot, parentHash, parentSlot, null);
  }

  /**
   * As {@link #certifyFor(long, byte[], long)}, for the forging pool {@code poolIdHex} (56 hex, or
   * {@code null} when unknown). The pool matters only to the opt-in {@link LeiosCertEmbed} {@code
   * full} mode: every gate below is unchanged, and the full-vote certificate is tried only when the
   * proven path says {@code no-cert-ready} with the committee-epoch gate satisfied.
   */
  public Optional<byte[]> certifyFor(
      long slot, byte[] parentHash, long parentSlot, String poolIdHex) {
    long gap = slot - parentSlot;
    final boolean fullWanted = certEmbed.fullFor(poolIdHex);
    RbContext.FullEmbedInput fullIn = null;
    // Checked directly, NOT through votingSuspendedReason: the committee-staleness cause of that
    // latch is deliberately scoped to casting (see the field's doc), and only the ledger-gap cause
    // reaches the τ weight this decision turns on. Computed BEFORE the lifecycle read lock: it is a
    // global refusal that does not depend on the committee in force, and closureGapSuspension may
    // print, which must not happen while holding the lock. suspendVoting is a bare CAS with no
    // ordering-lock guard, so calling it from the forge thread neither throws nor deadlocks.
    boolean closureGap = closureGapSuspension() != null;

    String reason;
    Optional<byte[]> result;
    boolean announcer;
    boolean closure;
    boolean certReady;
    boolean epochOk;
    RbContext shadowCtx = null;
    committeeLifecycle.readLock().lock();
    try {
      CommitteeState inForce = committeeState;
      long generation = inForce.generation();
      // THE INVARIANT, certify side: peers verify a CertRB against the committee of the ANNOUNCING
      // PARENT's epoch (LeiosLedgerCertVerifier.verify; prototype Forker.applyBlock reads the
      // committee of the parent ledger state), so that is the epoch the committee must be for —
      // not the epoch of the certifying slot, which differs at the first slot after a boundary.
      // A relabelled identical committee keeps verifying for the earlier epochs it was installed
      // for, so the test is the committee's validity RANGE, not its latest label alone.
      epochOk = inForce.validForEpoch(slotToEpoch.applyAsLong(parentSlot));
      RbContext ctx = byRbHash.get(HashKey.wrap(parentHash));
      announcer = ctx != null;
      shadowCtx = ctx;
      // The gap is a compiled constant under prototype-2026w35 and a GOVERNED quantity from
      // prototype-2026w36 (derived from the three period lengths and the era's slot length —
      // LeiosParams.fromDijkstraGenesis). Reading the constant where the network reads a parameter
      // certifies an EB the network calls too fresh: the block carries a certificate its peers
      // reject and the leader slot is lost. So read it off the params this service was built with.
      long minCertificationGap = paramsAt(slot).minCertificationGap();
      // Armed W42 matches decideLeiosCertify (gap >= min) and refuses a certificate whose slot
      // has crossed into the next epoch. W36 and an unarmed node keep the one-slot-later gate.
      boolean w42Cert = w42CertRules();
      boolean gapOk = w42Cert ? gap >= minCertificationGap : gap > minCertificationGap;
      boolean sameEpoch = slotToEpoch.applyAsLong(slot) == slotToEpoch.applyAsLong(parentSlot);
      closure = announcer && closureHeld(ctx);
      // ONE guarded read of the context, inside the monitor, returning a clone of the one reference
      // it took. The previous shape read the volatile field twice — `!= null`, then `.clone()` —
      // which is a check-then-act that becomes an NPE on the FORGE path (a lost leader slot) as
      // soon as anything clears the field, which is precisely what a lifecycle rebind does.
      Optional<byte[]> cert = announcer ? ctx.certificateFor(generation) : Optional.<byte[]>empty();
      certReady = cert.isPresent();

      if (closureGap) {
        // A certificate is bean asserting a quorum TO THE CHAIN, permanently. τ is weighed against
        // σ, which the gap corrupts, so an incomplete ledger can embed an under-weight cert no
        // signature check catches. Empty is the ordinary outcome here (nil cert slot, mempool txs
        // as usual — ForgeLoop.LeiosCertifySource), so the RB is still forged. Reported FIRST — a
        // global refusal outranks any per-RB gate.
        reason = "closure-gap";
        result = Optional.empty();
      } else if (!announcer) {
        reason = "parent-not-announcer"; // the tip carries no EB announcement — nothing to certify
        result = Optional.empty();
      } else if (!gapOk) {
        reason = (w42Cert ? "gap<" : "gap<=") + minCertificationGap; // announcement too fresh
        result = Optional.empty();
      } else if (w42Cert && !sameEpoch) {
        // The ticked chain-dep state no longer holds the announcement, so upstream never reaches
        // a certificate here. Named on its own so a mature announcement is not reported as a
        // missing closure.
        reason = "cross-epoch";
        result = Optional.empty();
      } else if (!closure) {
        reason = "no-closure"; // EB not (fully) downloaded — upstream refuses to certify blind
        result = Optional.empty();
      } else if (!certReady) {
        // No cert for THIS generation: either none assembled yet, or one was assembled under a
        // committee that has since been replaced and was discarded with it. Both are the same
        // decision — a plain RB — and both are recoverable; embedding a superseded cert is not.
        reason = "no-cert-ready";
        result = Optional.empty();
      } else if (!epochOk) {
        // The committee in force was derived for another epoch, so its seat table is not the one a
        // peer validating a block at THIS slot uses. The certificate itself is untouched and stays
        // perfectly good for its own epoch — it is only refused here. Checked LAST so the earlier,
        // more specific skip reasons are not masked by it on a slot that could not certify anyway.
        reason =
            "committee-epoch="
                + inForce.sourceEpoch()
                + "!=parent-epoch="
                + slotToEpoch.applyAsLong(parentSlot);
        result = Optional.empty();
      } else {
        reason = "EMBED";
        result = cert;
      }
      // Opt-in full-vote path: ONLY where the proven path declined for lack of a certificate and
      // every other gate (announcer, closure, gap, same-epoch, committee epoch) passed. The
      // snapshot is a copy under the context monitor and is generation-checked.
      if (fullWanted && "no-cert-ready".equals(reason) && epochOk && ctx != null) {
        fullIn = ctx.fullEmbedInput(generation);
      }
    } finally {
      committeeLifecycle.readLock().unlock();
    }

    // SHADOW (count only): on a mature announcer whose closure we hold, evaluate the certificate
    // over every collected vote OFF this thread. Nothing below depends on it.
    LeiosCertShadow shadow = certShadow;
    if (shadow != null) {
      shadow.noteOwnSlot(slot); // a certificate in the block we forge here is our own
    }
    // Only the two decisions the flip question is about: no certificate was ready, or one embedded.
    // Gap, cross-epoch and committee-epoch skips say nothing about the full certificate.
    if (shadow != null
        && shadowCtx != null
        && ("no-cert-ready".equals(reason) || "EMBED".equals(reason))
        && lastShadowSlot.getAndSet(slot) != slot) {
      final RbContext sctx = shadowCtx;
      final byte[] sHash = parentHash.clone();
      final boolean sProven = certReady;
      final long sEpoch = slotToEpoch.applyAsLong(parentSlot);
      try {
        shadow.submit(
            () -> {
              try {
                RbContext.ShadowInput in = sctx.shadowInput(); // brief monitor hold: a copy
                if (in != null) {
                  // The BLS aggregation runs here, outside the monitor.
                  shadow.evaluate(
                      new LeiosCertShadow.Eval(
                          sHash,
                          parentSlot,
                          sEpoch,
                          in.snapshot().collected(),
                          in.snapshot().quorum(),
                          LeiosVoteTally.assemble(in.snapshot()),
                          in.snapshot().committeeSize(),
                          sProven,
                          in.localSeats(),
                          in.holdNanos()));
                }
              } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "🏅 cert-shadow: skipped: " + e);
              }
            });
      } catch (RuntimeException ignored) {
        // observation only
      }
    }
    // Opt-in full-vote embed (default off): assemble + verify under a strict budget; on any doubt
    // the decision stays a plain RB.
    FullEmbedResult full = null;
    final String proofReason = reason;
    if (fullWanted && "no-cert-ready".equals(proofReason) && epochOk) {
      full = embedFull(slot, poolIdHex, parentHash, parentSlot, fullIn);
      if (full.cert().isPresent()) {
        result = full.cert();
        reason = "EMBED-FULL";
      }
    }
    // consensus#2558 (rc-2026w50): certify an EB only if we hold its closure AND the closure
    // applies. Holding it is the gate above; applying is judged here, on the candidate embed
    // only (proven or full), through the wired vote-time closure check — the same Gate B rules
    // the fold uses. A closure that does not apply (or cannot be judged) falls back to an
    // ordinary RB: the cert is dropped, the slot is still forged, and the open-EB veto below
    // must not decline it. Unwired (no check) preserves the pre-#2558 behaviour for tests and
    // non-Leios-wire boots.
    boolean closureApplies = true;
    if (result.isPresent() && shadowCtx != null && voteClosureCheck != null) {
      closureApplies = closureAppliesForCertify(shadowCtx);
      if (!closureApplies) {
        result = Optional.empty();
        reason = "closure-invalid";
      }
    }
    // F5: never forge a CertRB this node's own fold sinks would refuse at adoption. The full-vote
    // certificate was verified above; the proven one is checked here.
    if ("EMBED".equals(reason) && result.isPresent()) {
      String refused = embedSelfRefusal(slot, result.get(), parentHash, parentSlot);
      if (refused != null) {
        result = Optional.empty();
        reason = "self-check-" + refused;
      }
    }
    // WP17-instr: one line on EVERY v2 forge's certify decision, so a live miss is self-explaining
    // (which of the four gates blocked, and the exact gap). The embed/skip counters ride the 🌿
    // status line. Certification is rare BY CONSTRUCTION (the parent must stay bean's un-extended
    // tip for >10 slots AND bean must hold its quorum cert), so this log is the proof the gate WILL
    // fire when the alignment occurs.
    // A re-forge of the same led slot (the tip moved under the first build) decides again; the
    // counters tally led slots, so only the first decision of a slot is counted. The log line below
    // still prints every decision.
    if (lastCountedCertifySlot.getAndSet(slot) != slot) {
      certifyDecisions.incrementAndGet();
      if (result.isPresent()) {
        certifyEmbeds.incrementAndGet();
      }
      LeiosCertEmbed embed = certEmbed;
      if (result.isPresent()) {
        if (full != null && full.cert().isPresent()) {
          embed.countFull(full.verifyNanos());
        } else {
          embed.countProven();
        }
      } else {
        embed.countPlain();
        if (full != null && full.fallback() != null) {
          embed.countFallback(full.fallback());
        }
      }
    }
    if (result.isEmpty()) {
      lastCertifySkipReason = reason;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🏅 certify-decision: slot=%d parent=%s parentSlot=%d gap=%d announcer=%s closure=%s"
                + " cert-ready=%s epoch-ok=%s → %s",
            slot,
            shortHex(parentHash),
            parentSlot,
            gap,
            announcer,
            closure,
            certReady,
            epochOk,
            reason));
    // Same decision the log just printed. The forge calls declineKillingPlainRb on this thread
    // before it publishes a plain RB. A missing closure is deliberately not a decline: the
    // accepted policy gives up the slot only when the closure is already in hand. Forging the
    // no-closure child still ends the EB.
    openEbVeto.set(
        new OpenEbVeto(
            slot,
            parentHash == null ? new byte[0] : parentHash.clone(),
            parentSlot,
            declineOpenEb(result.isPresent(), announcer, closure && closureApplies)));
    return result;
  }

  /**
   * The outcome of one full-vote embed attempt.
   *
   * @param cert the verified full-vote certificate, or empty (a plain RB)
   * @param fallback why it is empty; null when it is present
   */
  private record FullEmbedResult(
      Optional<byte[]> cert, LeiosCertEmbed.Fallback fallback, long verifyNanos) {}

  /**
   * Assemble the full-vote certificate and judge it with the ledger-committee verifier, within
   * {@link LeiosCertEmbed#budgetMs()}. The work runs on a helper thread the forge waits on, so a
   * stuck pairing cannot hold the slot past the budget. Returns a certificate only when it was
   * assembled, reached tau, and verified VALID in time; a full-INVALID certificate is never
   * embedded (ERROR, counted).
   */
  private FullEmbedResult embedFull(
      long slot,
      String poolIdHex,
      byte[] parentHash,
      long parentSlot,
      RbContext.FullEmbedInput in) {
    final LeiosCertEmbed embed = certEmbed;
    final String pool = poolIdHex == null ? "?" : shortHexString(poolIdHex);
    final com.zw3rk.bean.node.forge.ForgePhaseTimers.Phases ph =
        com.zw3rk.bean.node.forge.ForgePhaseTimers.start(
            com.zw3rk.bean.node.forge.ForgePhaseTimers.CERT_TAG,
            com.zw3rk.bean.node.forge.ForgePhaseTimers.CERT_FIELDS,
            slot,
            com.zw3rk.bean.node.forge.ForgePhaseTimers.enabled()
                ? com.zw3rk.bean.node.forge.ForgePhaseTimers.asyncSink()
                : null);
    final long t0 = System.nanoTime();
    LeiosCertEmbed.Fallback fb = null;
    String detail = "";
    Optional<byte[]> out = Optional.empty();
    int bits = 0;
    int size = 0;
    try {
      final com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier verifier = fullCertVerifier;
      if (in == null || !in.snapshot().quorum() || in.snapshot().bits().isEmpty()) {
        fb = LeiosCertEmbed.Fallback.BELOW_TAU;
        detail = in == null ? "no-tally-for-generation" : "collected=" + in.snapshot().collected();
      } else if (verifier == null) {
        fb = LeiosCertEmbed.Fallback.NO_VERIFIER;
      } else {
        final LeiosVoteTally.FullSnapshot snap = in.snapshot();
        bits = snap.bits().size();
        size = snap.committeeSize();
        java.util.concurrent.Future<Optional<byte[]>> job =
            fullEmbedExecutor.submit(
                () -> {
                  Optional<com.zw3rk.bean.network.protocols.leios.LeiosCert> cert =
                      LeiosVoteTally.assemble(snap);
                  if (cert.isEmpty()) {
                    return Optional.<byte[]>empty(); // votes cancelled to the identity
                  }
                  byte[] enc = cert.get().encode();
                  return switch (verifier.verify(enc, parentHash, parentSlot)) {
                    case VALID -> Optional.of(enc);
                    case INVALID -> throw new FullInvalid();
                    case UNVERIFIABLE -> throw new FullUnverifiable();
                  };
                });
        try {
          out = job.get(embed.budgetMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
          if (out.isEmpty()) {
            fb = LeiosCertEmbed.Fallback.BELOW_TAU;
            detail = "aggregate-identity";
          }
        } catch (java.util.concurrent.TimeoutException te) {
          job.cancel(true);
          fb = LeiosCertEmbed.Fallback.BUDGET;
          detail = "over " + embed.budgetMs() + "ms";
        } catch (java.util.concurrent.ExecutionException ee) {
          if (ee.getCause() instanceof FullInvalid) {
            fb = LeiosCertEmbed.Fallback.INVALID;
            LOG.log(
                System.Logger.Level.ERROR,
                "🏅 cert-embed: slot="
                    + slot
                    + " pool="
                    + pool
                    + " the full-vote certificate over RB "
                    + shortHex(parentHash)
                    + " is INVALID against the ledger committee; NOT embedding");
          } else if (ee.getCause() instanceof FullUnverifiable) {
            fb = LeiosCertEmbed.Fallback.NO_VERIFIER;
            detail = "no committee for the parent epoch";
          } else {
            fb = LeiosCertEmbed.Fallback.NO_VERIFIER;
            detail = String.valueOf(ee.getCause());
            LOG.log(
                System.Logger.Level.WARNING,
                "🏅 cert-embed: slot="
                    + slot
                    + " pool="
                    + pool
                    + " full-vote assemble/verify threw "
                    + ee.getCause().getClass().getName()
                    + ": "
                    + ee.getCause().getMessage(),
                ee.getCause());
          }
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          job.cancel(true);
          fb = LeiosCertEmbed.Fallback.BUDGET;
          detail = "interrupted";
        }
      }
    } finally {
      if (ph != com.zw3rk.bean.node.forge.ForgePhaseTimers.NOOP) {
        ph.mark("certFull");
        ph.finish();
      }
    }
    final long nanos = System.nanoTime() - t0;
    embed.noteVerify(nanos);
    final String head = "🏅 cert-embed: slot=" + slot + " pool=" + pool + " mode=full ";
    if (out.isPresent() && fb == null) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "%ssource=full-vote bits=%d/%d signed-stake=%.1f%% verifyMs=%.2f",
              head, bits, size, in.signedFraction() * 100.0, nanos / 1e6));
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "%sfallback=%s%s verifyMs=%.2f",
              head,
              fb == null ? "unknown" : fb.label(),
              detail.isEmpty() ? "" : " (" + detail + ")",
              nanos / 1e6));
    }
    return new FullEmbedResult(fb == null ? out : Optional.empty(), fb, nanos);
  }

  private static final class FullInvalid extends RuntimeException {
    FullInvalid() {
      super(null, null, false, false);
    }
  }

  private static final class FullUnverifiable extends RuntimeException {
    FullUnverifiable() {
      super(null, null, false, false);
    }
  }

  private static String shortHexString(String hex) {
    return hex.length() > 8 ? hex.substring(0, 8) : hex;
  }

  /**
   * True when a plain RB at this slot would end an open EB under the policy the forge veto
   * enforces: nothing is embedded, the parent announced, and the closure is held.
   */
  static boolean declineOpenEb(boolean embedded, boolean announcer, boolean closureHeld) {
    return !embedded && announcer && closureHeld;
  }

  private record OpenEbVeto(long slot, byte[] parentHash, long parentSlot, boolean decline) {
    boolean matches(long s, byte[] hash, long pslot) {
      return slot == s && parentSlot == pslot && Arrays.equals(parentHash, hash);
    }
  }

  /**
   * Whether the forge should decline this slot rather than publish a plain RB. Reads the decision
   * {@link #certifyFor} just recorded on this thread. A call that does not match that decision
   * returns false, so a forge that did not consult {@code certifyFor} still publishes.
   */
  public boolean declineKillingPlainRb(long slot, byte[] parentHash, long parentSlot) {
    OpenEbVeto veto = openEbVeto.get();
    if (veto == null || !veto.matches(slot, parentHash, parentSlot)) {
      return false;
    }
    openEbVeto.remove();
    if (!declinePlainRb || !veto.decline()) {
      return false;
    }
    killingChildSkips.incrementAndGet();
    return true;
  }

  /** The certify source installed on each pool's forge loop, including the plain-RB veto. */
  public com.zw3rk.bean.consensus.ForgeLoop.LeiosCertifySource certifySource() {
    return certifySource(null);
  }

  /**
   * As {@link #certifySource()}, bound to the forging pool {@code poolIdHex} so the opt-in full
   * embed ({@link LeiosCertEmbed}) can be allowlisted per pool.
   */
  public com.zw3rk.bean.consensus.ForgeLoop.LeiosCertifySource certifySource(
      String poolIdHex) {
    return new com.zw3rk.bean.consensus.ForgeLoop.LeiosCertifySource() {
      @Override
      public Optional<byte[]> certFor(long slot, byte[] parentHash, long parentSlot) {
        return certifyFor(slot, parentHash, parentSlot, poolIdHex);
      }

      @Override
      public boolean declinePlainRb(long slot, byte[] parentHash, long parentSlot) {
        return declineKillingPlainRb(slot, parentHash, parentSlot);
      }
    };
  }

  /** Leader slots declined so a plain RB would not end an open EB. */
  public long killingChildSkips() {
    return killingChildSkips.get();
  }

  /**
   * Pin the announcer ledger by the EXACT point (announce slot, announcing RB hash). The chain tip
   * moves when the RB is stored, before the ledger folds it, so "the tip is the announcer" says
   * nothing about the selected ledger handle: pinning that handle judged closures against the
   * PARENT state and refused valid EBs that spend outputs the announcing RB (or, for a CertRB, the
   * certified parent EB) created. When the exact state is not folded yet this returns without a
   * handle: nothing is checked, nothing is cached, and the next pulse asks again while the vote
   * window is open. First non-null handle wins. A failing supplier counts as not ready.
   */
  private void captureAnnouncerLedger(RbContext ctx) {
    if (ctx.voteLedger != null) {
      return;
    }
    LeiosVoteClosureCheck check = voteClosureCheck;
    if (check == null) {
      return;
    }
    LedgerHandle captured;
    try {
      captured = check.announcerLedgerAt(ctx.announceSlot, ctx.rbHash);
    } catch (RuntimeException e) {
      captured = null;
    }
    long nowMillis = System.currentTimeMillis();
    if (captured == null) {
      announcerNotReadyPulses.incrementAndGet();
      synchronized (ctx) {
        if (ctx.announcerWaitStartMillis == 0) {
          ctx.announcerWaitStartMillis = nowMillis;
          announcerNotReadyRbs.incrementAndGet();
        }
      }
      return;
    }
    long waited = 0;
    boolean waitedBefore = false;
    boolean won = false;
    synchronized (ctx) {
      if (ctx.voteLedger == null) {
        ctx.voteLedger = captured;
        won = true;
        waitedBefore = ctx.announcerWaitStartMillis != 0;
        waited = waitedBefore ? nowMillis - ctx.announcerWaitStartMillis : 0;
      }
    }
    if (won && waitedBefore) {
      announcerReadyAfterWait.incrementAndGet();
      announcerWaitMillisTotal.addAndGet(waited);
      announcerWaitMillisMax.accumulateAndGet(waited, Math::max);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🗳 announcer state ready after wait: rb=%s announceSlot=%d waitMs=%d",
              shortHex(ctx.rbHash), ctx.announceSlot, waited));
    }
  }

  /**
   * ENFORCE pre-window closure check. Before the vote window opens, once the tip is this announcer
   * (the caller's tip gate), the closure is held and the exact announcer ledger is captured, queue
   * {@link #closureCheckOnce} for {@code ctx} on {@link #precheckWorker}, at most once per context.
   * It is the same check on the same inputs (announce slot, EB hash, held closure bytes, {@code
   * ctx.voteLedger}); it publishes the verdict in the context's cache, and fires the accounting and
   * the log there, once. The window path then reads that verdict: INVALID or UNAVAILABLE still
   * refuse there, a W42 parity change still re-checks there, and CON7-2 still re-judges the window
   * there. A null {@code voteLedger} is never pre-checked. Off with {@link
   * #VOTE_CLOSURE_PRECHECK_PROPERTY}{@code =false}.
   */
  private void maybePrecheckClosure(RbContext ctx, long now) {
    if (!voteClosurePrecheck || ctx.precheckSubmitted.get()) {
      return;
    }
    LeiosVoteClosureCheck check = voteClosureCheck;
    if (check == null || check.mode() != LeiosVoteClosureCheck.Mode.ENFORCE) {
      return; // MONITOR judges after the vote; nothing to move earlier
    }
    if (!beforeVoteWindowOpens(ctx, now)) {
      return; // past the deadline: no vote can read a verdict
    }
    if (!closureHeld(ctx)) {
      return;
    }
    captureAnnouncerLedgerBeforeWindow(ctx, check);
    if (ctx.voteLedger == null) {
      return; // never judge against any state but the exact announcer's
    }
    if (!ctx.precheckSubmitted.compareAndSet(false, true)) {
      return;
    }
    boolean queued =
        precheckWorker.submit(
            () -> {
              try {
                closureCheckOnce(ctx, true);
              } catch (RuntimeException failed) {
                // closureCheckOnce already turns a checker failure into UNAVAILABLE; this is the
                // service's own fault. Nothing is cached, so the window checks inline.
                LOG.log(
                    System.Logger.Level.WARNING,
                    "🗳 pre-window closure check failed (the window checks inline): " + failed);
              } finally {
                ctx.precheckDone.countDown();
              }
            });
    if (!queued) {
      ctx.precheckDone.countDown(); // dropped: the window checks inline, nobody waits
    }
  }

  /**
   * The pre-window half of {@link #captureAnnouncerLedger}: the same exact-point source, first
   * non-null handle wins, but a not-yet-folded state is not counted or timed as an in-window wait
   * (that accounting, and the sweep's no-announcer-state classification it feeds, stay in-window).
   */
  private void captureAnnouncerLedgerBeforeWindow(RbContext ctx, LeiosVoteClosureCheck check) {
    if (ctx.voteLedger != null) {
      return;
    }
    LedgerHandle captured;
    try {
      captured = check.announcerLedgerAt(ctx.announceSlot, ctx.rbHash);
    } catch (RuntimeException e) {
      return; // not ready; the in-window capture asks again and counts it
    }
    if (captured == null) {
      return;
    }
    synchronized (ctx) {
      if (ctx.voteLedger == null) {
        ctx.voteLedger = captured;
      }
    }
  }

  /**
   * Whether {@code ctx}'s vote window has not opened yet at {@code nowSlot}, judged by the same
   * clock as {@link #withinVoteWindow}.
   */
  boolean beforeVoteWindowOpens(RbContext ctx, long nowSlot) {
    LeiosVoteTiming timing = voteTimingFor(ctx);
    java.util.function.LongSupplier wall = voteWallClock;
    java.util.function.LongUnaryOperator start = slotStartMillis;
    if (wall != null && start != null) {
      long onset;
      try {
        onset = start.applyAsLong(ctx.announceSlot);
      } catch (RuntimeException unknown) {
        onset = 0L;
      }
      if (onset > 0) {
        return !timing.open(onset, wall.getAsLong());
      }
    }
    long slotLength = slotLengthAt(ctx.announceSlot);
    return !timing.open(0, Math.multiplyExact(nowSlot - ctx.announceSlot, slotLength));
  }

  /**
   * At window time, wait (at most {@link #PRECHECK_AWAIT_MILLIS}) for this context's pre-window
   * check if one was queued and has not finished. Returns at once when none was queued.
   */
  private void awaitPrecheck(RbContext ctx) {
    if (!ctx.precheckSubmitted.get() || ctx.precheckDone.getCount() == 0) {
      return;
    }
    try {
      ctx.precheckDone.await(PRECHECK_AWAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Test seam: wait (bounded) until the pre-window checks queued so far have finished. */
  boolean awaitVoteClosurePrechecks(long timeoutMillis) {
    try {
      return precheckWorker.awaitIdle(timeoutMillis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Pre-window closure checks handed to the pre-check worker (accepted, not dropped). */
  long voteClosurePrechecksSubmitted() {
    return precheckWorker.submitted();
  }

  /**
   * Cast this bean's committee votes judged against the producer wall-clock slot {@code now} — the
   * respin rule: only when bean's <b>currently selected tip IS an announcing RB</b>, inside the
   * governed vote window ({@link #withinVoteWindow}: {@code [onset + 3·key40, onset + 3·key40 +
   * key41]}, {@code [announce+3, announce+7]} in slots on the live parameters), with the announced
   * EB's closure held; at most once per (pool, RB). Each cast vote is offered to the local tally
   * (counts toward quorum) and diffused over the demo wire.
   */
  private void tryVoteRespin(long now) {
    tryVoteRespin(now, null, "pulse");
  }

  /**
   * As {@link #tryVoteRespin(long)}, run for {@code wokenFor} by the window wake ({@code trigger}
   * {@code wake}) or by its closure's arrival ({@code closure}); {@code null} is the pulse or the
   * forge tick. While a wake is pending for the tip's context, only that wake decides it ({@link
   * #wakePending}).
   *
   * <p>One decision per context at a time ({@code RbContext.castDecision}), so the seats of one
   * RB are reserved and published by ONE decision, in one batch: a pulse that finds another
   * decision running skips the tick (that decision casts); the wake and the closure trigger, on
   * the wake thread holding no other lock, wait their turn and then find whatever is left. The
   * lock is taken before, and released after, the committee read lock the decision takes.
   */
  private void tryVoteRespin(long now, RbContext wokenFor, String trigger) {
    closureGapSuspension(); // an incomplete ledger suspends casting, re-asserted every tick
    if (votingSuspendedReason.get() != null) {
      // BEAN-ADR-20260817-10: the committee in force is knowably stale, so its seat indices are
      // superseded and every vote would resolve to the wrong key. Checked before the per-gate
      // classification below: a window skipped for this reason is classified by the sweep under
      // whichever earlier gate it happened to sit at, and the suspension itself is on status().
      return;
    }
    Optional<byte[]> tip = selectedTipHash.get();
    if (tip.isEmpty()) {
      return; // tip unknown — cannot establish "tip IS the announcer"
    }
    RbContext ctx = byRbHash.get(HashKey.wrap(tip.get()));
    if (ctx == null) {
      return; // the selected tip announces no EB (per-RB misses are classified by the sweep)
    }
    LeiosIngestProbe.tipMatched(ctx.rbHash); // the tip gate passed — before the window is judged
    // Says once per epoch if the override pins another window than the governed one.
    voteWindowWatch.observe(slotToEpoch.applyAsLong(ctx.announceSlot), governedVoteTiming(ctx));
    if (!castWindowOpen(ctx, now)) {
      // Before the window, ENFORCE may already judge the held closure off this thread, so the
      // vote at window open reads the verdict instead of validating on the path.
      maybePrecheckClosure(ctx, now);
      // And sign our votes now, so the window open only checks and publishes.
      maybePresign(ctx, now);
      return; // before 3·key40, or past the key-41 deadline (TooLate: now > deadline)
    }
    if (ctx != wokenFor && wakePending(ctx)) {
      return; // the wake armed for this RB casts it, whole; this tick would split the seats
    }
    if (wokenFor == null) {
      if (!ctx.castDecision.tryLock()) {
        return; // another decision for this RB is running and casts it; never block the pulse
      }
    } else {
      ctx.castDecision.lock();
    }
    // Held through decideCast's drainRemainder too: latency only, the seats are already published.
    try {
      decideCast(ctx, now, trigger);
    } finally {
      ctx.castDecision.unlock();
    }
  }

  /** The in-window half of {@link #tryVoteRespin}, under {@code ctx.castDecision}. */
  private void decideCast(RbContext ctx, long now, String trigger) {
    // The wake lag: how far past its target this decision starts (the first cast line reports it).
    final long enteredWallMillis = wallNow();
    captureAnnouncerLedger(ctx);
    ctx.sawTipMatchInWindow = true; // WP5: the tip gate passed at least once in-window
    if (!closureHeld(ctx)) {
      // BF-6 lazy path, once per context: the announcement may have arrived before the first
      // pulse (no freshness clock yet), so the in-window gate asks the durable store itself.
      LeiosRestartReemit reemit = restartReemit;
      if (reemit == null
          || !ctx.storedClosureAsked.compareAndSet(false, true)
          || !reemit.lazyReemit(ctx.rbHash, ctx.announceSlot, ctx.ebHash)) {
        return; // the announced EB's txs are not all here yet (AcquiredEbTxs pending)
      }
    }
    ctx.sawClosureInWindow = true; // WP5: the closure gate passed in-window too
    noteClosureHeld(ctx);
    // Owner-gated ENFORCE: the closure is in hand (we just confirmed it above), so this is the
    // earliest point the check CAN run, and it must run before the seat gate below — a window
    // this refuses must never be mislabelled no-local-seat by the sweep.
    LeiosVoteClosureCheck enforceCheck = voteClosureCheck;
    if (enforceCheck != null && enforceCheck.mode() == LeiosVoteClosureCheck.Mode.ENFORCE) {
      if (ctx.voteLedger == null) {
        // Fail closed and do not judge: without the exact announcer state any verdict would be
        // against another state (the parent, or the moved live tip). Nothing is cached; the next
        // pulse retries while the window is open, and the sweep classifies no-announcer-state if
        // it closes first.
        return;
      }
      // A pre-window check still running: its rest is shorter than a re-run. On the wake thread
      // this blocks that thread (up to the precheck bound) and, past WAKE_GRACE_MILLIS, lets the
      // pulse race it; reserveOwnIfFirst keeps that safe, the seats may then split in two batches.
      awaitPrecheck(ctx);
      LeiosVoteClosureCheck.Outcome outcome = closureCheckOnce(ctx, false);
      if (outcome == null) {
        return; // another thread's check is in flight — decide again next tick
      }
      if (outcome.status() != LeiosVoteClosureCheck.Status.VALID) {
        // Fail closed: not casting is recoverable (another honest seat still votes), helping
        // certify an invalid EB is not.
        ctx.closureInvalidObserved = true;
        votePathDeclined(ctx, "closure-invalid");
        return;
      }
      // A later re-check (a new protocol-major parity under W42) can be VALID. Leaving the flag
      // set would make the sweep say closure-invalid after that revalidation.
      ctx.closureInvalidObserved = false;
      // CON7-2: the closure check is slow I/O judged against the pre-check clock — re-read the
      // clock now and re-judge the window before reserving. A vote reserved on the stale timestamp
      // could land past the deadline; the window is rechecked, the vote is not cast.
      long postCheckNow = voteClock != null ? voteClock.getAsLong() : lastVotePulseSlot.get();
      if (postCheckNow >= 0 && !castWindowOpen(ctx, postCheckNow)) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🗳 vote window elapsed during the closure check, not casting: rb=%s"
                    + " announceSlot=%d",
                shortHex(ctx.rbHash), ctx.announceSlot));
        votePathDeclined(ctx, "window-elapsed-during-check");
        return;
      }
    }
    LeiosIngestProbe.closureGate(ctx.rbHash);
    // Classification only — an unlocked read is enough to say "bean holds no seat anywhere", and
    // the authoritative seat lookup happens per pool under the lock below.
    CommitteeState observed = committeeState;
    if (observed.localPools().isEmpty()
        || observed.localPools().stream()
            .noneMatch(pool -> observed.committee().voterId(pool.poolId()).isPresent())) {
      ctx.noLocalSeatObserved = true; // truthful classification — every earlier gate passed
      return;
    }
    // ONE read-lock hold, from seat selection THROUGH publication. A vote names its seat by index,
    // so the committee that assigned the index and the committee in force when the bytes leave must
    // be the same one — otherwise a refresh landing in between puts `[rb, seat_under_g, sig]` on
    // the
    // wire while g+1 is in force. A peer on g+1 fails verification at that seat, recovers the
    // signer
    // at its true seat when the two stakes are within the 1% σ-drift tolerance, credits the
    // recovered signer but keeps the OBSOLETE bit, and dedups the later correct vote by signer
    // identity — so past τ the certificate's bitfield names a key that did not sign. Publishing
    // outside the lock was the one deviation from this design; it is not a safe one.
    //
    // Publishing under the read lock is safe because LeiosRelayStore.putVotes takes NO store lock:
    // the publication is a lock-free append to the relay store's notification log. While the store
    // monitor was on this path, this hold closed a three-way cycle (caster: {read lock} → store
    // monitor; follower: {store monitor} → read lock, queued behind a fair writer) and wedged
    // voting permanently.
    //
    // What the store does with the batch afterwards is the ORDERED DELIVERY (applyOwnVotes below):
    // it runs on whichever thread owns the log's single drainer, which uncontended is this one, and
    // it re-enters this service's read lock — reentrantly here, so a queued refresh cannot deadlock
    // it. (onDemoVotes still locks PER VOTE, because a remote MsgLeiosVotes batch is bounded by the
    // peer, not by us.)
    //
    // What this hold does NOT cover is anyone else's work. Electing the publishing thread drainer
    // would otherwise hand it every peer delivery already due — one drainer with no dedicated
    // thread means whoever publishes does the pending work — and a peer keeps the log non-empty for
    // as long as it likes, so a queued refresh would wait on a peer-chosen number of BLS pairings
    // (65 536 votes per MsgLeiosVotes) with no event, size or time bound. A fair writer cannot
    // preempt an existing reader, and the deliveries re-enter this lock reentrantly, so it is not
    // served by fairness either. LeiosRelayStore.publishOwnVotes therefore delivers OUR batch here
    // — bounded by this bean's own pools, the bound this contract already claims — and hands back
    // the remainder, which is drained below, after the hold is released.
    List<DemoLeiosNotify.Vote> reserved = new ArrayList<>(localPoolIds.size());
    final VotePathTimers pathTimers = votePathTimers;
    final long[] signNanos = pathTimers == null ? null : new long[1]; // timers on only
    long reservedGeneration = -1L;
    LeiosRelayStore drainOwed = null;
    // Pre-signed votes (LeiosVotePresigner) are taken only here, after every check above passed at
    // the window; a check that failed returned without consuming them. Taken at most once: a cast
    // racing this one (the pulse right behind the wake) signs inline what this one did not reserve.
    final LeiosVotePresigner.Signed presignTaken = votePresign ? takePresigned(ctx) : null;
    // With pre-signatures the cast lines are logged after publication, not between the seats.
    List<String> deferredCastLines = null;
    committeeLifecycle.readLock().lock();
    try {
      // THE INVARIANT, on the CASTING side (see CommitteeState). A vote names its seat by INDEX,
      // and the seat table is only the network's for the epoch it was computed for: seats are
      // ordered by descending stake and stake moves at every boundary. So voting under a committee
      // derived for another epoch is the same wrong-seat error as certifying under one, a message
      // earlier — a peer on the current epoch resolves the index to a different pool's key.
      //
      // This is the SAME 15-second refresher-poll window certifyFor closes: for up to a poll
      // interval after a boundary the committee in force is the previous epoch's, and every gate
      // above this one passes. Checked inside the read lock, which is where the committee that
      // chooses the seat is pinned — a check outside it could be overtaken by a refresh before the
      // seat is resolved.
      if (committeeState.sourceEpoch() != slotToEpoch.applyAsLong(now)) {
        return;
      }
      // Pre-signatures stand in for inline signing only under the committee generation they were
      // made for and over the message the inline path signs now; otherwise they are discarded and
      // every seat is signed below exactly as without pre-signing.
      final LeiosVotePresigner.Signed presigned =
          presignTaken != null
                  && presignTaken.usableFor(
                      committeeState.generation(), LeiosVoteTally.signableMessage(ctx.rbHash))
              ? presignTaken
              : null;
      if (presignTaken != null && presigned == null) {
        presignDiscarded.incrementAndGet();
        LOG.log(
            System.Logger.Level.INFO,
            "🗳 pre-signed votes discarded (committee or message changed): rb="
                + shortHex(ctx.rbHash));
      }
      if (presigned != null) {
        deferredCastLines = new ArrayList<>(localPoolIds.size());
      }
      // Iterate this bean's CONFIGURED pools, and resolve each against the committee in force
      // inside the lock: an outer snapshot of localPools() would be exactly the stale capture the
      // generation ordering exists to reject.
      for (byte[] poolId : localPoolIds) {
        String poolHex = java.util.HexFormat.of().formatHex(poolId);
        // WP8: vote under the committee IN FORCE (the upstream rule — recomputed from the current
        // ledger state at vote time), so an epoch rotation mid-window signs the seats peers expect.
        CommitteeState current = committeeState;
        Optional<LocalPool> local = current.localPool(poolId);
        int voterId = current.committee().voterIdOrMinusOne(poolId);
        if (local.isEmpty() || voterId < 0) {
          continue; // this pool holds no votable seat on the CURRENT committee
        }
        // The at-most-once guard lives INSIDE the context monitor (reserveOwnIfFirst) and is scoped
        // to the generation. Checking it out here is what made the reseat repair dead code.
        BigInteger secret = local.get().votingSecretKey();
        RbContext.OwnVote outcome =
            ctx.reserveOwnIfFirst(
                current,
                poolHex,
                () -> {
                  byte[] ahead = presigned == null ? null : presigned.signatureFor(poolHex, secret);
                  if (ahead != null) {
                    return new DemoLeiosNotify.Vote(ctx.rbHash, voterId, ahead);
                  }
                  long signStart = signNanos == null ? 0L : System.nanoTime();
                  DemoLeiosNotify.Vote signed =
                      new DemoLeiosNotify.Vote(
                          ctx.rbHash,
                          voterId,
                          BlsVote.signDemoVote(secret, LeiosVoteTally.signableMessage(ctx.rbHash)));
                  if (signNanos != null) {
                    signNanos[0] += System.nanoTime() - signStart;
                  }
                  return signed;
                });
        if (outcome.cast() == null) {
          continue; // already cast under this generation
        }
        reservedGeneration = outcome.generation();
        long castMillis = System.currentTimeMillis();
        votesCast.incrementAndGet();
        if (reserved.isEmpty()) { // the first seat of this EB: one margin sample per voted EB
          closureLatency.voteMargin(voteDeadlineSlot(ctx) - now);
        }
        ctx.votedLocally = true;
        // Vote-ledger: one cast event per (pool seat, RB) — the row's seats_signed counter.
        voteAccounting.onVoteCast(ctx.rbHash, outcome.cast().voterId());
        LeiosIngestProbe.voted(ctx.rbHash, now); // the ingest probe's terminal stage
        reserved.add(outcome.cast());
        String decomposition =
            castDecomposition(ctx.announceSeenMillis, ctx.closureHeldMillis, castMillis);
        if ((votePresign || castOnClosure) && reserved.size() == 1) { // the first cast line
          decomposition +=
              presignTimings(ctx, presigned, enteredWallMillis) + " trigger=" + trigger;
        }
        String castLine =
            String.format(
                "🗳 vote cast pool=%s seat=%d rb=%s pos=%d/%d t=%d%s (announce slot %d, now %d)",
                shortHex(poolId),
                outcome.cast().voterId(),
                shortHex(ctx.rbHash),
                // reserved already CONTAINS this vote (added just above), so its size IS this
                // vote's 1-based position. The former "+ 1" logged 2/6..7/6 for a six-seat batch.
                reserved.size(),
                localPoolIds.size(),
                castMillis,
                decomposition,
                ctx.announceSlot,
                now);
        if (deferredCastLines != null) {
          deferredCastLines.add(castLine);
        } else {
          LOG.log(System.Logger.Level.INFO, castLine);
        }
      }
      if (reserved.isEmpty()) {
        return;
      }
      if (pathTimers != null) {
        pathTimers.signed(ctx.rbHash, signNanos[0]);
      }
      final long emitStartNanos = pathTimers == null ? 0L : System.nanoTime();
      LeiosRelayStore ds = this.demoStore;
      if (ds == null) {
        // No demo wire: nothing is published, so there is no publication sequence for the tally to
        // agree with. Apply here, still inside the hold that chose the seats.
        applyOwnVotes(ctx, reserved, reservedGeneration, () -> {});
        votePathVoted(ctx, emitStartNanos);
        return;
      }
      // Diffuse over the demo wire (one MsgLeiosVotes batch) and apply the batch to our own tally
      // AT ITS PUBLISHED POSITION — see applyOwnVotes.
      long generation = reservedGeneration;
      // Inline path, W49: one vote per append, as upstream sends them (leiosNotifyServer, "One
      // vote per message", ouroboros-consensus a65b396b NodeToNode/LeiosNotify.hs:217-219). The
      // frozen wire caps a batch at 16 (msgLeiosVotes = [7, [1*16 vote]]), so a multi-pool
      // producer's single batch could not even be encoded for a W49 peer. The pre-signed path
      // below appends batches of up to 16 instead; receivers take 1..16 per message and the W49
      // discipline still checks every vote.
      if (presigned != null && !splitVoteBatches) {
        // Pre-signed: every own vote of this decision in as few appends as the wire allows — one
        // batch, or on W49 batches of at most the frozen 16 (a batch is never split when served:
        // LeiosRelayStore's W49 merge packs whole batches, own first, up to that cap). Each batch
        // is its own ordered delivery, as in the one-per-vote branch below.
        int cap =
            demoWire.atLeast(WireGeneration.W49) ? DemoLeiosNotify.MAX_VOTES_W49 : reserved.size();
        for (int from = 0; from < reserved.size(); from += cap) {
          List<DemoLeiosNotify.Vote> batch =
              List.copyOf(reserved.subList(from, Math.min(reserved.size(), from + cap)));
          if (ds.publishOwnVotes(
              batch, notifyObserver -> applyOwnVotes(ctx, batch, generation, notifyObserver))) {
            drainOwed = ds;
          }
        }
        presignCasts.incrementAndGet();
      } else if ((splitVoteBatches || demoWire.atLeast(WireGeneration.W49))
          && reserved.size() > 1) {
        // The batch-position experiment: one published batch per vote. Each append is still an
        // ordered node in the same log and each carries its own ordered delivery, so the tally
        // still sees them at their published positions — the ordering contract applyOwnVotes
        // depends on is per-batch, and a batch of one satisfies it trivially. Drain ownership is
        // sticky: whichever append elected us keeps us the drainer for the remainder.
        for (DemoLeiosNotify.Vote single : reserved) {
          List<DemoLeiosNotify.Vote> one = List.of(single);
          if (ds.publishOwnVotes(
              one, notifyObserver -> applyOwnVotes(ctx, one, generation, notifyObserver))) {
            drainOwed = ds;
          }
        }
      } else if (ds.publishOwnVotes(
          reserved, notifyObserver -> applyOwnVotes(ctx, reserved, generation, notifyObserver))) {
        drainOwed = ds; // we are the log's drainer; the rest of it is drained below, unlocked
      }
      votePathVoted(ctx, emitStartNanos);
    } finally {
      committeeLifecycle.readLock().unlock();
      if (drainOwed != null) {
        // In the SAME finally as the unlock, and unconditional after it: a drain this thread owns
        // and never finishes is a permanently stalled Leios notification log, so the release and
        // the hand-back are written as one act rather than two statements a later edit can
        // separate.
        try {
          drainOwed.drainRemainder();
        } finally {
          logCastLines(deferredCastLines);
        }
      } else {
        logCastLines(deferredCastLines);
      }
    }
  }

  private static void logCastLines(List<String> lines) {
    if (lines != null) {
      for (String line : lines) {
        LOG.log(System.Logger.Level.INFO, line);
      }
    }
  }

  /** The wall clock the vote window is judged by, or the system clock when none is wired. */
  private long wallNow() {
    java.util.function.LongSupplier wall = voteWallClock;
    return wall != null ? wall.getAsLong() : System.currentTimeMillis();
  }

  /**
   * The pre-sign keys of a decision's first cast line: {@code sign_ms} is how long pre-signing
   * every seat took ({@code ?} when this decision signed inline); {@code wake_lag_ms} how far past
   * its target ({@code voteFrom − lead_ms}) the decision started, measured after the wake's spin
   * ({@code ?} without a slot clock); {@code lead_ms} the configured lead.
   */
  private String presignTimings(
      RbContext ctx, LeiosVotePresigner.Signed presigned, long enteredWallMillis) {
    long open = windowOpenWall(ctx);
    long lead = voteLeadMillis;
    return " sign_ms="
        + (presigned == null ? "?" : Long.toString(presigned.signMillis()))
        + " wake_lag_ms="
        + (open <= 0 ? "?" : Long.toString(enteredWallMillis - (open - lead)))
        + " lead_ms="
        + lead;
  }

  /**
   * Take {@code ctx}'s pre-signed votes, once: {@code null} when none were made, when they are not
   * finished yet (this cast signs inline; the late result is dropped with the reference), or when
   * signing failed.
   */
  private static LeiosVotePresigner.Signed takePresigned(RbContext ctx) {
    java.util.concurrent.CompletableFuture<LeiosVotePresigner.Signed> f =
        ctx.presigned.getAndSet(null);
    if (f == null || !f.isDone() || f.isCompletedExceptionally()) {
      return null;
    }
    return f.getNow(null);
  }

  /**
   * Before the window opens, once {@code ctx}'s closure is held and this bean holds seats on the
   * committee in force: sign every own seat's vote now ({@link LeiosVotePresigner}) and arm a wake
   * at the window's first instant. At most once per RB; off with {@link #votePresign} false.
   *
   * <p>Nothing here decides a vote. A closure the ENFORCE pre-check already proved invalid is not
   * signed for, and every other check — tip still the announcer, window, closure verdict, committee
   * epoch and generation, at-most-once per seat — runs again at the window exactly as without
   * pre-signing. A closure that arrives after the window opened never gets here: that vote is
   * signed inline, at once, as before.
   */
  private void maybePresign(RbContext ctx, long now) {
    if (!votePresign || ctx.presignStarted.get()) {
      return;
    }
    if (!beforeVoteWindowOpens(ctx, now) || !closureHeld(ctx)) {
      return;
    }
    LeiosVoteClosureCheck.Outcome known = ctx.closureCheckOutcome;
    if (known != null && known.status() != LeiosVoteClosureCheck.Status.VALID) {
      return; // proven invalid before the window: no vote will be cast, nothing to sign
    }
    CommitteeState state = committeeState;
    List<LeiosVotePresigner.Seat> seats = ownSeats(state);
    if (seats.isEmpty()) {
      return; // no seat: the window path classifies no-local-seat
    }
    LeiosVotePresigner p = presigner();
    if (p == null || !ctx.presignStarted.compareAndSet(false, true)) {
      return;
    }
    // The closure is held now, ahead of the window: stamp and report it here, so the window open
    // does not spend its first milliseconds on the record.
    noteClosureHeld(ctx);
    java.util.concurrent.CompletableFuture<LeiosVotePresigner.Signed> signing;
    try {
      signing = p.sign(ctx.rbHash, state.generation(), seats);
    } catch (RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🗳 pre-signing failed (the window signs inline): rb="
              + shortHex(ctx.rbHash)
              + " "
              + failed);
      return;
    }
    if (signing != null) {
      ctx.presigned.set(signing);
    }
    armVoteWake(p, ctx);
  }

  /** This bean's pools with a seat on {@code state}'s committee, with their voting secrets. */
  private List<LeiosVotePresigner.Seat> ownSeats(CommitteeState state) {
    List<LeiosVotePresigner.Seat> seats = new ArrayList<>(localPoolIds.size());
    for (byte[] poolId : localPoolIds) {
      Optional<LocalPool> local = state.localPool(poolId);
      if (local.isPresent() && state.committee().voterIdOrMinusOne(poolId) >= 0) {
        seats.add(
            new LeiosVotePresigner.Seat(
                java.util.HexFormat.of().formatHex(poolId), local.get().votingSecretKey()));
      }
    }
    return seats;
  }

  /**
   * An EB's closure has just become visible (deposited in the relay store, or retained by the CIP
   * sink): hand the cast-on-closure decision ({@link #castOnClosureArrival}) to its own platform
   * thread ({@link #closureCastExecutor}). The depositing thread only enqueues: a closure-fetch
   * thread must never wait on a context's decision or on the committee lock. Off with {@value
   * #CAST_ON_CLOSURE_PROPERTY}{@code =false}, and until the vote pulse runs (it starts the thread
   * and the slot clock that judges the window).
   */
  private void onClosureVisible(byte[] ebHash) {
    java.util.concurrent.Executor caster = closureCastExecutor;
    if (!castOnClosure || ebHash == null || voteWakeSlot == null || caster == null) {
      return;
    }
    // Without pre-signing the decision signs inline: no pool, no second BLS pass.
    LeiosVotePresigner p = votePresign ? presigner() : null;
    byte[] eb = ebHash.clone();
    try {
      caster.execute(() -> castOnClosureArrival(p, eb));
    } catch (java.util.concurrent.RejectedExecutionException stopped) {
      // the pulse stopped: no vote follows
    }
  }

  /**
   * Cast at once for a closure that landed inside its RB's cast window (on {@link
   * #closureCastExecutor}).
   *
   * <p>Why: on darwin-2 (0df0f0902, 2026-12-09, 08:00-09:00Z and 09:42-10:42Z) 138/148 and 57/63
   * first casts were released on the window wake with {@code wake_lag_ms=0}. The rest had their
   * closure held only at or after the window opened ({@code seen2closure} 2755-3315 ms, {@code
   * sign_ms=?}): nothing was pre-signed, no wake was armed, and the 250 ms vote pulse cast them
   * 80-304 ms after the closure landed ({@code wake_lag_ms} 254 … 760, multiples of the pulse).
   *
   * <p>Only for the selected tip's context, announcing exactly this EB, inside its cast window,
   * not yet voted, at most once per context. With pre-signing on ({@code p} non-null) its seats
   * are signed on the pre-sign pool in parallel (measured 20 seats ~1.6 ms against ~4.5 ms one
   * after another, 10 cores), otherwise inline by the decision; then the unchanged decision runs,
   * with every eligibility check and {@code reserveOwnIfFirst} as the double-cast guard.
   */
  private void castOnClosureArrival(LeiosVotePresigner p, byte[] ebHash) {
    try {
      java.util.function.LongSupplier slotSource = voteWakeSlot;
      long slot = slotSource == null ? -1L : slotSource.getAsLong();
      Optional<byte[]> tip = selectedTipHash.get();
      if (slot < 0 || tip.isEmpty()) {
        return;
      }
      RbContext ctx = byRbHash.get(HashKey.wrap(tip.get()));
      if (ctx == null
          || !Arrays.equals(ctx.ebHash, ebHash)
          || ctx.votedLocally
          || !castWindowOpen(ctx, slot)
          || !closureHeld(ctx)
          || !ctx.closureTriggered.compareAndSet(false, true)) {
        return; // not this tip's EB, already voted, outside the window, or already triggered
      }
      closureTriggeredCasts.incrementAndGet();
      if (p != null && votePresign && !signNowForCast(p, ctx)) {
        return; // interrupted (the pulse stopped): flag restored, no vote follows
      }
      lastVotePulseSlot.accumulateAndGet(slot, Math::max); // as the wake does (CON7-2 fallback)
      tryVoteRespin(slot, ctx, "closure");
    } catch (Throwable t) {
      if (t instanceof Error fatal) {
        NodeFatal.HANDLER.uncaughtException(Thread.currentThread(), fatal); // WS78: node-wide
        return;
      }
      LOG.log(System.Logger.Level.WARNING, "🗳 cast on closure failed (the pulse casts): " + t);
    }
  }

  /**
   * Sign {@code ctx}'s own seats on the pre-sign pool and wait (bounded by {@link
   * #CLOSURE_SIGN_WAIT_MILLIS}) for them, unless signing was already started for it. On a timeout
   * or a failure the decision signs inline, as without this. Returns {@code false} only when
   * interrupted while waiting (the interrupt flag is restored).
   */
  private boolean signNowForCast(LeiosVotePresigner p, RbContext ctx) {
    CommitteeState state = committeeState;
    List<LeiosVotePresigner.Seat> seats = ownSeats(state);
    if (seats.isEmpty() || !ctx.presignStarted.compareAndSet(false, true)) {
      return true;
    }
    java.util.concurrent.CompletableFuture<LeiosVotePresigner.Signed> signing =
        p.sign(ctx.rbHash, state.generation(), seats);
    if (signing == null) {
      return true;
    }
    ctx.presigned.set(signing);
    try {
      signing.get(CLOSURE_SIGN_WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException notReady) {
      // takePresigned skips an unfinished or failed signing: the decision signs inline
    }
    return true;
  }

  /**
   * Whether a decision at {@code nowSlot} may cast: {@link #withinVoteWindow}, opened {@link
   * #voteLeadMillis} early when pre-signing with a wall clock (the deadline is not moved). With the
   * default lead of 0 this is exactly {@link #withinVoteWindow}: nothing leaves before voteFrom.
   */
  private boolean castWindowOpen(RbContext ctx, long nowSlot) {
    long lead = votePresign ? voteLeadMillis : 0L;
    java.util.function.LongSupplier wall = voteWallClock;
    java.util.function.LongUnaryOperator start = slotStartMillis;
    if (lead == 0L || wall == null || start == null) {
      return withinVoteWindow(ctx, nowSlot);
    }
    long onset;
    try {
      onset = start.applyAsLong(ctx.announceSlot);
    } catch (RuntimeException unknown) {
      onset = 0L;
    }
    if (onset <= 0) {
      return withinVoteWindow(ctx, nowSlot);
    }
    LeiosVoteTiming timing = voteTimingFor(ctx);
    long now = wall.getAsLong();
    return timing.open(onset, now + lead) && !timing.tooLate(onset, now);
  }

  /**
   * Whether the wake armed for {@code ctx} still owns its cast: armed, not yet run to its end, and
   * its target not passed by more than {@link #WAKE_GRACE_MILLIS}. The pulse lands 5 ms past the
   * boundary, right behind a wake still reserving, and two decisions racing over the seats publish
   * them in two batches; past the grace the wake is presumed lost and the pulse casts as before.
   */
  private boolean wakePending(RbContext ctx) {
    long target = ctx.wakeTargetMillis;
    return target != 0L && !ctx.wakeDone && wallNow() <= target + WAKE_GRACE_MILLIS;
  }

  /**
   * Schedule {@link #onVoteWake} {@link #voteSpinPreMillis} before the target {@code voteFrom −
   * voteLeadMillis}, so it can spin the rest ({@link BoundaryWait}, as the forge loop does) and
   * start the cast on the target instead of on the next pulse tick ({@link #pulseSleepMillis} lands
   * {@value #PULSE_BOUNDARY_EPSILON_MILLIS} ms past the boundary, plus the sleep overshoot). Needs
   * the wall clock, the slot clock and the pulse's slot source; without them the pulse casts.
   */
  private void armVoteWake(LeiosVotePresigner p, RbContext ctx) {
    if (voteWakeSlot == null || voteWallClock == null) {
      return;
    }
    long open = windowOpenWall(ctx);
    if (open <= 0) {
      return;
    }
    long target = open - voteLeadMillis;
    long ahead = target - wallNow();
    if (ahead <= 0) {
      return; // the target is here: the pulse decides now
    }
    ctx.wakeTargetMillis = target; // before scheduling: from here the pulse defers to the wake
    if (!p.wakeIn(Math.max(0L, ahead - voteSpinPreMillis), () -> onVoteWake(p, ctx, target))) {
      ctx.wakeTargetMillis = 0L;
    }
  }

  /**
   * The window wake, on the pre-signer's platform thread: spin to {@code target}, never decide
   * before it (a wake early by the clock the window is judged on waits the rest), then run the
   * same decision the pulse runs. The decision re-checks everything; if the tip no longer
   * announces {@code ctx}'s EB it casts nothing and the pre-signatures stay unused, as they would
   * on any refused check. Once it has run, the pulse decides {@code ctx} again.
   */
  private void onVoteWake(LeiosVotePresigner p, RbContext ctx, long target) {
    boolean rescheduled = false;
    try {
      BoundaryWait.spinUntil(java.time.Instant.ofEpochMilli(target), voteSpinPreMillis);
      long early = target - wallNow();
      if (early > 0
          && p.wakeIn(
              Math.max(0L, early - voteSpinPreMillis), () -> onVoteWake(p, ctx, target))) {
        rescheduled = true;
        return;
      }
      java.util.function.LongSupplier slotSource = voteWakeSlot;
      long slot = slotSource == null ? -1L : slotSource.getAsLong();
      if (slot < 0 || early > 0) {
        return; // no slot clock, or early with no wake left: the pulse casts
      }
      // The pulse slot the CON7-2 recheck falls back to; monotone, as in onVoteTick.
      lastVotePulseSlot.accumulateAndGet(slot, Math::max);
      tryVoteRespin(slot, ctx, "wake");
    } catch (InterruptedException stopping) {
      Thread.currentThread().interrupt(); // the pre-signer closed: no vote follows
    } catch (Throwable t) {
      if (t instanceof Error fatal) {
        NodeFatal.HANDLER.uncaughtException(Thread.currentThread(), fatal); // WS78: node-wide
        return;
      }
      LOG.log(System.Logger.Level.WARNING, "🗳 vote wake failed (the pulse casts): " + t);
    } finally {
      if (!rescheduled) {
        ctx.wakeDone = true;
      }
    }
  }

  /**
   * P1: stamp the moment {@code ctx}'s closure became held ({@link #closureHeldSince}) and report
   * it once: the closure-latency sample, the vote-path timers and the {@code 🧩 closure held} line.
   */
  private void noteClosureHeld(RbContext ctx) {
    if (ctx.closureHeldMillis != 0) {
      return;
    }
    // Backstop for a closure that arrived by a path no hook saw: it is acquired by now.
    noteClosureAcquired(ctx.announceSlot, ctx.ebHash);
    ctx.closureHeldMillis = closureHeldSince(ctx, System.currentTimeMillis());
    List<byte[]> closure = heldClosureBytes(ctx);
    int txs = closure == null ? 0 : closure.size();
    long bytes = 0;
    if (closure != null) {
      for (byte[] tx : closure) {
        bytes += tx.length;
      }
    }
    closureLatency.closureComplete(
        ctx.announceSeenMillis == 0 ? -1 : ctx.closureHeldMillis - ctx.announceSeenMillis,
        txs,
        bytes);
    VotePathTimers seenTimers = votePathTimers;
    if (seenTimers != null) {
      seenTimers.closureSeen(
          ctx.rbHash,
          ctx.ebHash,
          closure == null ? VotePathTimers.UNKNOWN_SIZE : txs, // evicted since the gate: unknown
          closure == null ? VotePathTimers.UNKNOWN_SIZE : bytes,
          ctx.announceSeenMillis,
          windowOpenWall(ctx),
          ctx.closureHeldMillis);
    }
    LOG.log(
        System.Logger.Level.INFO,
        closureHeldRecord(
            ctx.rbHash,
            ctx.ebHash,
            ctx.announceSlot,
            txs,
            bytes,
            ctx.closureHeldMillis - ctx.announceSeenMillis));
  }

  /**
   * The ORDERED DELIVERY of a batch of this bean's own votes: apply them to the announcing RB's
   * tally at the position the batch was published at, then — only if they are still ours to apply —
   * hand the batch on to the generic vote observer.
   *
   * <p><b>Why the tally mutation is here and not at cast time.</b> The tally is order-dependent:
   * the first accepted claimed seat owns the certificate bit and a later vote from the same signer
   * is deduplicated away. Tallying at cast time gives our own vote a position in the local tally
   * that it does not have in the published sequence, so a peer batch published in between is
   * tallied here in the opposite order from every node that received both — and past τ this bean
   * assembles a certificate from a bit its peers dropped. The relay store's notification log gives
   * every consumer one order; this is how the local tally joins it.
   *
   * <p><b>Under the read lock, across BOTH steps.</b> The delivery may run on another publisher's
   * thread (that is the point of the single-drainer design), so it re-establishes the lifecycle
   * hold rather than assuming one — reentrantly and freely when this IS the casting thread. Holding
   * it across the hand-on is what makes the two steps agree: a batch we applied cannot be
   * re-admitted by the observer's PEER path under a generation that arrived in between, which has
   * no own-seat concept and would credit the signer at a seat the committee no longer assigns.
   *
   * <p>A superseded batch is dropped locally and NOT handed on. Its bytes are already on the wire
   * and are good there — they were published under the committee that assigned their seat — and the
   * reservation went with the old generation, so the next tick casts again under the new one.
   */
  private void applyOwnVotes(
      RbContext ctx,
      List<DemoLeiosNotify.Vote> reserved,
      long generation,
      Runnable notifyObserver) {
    committeeLifecycle.readLock().lock();
    try {
      boolean current = false;
      for (DemoLeiosNotify.Vote vote : reserved) {
        RbContext.OwnApply outcome = ctx.applyOwnIfCurrent(vote, generation);
        current |= outcome.current();
        if (outcome.current()) {
          (outcome.afterCert() ? ownVotesAfterOwnCert : ownVotesBeforeOwnCert)
              .computeIfAbsent(vote.voterId(), k -> new AtomicLong())
              .incrementAndGet();
        }
        if (outcome.newQuorum()) {
          long n = certsFinalized.incrementAndGet();
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🌿 Leios quorum cert #%d ready for RB %s (our vote completed quorum)",
                  n, shortHex(ctx.rbHash)));
        }
      }
      if (current) {
        notifyObserver.run();
      }
    } finally {
      committeeLifecycle.readLock().unlock();
    }
  }

  /**
   * Whether the announced EB's transaction closure is held locally: its tx bodies were retained by
   * the CIP fetch sink (keyed by EB hash) or fetched into the demo-wire relay store (keyed by the
   * announce slot — the {@code DemoPoint} slot IS the announcing RB's slot). An upstream node only
   * votes/certifies after {@code AcquiredEbTxs}.
   */
  private boolean closureHeld(RbContext ctx) {
    return closureHeldFor(ctx.announceSlot, ctx.ebHash);
  }

  /**
   * The store check {@link #closureHeld} performs, factored out so the announcement-intake path
   * ({@link #onRbAnnouncement}) can ask the SAME question before an {@link RbContext} exists.
   */
  private boolean closureHeldFor(long announceSlot, byte[] ebHash) {
    if (ebTxsByHash.containsKey(ebHash)) {
      return true;
    }
    LeiosRelayStore ds = this.demoStore;
    return ds != null && ds.txsFor(announceSlot, ebHash).isPresent();
  }

  /**
   * The announced EB's transaction closure, if held — the SAME two sources {@link #closureHeld}
   * consults, in the same order, but returning the bytes rather than a boolean: the vote-time
   * closure check needs the closure itself to validate. {@code null} when neither source has it (a
   * possible-but-rare eviction between the cast and the window-close check, since {@link
   * #closureHeld} was already {@code true} at cast time).
   */
  /**
   * consensus#2558: whether {@code ctx}'s held EB closure applies under the wired vote-time
   * closure check (the Gate B rules), judged at certify time against the announcer ledger the
   * context captured — or, when none was captured, the check's own base, which at certify time
   * is the announcing parent itself (the tip being extended). Fail closed: no held bytes, a
   * throwing check, or any non-{@code VALID} outcome means the closure does not apply and the
   * forge falls back to an ordinary RB. Direct (not {@link #closureCheckOnce}) so the vote
   * path's MONITOR short-circuit — "not judged" without an announcer snapshot — cannot be
   * mistaken for an application judgement at the slot that must decide.
   */
  private boolean closureAppliesForCertify(RbContext ctx) {
    LeiosVoteClosureCheck check = voteClosureCheck;
    if (check == null) {
      return true; // unwired: no applies judgement exists to fail (see certifyFor)
    }
    List<byte[]> closure = heldClosureBytes(ctx);
    if (closure == null) {
      return false;
    }
    try {
      LeiosVoteClosureCheck.Outcome outcome =
          check.check(ctx.announceSlot, ctx.ebHash, closure, ctx.voteLedger);
      return outcome != null && outcome.status() == LeiosVoteClosureCheck.Status.VALID;
    } catch (RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🏅 certify: closure-applies check threw for EB "
              + shortHex(ctx.ebHash)
              + " — treating the closure as not applying (#2558): "
              + failed);
      return false;
    }
  }

  private List<byte[]> heldClosureBytes(RbContext ctx) {
    List<byte[]> viaCip = ebTxsByHash.get(ctx.ebHash);
    if (viaCip != null) {
      return viaCip;
    }
    LeiosRelayStore ds = this.demoStore;
    return ds == null ? null : ds.txsFor(ctx.announceSlot, ctx.ebHash).orElse(null);
  }

  /**
   * ZD81: queue the MONITOR closure check for {@code ctx} on {@link #monitorCheckWorker} instead of
   * running it on the vote-pulse thread, so a slow Gate B check can never delay another ranking
   * block's vote. At most one check per context is queued at a time, and none is queued while a
   * cached outcome already covers the current enacted major (the sweep runs every pulse). A full
   * queue drops the check and counts it ({@link #monitorChecksDropped()}).
   */
  private void submitMonitorCheck(RbContext ctx) {
    synchronized (ctx) {
      if (ctx.closureCheckOutcome != null
          && voteCheckCovers(ctx.closureCheckMajor, mempool.enactedProtocolMajor())) {
        return; // already judged under the major in force: nothing to queue
      }
    }
    if (!ctx.monitorCheckQueued.compareAndSet(false, true)) {
      return; // one is queued or running for this context
    }
    boolean queued =
        monitorCheckWorker.submit(
            () -> {
              try {
                LeiosVoteClosureCheck.Outcome checked = closureCheckOnce(ctx, false);
                VotePathTimers t = votePathTimers;
                if (t != null && checked != null && t.pending(ctx.rbHash)) {
                  t.finish(ctx.rbHash, "voted"); // validation ran post-vote: it is now known
                }
              } catch (RuntimeException failed) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    "🗳 MONITOR closure check failed (vote already sent): " + failed);
              } finally {
                ctx.monitorCheckQueued.set(false);
              }
            });
    if (!queued) {
      // Dropped: a measurement is lost, never a vote. Leave the flag set so this context is not
      // re-queued (and re-counted) on every pulse.
      long n = monitorCheckWorker.dropped();
      if (Long.bitCount(n) == 1) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🗳 MONITOR closure-check queue full — check dropped and counted (dropped="
                + n
                + "); the vote is unaffected");
      }
    }
  }

  /**
   * ZD81: wait (bounded) until the MONITOR closure checks queued so far have finished. The checks
   * run off the vote pulse, so a caller that wants to read their effect (a test, a shutdown
   * report) waits here; the pulse itself never does.
   */
  public boolean awaitMonitorChecks(long timeoutMillis) {
    try {
      return monitorCheckWorker.awaitIdle(timeoutMillis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** ZD81: MONITOR closure checks dropped because the worker queue was full. */
  public long monitorChecksDropped() {
    return monitorCheckWorker.dropped();
  }

  /**
   * Run the wired {@link #voteClosureCheck} for {@code ctx}. Below W42 the outcome is published
   * once per RB. Under W42 it is reused only while {@link Mempool#enactedProtocolMajor()}'s parity
   * matches the major captured when the check started; a different parity runs the check again.
   * Bean has no per-transaction validation cache, so the re-check is this whole closure check
   * (upstream re-applies each cached transaction whose {@code pvMajor} parity differs). A W42
   * parity re-check uses {@code ctx.voteLedger} again, not the tip at the later major.
   *
   * <p>{@code preWindow} only labels the vote-path timers ({@code validateOnPath=no(pre-window)}):
   * the inputs, the verdict, the cache, the accounting and the log are the same as at window time.
   *
   * <p>Returns the outcome; {@code null} means either nothing is wired (the caller should not have
   * called this) or another thread's check is currently in flight — the caller decides again next
   * tick, it never blocks. A missing closure or a checker that throws is {@code UNAVAILABLE} rather
   * than propagating: this runs off threads that must never die, and the checker is not code this
   * class owns.
   */
  private LeiosVoteClosureCheck.Outcome closureCheckOnce(RbContext ctx, boolean preWindow) {
    LeiosVoteClosureCheck.Outcome existing = currentPublishedCheck(ctx);
    if (existing != null) {
      return existing; // still current — never re-run, never re-log, never re-fire accounting
    }
    LeiosVoteClosureCheck check = this.voteClosureCheck;
    if (check == null) {
      return null; // unwired; callers already guard on this, but stay defensive
    }
    if (!ctx.closureCheckStarted.compareAndSet(false, true)) {
      return null; // another thread's check is in flight; try again next tick
    }
    try {
      // Capture the major before the check, not after: the published tag is the parity the
      // outcome was actually validated under.
      int major = mempool.enactedProtocolMajor();
      synchronized (ctx) {
        if (ctx.closureCheckOutcome != null && voteCheckCovers(ctx.closureCheckMajor, major)) {
          return ctx.closureCheckOutcome;
        }
      }
      long startNanos = System.nanoTime();
      final VotePathTimers pathTimers = votePathTimers;
      VotePathTimers.TxSink txSink = null;
      List<byte[]> closure = heldClosureBytes(ctx);
      LeiosVoteClosureCheck.Outcome outcome;
      if (closure == null) {
        outcome = LeiosVoteClosureCheck.Outcome.unavailable("closure not held at check time");
      } else if (ctx.voteLedger == null && check.mode() == LeiosVoteClosureCheck.Mode.ENFORCE) {
        // Defensive: tryVoteRespin never gets here without a ledger. A null handle would fall
        // through to the moved live tip, so refuse to judge, and do not cache or account.
        return LeiosVoteClosureCheck.Outcome.unavailable("no-announcer-state");
      } else if (ctx.voteLedger == null && check.mode() == LeiosVoteClosureCheck.Mode.MONITOR) {
        // No announcer snapshot: the EB was seen only after the tip moved. Do not call the
        // check. A null handle would fall through to liveBase, which is that moved tip, and
        // the same false WOULD REFUSE would land in the count-first invalid bucket.
        outcome =
            LeiosVoteClosureCheck.Outcome.unavailable("not judged: announcer ledger not captured");
      } else {
        try {
          if (pathTimers != null) {
            txSink = pathTimers.openTxSink(); // per-tx apply nanos, reduced once below
          }
          outcome = check.check(ctx.announceSlot, ctx.ebHash, closure, ctx.voteLedger);
        } catch (RuntimeException e) {
          outcome = LeiosVoteClosureCheck.Outcome.unavailable("closure check threw: " + e);
        } finally {
          if (pathTimers != null) {
            pathTimers.closeTxSink();
          }
        }
      }
      long elapsedNanos = System.nanoTime() - startNanos;
      long micros = elapsedNanos / 1_000;
      if (pathTimers != null && closure != null) {
        pathTimers.validated(
            ctx.rbHash,
            elapsedNanos,
            txSink,
            preWindow
                ? VotePathTimers.ValidatePlacement.PRE_WINDOW
                : check.mode() == LeiosVoteClosureCheck.Mode.ENFORCE
                    ? VotePathTimers.ValidatePlacement.ON_PATH
                    : VotePathTimers.ValidatePlacement.POST_VOTE,
            check.lastCacheHits());
      }
      closureLatency.closureValidated(micros);
      voteChecksRun.incrementAndGet();
      voteCheckMicrosTotal.addAndGet(micros);
      boolean enforced = check.mode() == LeiosVoteClosureCheck.Mode.ENFORCE;
      switch (outcome.status()) {
        case INVALID -> {
          voteChecksInvalid.incrementAndGet();
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "🗳 vote-time closure check %s eb=%s rb=%s announceSlot=%d micros=%d status=%s%s"
                      + " reason=%s",
                  closureCheckVerb(enforced, outcome),
                  shortHex(ctx.ebHash),
                  shortHex(ctx.rbHash),
                  ctx.announceSlot,
                  micros,
                  outcome.status(),
                  statesFragment(outcome),
                  outcome.reason()));
        }
        case UNAVAILABLE -> {
          voteChecksUnavailable.incrementAndGet();
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "🗳 vote-time closure check %s eb=%s rb=%s announceSlot=%d micros=%d status=%s"
                      + " reason=%s",
                  closureCheckVerb(enforced, outcome),
                  shortHex(ctx.ebHash),
                  shortHex(ctx.rbHash),
                  ctx.announceSlot,
                  micros,
                  outcome.status(),
                  outcome.reason()));
        }
        case VALID -> {
          // Nothing to warn about.
        }
      }
      voteAccounting.onClosureCheck(
          ctx.rbHash, outcome.status(), enforced, outcome.reason(), micros);
      synchronized (ctx) {
        ctx.closureCheckMajor = major;
        ctx.closureCheckOutcome = outcome; // with the major: a reader never pairs them across runs
      }
      return outcome;
    } finally {
      ctx.closureCheckStarted.set(false);
    }
  }

  /**
   * The published closure check when it may still be reused, or {@code null} when there is none or
   * (under W42) its protocol-major parity no longer matches.
   */
  private LeiosVoteClosureCheck.Outcome currentPublishedCheck(RbContext ctx) {
    LeiosVoteClosureCheck.Outcome existing;
    int checkedMajor;
    synchronized (ctx) {
      existing = ctx.closureCheckOutcome;
      checkedMajor = ctx.closureCheckMajor;
    }
    if (existing == null || !voteCheckCovers(checkedMajor, mempool.enactedProtocolMajor())) {
      return null;
    }
    return existing;
  }

  /**
   * Below W42 a published check covers every later major. Under W42 it covers only the same parity
   * of the enacted protocol major.
   */
  private boolean voteCheckCovers(int checkedMajor, int enactedMajor) {
    if (!w42CertRules()) {
      return true;
    }
    return Math.floorMod(checkedMajor, 2) == Math.floorMod(enactedMajor, 2);
  }

  /**
   * The vote-time refusal's measurement, as one bracketed field: {@code states=[entry=17/2400
   * missing=1 checked=1 spent=1 never=0 live=0]}. {@code spent} counts inputs bean itself already
   * consumed — a re-reference across consecutive EBs, i.e. bean false-rejecting a good closure;
   * {@code never} counts inputs with no record on bean's chain. Empty (and omitted entirely) when
   * the gate measured nothing. See {@link MissingInputStates}.
   */
  static String statesFragment(LeiosVoteClosureCheck.Outcome outcome) {
    String detail = outcome.detail();
    return detail == null || detail.isEmpty() ? "" : " states=[" + detail + "]";
  }

  /**
   * Log verb for one closure-check outcome. ENFORCE always says {@code REFUSED}. MONITOR says
   * {@code NOT JUDGED} only when the reason starts with {@code not judged} (no announcer snapshot,
   * so the moved tip was not consulted) and {@code WOULD REFUSE} for a real judgement.
   */
  static String closureCheckVerb(boolean enforced, LeiosVoteClosureCheck.Outcome outcome) {
    if (enforced) {
      return "REFUSED";
    }
    String reason = outcome.reason();
    if (reason != null && reason.startsWith("not judged")) {
      return "NOT JUDGED";
    }
    return "WOULD REFUSE";
  }

  /** WP-vote-validate: the vote-time closure check summary for the periodic status line. */
  private String voteValidateStatusFragment() {
    LeiosVoteClosureCheck check = this.voteClosureCheck;
    if (check == null) {
      return "";
    }
    long run = voteChecksRun.get();
    double avgMs = run == 0 ? 0.0 : (voteCheckMicrosTotal.get() / 1_000.0) / run;
    return String.format(
        " | vote-validate: mode=%s checked=%d invalid=%d unavailable=%d avg-ms=%.2f"
            + " announcer-state: notReadyRbs=%d notReadyPulses=%d readyAfterWait=%d"
            + " waitMsTotal=%d waitMsMax=%d neverReady=%d",
        check.mode(),
        run,
        voteChecksInvalid.get(),
        voteChecksUnavailable.get(),
        avgMs,
        announcerNotReadyRbs.get(),
        announcerNotReadyPulses.get(),
        announcerReadyAfterWait.get(),
        announcerWaitMillisTotal.get(),
        announcerWaitMillisMax.get(),
        announcerNeverReady.get());
  }

  /**
   * Mirror a just-forged EB into the demo-wire store (if enabled), keyed by the demo {@link
   * DemoPoint} = {@code [slot, demoEbHash]}. The demo EB hash differs from the CIP {@link
   * EndorserBlock#id()} — the prototype encodes tx sizes as a fixed 4-byte word32 (non-canonical),
   * so the hash is taken over those exact bytes ({@link DemoLeiosFetch.Block#computeEbHash}). The
   * referenced tx bodies (held in the CIP store, index-aligned with the references) are mirrored
   * too, so a demo peer can pull the EB body AND its txs. No-op when the demo wire is off.
   */
  private void mirrorForgedEbToDemo(EndorserBlock eb, long slot) {
    // R5-S2-10: the 2-arg form (kept for the reflection tests) builds the demo block and hash,
    // then delegates to the 4-arg reuse form below.
    DemoLeiosFetch.Block demoBlock = toDemoBlock(eb);
    mirrorForgedEbToDemo(eb, slot, demoBlock, demoBlock.computeEbHash());
  }

  /**
   * R5-S2-10: mirror a just-forged EB into the demo-wire store reusing the caller's prebuilt {@code
   * DemoLeiosFetch.Block} and precomputed EB hash, so the forge path that already built both for
   * the announcement never builds or hashes them twice.
   */
  private void mirrorForgedEbToDemo(
      EndorserBlock eb, long slot, DemoLeiosFetch.Block prebuiltBlock, byte[] precomputedHash) {
    mirrorForgedEbToDemo(eb, slot, prebuiltBlock, precomputedHash, PhaseMarks.NONE);
  }

  /** As above, reporting each sub-step to the default-off commit timers. */
  private void mirrorForgedEbToDemo(
      EndorserBlock eb,
      long slot,
      DemoLeiosFetch.Block prebuiltBlock,
      byte[] precomputedHash,
      PhaseMarks marks) {
    LeiosRelayStore ds = this.demoStore;
    if (ds == null) {
      return;
    }
    // Record BEFORE putTxs so the counting observer never counts our own mirror as "received".
    trackAnnounceSlot(selfForgedAnnounceSlots, slot);
    DemoPoint point = new DemoPoint(slot, precomputedHash);
    marks.mark("demoTrack");
    ds.putEb(point, prebuiltBlock, marks);
    // The referenced bodies live in the CIP store (published by the notifier in reference order).
    var heldBlock = store.block(eb.id());
    marks.mark("demoStoreLookup");
    heldBlock.ifPresent(
        held -> {
          if (!held.txs().isEmpty()) {
            // The durable EB-tx observation (an fsync into the eb-txs sidecar) of our OWN closure
            // stays off the forge's critical path: the block never waits for the disk.
            ds.putTxs(point, held.txs(), marks, demoObserverRunner);
          }
        });
  }

  /**
   * Convert a CIP {@link EndorserBlock} to the demo-wire {@link DemoLeiosFetch.Block} (same ordered
   * {@code tx_hash → tx_size} references; the demo block reconstructs the prototype's fixed-width
   * eb-body bytes). Pure — exercised directly by the demo-wire tests.
   */
  static DemoLeiosFetch.Block toDemoBlock(EndorserBlock eb) {
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>(eb.referenceCount());
    for (EndorserBlock.TxRef r : eb.references()) {
      refs.add(new DemoLeiosFetch.TxRef(r.txHash(), r.txSize()));
    }
    return new DemoLeiosFetch.Block(refs);
  }

  /**
   * WP14: whether the periodic status line is due at {@code nowMillis} — true once per {@link
   * #STATUS_LOG_EVERY_MILLIS}, never on the first tick (the build/refresh lines cover startup).
   * Called from the single pulse thread only.
   */
  boolean statusLogDue(long nowMillis) {
    if (lastStatusLogMillis == 0) {
      lastStatusLogMillis = nowMillis; // arm on the first tick; the next period prints
      return false;
    }
    if (nowMillis - lastStatusLogMillis >= STATUS_LOG_EVERY_MILLIS) {
      lastStatusLogMillis = nowMillis;
      return true;
    }
    return false;
  }

  /** Live one-line status for the devnet log. */
  public String status() {
    long pulseAge =
        lastPulseTickMillis == 0 ? -1 : System.currentTimeMillis() - lastPulseTickMillis;
    // WP15/WP16 introspection: the closest-to-quorum tally among live contexts + its recovery
    // breakdown — so a near-miss (e.g. 72% < τ=75%) AND whether identity-recovery is firing are
    // both measurable from the log instead of an opaque "certs ready=0". The breakdown is summed
    // over the LIVE contexts (the sweep evicts old ones), which is why its own denominator —
    // resolved= — is summed the same way rather than reusing the cumulative votes received=.
    RbContext best = null;
    double bestFraction = 0.0;
    long resolvedTotal = 0;
    long unrecoverableTotal = 0;
    long invalidTotal = 0;
    for (RbContext ctx : byRbHash.values()) {
      TallyStat s = ctx.tallyStat();
      resolvedTotal += s.resolved();
      unrecoverableTotal += s.unrecoverable();
      invalidTotal += s.invalid();
      if (s.fraction() > bestFraction) {
        bestFraction = s.fraction();
        best = ctx;
      }
    }
    String bestTally = "none";
    if (best != null) {
      final RbContext bestRb = best;
      TallyStat s = bestRb.tallyStat();
      // WP16 why-not-quorum: the best RB's hash + %, its signers-counted, its dropped count,
      // AND whether bean's SELECTED TIP is this RB's announcer (the vote-gate condition) —
      // so a fork/latency fragmentation (best RB ≠ bean's tip's announcer ≠ the cohort's target)
      // is distinguishable from a recovery shortfall on the RIGHT RB.
      boolean isTip =
          selectedTipHash.get().map(t -> java.util.Arrays.equals(t, bestRb.rbHash)).orElse(false);
      bestTally =
          String.format(
              "rb %s %.1f%% (signers=%d dropped=%d %s)",
              shortHex(bestRb.rbHash),
              s.fraction() * 100.0,
              s.signers(),
              s.unrecoverable(),
              isTip ? "is-bean-tip" : "NOT-bean-tip");
    }
    // BEAN-ADR-20260817-10: a suspended producer looks exactly like a silent one from the vote
    // counters alone, so the reason rides the status line for as long as it holds.
    String suspended = votingSuspendedReason.get();
    // The certified-EB closure faults, counted by class: a Gate-B disagreement bean folded on the
    // certificate's authority, and a closure it could never obtain. Both must be legible without
    // grepping the log — see #closureDivergence.
    LeiosClosureDivergence closures = closureDivergence;
    LeiosClosureRepair repair = closureRepair;
    return String.format(
        "leios: EBs forged=%d received=%d | RBs announced=%d | votes cast=%d received=%d"
            + " (unknown-rb=%d) | certs ready=%d | best-tally=%s | live-tallies: resolved=%d"
            + " dropped-unrecoverable=%d invalid=%d |"
            + " certify: decisions=%d embeds=%d slot-skips=%d last-skip=%s |"
            + " vote-skips: tip-not-announcer=%d no-closure=%d window-missed=%d no-local-seat=%d"
            + " expired-backlog=%d | pulse-age=%dms"
            // SEVEN trailing %s, one per optional fragment below, counted against the argument
            // list every time either changes. The vote-dedup fragment was appended as an argument
            // WITHOUT its placeholder and String.format discards a surplus argument in silence —
            // no exception, no warning, just a counter that never printed. The comment below
            // guards the format string against untrusted TEXT; this one guards it against a
            // miscount, which is the same failure mode with a quieter symptom.
            + " | own-vote-in-cert(seat:before/total)=%s | %s%s%s%s%s%s%s",
        ebsForged.get(),
        ebsReceived.get(),
        rbAnnounced.get(),
        votesCast.get(),
        votesReceived.get(),
        votesForUnknownRb.get(),
        byRbHash.values().stream().filter(RbContext::hasCertificate).count(),
        bestTally,
        resolvedTotal,
        unrecoverableTotal,
        invalidTotal,
        certifyDecisions.get(),
        certifyEmbeds.get(),
        killingChildSkips.get(),
        lastCertifySkipReason,
        skipTipNotAnnouncer.get(),
        skipNoClosure.get(),
        skipWindowMissed.get(),
        skipNoLocalSeat.get(),
        skipExpiredBacklog.get(),
        pulseAge,
        // Per seat: how many of THIS bean's own votes reached its own tally before its own
        // certificate closed, out of the total applied. A seat reading well under 1.0 is having
        // valid votes land after the bitfield is already sealed.
        ownVotePlacement(),
        // PRODUCER EGRESS: does anyone pull votes DIRECTLY from us, bypassing the relay hop? That
        // path is one hop shorter than producer->relay->peer and was entirely unmeasured. A large
        // subs-open with a flat votes-served is the signature of peers that connect and never pull.
        egressStatusFragment(),
        // %s ARGUMENTS, never format-string splices. Both tails carry text this class did not
        // write — a Gate B reason is ValidationException.getMessage(), built at 74+ ledger sites
        // and able to carry transaction-derived content. Spliced into the format string, a single
        // '%' in one latched reason makes EVERY later status() throw
        // UnknownFormatConversionException; the vote pulse catches Throwable, so nothing crashes —
        // the periodic status line just goes silent for the rest of the process, killing the
        // observability channel with the very text it was built to surface.
        closures == null ? "" : " | " + closures.statusLine(),
        suspended == null ? "" : " | voting=SUSPENDED(" + suspended + ")",
        repair == null ? "" : repair.statusLine(),
        voteValidateStatusFragment(),
        // OFFER-GRAPH HEALTH: how much positive (point, peer) provenance the notify-only intake
        // links delivered. Omitted entirely when the offer graph is not armed.
        offerBook == null ? "" : " | " + offerBook.status(),
        // The gate's own counters: dropped should be roughly (links - 1) x admitted once the
        // intake links are up. Near-zero with intakes running means the duplicates are arriving
        // somewhere the gate does not cover, which is the failure this fragment exists to expose.
        voteDedup == null ? "" : " | " + voteDedup.status());
  }

  /**
   * WP16-instr: a per-RB tally dump for the periodic status — every live announcing RB with a
   * non-empty tally, its hash + %, signers-counted, dropped (unrecoverable) count, and whether it is
   * bean's selected tip's announcer. The DECISIVE cross-check: an operator polls a chain explorer
   * for an on-chain cert's announcer (its parent RB hash) and greps this dump for THAT hash — if
   * bean never lists it, bean is not tallying the canonical announcer (fragmentation, case A); if
   * bean lists it below 75%, recovery is under-counting on the right RB (case B).
   */
  public String tallyDump() {
    java.util.List<RbContext> live = new java.util.ArrayList<>(byRbHash.values());
    live.sort((a, b) -> Double.compare(b.tallyFraction(), a.tallyFraction()));
    StringBuilder sb = new StringBuilder("🔎 leios tallies (top by weight):");
    int shown = 0;
    for (RbContext ctx : live) {
      TallyStat s = ctx.tallyStat();
      if (s.signers() == 0) {
        continue; // no votes yet — nothing to discriminate
      }
      boolean isTip =
          selectedTipHash.get().map(t -> java.util.Arrays.equals(t, ctx.rbHash)).orElse(false);
      sb.append(
          String.format(
              "%n  rb=%s slot=%d %.1f%% signers=%d dropped=%d%s",
              java.util.HexFormat.of().formatHex(ctx.rbHash),
              ctx.announceSlot,
              s.fraction() * 100.0,
              s.signers(),
              s.unrecoverable(),
              isTip ? " [bean-tip]" : ""));
      if (++shown >= 12) {
        break; // bound the dump
      }
    }
    if (shown == 0) {
      sb.append(" (none with votes yet)");
    }
    return sb.toString();
  }

  private static String shortHex(byte[] b) {
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
