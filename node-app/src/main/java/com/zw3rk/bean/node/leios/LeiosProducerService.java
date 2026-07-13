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

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosVotingLoop;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The <b>live producer-side Leios service</b> (M9 T2 → live wiring): owns the collaborators that
 * turn a forging bean into a full Leios participant — EB forge, committee vote, vote aggregation,
 * and on-chain certificate embedding — and exposes the two hooks {@link FullNodeMain}'s forge path
 * needs: {@link #onForgeTick(long)} (forge + publish an EB, then locally vote for it) and {@link
 * #certForSlot(long)} (the {@link com.zw3rk.bean.consensus.ForgeLoop} certificate source).
 *
 * <p>This is the composition that {@link LeiosT2ProductionIT}'s offline gate proved, run live:
 *
 * <ol>
 *   <li><b>T2.2</b> the committee + BLS key registry are built once from the devnet's active pool
 *       stake ({@link LeiosStakeLoader} / {@link LeiosCommittee}); each pool's voting key is
 *       derived deterministically from its pool id (the prototype scheme, {@link
 *       BlsVote#secretKeyFromSeed}), so every bean computes every member's public key without a key
 *       exchange.
 *   <li><b>T2.1/T2.3</b> {@link #onForgeTick} forges an EB from the live mempool ({@link
 *       LeiosProducerNotifier}) and publishes it to the shared {@link LeiosProducerStore}, which
 *       announces it (LeiosBlockNotify) and serves its body (LeiosFetch) to peers.
 *   <li><b>T2.4</b> on each EB (its own just-forged one, and each peer's, delivered via {@link
 *       #sink()}) every committee bean votes after the {@code 3·L_hdr} equivocation window ({@link
 *       LeiosVotingLoop}); the vote is published to the store for diffusion (LeiosVotes) AND fed to
 *       the local aggregator.
 *   <li><b>T2.5</b> per-EB {@link LeiosCertificateAggregator}s collect votes (local + received over
 *       {@link #sink()}); on quorum (τ) they finalize a {@link LeiosCertificate}.
 *   <li><b>T2.6</b> {@link #certForSlot} hands the {@code ForgeLoop} a ready quorum certificate
 *       that is still within its inclusion deadline, so the forged Dijkstra RB embeds it in body
 *       segment 4 and the body hash binds it.
 * </ol>
 *
 * <p><b>Election id.</b> The 8-byte election id a vote BLS-signs ({@link BlsVote#signVoteMessage})
 * has no on-wire carrier in the announcement — every bean must derive the <em>same</em> id for an
 * EB or its votes will not aggregate. We derive it deterministically from the announcing slot
 * ({@link #electionId}: the big-endian uint of the slot, padded to 8 bytes), which every bean
 * learns from the {@code BlockOffer(slot, ebHash, …)} it receives. Producer, voter, aggregator and
 * verifier all use this one derivation.
 *
 * <p><b>Concurrency.</b> The follow loop's virtual threads call {@link #sink()} callbacks while the
 * forge platform thread calls {@link #onForgeTick}/{@link #certForSlot} — all concurrently. The
 * mutable surface is confined to two concurrent maps: {@code byEbHash} (an {@link EbContext} per
 * announced EB, created at most once via {@code computeIfAbsent}) and {@code announceSlotByEbHash}
 * (learned from {@link LeiosFollowSink#announced}). Each {@link LeiosVotingLoop} is itself
 * thread-safe (dedup via a concurrent set) and each {@link LeiosCertificateAggregator} is confined
 * by being driven only through {@code synchronized vote(...)} on its owning {@code EbContext}. The
 * latest ready certificate is published to an {@link java.util.concurrent.atomic.AtomicReference}
 * the forge thread reads lock-free.
 */
public final class LeiosProducerService {

  /**
   * The live committee state — the epoch committee, each member's public key (indexed by voter_id),
   * this bean's own committee pools, and their per-pool voting loops — held behind one {@code
   * volatile} reference so {@link #refreshCommittee} can swap in a freshly-selected committee as
   * the tracker's stake distribution advances across epochs. This is the boot-epoch-0 freeze fix
   * (#116): a from-genesis node boots at epoch 0 (committee = the bootstrap pool only); the live
   * follow then refreshes it per epoch so the committee reflects the real tip stake. Readers
   * ({@link #context}/{@link #voteFor}) snapshot the reference once, so a concurrent swap is
   * consistent.
   */
  private volatile CommitteeState committeeState;

  /**
   * This bean's pool ids (cold-key hashes); retained so a refresh re-derives its committee pools.
   */
  private final List<byte[]> localPoolIds;

  private final LeiosParams params;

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

  /** Per-EB context: announce slot, election id, aggregator. Created at most once per EB hash. */
  private final ConcurrentHashMap<String, EbContext> byEbHash = new ConcurrentHashMap<>();

  /** EB hash → announce slot, learned from peers' announcements (the fetch sink lacks the slot). */
  private final ConcurrentHashMap<String, Long> announceSlotByEbHash = new ConcurrentHashMap<>();

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): the referenced transaction bodies of each
   * fetched EB, retained (NOT discarded) so the RB-adoption path can fold an EB's carried spends
   * into the producer's UTxO — without this the producer's live UTxO is incomplete on a Leios net
   * and forges double-spends (the {@code from-genesis-utxo-eb-gap} defect). Keyed both by EB hash
   * and by announce slot (the RB-adoption seam matches the RB to its EB by the announce slot). The
   * fold-at-adoption wiring in the follow-sink composition is coordinated with {@code
   * fix/leios-mempool-drain} (see the milestone plan, B3.4b). The captured lists are immutable; the
   * byte[] bodies are shared references (freshly decoded by the fetch layer, never mutated).
   */
  private final ConcurrentHashMap<String, List<byte[]>> ebTxsByHash = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<Long, List<byte[]>> ebTxsBySlot = new ConcurrentHashMap<>();

  /**
   * #193 (RCA #189): notified with each fetched EB's (announce slot, tx bodies) so an owner
   * persists them durably at observe-time, independent of RB-adoption fold timing. Volatile: set
   * once at wiring time, read by follow threads in {@link #sink}. Defaults to the no-op.
   */
  private volatile EbTxSlotObserver ebTxObserver = EbTxSlotObserver.NONE;

  /** Counters for the live log (visible in the devnet gate). */
  private final AtomicLong ebsForged = new AtomicLong();

  private final AtomicLong ebsReceived = new AtomicLong();

  private final AtomicLong votesCast = new AtomicLong();

  private final AtomicLong votesReceived = new AtomicLong();

  private final AtomicLong certsFinalized = new AtomicLong();

  /** This bean's own pool: its id and its derived BLS voting secret key. */
  private record LocalPool(byte[] poolId, BigInteger votingSecretKey) {}

  /**
   * One epoch's committee snapshot: the selected {@link LeiosCommittee}, the public key of each
   * member (indexed by voter_id, the order the cert verifier expects), this bean's own pools that
   * are on the committee, and one {@link LeiosVotingLoop} per local pool. Immutable — a {@link
   * #refreshCommittee} builds a whole new instance and swaps the {@code volatile} reference, so a
   * reader either sees the entire old or entire new committee, never a torn mix.
   */
  private record CommitteeState(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      List<LocalPool> localPools,
      List<LeiosVotingLoop> votingLoops) {}

  /**
   * One announced EB's voting context: the slot it was announced at, the derived election id, and
   * the aggregator collecting its votes (local + received). The aggregator + finalized certificate
   * are mutated only under {@link #vote}'s monitor; the certificate is also stashed lock-free for
   * the forge thread.
   */
  private static final class EbContext {
    final long announceSlot;
    final byte[] electionId;
    final byte[] ebHash;
    final LeiosCertificateAggregator aggregator;
    volatile LeiosCertificate certificate; // null until quorum

    EbContext(long announceSlot, byte[] electionId, byte[] ebHash, LeiosCertificateAggregator agg) {
      this.announceSlot = announceSlot;
      this.electionId = electionId;
      this.ebHash = ebHash;
      this.aggregator = agg;
    }

    /**
     * Offer a vote to the aggregator and, on quorum, finalize the certificate. Serialized so the
     * aggregator (not itself thread-safe) is driven by one thread at a time. Returns {@code true}
     * iff this offer is the one that <em>newly</em> finalized the quorum certificate.
     */
    synchronized boolean offer(LeiosVote vote) {
      boolean accepted = aggregator.offer(vote);
      if (accepted && certificate == null && aggregator.hasQuorum()) {
        Optional<LeiosCertificate> c = aggregator.certificate();
        if (c.isPresent()) {
          certificate = c.get();
          return true; // newly reached quorum
        }
      }
      return false;
    }
  }

  private LeiosProducerService(
      CommitteeState initialState,
      List<byte[]> localPoolIds,
      LeiosParams params,
      Mempool mempool,
      LeiosProducerStore store) {
    this.committeeState = initialState;
    this.localPoolIds = deepCopyIds(localPoolIds);
    this.params = params;
    this.store = store;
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
   * Build the live producer service from the devnet's active pool stake distribution and this
   * bean's own pools (by id + the BLS voting secret key derived from each id). Returns empty when
   * there is no stake or no local pool on the committee — Leios production then stays off (the node
   * still forges plain Dijkstra RBs).
   *
   * @param distribution the active per-pool stake (poolId → lovelace) — the whole devnet's pools
   * @param localPoolIds this bean's pool ids (cold-key Blake2b-224 hashes)
   * @param params the Linear Leios parameters in force
   * @param mempool the shared mempool the EB is forged from
   * @param store the shared producer store (announce/serve/diffuse)
   */
  public static Optional<LeiosProducerService> build(
      List<PoolStake> distribution,
      List<byte[]> localPoolIds,
      LeiosParams params,
      Mempool mempool,
      LeiosProducerStore store) {
    if (distribution.isEmpty() || localPoolIds.isEmpty()) {
      return Optional.empty();
    }
    Optional<CommitteeState> initial = buildCommitteeState(distribution, localPoolIds, params);
    if (initial.isEmpty()) {
      return Optional.empty();
    }
    LeiosProducerService svc =
        new LeiosProducerService(initial.get(), localPoolIds, params, mempool, store);
    logCommittee("Leios producer", initial.get(), params);
    return Optional.of(svc);
  }

  /**
   * Build one epoch's {@link CommitteeState} from a stake distribution and this bean's pool ids.
   * Factored out of {@link #build} so the same construction backs {@link #refreshCommittee}.
   * Returns empty for an empty distribution (no committee). The committee covers σ_c of stake; the
   * registry build ({@link LeiosStakeLoader}) is the same Fait-Accompli construction the cert
   * verifier expects, exercised here so a malformed key/stake is caught early rather than mid-vote.
   * Each pool's voting key is derived deterministically from its pool id (the prototype scheme), so
   * every bean computes every member's public key with no key exchange.
   */
  private static Optional<CommitteeState> buildCommitteeState(
      List<PoolStake> distribution, List<byte[]> localPoolIds, LeiosParams params) {
    if (distribution.isEmpty()) {
      return Optional.empty();
    }
    List<LeiosStakeLoader.PoolEntry> loaderEntries = new ArrayList<>(distribution.size());
    for (PoolStake p : distribution) {
      BigInteger sk = BlsVote.secretKeyFromSeed(p.poolId());
      loaderEntries.add(
          new LeiosStakeLoader.PoolEntry(p.poolId(), p.stake(), BlsVote.publicKey(sk)));
    }
    LeiosStakeLoader.load(loaderEntries, distribution.size()); // registry build (fail-fast)
    LeiosCommittee committee =
        LeiosCommittee.select(distribution, params.sigmaCNum(), params.sigmaCDen());
    // The committee's public keys, indexed by voter_id (the order EbCertifier/EbCertVerifier
    // expect).
    List<byte[]> committeeKeys = new ArrayList<>(committee.size());
    for (LeiosCommittee.Member m : committee.members()) {
      committeeKeys.add(BlsVote.publicKey(BlsVote.secretKeyFromSeed(m.poolId())));
    }
    // This bean's own pools that actually sit on the committee — only those can vote.
    List<LocalPool> locals = new ArrayList<>();
    for (byte[] poolId : localPoolIds) {
      if (committee.voterId(poolId).isPresent()) {
        locals.add(new LocalPool(poolId.clone(), BlsVote.secretKeyFromSeed(poolId)));
      }
    }
    // One vote-eligibility loop per local committee pool (dedup + window gating are per (loop,
    // EB)).
    List<LeiosVotingLoop> loops = new ArrayList<>(locals.size());
    for (int i = 0; i < locals.size(); i++) {
      loops.add(new LeiosVotingLoop(committee, params));
    }
    return Optional.of(
        new CommitteeState(
            committee, List.copyOf(committeeKeys), List.copyOf(locals), List.copyOf(loops)));
  }

  /**
   * Refresh the committee from a newly-observed stake distribution (the boot-epoch-0 freeze fix,
   * #116). Re-selects the committee + re-derives this bean's committee pools, and atomically swaps
   * the {@code volatile} committee state when the membership actually changed. Returns {@code true}
   * iff the committee was replaced — a no-op (returning {@code false}) when the distribution yields
   * the identical committee (so a per-epoch poll that re-observes the same stake does not churn).
   * Synchronized so concurrent refreshes serialize; in-flight {@link EbContext}s keep the committee
   * they were created under (an EB is voted under its announcing epoch's committee), and only EBs
   * seen after the swap use the new one.
   */
  public synchronized boolean refreshCommittee(List<PoolStake> distribution) {
    Optional<CommitteeState> next = buildCommitteeState(distribution, localPoolIds, params);
    if (next.isEmpty()) {
      return false; // no stake yet — keep the current committee
    }
    CommitteeState current = this.committeeState;
    if (current.committee().members().equals(next.get().committee().members())) {
      return false; // identical committee — nothing to swap
    }
    this.committeeState = next.get();
    logCommittee("Leios committee refreshed", next.get(), params);
    return true;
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
    }
    return demoStore;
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
      demoStore.setEbTxObserver(this.ebTxObserver);
    }
  }

  /** Current committee size (members covering σ_c of stake). Reflects the latest refresh. */
  public int committeeSize() {
    return committeeState.committee().size();
  }

  /** How many of this bean's own pools currently sit on the committee (and so can vote). */
  public int localCommitteeCount() {
    return committeeState.localPools().size();
  }

  /** Whether {@code poolId} is on the current committee. */
  public boolean committeeContains(byte[] poolId) {
    return committeeState.committee().voterId(poolId).isPresent();
  }

  /** One-line committee summary, shared by build + refresh logging. */
  private static void logCommittee(String label, CommitteeState state, LeiosParams params) {
    System.out.printf(
        "🌿 %s: committee size %d (σ_c=%d/%d, τ=%d/%d), %d local committee pool(s), S_EB-tx=%d B%n",
        label,
        state.committee().size(),
        params.sigmaCNum(),
        params.sigmaCDen(),
        params.tauNum(),
        params.tauDen(),
        state.localPools().size(),
        params.sizeEbTx());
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
    return Optional.ofNullable(ebTxsByHash.get(hex(ebHash)));
  }

  /** As {@link #ebTxsForEbHash} but keyed by the EB's announce slot (the RB-adoption seam). */
  public Optional<List<byte[]>> ebTxsForSlot(long slot) {
    return Optional.ofNullable(ebTxsBySlot.get(slot));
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
        announceSlotByEbHash.put(hex(announcement.ebHash()), announcement.slot());
      }

      @Override
      public void ebFetched(EndorserBlock eb, List<byte[]> referencedTxs) {
        Long slot = announceSlotByEbHash.get(hex(eb.id()));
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
        ebTxsByHash.put(hex(eb.id()), captured);
        ebTxsBySlot.put(slot, captured);
        // #193: persist this EB's tx bodies durably at observe-time, keyed by its announce slot, so
        // a
        // from-genesis restart replays its EB-carried certs (independent of RB-adoption fold
        // timing).
        ebTxObserver.onEbTxs(slot, captured);
        // T2.4: register the EB's voting context now; the actual vote is deferred to the producer's
        // next forge tick (our wall-clock pulse) once the 3·L_hdr equivocation window has opened —
        // see tryVotePending. This callback runs on a follow virtual thread with no slot clock, so
        // it must not judge the window itself.
        context(eb.id(), slot);
      }

      @Override
      public void voteReceived(LeiosVote vote) {
        votesReceived.incrementAndGet();
        EbContext ctx = byEbHash.get(hex(vote.ebHash()));
        if (ctx != null && ctx.offer(vote)) {
          // a peer's vote was the one that completed the quorum
          long n = certsFinalized.incrementAndGet();
          System.out.printf(
              "🌿 Leios quorum cert #%d ready for EB %s (peer vote completed quorum, announce slot"
                  + " %d)%n",
              n, shortHex(vote.ebHash()), ctx.announceSlot);
        }
        // A vote for an EB we have not yet seen announced is dropped — when we fetch that EB the
        // window-gated re-vote will populate the aggregator from our own + later received votes.
      }
    };
  }

  /**
   * On a forge tick for {@code slot}: forge an EB from the live mempool and publish it (announce +
   * serve), then register its voting context and immediately try to vote for it (if the
   * equivocation window has already elapsed — at forge time it generally has not, so the vote lands
   * on a later tick via {@link #tryVotePending}). Returns the forged EB, or empty when the mempool
   * is empty.
   */
  public Optional<EndorserBlock> onForgeTick(long slot) {
    // The producer tick is our wall-clock pulse: cast any deferred vote whose equivocation window
    // has now opened (ours and peers'), judged against this slot.
    tryVotePending(slot);

    Optional<EndorserBlock> forged = notifier.onForgeTick(slot);
    forged.ifPresent(
        eb -> {
          ebsForged.incrementAndGet();
          announceSlotByEbHash.put(hex(eb.id()), slot);
          context(eb.id(), slot); // register the aggregator now (a fresh EB cannot be voted yet)
          System.out.printf(
              "🌿 forged Leios EB %s at slot %d: %d tx ref(s), %d B%n",
              shortHex(eb.id()), slot, eb.referenceCount(), eb.totalTxBytes());
          // #116: when the demo wire is on (magic-164), mirror the forged EB into the demo store so
          // a prototype peer can pull it over DemoLeiosNotify(18)/DemoLeiosFetch(19).
          mirrorForgedEbToDemo(eb, slot);
          // Vote for our own EB the moment its window opens too (no-op now — slot <
          // announce+window).
          voteFor(eb.id(), slot, slot);
        });
    return forged;
  }

  /**
   * The {@code ForgeLoop} Leios-certificate source (T2.6): the encoded {@link LeiosCertificate} for
   * an EB whose quorum cert is ready AND still within its inclusion deadline at {@code forgeSlot},
   * else empty (⇒ a CBOR-null body segment). Picks the freshest deadline-eligible ready cert. Read
   * lock-free from the forge thread.
   */
  public Optional<byte[]> certForSlot(long forgeSlot) {
    EbContext best = null;
    for (EbContext ctx : byEbHash.values()) {
      if (ctx.certificate == null) {
        continue;
      }
      if (!params.withinCertDeadline(ctx.announceSlot, forgeSlot)) {
        continue; // past its inclusion window — a stale cert must not be embedded
      }
      if (best == null || ctx.announceSlot > best.announceSlot) {
        best = ctx; // freshest eligible cert
      }
    }
    if (best == null) {
      return Optional.empty();
    }
    return Optional.of(best.certificate.encode());
  }

  /**
   * Re-attempt voting for every tracked EB whose equivocation window has opened. {@code now} is the
   * producer's current wall-clock slot — the pulse that drives the deferred votes (a vote is gated
   * "not before {@code announceSlot + 3·L_hdr}", and is cast the first tick at/after that).
   * Iterates a snapshot of the announced set so a concurrent {@code announced} callback never
   * disturbs it.
   */
  private void tryVotePending(long now) {
    for (var e : List.copyOf(announceSlotByEbHash.entrySet())) {
      long announceSlot = e.getValue();
      if (now >= announceSlot + params.equivocationWindow()) {
        voteFor(HexFormat.of().parseHex(e.getKey()), announceSlot, now);
      }
    }
  }

  /**
   * Cast this bean's committee votes for {@code ebHash} (announced at {@code announceSlot}), judged
   * against the producer wall-clock slot {@code now}: at most once per (pool, EB), and only once
   * the {@code 3·L_hdr} equivocation window has opened ({@link LeiosVotingLoop#maybeVote} enforces
   * the gate). Each cast vote is fed to the local aggregator (counts toward quorum) and diffused
   * over the store (LeiosVotes). A no-op for a pool not on the committee, or before the window.
   */
  private void voteFor(byte[] ebHash, long announceSlot, long now) {
    EbContext ctx = context(ebHash, announceSlot);
    // Snapshot the committee state once: the local pools + their voting loops move together across
    // a refresh, so index i is always a consistent (pool, loop) pair within one snapshot.
    CommitteeState state = committeeState;
    List<LocalPool> localPools = state.localPools();
    List<LeiosVotingLoop> votingLoops = state.votingLoops();
    for (int i = 0; i < localPools.size(); i++) {
      LocalPool pool = localPools.get(i);
      LeiosVotingLoop loop = votingLoops.get(i);
      Optional<LeiosVote> v =
          loop.maybeVote(
              pool.poolId(), pool.votingSecretKey(), ctx.electionId, ebHash, announceSlot, now);
      v.ifPresent(
          vote -> {
            votesCast.incrementAndGet();
            boolean ready = ctx.offer(vote); // feed our own vote; finalizes the cert on quorum
            store.publishVote(vote); // diffuse it over LeiosVotes
            System.out.printf(
                "🌿 voted for Leios EB %s (slot %d, now %d)%n",
                shortHex(ebHash), announceSlot, now);
            if (ready) {
              long n = certsFinalized.incrementAndGet();
              System.out.printf(
                  "🌿 Leios quorum cert #%d ready for EB %s (our vote completed quorum, announce"
                      + " slot %d)%n",
                  n, shortHex(ebHash), announceSlot);
            }
          });
    }
  }

  /** The {@link EbContext} for {@code ebHash}, created (with its aggregator) at most once. */
  private EbContext context(byte[] ebHash, long announceSlot) {
    CommitteeState state = committeeState; // snapshot once — a concurrent refresh stays consistent
    return byEbHash.computeIfAbsent(
        hex(ebHash),
        k -> {
          byte[] electionId = electionId(announceSlot);
          LeiosCertificateAggregator agg =
              LeiosCertificateAggregator.forCommittee(
                  state.committee(),
                  state.committeeKeys(),
                  electionId,
                  ebHash,
                  params.tauNum(),
                  params.tauDen());
          return new EbContext(announceSlot, electionId, ebHash.clone(), agg);
        });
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
    LeiosRelayStore ds = this.demoStore;
    if (ds == null) {
      return;
    }
    DemoLeiosFetch.Block demoBlock = toDemoBlock(eb);
    DemoPoint point = new DemoPoint(slot, demoBlock.computeEbHash());
    ds.putEb(point, demoBlock);
    // The referenced bodies live in the CIP store (published by the notifier in reference order).
    store
        .block(eb.id())
        .ifPresent(
            held -> {
              if (!held.txs().isEmpty()) {
                ds.putTxs(point, held.txs());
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
   * Derive the 8-byte election id from the announcing slot: the slot as a big-endian unsigned
   * 64-bit value (right-aligned in the 8-byte buffer). Deterministic, so producer + every voter +
   * the aggregator + the verifier agree on the same id for an EB. (The vote signature binds
   * election_id ‖ eb_hash, so this consistency is what lets votes aggregate into one certificate.)
   */
  static byte[] electionId(long slot) {
    byte[] out = new byte[LeiosVote.ELECTION_ID_SIZE];
    for (int i = 0; i < 8; i++) {
      out[7 - i] = (byte) (slot >>> (8 * i));
    }
    return out;
  }

  /** Live one-line status for the devnet log. */
  public String status() {
    return String.format(
        "leios: EBs forged=%d received=%d | votes cast=%d received=%d | certs ready=%d",
        ebsForged.get(),
        ebsReceived.get(),
        votesCast.get(),
        votesReceived.get(),
        byEbHash.values().stream().filter(c -> c.certificate != null).count());
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static String shortHex(byte[] b) {
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
