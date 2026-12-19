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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver;
import com.zw3rk.bean.network.protocols.leios.LeiosEquivocationGuard;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.PhaseMarks;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * In-memory <b>store-and-forward</b> backing for bean as a Leios relay: it holds the EB bodies, EB
 * transaction bodies, and votes the node has acquired (e.g. while following), serves them by {@link
 * DemoPoint} to {@link DemoLeiosFetchServer}, and <b>fans out</b> notifications to each downstream
 * {@link DemoLeiosNotifyServer}. This is the bridge that turns a <em>follower</em> into a
 * <em>relay</em>: follow → store → serve.
 *
 * <p><b>THE PUBLICATION INVARIANT.</b> Every notification has ONE publication position, and every
 * consumer — each downstream subscriber AND the local delivery — processes notifications strictly
 * in that order. No store lock is acquired while a lifecycle lock is held, and no lifecycle lock is
 * acquired while the store monitor is held. The ONE lock a publisher may take under a lifecycle
 * lock is {@link #votePublication}, which exists to be safe there: it is a leaf, held only across
 * O(1) lock-free work, and it is what keeps a vote batch's seed entry and its log position one
 * atomic step against {@link #notificationSource()}.
 *
 * <p><b>AND NO PUBLISHER'S LOCK PAYS FOR ANOTHER PUBLISHER'S WORK.</b> Fixing a notification's
 * position is lock-free and O(1), so it can sit inside a caller's critical section; running the
 * DELIVERIES is neither, so it cannot. {@link #publishOwnVotes} is the entry point for a publisher
 * that holds a lock: it fixes the position (and delivers that one batch, which is the caller's own
 * and bounded by it) inside the lock, and leaves the rest of the drain to {@link #drainRemainder()}
 * outside it.
 *
 * <p>The order is <b>structural, not lock-enforced</b>: notifications form one append-only linked
 * log ({@link NotificationNode}), publication is a lock-free swap of the shared tail, and every
 * consumer walks that same chain from its own cursor. There is no second sequence for anyone to
 * disagree with, so the ordering cannot be lost by narrowing a lock — which is exactly how it was
 * lost before. See {@link #putVotes(List, OwnVoteDelivery)} for the three attempts this replaces.
 *
 * <p><b>Multi-peer pub/sub.</b> Each downstream peer calls {@link #notificationSource()} to get its
 * own subscription — seeded with a {@code BlockOffer} (and {@code BlockTxsOffer}) for every EB the
 * relay already holds, then walking the log from the position it subscribed at. A single shared
 * queue would be wrong (peers would <em>split</em> the offers); a per-subscriber cursor over one
 * shared log gives each peer the full stream, in one agreed order, with no per-peer copy. Fetch
 * ({@link #block}/{@link #txs}) is naturally multi-peer-safe (request/response over the shared
 * maps).
 *
 * <p>Transactions are kept in EB-reference order (index-aligned with {@link
 * DemoLeiosFetch.Block#references}), so a {@code TxBitmaps} request selects exactly the right
 * transactions (LSB-first within each chunk — the convention verified against the live relay).
 * Thread-safe: follower threads write while server threads read.
 *
 * <p><b>rc-2026w41 offer discipline.</b> A subscription taken with {@link
 * #notificationSource(WireGeneration)} at {@link WireGeneration#W41} holds its offers to {@link
 * LeiosOfferDiscipline}: an EB is offered on that connection only after its announcement ({@link
 * #putAnnouncement}) went out on it, each part at most once, sized by its reference list, and only
 * while {@link LeiosOfferDiscipline#mayOffer} holds against {@link #setOfferLead}. A W41
 * subscription is seeded with votes only. A {@link WireGeneration#W36} subscription, what {@link
 * #notificationSource()} hands out, is exactly what it always was: it never sees an announcement.
 */
public final class LeiosRelayStore implements LeiosServable {

  public LeiosRelayStore() {
    this(System::currentTimeMillis);
  }

  /** Test seam: the clock that ages {@link #VOTE_SEED_MAX_AGE_MILLIS}. */
  LeiosRelayStore(LongSupplier clock) {
    this(clock, MAX_RETAINED_EB_BYTES);
  }

  /**
   * Test seam: as above, with the retention byte budget (L-EBMEM). A test can drive the eviction
   * path for real over a small budget instead of allocating {@link #MAX_RETAINED_EB_BYTES} of heap
   * in a worker; production always gets that constant.
   */
  LeiosRelayStore(LongSupplier clock, long maxRetainedBytes) {
    this(clock, maxRetainedBytes, MAX_SUBSCRIBER_LAG);
  }

  /** Test seam: as above, with the per-subscriber backlog bound ({@link #MAX_SUBSCRIBER_LAG}). */
  LeiosRelayStore(LongSupplier clock, long maxRetainedBytes, long maxSubscriberLag) {
    this(clock, maxRetainedBytes, maxSubscriberLag, LeiosFetchAdmission.fromSystemProperties());
  }

  /** Test seam: the default bounds with an explicit fetch admission (BF-5). */
  LeiosRelayStore(LeiosFetchAdmission fetchAdmission) {
    this(System::currentTimeMillis, MAX_RETAINED_EB_BYTES, MAX_SUBSCRIBER_LAG, fetchAdmission);
  }

  private LeiosRelayStore(
      LongSupplier clock,
      long maxRetainedBytes,
      long maxSubscriberLag,
      LeiosFetchAdmission fetchAdmission) {
    this.clock = clock;
    this.maxRetainedBytes = maxRetainedBytes;
    this.maxSubscriberLag = maxSubscriberLag;
    this.fetchAdmission = java.util.Objects.requireNonNull(fetchAdmission, "fetchAdmission");
  }

  /**
   * BF-5: the admission every LeiosFetch request into this store passes — the per-datum copy cap
   * with its hedge gate, and the node-wide outstanding-byte budget. The same instance for the
   * store's life, so the bounds hold across every fetch path that deposits here (standing link,
   * ladder, links, sweep, prefetch).
   */
  public LeiosFetchAdmission fetchAdmission() {
    return fetchAdmission;
  }

  private final LeiosFetchAdmission fetchAdmission;

  /** The reply-shape registry for peers of this store. The same instance for the store's life. */
  LeiosFetchReplyShapes replyShapes() {
    return replyShapes;
  }

  /**
   * The most unconsumed log WEIGHT one subscription may hold before it is dropped. A notification
   * weighs 1, a vote batch one per vote, so a peer feeding 65536-vote batches reaches the bound in
   * a few messages rather than after thousands. An idle or slow subscriber otherwise keeps every
   * later node reachable from its cursor until it disconnects.
   */
  static final long MAX_SUBSCRIBER_LAG = 262_144L;

  private final long maxSubscriberLag;

  /**
   * W42 {@code MsgLeiosBlockTxs} reply shapes for remote hosts this store follows and serves. The
   * follower writes it; a {@link DemoLeiosFetchServer} built on this store reads it. The map lives
   * as long as the store, which is the node's Leios relay, and is keyed by remote host so a
   * reconnect does not add an entry.
   */
  private final LeiosFetchReplyShapes replyShapes = new LeiosFetchReplyShapes();

  /** Total weight appended so far; a subscription's lag is this minus what it has taken. */
  private final java.util.concurrent.atomic.AtomicLong appendedWeight =
      new java.util.concurrent.atomic.AtomicLong();

  /** Live subscriptions, weakly held so one that is never closed still leaks nothing. */
  private final java.util.concurrent.ConcurrentLinkedQueue<SubRef> subscriptions =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  /**
   * Weak handle on a {@link Subscription} that also carries its release flag (AD112): when the
   * referent was collected without ever being released, the prune can still count the release, so
   * {@code subs-open} does not drift upward.
   */
  private static final class SubRef extends java.lang.ref.WeakReference<Subscription> {
    private final AtomicBoolean released;

    SubRef(Subscription sub, AtomicBoolean released) {
      super(sub);
      this.released = released;
    }
  }

  private static final System.Logger LOG = System.getLogger(LeiosRelayStore.class.getName());

  private final Map<DemoPoint, DemoLeiosFetch.Block> ebs = new ConcurrentHashMap<>();

  // W43-OPS-2: offer decisions on W41/W42 subscriptions, summed over every connection. An offer
  // is one (connection, EB point, part) decision; a lead hold is final for that offer (it is not
  // retried), so held + sent counts each decision once.
  private final java.util.concurrent.atomic.AtomicLong offersSent =
      new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.atomic.AtomicLong offersHeldByLead =
      new java.util.concurrent.atomic.AtomicLong();

  /** Offers sent to peers (body and closure offers) since this store was created. */
  public long offersSent() {
    return offersSent.get();
  }

  /**
   * Offers withheld because the block's slot was less than the minimum offer lead above the
   * immutable tip ({@link LeiosOfferDiscipline#mayOffer}), since this store was created.
   */
  public long offersHeldByLead() {
    return offersHeldByLead.get();
  }

  /**
   * Reserved for authenticated, issuer-scoped evidence. Neither remote bodies nor unverified
   * announcements may populate this guard; content hashes alone do not prove equivocation.
   */
  private final LeiosEquivocationGuard equivocationGuard = new LeiosEquivocationGuard();

  /** EBs and announcements refused from diffusion as equivocating, since this store was created. */
  private final java.util.concurrent.atomic.AtomicLong equivocationRefusals =
      new java.util.concurrent.atomic.AtomicLong();

  /** EBs and announcements refused from diffusion as equivocating, since this store was created. */
  public long equivocationRefusals() {
    return equivocationRefusals.get();
  }

  /** Test seam: how many slots the equivocation screen currently tracks (never above its cap). */
  int equivocationTrackedSlotsForTest() {
    return equivocationGuard.retainedSlotCount();
  }

  /**
   * W49: votes withheld from a connection because their announcement did not go out on it
   * (upstream's receiver disconnects on such a vote, {@code ExnLeiosVoteWithoutAnnouncement}).
   */
  public long votesWithheldUnannounced() {
    return votesWithheldUnannounced.get();
  }

  /**
   * W49: votes withheld from a connection because a vote of the same seat in the same slot went
   * out on it already (upstream: {@code ExnLeiosRepeatedVote}).
   */
  public long votesWithheldRepeated() {
    return votesWithheldRepeated.get();
  }

  private final AtomicLong votesWithheldUnannounced = new AtomicLong();
  private final AtomicLong votesWithheldRepeated = new AtomicLong();

  /** The newest slot of any EB body ever stored here (monotonic); see {@link #bodyMayArriveSoon}. */
  private volatile long newestEbSlot = Long.MIN_VALUE;
  private final Map<DemoPoint, List<byte[]>> ebTxs = new ConcurrentHashMap<>();

  /**
   * An (EB, closure) pair {@link #referencesMatch} already verified (see {@link #txsFor}): the fold
   * asks for the same point's closure repeatedly, and re-hashing every body per call is the cost.
   * Identity-compared: both maps replace (never mutate) their values, so a stored pair is current
   * exactly while the maps hold those same instances.
   */
  private record VerifiedClosure(DemoLeiosFetch.Block eb, List<byte[]> txs) {}

  /** Points whose held closure verified against their held EB body (see {@link #txsFor}). */
  private final Map<DemoPoint, VerifiedClosure> verifiedClosures = new ConcurrentHashMap<>();

  /**
   * The two per-EB sizes an offer states, computed once when the body is deposited (see {@link
   * #putEb}): the body's reference closure byte sum (W36 seed offers) and its encoded reference
   * size (W41 offers, {@link LeiosOfferDiscipline#offeredSize}).
   */
  private record EbSizes(long totalTxBytes, long offeredSize) {}

  /**
   * Both sizes of one EB in a single reference-list pass: the closure byte sum ({@code
   * Block.totalTxBytes}) and the offered reference-list size ({@code announcedEbSize}). The same
   * sums, in the same order, as the two separate scans this replaces.
   */
  private static EbSizes sizesOf(DemoLeiosFetch.Block eb) {
    long closure = 0;
    long size = DemoLeiosFetch.cborIntBytesSize(eb.references().size());
    for (DemoLeiosFetch.TxRef ref : eb.references()) {
      size += 34 + DemoLeiosFetch.cborIntBytesSize(ref.txSize());
      closure += ref.txSize();
    }
    return new EbSizes(closure, size);
  }

  /** Per-point offer sizes, populated by {@link #putEb} alongside {@link #ebOrder}. */
  private final Map<DemoPoint, EbSizes> ebSizes = new ConcurrentHashMap<>();

  /**
   * EB points in arrival order — seeds a new subscriber with offers for everything held. R3-S3-013:
   * a {@link java.util.LinkedHashSet} (insertion-ordered, duplicate-free) instead of a {@link
   * java.util.concurrent.CopyOnWriteArrayList}, so the working set copies no array on any arrival;
   * every access stays under the instance monitor.
   */
  private final java.util.LinkedHashSet<DemoPoint> ebOrder = new java.util.LinkedHashSet<>();

  /**
   * L-11: the demo EB store is upstream-driven and grew without bound (one entry per announced EB
   * for the life of the process). Retain the most recent MAX_RETAINED_EBS in insertion order and
   * evict the oldest beyond it — generously above the vote-window + closure-fetch working set, so a
   * still-needed EB is never dropped, while a long-running relay's footprint stays bounded. Called
   * under the instance monitor (putEb).
   */
  private static final int MAX_RETAINED_EBS = 8192;

  /**
   * L-EBMEM (adversarial review 2026-09-21) — the <b>byte</b> half of the retention bound.
   *
   * <p>A count bound is not a memory bound when the counted thing is unbounded in size. Every
   * retained point holds an EB body plus its whole transaction closure, and both are sized by the
   * <em>peer</em> that offers them: up to 1 MB per EB on magic-164 and 12 MB under devnet
   * parameters. {@value #MAX_RETAINED_EBS} of those is on the order of 8 GB of heap, driven
   * entirely by upstream offers, on nodes that run at {@code -Xmx3g}.
   *
   * <p>128 MiB is the budget the producer-side map already carries for exactly this reason ({@code
   * LeiosProducerService.EB_RETENTION_BYTES}, BEAN-AR-20260818-17), and the two bounds are the same
   * shape so there is one rule to reason about. It holds ~128 worst-case magic-164 EBs — far above
   * both the {@value #SEED_OFFER_EBS}-offer subscribe seed and the announce→certify window the
   * closure fetch has to resolve — so on an honest net the count bound stays the binding one.
   * Exceeding it evicts oldest-first, which degrades exactly like never having been offered the EB.
   */
  static final long MAX_RETAINED_EB_BYTES = 128L << 20;

  /**
   * How many of the retained EBs a FRESH subscription is offered, newest last.
   *
   * <p>{@link DemoLeiosNotifyServer} sends one notification per {@code RequestNext}, so every
   * seeded offer costs the subscriber a wire round trip before it reaches the live log where votes
   * are published. Seeding all {@link #MAX_RETAINED_EBS} therefore put thousands of round trips in
   * front of a peer's first vote -- and a vote is only useful inside its 4-slot window, so a peer
   * that reconnected could not vote on anything current. It is also pointless work: past {@code
   * 3.L_hdr + L_vote + L_diff} slots from its announcement an EB can no longer be certified, so an
   * older offer cannot lead to participation. Everything retained stays FETCHABLE via {@link
   * #block}/{@link #txs}; this bounds only what we volunteer on subscribe.
   */
  private static final int SEED_OFFER_EBS = 32;

  /**
   * How long a published vote batch stays eligible to SEED a newly opened subscription.
   *
   * <p>A vote is only useful while its EB can still be certified, so replaying an old batch costs
   * bandwidth and buys nothing. Sized against the vote window ({@code L_hdr + L_vote} slots at 1
   * s/slot, with headroom for a reconnect landing mid-window) rather than picked round.
   */
  public static final long VOTE_SEED_MAX_AGE_MILLIS = 8_000L;

  /** Hard cap on seeded batches, so a burst cannot make one subscribe unboundedly expensive. */
  private static final int SEED_VOTE_BATCHES = 16;

  /**
   * Replay on a backhaul (re)connect ({@code -Dcardano.bean.leios.relay.replayOnReconnect}, default
   * on): what this node ORIGINATED and the link may have lost is offered again on the new session.
   * The bounds are the receivers', not round numbers:
   *
   * <ul>
   *   <li>An announcement is replayed while it is younger than {@link
   *       #OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS}, measured from the local time {@link
   *       #putOwnAnnouncement} recorded it (an own block is announced at its forge, inside its own
   *       slot, so this approximates the slot onset), and checked again when it is sent. This is the USEFUL horizon (the vote
   *       window plus the certifying-RB gap), NOT Haskell's receive bound: {@code
   *       maxAnnouncementAgeRecv} (600 s) is the line past which a receiver raises ErrTooOld and
   *       drops the whole connection, and senders upstream stop at {@code
   *       maxAnnouncementAgeSend} (300 s). The horizon is clamped to {@link
   *       #MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS}, 300 s less a margin.
   *   <li>An own vote batch is replayed for {@link #OWN_VOTE_REPLAY_MAX_AGE_MILLIS}. Receivers apply
   *       no time gate to a vote (ouroboros-consensus-leios {@code LeiosVoteState.addVote} returns
   *       only NoCommittee / VoteInvalid / AlreadyKnown / Added), so a late vote still counts toward
   *       the certificate until the EB can no longer be certified. The vote window itself is
   *       onset+3..onset+7 s; 30 s is that window plus the reconnect backoff, with headroom, not a
   *       protocol constant.
   * </ul>
   */
  public static final long OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS = 120_000L;

  /** Hard ceiling for the horizon: {@code maxAnnouncementAgeSend} (300 s) less a 60 s margin. */
  public static final long MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS = 240_000L;

  /** See {@link #OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS}. */
  public static final long OWN_VOTE_REPLAY_MAX_AGE_MILLIS = 30_000L;

  /** Most announcements one reconnect replays; each costs up to three wire round trips. */
  static final int MAX_REPLAY_ANNOUNCEMENTS = 16;

  /**
   * W49: merge deferred vote batches into one message, own votes first (see {@code
   * Subscription.pollDeferredVote}). On by default; {@code -Dbean.leios.notify.mergeVotes=false}
   * restores one batch per message.
   */
  static final boolean MERGE_VOTE_BATCHES =
      Boolean.parseBoolean(System.getProperty("bean.leios.notify.mergeVotes", "true"));

  /** Most announcement-header bytes one reconnect replays. */
  static final int MAX_REPLAY_ANNOUNCEMENT_BYTES = 64 * 1024;

  /**
   * Most OWN vote batches kept for replay (their own deque, so a peer's single-vote batches, which
   * arrive by the dozen inside a vote window, cannot evict them), and most votes one reconnect
   * replays.
   */
  static final int MAX_REPLAY_VOTE_BATCHES = 32;

  static final int MAX_REPLAY_VOTES = 2048;

  /** Milliseconds, injectable so the ageing above is testable without sleeping. */
  private final LongSupplier clock;

  /**
   * Recently published vote batches, newest last, for seeding a subscription that opened after the
   * cast. WHY THIS EXISTS: the notification log is a linked list and a new {@link Subscription}
   * starts at the CURRENT tail, so it sees only what is published afterwards. EB offers were
   * already seeded; votes were not. Measured on magic-164 on 2026-09-15, the sole vote-egress
   * consumer reconnected with a p50 session lifetime of 280 ms and 73% of its sessions served zero
   * votes, so most batches were skipped permanently and earned no on-chain credit.
   *
   * <p>Guarded by {@link #votePublication}, NOT by the store monitor.
   */
  private final ArrayDeque<SeededVotes> recentVotes = new ArrayDeque<>();

  /** Own batches only, for the backhaul replay; guarded by {@link #votePublication}. */
  private final ArrayDeque<SeededVotes> ownVotes = new ArrayDeque<>();

  /** A published batch with the time it was published, for {@link #VOTE_SEED_MAX_AGE_MILLIS}. */
  private record SeededVotes(
      long publishedAtMillis, DemoLeiosNotify.Votes notification, boolean own) {}

  /**
   * The monitor that makes a vote batch's SEED ENTRY and its LOG POSITION one atomic step against
   * {@link #notificationSource()} — so a batch is either in a new subscription's seed or after its
   * cursor, never both (a duplicate) and never neither (the loss this seed exists to stop). It is
   * the vote-side twin of the invariant {@link #putEb} states for the EB offers.
   *
   * <p><b>Why a dedicated monitor and not the store monitor.</b> {@link #publishOwnVotes} is called
   * by the vote caster from inside its committee-lifecycle READ lock, so whatever it acquires
   * becomes an edge {committee lifecycle} → {that lock}. The store monitor cannot be that edge: it
   * was historically held across {@link #putTxs}'s {@link EbTxSlotObserver} callback, which in the
   * live wiring durably persists an EB's whole tx closure to disk (it no longer is — see {@code
   * depositTxs} — but the store monitor still guards the O(n) retention eviction, so it stays the
   * wrong edge). Putting the caster behind it would park a lifecycle reader on a long hold, and a
   * FAIR writer — the epoch committee refresh — cannot preempt an existing reader. It would also
   * contradict this class's standing rule that no store lock is taken under a lifecycle lock, which
   * the three failed shapes in {@link #putVotes(List, OwnVoteDelivery)} were the cost of learning.
   *
   * <p><b>It is a LEAF and must stay one.</b> Everything run under it is O(1) and lock-free: the
   * clock read, the deque append and trim, and the log's tail swap. It calls no observer, runs no
   * delivery, and acquires nothing — so it can never be the waiting end of a cycle, whichever lock
   * a publisher already holds. {@link #notificationSource()} nests it INSIDE the store monitor
   * (store → votePublication); nothing anywhere nests the two the other way.
   */
  private final Object votePublication = new Object();

  /**
   * Publish one vote batch: fix its position in the notification log and make it eligible to seed a
   * subscription, as ONE step against {@link #notificationSource()}.
   *
   * <p>Returns the log node, which {@link #publishOwnVotes} needs to tell whether the batch is the
   * immediate successor of the delivery cursor. Runs NO delivery — the caller drains outside this
   * monitor, because a delivery re-enters the producer and takes its lifecycle lock.
   */
  private NotificationNode publishVotes(
      DemoLeiosNotify.Votes votes, Runnable delivery, boolean own) {
    synchronized (votePublication) {
      // The append and the seed entry, in one critical section. Their ORDER within it is
      // irrelevant — a subscriber takes both snapshots under this same monitor, so it can observe
      // neither half separately — which is exactly the property the two split critical sections
      // this replaces did not have.
      NotificationNode node =
          own ? appendNode(NotificationNode.ownVotes(votes, delivery)) : append(votes, delivery);
      SeededVotes seeded = new SeededVotes(clock.getAsLong(), votes, own);
      recentVotes.addLast(seeded);
      while (recentVotes.size() > SEED_VOTE_BATCHES) {
        recentVotes.removeFirst();
      }
      if (own) {
        ownVotes.addLast(seeded);
        while (ownVotes.size() > MAX_REPLAY_VOTE_BATCHES) {
          ownVotes.removeFirst();
        }
      }
      return node;
    }
  }

  /**
   * The retention byte budget (L-EBMEM); {@link #MAX_RETAINED_EB_BYTES} in production, a small
   * value through the test seam.
   */
  private final long maxRetainedBytes;

  /**
   * Arrival order of every point this store retains ANYTHING for — an EB body, a closure, or both.
   * Distinct from {@link #ebOrder}, which is the subscribe seed's list of points whose <b>body</b>
   * we hold: a closure can legitimately arrive for a point whose body we never stored, and those
   * bytes must be evictable too. Guarded by the instance monitor, like the two maps it orders.
   */
  private final java.util.LinkedHashSet<DemoPoint> retentionOrder = new java.util.LinkedHashSet<>();

  /** Per-point retained weight, and its running total. Guarded by the instance monitor. */
  private final Map<DemoPoint, Long> retainedBytes = new java.util.HashMap<>();

  private long totalRetainedBytes;

  /**
   * The bytes one EB body costs us: its verbatim CBOR plus a flat allowance per transaction
   * reference (a 32-byte hash, its size, and the record + list slot holding them). An estimate, but
   * a conservative one, and the closure below is the dominant term in any case.
   */
  private static long weightOfEb(DemoLeiosFetch.Block eb) {
    return (long) eb.ebBytes().length + 64L * eb.references().size();
  }

  private static long weightOfTxs(List<byte[]> txs) {
    long sum = 0;
    for (byte[] tx : txs) {
      sum += tx.length;
    }
    return sum;
  }

  /** Add {@code delta} bytes to {@code point}'s retained weight. Caller holds the monitor. */
  private void chargeRetention(DemoPoint point, long delta) {
    retentionOrder.add(point); // no-op when already ordered — an arrival never refreshes recency
    long updated = retainedBytes.getOrDefault(point, 0L) + delta;
    retainedBytes.put(point, updated);
    totalRetainedBytes += delta;
  }

  /**
   * Evict oldest-first until BOTH bounds hold: at most {@link #MAX_RETAINED_EBS} retained points
   * and at most {@link #maxRetainedBytes} retained bytes (L-EBMEM).
   *
   * <p>The newest entry is never evicted, so a single closure larger than the whole budget is
   * retained alone rather than dropped on arrival — the budget can never turn into "retain
   * nothing". Caller holds the instance monitor.
   */
  private void evictOldestBeyondRetention() {
    java.util.Iterator<DemoPoint> oldest = retentionOrder.iterator();
    while (retentionOrder.size() > 1
        && (retentionOrder.size() > MAX_RETAINED_EBS || totalRetainedBytes > maxRetainedBytes)
        && oldest.hasNext()) {
      DemoPoint evicted = oldest.next();
      oldest.remove();
      Long weight = retainedBytes.remove(evicted);
      if (weight != null) {
        totalRetainedBytes -= weight;
      }
      ebOrder.remove(evicted);
      ebs.remove(evicted);
      ebTxs.remove(evicted);
      haveTxs.remove(evicted);
      verifiedClosures.remove(evicted);
      ebSizes.remove(evicted);
    }
  }

  /** Test seam: the bytes currently charged against the retention budget. */
  synchronized long retainedBytesForTest() {
    return totalRetainedBytes;
  }

  /** Test seam: the retention byte budget this store was armed with. */
  long retainedByteBudgetForTest() {
    return maxRetainedBytes;
  }

  private final java.util.Set<DemoPoint> haveTxs = ConcurrentHashMap.newKeySet();

  /**
   * Hash-verified zero-reference EB points this node has settled as done-with-nothing (ZD48).
   * Upstream never acquires such a body (a W36 {@code sqlInsertEbBody} throws on an empty one, w45
   * {@code decodeLeiosEb} rejects it), so it must not be held, offered, voted or folded here; this
   * set only stops the closure ladder from re-arming for it. Bounded oldest-first.
   */
  private final java.util.Set<DemoPoint> settledEmpty =
      java.util.Collections.newSetFromMap(
          java.util.Collections.synchronizedMap(
              new java.util.LinkedHashMap<DemoPoint, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<DemoPoint, Boolean> eldest) {
                  return size() > MAX_RETAINED_EBS;
                }
              }));

  /** Record {@code point} as an empty EB that is settled without being stored (ZD48). */
  public void settleEmptyEb(DemoPoint point) {
    settledEmpty.add(point);
  }

  /** Whether {@code point} was settled as an empty EB: nothing to acquire, and never held. */
  public boolean isSettledEmpty(DemoPoint point) {
    return settledEmpty.contains(point);
  }

  /**
   * One link in the append-only notification log. {@code next} is completed exactly once, by the
   * thread that appended the successor, so a consumer can either take the successor immediately
   * ({@link CompletableFuture#getNow}) or BLOCK on it ({@link CompletableFuture#get}, interruptibly
   * — a parked notify responder must still be interruptible on peer disconnect, task #26).
   *
   * <p>{@code delivery} is the notification's LOCAL handling, run by the single elected drainer in
   * log order and never under any store lock. {@code null} for notifications with no local consumer
   * (the EB offers): the drainer walks past them.
   */
  private static final class NotificationNode {
    private final DemoLeiosNotify notification;
    private final Runnable delivery;
    private final CompletableFuture<NotificationNode> next = new CompletableFuture<>();

    /**
     * Backlog weight: 1, or one per vote in a vote batch. A delivery-only node (no notification: a
     * peer batch with nothing to relay, see {@link #putVotes(List, OwnVoteDelivery)}) weighs the
     * batch its delivery retains, so a stalled subscriber pinning a storm of them is still dropped
     * at {@link #maxSubscriberLag}.
     */
    private final long weight;

    /** For an announcement, the point it announces; {@code null} for every other notification. */
    private final DemoPoint announced;

    /** When the node was appended, for the default-off {@link #EB_LAG_TRACE} measurement. */
    private final long appendedNanos = EB_LAG_TRACE ? System.nanoTime() : 0L;

    /**
     * A vote batch this node cast itself ({@link #publishOwnVotes}); a W49 subscription sends it
     * ahead of forwarded votes (see {@link Subscription#pollDeferredVote}).
     */
    private final boolean own;

    private NotificationNode(DemoLeiosNotify notification, Runnable delivery) {
      this(notification, delivery, null);
    }

    private NotificationNode(DemoLeiosNotify notification, Runnable delivery, DemoPoint announced) {
      this(
          notification,
          delivery,
          announced,
          notification instanceof DemoLeiosNotify.Votes v ? Math.max(1, v.votes().size()) : 1);
    }

    private NotificationNode(
        DemoLeiosNotify notification, Runnable delivery, DemoPoint announced, long weight) {
      this(notification, delivery, announced, weight, false);
    }

    private NotificationNode(
        DemoLeiosNotify notification,
        Runnable delivery,
        DemoPoint announced,
        long weight,
        boolean own) {
      this.notification = notification;
      this.delivery = delivery;
      this.announced = announced;
      this.weight = weight;
      this.own = own;
    }

    /** A vote batch this node cast itself; weighs one per vote, like any vote batch. */
    static NotificationNode ownVotes(DemoLeiosNotify.Votes votes, Runnable delivery) {
      return new NotificationNode(votes, delivery, null, Math.max(1, votes.votes().size()), true);
    }

    /** A node the local observer delivers and no subscriber is served; weighs {@code votes}. */
    static NotificationNode deliveryOnly(Runnable delivery, int votes) {
      return new NotificationNode(null, delivery, null, Math.max(1, votes));
    }
  }

  /**
   * The log's tail. A publication is {@code getAndSet} (which fixes the notification's position
   * atomically, for everyone) followed by completing the predecessor's {@code next} (which links
   * it). Lock-free and wait-free for the swap; the whole point is that a publisher never waits for
   * anything, in particular never for a consumer.
   *
   * <p>Seeded with a sentinel so a subscriber's cursor and the drainer's cursor are always a real
   * node whose {@code next} can be awaited. Nothing references a node from behind, so the log is
   * garbage-collected up to the slowest live cursor.
   */
  private final AtomicReference<NotificationNode> logTail =
      new AtomicReference<>(new NotificationNode(null, null));

  /**
   * The single local-delivery cursor: the last node whose {@code delivery} has been run. Written
   * only by the elected drainer, and the {@link #observerWip} handover publishes it (the losing
   * drainer's decrement-to-zero happens-before the next winner's increment-from-zero). Declared
   * volatile anyway — the cost is nil and the reasoning above is not something a later reader
   * should have to reconstruct.
   */
  private volatile NotificationNode deliveryCursor = logTail.get();

  /**
   * Work-in-progress counter electing AT MOST ONE local drainer. A publisher increments it after
   * appending; the thread that takes it 0→1 owns the drain until it is back to 0, and every other
   * publisher returns immediately rather than waiting. That is what keeps a delivery callback —
   * which may block on the producer's committee-lifecycle lock — off the critical path of every
   * other publisher, without a dedicated thread and without a delivery lock.
   */
  private final AtomicLong observerWip = new AtomicLong();

  /**
   * #193 (RCA #189): invoked with each stored EB's (announce slot, EB hash, tx bodies) so an owner
   * can persist them durably at observe-time — independent of RB-adoption fold timing (the demo EB
   * layer is fetched on a dedicated connection, so an EB can arrive after its RB was already
   * adopted RB-only). Volatile: set once at wiring time, read by follower threads that call {@link
   * #putTxs}. Defaults to the no-op.
   */
  private volatile EbTxSlotObserver ebTxObserver = EbTxSlotObserver.NONE;

  /**
   * Attach the durable EB-tx observer (#193). Called once at wiring time before the follow starts;
   * every subsequent {@link #putTxs} notifies it with the EB's announce slot + its tx bodies.
   */
  public void setEbTxObserver(EbTxSlotObserver observer) {
    this.ebTxObserver = observer == null ? EbTxSlotObserver.NONE : observer;
  }

  /**
   * Store an EB body and offer it to downstream peers — <b>once per point</b>.
   *
   * <p>The dedup used to guard only {@code ebOrder}, so a second {@code putEb} of a point already
   * held still appended a second {@code BlockOffer}. Most callers pre-check ({@code
   * LeiosEbFollower.fetchClosureOutcome}), but the standing link's {@code BlockOffer} branch does
   * not, and since the in-window ladder RACES several sources for the same point the losers
   * routinely arrive with a body the winner already deposited. Every redundant append is a
   * notification every downstream subscriber pays a round trip for, in front of the votes that are
   * only useful inside a four-slot window. An offer carries no information the first one did not,
   * so it is appended exactly when the body is new.
   */
  public void putEb(DemoPoint point, DemoLeiosFetch.Block eb) {
    putEb(point, eb, PhaseMarks.NONE);
  }

  /**
   * As {@link #putEb(DemoPoint, DemoLeiosFetch.Block)}, reporting its steps to {@code marks}. A
   * distinct body for the same slot is stored independently: body admission cannot establish
   * issuer equivocation. Authentication belongs to the header/announcement path.
   */
  public void putEb(DemoPoint point, DemoLeiosFetch.Block eb, PhaseMarks marks) {
    synchronized (this) {
      marks.mark("demoEbMonitor");
      // Bodies are content-addressed data, not authenticated issuer evidence. A peer may
      // supply any hash for a slot; it must not suppress a genuine EB for that same slot.
      if (ebs.put(point, eb) != null) {
        return; // already held — re-offering it tells no subscriber anything new
      }
      ebOrder.add(point);
      if (point.slot() > newestEbSlot) {
        newestEbSlot = point.slot();
      }
      EbSizes sizes = sizesOf(eb);
      ebSizes.put(point, sizes);
      verifiedClosures.remove(point);
      chargeRetention(point, weightOfEb(eb));
      evictOldestBeyondRetention();
      // Under the monitor, so the seed a new subscriber takes and the log position it starts from
      // are one snapshot: an EB is either in the seed or after the cursor, never both and never
      // neither. The APPEND itself needs no lock; it is here only for that snapshot.
      append(new DemoLeiosNotify.BlockOffer(point, sizes.totalTxBytes()), null);
      marks.mark("demoEbInsert");
    }
    driveDelivery();
    marks.mark("demoEbDrive");
  }

  /**
   * Store an EB's transaction bodies in reference order (index 0 = {@code references().get(0)}),
   * and offer them ({@code BlockTxsOffer}) to downstream peers.
   */
  public void putTxs(DemoPoint point, List<byte[]> txsInReferenceOrder) {
    putTxs(point, txsInReferenceOrder, PhaseMarks.NONE);
  }

  /** As {@link #putTxs(DemoPoint, List)}, reporting its steps to {@code marks}. */
  public void putTxs(DemoPoint point, List<byte[]> txsInReferenceOrder, PhaseMarks marks) {
    putTxs(point, txsInReferenceOrder, marks, INLINE);
  }

  /**
   * As {@link #putTxs(DemoPoint, List, PhaseMarks)}, handing the durable {@link EbTxSlotObserver}
   * call to {@code observerRunner} instead of running it on the calling thread. The forge's mirror
   * of its own EB uses this so the forged block never waits for a disk write; {@code
   * observerRunner} should preserve submission order.
   */
  public void putTxs(
      DemoPoint point,
      List<byte[]> txsInReferenceOrder,
      PhaseMarks marks,
      java.util.concurrent.Executor observerRunner) {
    List<byte[]> copy = new ArrayList<>(txsInReferenceOrder.size());
    // Weight the stored list while cloning it: the sum of the stored lengths, exactly what
    // weightOfTxs would rescan for below — without the second pass.
    long storedWeight = 0;
    for (byte[] t : txsInReferenceOrder) {
      byte[] c = t.clone();
      storedWeight += c.length;
      copy.add(c);
    }
    marks.mark("demoTxsClone");
    depositTxs(point, Collections.unmodifiableList(copy), storedWeight, marks, observerRunner);
  }

  /**
   * {@link #putTxs} without the per-body clone: the caller hands over a {@code byte[][]} it freshly
   * filled (no other owner retains the bodies), so wrapping it is sufficient. The list wrapper
   * copies only the references, not the bodies.
   */
  void putTxsOwned(DemoPoint point, byte[][] txsInReferenceOrder) {
    long storedWeight = 0;
    for (byte[] t : txsInReferenceOrder) {
      storedWeight += t.length;
    }
    depositTxs(point, List.of(txsInReferenceOrder), storedWeight, PhaseMarks.NONE, INLINE);
  }

  /** Run the observer on the depositing thread (the default). */
  private static final java.util.concurrent.Executor INLINE = Runnable::run;

  /** Told when an EB's closure is first held: its point and its bytes (null: nobody). */
  private volatile java.util.function.ObjLongConsumer<DemoPoint> closureFirstHeld;

  /**
   * Be told, outside the store's monitor, each time an EB's closure is first held (a deposit that
   * replaced nothing): its point and the sum of its tx sizes. The w44 egress credit's closure half
   * ({@code LeiosFreshBytes.addFresh}). A listener failure is swallowed: it never fails a deposit.
   */
  public void onClosureFirstHeld(java.util.function.ObjLongConsumer<DemoPoint> listener) {
    this.closureFirstHeld = listener;
  }

  /** The synchronized deposit core shared by {@link #putTxs} and {@link #putTxsOwned}. */
  private void depositTxs(
      DemoPoint point,
      List<byte[]> stored,
      long storedWeight,
      PhaseMarks marks,
      java.util.concurrent.Executor observerRunner) {
    boolean firstHeld;
    synchronized (this) {
      marks.mark("demoTxsMonitor");
      List<byte[]> previous = ebTxs.put(point, stored);
      firstHeld = previous == null;
      haveTxs.add(point);
      verifiedClosures.remove(point);
      // L-EBMEM: the closure is the dominant retained term and the one the peer sizes. A repeat
      // deposit REPLACES the stored list, so it must replace its weight too — charging the
      // difference, never the whole list again, or the running total would drift upward and start
      // evicting live EBs on an honest net.
      chargeRetention(point, storedWeight - (previous == null ? 0L : weightOfTxs(previous)));
      evictOldestBeyondRetention();
      // The charge above may have pushed THIS point (the oldest in retention order) out. Offering
      // it would announce bytes no longer held: the downstream BlockRequest would find no body and
      // wait out its reply deadline.
      if (retentionOrder.contains(point) && holdsFullClosure(point)) {
        append(new DemoLeiosNotify.BlockTxsOffer(point), null);
      }
      marks.mark("demoTxsInsert");
    }
    java.util.function.ObjLongConsumer<DemoPoint> heldListener = closureFirstHeld;
    if (firstHeld && heldListener != null) {
      try {
        heldListener.accept(point, storedWeight);
      } catch (RuntimeException ignored) {
        // observability of the egress credit must never fail a deposit
      }
    }
    // #193: persist this EB's tx bodies durably at observe-time (keyed by the EB's announce
    // slot), so a from-genesis restart's boot re-fold can replay its EB-carried certs — even
    // though the EB arrived on the dedicated fetch connection, decoupled from RB-adoption fold
    // timing.
    //
    // OUTSIDE the store monitor. The live observer fsyncs the closure into the multi-GB eb-txs
    // sidecar; held under the monitor, one slow disk write parked every other taker of the
    // monitor, including the forge's own EB mirror (putEb): on 2026-10-29T03:33Z that was 8.157 s
    // and a 7-slot forge-loop leap. The in-memory deposit above is already complete and
    // servable, so the observation needs no atomicity with it; it still runs before
    // driveDelivery, on the depositing thread, unless the caller supplied another runner. Note a
    // reader may now see the closure held before the observer's side effects (the vote-ledger
    // stamp, the sidecar record) land; under fsync pressure that lag can be seconds, not the
    // microseconds the monitor used to hide.
    final EbTxSlotObserver observer = ebTxObserver;
    observerRunner.execute(
        () -> {
          try {
            observer.onEbTxs(point.slot(), point.ebHash(), stored);
          } catch (RuntimeException observerFailed) {
            // An Error (OOM, VirtualMachineError) is NOT caught: on a runner's thread it must
            // reach that thread's uncaught-exception handler (NodeFatal.HANDLER).
            if (observerRunner == INLINE) {
              throw observerFailed; // the depositing thread keeps its historical contract
            }
            LOG.log(
                System.Logger.Level.WARNING,
                "EB-tx observer failed at slot "
                    + point.slot()
                    + " (off-thread): "
                    + observerFailed);
          }
        });
    marks.mark("demoTxsObserver");
    driveDelivery();
    marks.mark("demoTxsDrive");
  }

  /** The immutable tip and the lead a W41 offer is held to ({@link #setOfferLead}). */
  private record OfferLead(java.util.function.LongSupplier immutableTipSlot, long minOfferLead) {}

  private volatile OfferLead offerLead =
      new OfferLead(LeiosOfferDiscipline.ORIGIN, LeiosOfferDiscipline.DEFAULT_MIN_OFFER_LEAD);

  /**
   * Set what a W41 subscription holds an offer to: an EB is offered only while {@code ebSlot >=
   * immutableTipSlot + minOfferLead} ({@link LeiosOfferDiscipline#mayOffer}; upstream {@code
   * LeiosMinOfferLead}). Until called, the tip is Origin and the lead is {@link
   * LeiosOfferDiscipline#DEFAULT_MIN_OFFER_LEAD}. A W36 subscription reads neither.
   *
   * @param immutableTipSlot this node's immutable tip slot, read when an offer is decided; 0 (or
   *     less) at Origin. It must be cheap: it runs on the serving thread.
   * @param minOfferLead the lead, in slots, at least 0
   */
  public void setOfferLead(java.util.function.LongSupplier immutableTipSlot, long minOfferLead) {
    if (minOfferLead < 0) {
      throw new IllegalArgumentException("LeiosMinOfferLead must be at least 0: " + minOfferLead);
    }
    this.offerLead =
        new OfferLead(
            java.util.Objects.requireNonNull(immutableTipSlot, "immutableTipSlot"), minOfferLead);
  }

  /**
   * The points already announced through {@link #putAnnouncement}, oldest first, so each is
   * published once. Bounded like the EB retention. Guarded by the instance monitor.
   */
  private final java.util.LinkedHashSet<DemoPoint> announcedPoints =
      new java.util.LinkedHashSet<>();

  /**
   * Publish the announcement of an EB — the announcing ranking-block header, era-tagged as {@code
   * MsgLeiosBlockAnnouncement} carries it — to every W41 subscriber, once per announced point. A
   * W41 subscriber sends it on, then offers whichever parts of that EB this store already holds;
   * parts deposited later are offered as they arrive. A W36 subscriber never sees it.
   *
   * <p>Appended under the store monitor, like {@link #putEb}'s offer, so a subscriber that reads
   * the announcement sees every body and closure deposited before it.
   *
   * @return whether it was published: false when it announces no EB, its header does not decode
   *     ({@link LeiosOfferDiscipline#announcedPoint}), or the point was announced already
   */
  public boolean putAnnouncement(DemoLeiosNotify.BlockAnnouncement announcement) {
    return putAnnouncement(announcement, LeiosOfferDiscipline.announcedPoint(announcement));
  }

  /** A replay step: the announcement node and when this node recorded it (for the send-time age). */
  private record ReplayEntry(NotificationNode node, long publishedAtMillis) {}

  /** An announcement this node forged, kept for the backhaul replay. */
  private record OwnAnnouncement(
      long publishedAtMillis,
      DemoLeiosNotify.BlockAnnouncement announcement,
      DemoPoint point,
      byte[] rbHash) {}

  /** Own announcements, oldest first, bounded. Guarded by the instance monitor. */
  private final ArrayDeque<OwnAnnouncement> ownAnnouncements = new ArrayDeque<>();

  /**
   * Whether a ranking block (by header hash) is still on this node's chain, so a replay never
   * announces an orphan. Null means "assume yes".
   */
  private volatile java.util.function.Predicate<byte[]> replayRbOnChain = null;

  /** Set the on-chain test applied to an own announcement's RB before it is replayed. */
  public void setReplayRbOnChain(java.util.function.Predicate<byte[]> onChain) {
    this.replayRbOnChain = onChain;
  }

  /**
   * As {@link #putAnnouncement(DemoLeiosNotify.BlockAnnouncement)}, for an announcement THIS node
   * forged: it is also remembered (bounded; {@code rbHash} is the announcing RB's header hash and
   * may be null) so a backhaul (re)connect can announce it again on the new session.
   */
  public boolean putOwnAnnouncement(DemoLeiosNotify.BlockAnnouncement announcement, byte[] rbHash) {
    Optional<DemoPoint> point = LeiosOfferDiscipline.announcedPoint(announcement);
    if (point.isPresent()) {
      synchronized (this) {
        boolean known = false;
        for (OwnAnnouncement o : ownAnnouncements) {
          known |= o.point().equals(point.get());
        }
        if (!known) {
          ownAnnouncements.addLast(
              new OwnAnnouncement(clock.getAsLong(), announcement, point.get(), rbHash));
          while (ownAnnouncements.size() > MAX_REPLAY_ANNOUNCEMENTS * 2) {
            ownAnnouncements.removeFirst();
          }
        }
      }
    }
    return putAnnouncement(announcement, point);
  }

  /**
   * As {@link #putAnnouncement(DemoLeiosNotify.BlockAnnouncement)} over an already-decoded point: a
   * follower that already held the announcement to the offer discipline passes the point it
   * computed there instead of decoding the header twice.
   */
  boolean putAnnouncement(
      DemoLeiosNotify.BlockAnnouncement announcement, Optional<DemoPoint> announcedPoint) {
    Optional<DemoPoint> point = announcedPoint;
    if (point.isEmpty()) {
      return false;
    }
    synchronized (this) {
      // An announcement has not passed header/issuer authentication here. It is an offer
      // hint, not equivocation evidence: arbitrary hashes must not poison a slot before
      // its EB arrives. Keep point deduplication separate from the body guard.
      if (!announcedPoints.add(point.get())) {
        return false;
      }
      if (announcedPoints.size() > MAX_RETAINED_EBS) {
        java.util.Iterator<DemoPoint> oldest = announcedPoints.iterator();
        oldest.next();
        oldest.remove();
      }
      appendNode(new NotificationNode(announcement, null, point.get()));
    }
    driveDelivery();
    return true;
  }

  /**
   * Respin vote tap: invoked with every batch of committee votes deposited via {@link #putVotes} —
   * votes received off the wire (the dedicated EB-layer follow forwards them here) and bean's own
   * cast votes alike — so the producer's per-announcing-RB tally ({@code
   * LeiosProducerService.onDemoVotes}) sees them at their single choke point, in the batches'
   * publication order. Volatile: set once at wiring time, read by the drainer. Defaults to the
   * no-op.
   */
  private volatile java.util.function.Consumer<List<DemoLeiosNotify.Vote>> voteObserver =
      votes -> {};

  /**
   * Attach the respin vote observer. Called once at wiring time before the follow starts; every
   * subsequent {@link #putVotes} batch notifies it. {@code null} restores the no-op.
   */
  public void setVoteObserver(java.util.function.Consumer<List<DemoLeiosNotify.Vote>> observer) {
    this.voteObserver = observer == null ? votes -> {} : observer;
  }

  /**
   * rc-2026w47 relay window ({@link LeiosVotable}); {@code null} (the default) relays every peer
   * deposit, as before it existed. Volatile: set once at wiring, read by every publisher.
   */
  private volatile LeiosVoteRelayFilter voteRelay;

  /** W49 receive-window counts of relayed peer votes (count only; see the class). */
  private final LeiosVoteRelayTiming relayTiming = new LeiosVoteRelayTiming();

  /**
   * Relay a PEER's vote downstream only while {@code votable} calls its point votable, and only
   * once while it is (rc-2026w47, ouroboros-consensus #2534). {@code null} restores pass-through.
   *
   * <p>Only relaying is gated. The {@linkplain #setVoteObserver vote observer} still receives every
   * deposited vote in log order, so the local tally counts what rc-2026w46 counts; a vote that is
   * not relayed costs no signature work here. This node's own votes ({@link #publishOwnVotes}) are
   * not filtered (the {@code own != null} bypass in {@link #putVotes(List, OwnVoteDelivery)} and
   * {@link #publishOwnVotes} is the guarantee; today they are also cast only on the selected tip,
   * which is votable).
   */
  public void setVotable(LeiosVotable votable) {
    this.voteRelay = votable == null ? null : new LeiosVoteRelayFilter(votable);
  }

  /**
   * As {@link #setVotable(LeiosVotable)}, also relaying a vote only when {@code signaturePoint}
   * says its signature decodes as a G1 point in the subgroup (production: {@code
   * BlsVote::isSignaturePoint}). Checked only for a vote that would otherwise be relayed, outside
   * every lock. A vote it refuses is counted {@code malformed} and still reaches the observer.
   */
  public void setVotable(
      LeiosVotable votable, java.util.function.Predicate<byte[]> signaturePoint) {
    this.voteRelay =
        votable == null ? null : new LeiosVoteRelayFilter(votable, signaturePoint);
  }

  /** Peer votes not relayed because their point was outside the window (tests/ops). */
  public long votesNotVotable() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.notVotable();
  }

  /**
   * Peer votes not relayed because the signature lacks the compression flag or is not a G1 point in
   * the subgroup (tests/ops).
   */
  public long votesRelayMalformed() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.malformed();
  }

  /** Peer sessions ended for an in-window vote whose signature is not a G1 point (tests/ops). */
  public long votesMalformedInWindow() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.malformedInWindow();
  }

  /** Votes not relayed because their seat already relayed an undisproven vote (tests/ops). */
  public long votesRelaySeatTaken() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.seatTaken();
  }

  /** Seats that relayed a second vote after the tally disproved the first (tests/ops). */
  public long votesRelayReopened() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.reopened();
  }

  /** Point checks the relay ran (tests/ops). */
  public long votesRelayPointChecks() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.pointChecks();
  }

  /** Peer votes not relayed because they were already relayed while votable (tests/ops). */
  public long votesRelayDuplicates() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.duplicates();
  }

  /**
   * BF-4 late-vote gate ({@link LeiosLateVoteGate}); {@code null} (the default) takes every peer
   * vote as before it existed. Volatile: set once at wiring, read by every publisher.
   */
  private volatile LeiosLateVoteGate lateVoteGate;

  /**
   * Screen every PEER vote batch through {@code gate} before anything else in {@link #putVotes}
   * sees it: a late vote is never relayed and never reaches the vote observer (the tally), and a
   * penalized one ends the peer's session ({@link LeiosVoteLateException}). This node's own votes
   * are never screened. {@code null} removes the gate.
   */
  public void setLateVoteGate(LeiosLateVoteGate gate) {
    this.lateVoteGate = gate;
  }

  /** The installed late-vote gate, or {@code null} (tests/ops). */
  public LeiosLateVoteGate lateVoteGate() {
    return lateVoteGate;
  }

  /**
   * The ordered local handling of a vote batch by the node that PUBLISHED it — everything the
   * originator must do at the batch's publication position rather than at cast time.
   *
   * <p>It exists because the originator is the only party that knows which committee generation the
   * batch's seats were stamped under. It applies the batch to its own state and then, if the batch
   * is still the one it published, hands it on by running {@code notifyObserver} (the generic
   * {@linkplain #setVoteObserver vote observer}) — from inside whatever lock the originator needs
   * held across both. A batch the originator has DISOWNED (its generation is gone) must not be
   * handed on: the observer's path has no own-seat concept, so it would re-admit the batch as if a
   * peer had sent it, crediting the signer at a seat the committee no longer assigns and blocking
   * the corrected vote by signer-identity dedup.
   */
  @FunctionalInterface
  public interface OwnVoteDelivery {
    /** Handle the published batch locally; run {@code notifyObserver} to hand it on. */
    void deliver(Runnable notifyObserver);
  }

  /**
   * Forward committee votes to all downstream peers, and to the local delivery — in ONE order.
   *
   * <p>The batch's position is fixed by a lock-free append to the notification log; the local
   * delivery then runs from the log, so subscribers and the local consumer cannot disagree about
   * the order. THREE earlier shapes could, and each failed differently:
   *
   * <ol>
   *   <li><b>Observer under the store monitor.</b> The live wiring points {@code voteObserver} at
   *       {@code LeiosProducerService.onDemoVotes}, which takes the producer's FAIR
   *       committee-lifecycle read lock — so the store monitor became an edge in the lifecycle lock
   *       graph: a follow thread held {store monitor} and waited for {lifecycle read} behind a
   *       queued committee refresh, while the vote caster held {lifecycle read} and waited for the
   *       store monitor. A permanent wedge of the whole vote path.
   *   <li><b>Publish outside the caster's read lock.</b> It broke the wedge by giving away the
   *       publication rule: a vote could go out naming a seat from a committee already superseded,
   *       which a peer recovers onto the true signer while keeping the obsolete bit — a certificate
   *       naming a key that did not sign.
   *   <li><b>Broadcast under the monitor, observer outside it.</b> Subscribers kept one order and
   *       the local observer got another, because two callers could broadcast A→B and then reach
   *       the callback B→A. The respin tally is order-dependent (the first accepted claimed seat
   *       owns the certificate bit), so the local inversion retains an obsolete bit and assembles a
   *       certificate the nodes that saw the published order reject.
   * </ol>
   *
   * <p>No store lock is taken here at all, so (1) cannot recur; the append is cheap enough to sit
   * inside the caster's read lock, so (2) cannot recur; and there is only one sequence, so (3)
   * cannot recur. The publication does take {@link #votePublication} — a leaf that runs no observer
   * and no delivery, so it reintroduces none of the three.
   *
   * <p>A fourth shape failed on the other side of the same trade. Publishing under the caster's
   * read lock also made the caster the log's DRAINER, so it ran every other publisher's pending
   * delivery inside that hold — unbounded work, because a publisher that finds a drainer running
   * returns at once and keeps appending. A queued committee refresh starved: a fair writer cannot
   * preempt an existing reader. {@link #publishOwnVotes} is the split that keeps the position under
   * the hold and puts everyone else's work outside it.
   */
  public void putVotes(List<DemoLeiosNotify.Vote> votes) {
    putVotes(votes, null);
  }

  /**
   * As {@link #putVotes(List)}, with the publisher's own ordered handling of a batch it originated
   * ({@link OwnVoteDelivery}); {@code null} means "not mine" and the generic vote observer is the
   * whole delivery.
   *
   * <p>For a publisher that is holding a lock across the publication, use {@link #publishOwnVotes}:
   * this method may drain the WHOLE log on the calling thread, which is unbounded work and must
   * never sit inside anyone's critical section.
   */
  public void putVotes(List<DemoLeiosNotify.Vote> wire, OwnVoteDelivery own) {
    // BF-4: a peer's late vote is screened out first, on this (the receiving) thread, before the
    // relay decision, the log and the tally. A penalized vote ends the session below, after the
    // on-time votes before it in the message were taken.
    LeiosLateVoteGate late = own == null ? lateVoteGate : null;
    LeiosLateVoteGate.Screen screen = late == null ? null : late.screen(wire);
    List<DemoLeiosNotify.Vote> votes = screen == null ? wire : screen.kept();
    if (screen != null && votes != wire && votes.isEmpty()) {
      throwIfPenalized(wire, screen); // every vote was late: nothing to relay or deliver
      return;
    }
    // rc-2026w47: a peer's vote goes downstream only while its point is votable, one per seat.
    // Decided here, before any lock: the predicate may take the ChainDb monitor on a tip change.
    LeiosVoteRelayFilter relay = own == null ? voteRelay : null;
    LeiosVoteRelayFilter.Decision decision =
        relay == null
            ? new LeiosVoteRelayFilter.Decision(votes, LeiosVoteRelayFilter.NONE)
            : relay.decide(votes);
    int malformedAt = decision.malformedAt();
    // Upstream handles the votes of a message in order and stops at the one it disconnects on:
    // the ones before it were taken, it and the rest were not. The observer sees the same prefix.
    List<DemoLeiosNotify.Vote> taken =
        malformedAt == LeiosVoteRelayFilter.NONE
            ? votes
            : List.copyOf(votes.subList(0, malformedAt));
    Runnable notifyObserver = () -> voteObserver.accept(taken);
    Runnable delivery = own == null ? notifyObserver : () -> own.deliver(notifyObserver);
    List<DemoLeiosNotify.Vote> relayed = decision.relay();
    if (own == null && !relayed.isEmpty()) {
      relayTiming.count(relayed, clock.getAsLong()); // count only: no vote is held back
    }
    if (relayed == votes || !relayed.isEmpty()) {
      publishVotes(new DemoLeiosNotify.Votes(relayed), delivery, false);
    } else if (!taken.isEmpty() || malformedAt == LeiosVoteRelayFilter.NONE) {
      // Nothing to relay, but the observer still takes the batch at its place in the log, so the
      // tally keeps the one published order. No seed entry: there is nothing to serve.
      appendNode(NotificationNode.deliveryOnly(delivery, taken.size()));
    }
    driveDelivery();
    if (malformedAt != LeiosVoteRelayFilter.NONE) {
      DemoLeiosNotify.Vote bad = votes.get(malformedAt);
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 LeiosNotify: a peer sent a vote for an in-window RB whose signature is not a G1"
              + " point (seat "
              + bad.voterId()
              + ") — ending the session, as rc-2026w47 disconnects on MalformedSignature");
      throw new LeiosVoteMalformedException(bad);
    }
    if (screen != null) {
      throwIfPenalized(wire, screen);
    }
  }

  /** Penalized late votes logged so far: the 1st, 2nd, 4th, 8th … are logged, never a flood. */
  private final java.util.concurrent.atomic.AtomicLong lateVotePenalties =
      new java.util.concurrent.atomic.AtomicLong();

  /** End the session when the screen penalized a vote of {@code wire} (BF-4). */
  private void throwIfPenalized(List<DemoLeiosNotify.Vote> wire, LeiosLateVoteGate.Screen screen) {
    if (screen.penaltyAt() == LeiosLateVoteGate.NONE) {
      return;
    }
    DemoLeiosNotify.Vote bad = wire.get(screen.penaltyAt());
    long n = lateVotePenalties.incrementAndGet();
    if (Long.bitCount(n) == 1) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 LeiosNotify: a peer sent a late vote ("
              + screen.reason().label()
              + ", seat "
              + bad.voterId()
              + ", penalty #"
              + n
              + ") — ending the session (BF-4)");
    }
    throw new LeiosVoteLateException(bad, screen.reason());
  }

  /**
   * The tally proved {@code signature} invalid for seat {@code voterId} of {@code rbHash}: if that
   * is the vote this store relayed for the seat, the seat may relay ONE more vote (see {@link
   * LeiosVoteRelayFilter#provenInvalid}). A no-op without a relay window. Called from the vote
   * observer; takes only the filter's monitor.
   */
  public void voteProvenInvalid(byte[] rbHash, int voterId, byte[] signature) {
    LeiosVoteRelayFilter f = voteRelay;
    if (f != null) {
      f.provenInvalid(rbHash, voterId, signature);
    }
  }

  /**
   * The tally fully verified and counted {@code vote} (owner, 2026-11-22): when its seat already
   * relayed another signature, publish this one downstream too, once per seat (see {@link
   * LeiosVoteRelayFilter#provenValid}). The published node has no local delivery: the tally has
   * already counted the vote. Called from the vote observer, outside the producer's lifecycle lock;
   * takes the filter's monitor, then only the {@code votePublication} leaf. A no-op without a relay
   * window.
   */
  public void voteProvenValid(DemoLeiosNotify.Vote vote) {
    LeiosVoteRelayFilter f = voteRelay;
    if (f != null && f.provenValid(vote)) {
      relayTiming.count(List.of(vote), clock.getAsLong());
      publishVotes(new DemoLeiosNotify.Votes(List.of(vote)), null, false);
    }
  }

  /**
   * The rc-2026w49 receive window of votes naming announcing RB {@code rbHash} ({@code voteFrom =
   * onset + 3·L_hdr}, {@code voteUntil = voteFrom + L_vote + L_diff}, wall-clock epoch ms), so a
   * relayed peer vote outside it is counted ({@link #votesRelayTooEarly}, {@link
   * #votesRelayTooLate}). Count only: no vote is dropped, delayed or reordered. Called from the
   * announcement intake, never from the forward path; takes only a leaf lock of its own.
   */
  public void noteVoteReceiveWindow(byte[] rbHash, long voteFromMillis, long voteUntilMillis) {
    relayTiming.note(rbHash, voteFromMillis, voteUntilMillis);
  }

  /**
   * Peer votes relayed more than upstream's 2 s clock skew before their RB's {@code voteFrom}: an
   * rc-2026w49 receiver disconnects on each ({@code ExnLeiosVoteTooEarly}) (tests/ops).
   */
  public long votesRelayTooEarly() {
    return relayTiming.tooEarly();
  }

  /**
   * Peer votes relayed more than 60 s after their RB's {@code voteUntil}: an rc-2026w49 receiver
   * disconnects on each ({@code ExnLeiosVoteTooLate}) (tests/ops).
   */
  public long votesRelayTooLate() {
    return relayTiming.tooLate();
  }

  /** Peer votes relayed while their RB had no noted receive window, timing unjudged (ops). */
  public long votesRelayTimingUnknown() {
    return relayTiming.unknown();
  }

  /**
   * Relayed peer votes the tally later proved invalid (see {@link
   * LeiosVoteRelayFilter#relayedThenDisproven}); an rc-2026w49 receiver disconnects on each
   * ({@code ExnLeiosInvalidVote}) (tests/ops).
   */
  public long votesRelayDisproven() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.relayedThenDisproven();
  }

  /** Tally-accepted votes relayed for a seat a forgery had taken (tests/ops). */
  public long votesRelayAccepted() {
    LeiosVoteRelayFilter f = voteRelay;
    return f == null ? 0L : f.acceptedRelays();
  }

  /**
   * Publish a batch this node ORIGINATED from inside a lock the caller holds, delivering AT MOST
   * that one batch on the calling thread.
   *
   * <p><b>Why this exists.</b> The vote caster publishes under its committee-lifecycle READ lock,
   * because a vote names its seat by index and the committee that assigned the index must still be
   * the one in force when the batch takes its log position. {@link #putVotes} would then also make
   * the caster the log's drainer and run every OTHER publisher's pending delivery inside that hold
   * — work with no event, size or time bound, since a publisher that finds a drainer running
   * returns immediately and keeps appending. A queued committee refresh cannot preempt an existing
   * reader (and the deliveries re-acquire the read lock reentrantly, bypassing the fair writer
   * altogether), so an epoch boundary waited on a peer-chosen amount of work: one {@code
   * MsgLeiosVotes} carries up to 65 536 votes, each of which can cost several BLS pairings.
   *
   * <p><b>The bound.</b> The caller's own batch is delivered here — inside its lock, at its
   * published position, so the tally application and the hand-on to the generic observer stay
   * inseparable from the committee generation that stamped the seats — and NOTHING else is. That
   * batch is bounded by the publisher's own pools, which is exactly the bound the caster's lock
   * contract already claims. Everything ahead of it in the log, and everything appended behind it,
   * is drained by {@link #drainRemainder()} after the caller has released its lock.
   *
   * <p>Ordering is untouched: the batch is delivered here only when it is the immediate successor
   * of the delivery cursor, so the drain can never step over an undelivered predecessor. When it is
   * not, nothing runs here and the whole remainder — the predecessors first, then this batch — is
   * delivered by {@link #drainRemainder()}, in the one published order.
   *
   * @return whether this thread now OWNS the drain, in which case the caller MUST call {@link
   *     #drainRemainder()} once it has released its lock. {@code false} means another thread is
   *     already draining and will deliver this batch in order.
   */
  public boolean publishOwnVotes(List<DemoLeiosNotify.Vote> votes, OwnVoteDelivery own) {
    Runnable notifyObserver = () -> voteObserver.accept(votes);
    // Through publishVotes, so a batch this node ORIGINATED seeds a subscription that opens after
    // the cast exactly as a peer-forwarded one does. It did not, and every vote bean cast was
    // therefore invisible to a late or reconnecting subscriber — which on magic-164 was ALL of
    // them: the sole vote-egress consumer reconnected with a p50 session of 280 ms, so the batch
    // it needed was almost always published while no session was pulling. The seed was added for
    // exactly that measurement and then wired only into the peer-forward path.
    NotificationNode node =
        publishVotes(
            new DemoLeiosNotify.Votes(votes),
            own == null ? notifyObserver : () -> own.deliver(notifyObserver),
            true);
    if (observerWip.getAndIncrement() != 0L) {
      return false; // a drainer is already running and will deliver this batch, in order
    }
    // Elected drainer. Only OUR node may run under the caller's lock, and only when nothing
    // precedes it: the cursor is written by the drainer alone, and we are it, so this read is
    // stable.
    if (deliveryCursor.next.getNow(null) == node) {
      deliveryCursor = node;
      deliver(node);
    }
    return true;
  }

  /**
   * Deliver the rest of the log for a drain this thread owns — the second half of {@link
   * #publishOwnVotes}, to be called once the caller's lock is released. Acquires nothing itself, so
   * it always terminates; the deliveries it runs may take the publisher's own locks freely, because
   * this thread now holds none of them.
   */
  public void drainRemainder() {
    drainOwned();
  }

  /**
   * Append one notification to the log, fixing its position for every consumer. Lock-free: the tail
   * swap orders it against every concurrent append, and completing the predecessor's {@code next}
   * links it in. Callers that hold the store monitor (the EB offers) may append; NOTHING here
   * acquires a lock, so appending under a caller's own lock can never close a cycle.
   */
  private NotificationNode append(DemoLeiosNotify notification, Runnable delivery) {
    return appendNode(new NotificationNode(notification, delivery));
  }

  /** {@link #append}, for a node already built. */
  private NotificationNode appendNode(NotificationNode node) {
    NotificationNode previous = logTail.getAndSet(node);
    previous.next.complete(node);
    dropLaggingSubscriptions(appendedWeight.addAndGet(node.weight));
    return node;
  }

  /**
   * Drop every subscription whose unconsumed backlog exceeds {@link #maxSubscriberLag}, releasing
   * its cursor so the log behind it is collectable. Lock-free like {@link #append}; also prunes
   * closed and collected entries.
   */
  private void dropLaggingSubscriptions(long appended) {
    java.util.Iterator<SubRef> it = subscriptions.iterator();
    while (it.hasNext()) {
      SubRef ref = it.next();
      Subscription sub = ref.get();
      if (sub == null) {
        // AD112: collected without close(); count the release exactly once.
        if (ref.released.compareAndSet(false, true)) {
          subscriptionsClosed.incrementAndGet();
        }
        it.remove();
      } else if (sub.finished()) {
        it.remove();
      } else if (appended - sub.consumedUpTo() > maxSubscriberLag) {
        sub.drop();
        it.remove();
      }
    }
  }

  /**
   * Run the local deliveries that are due, in log order, on AT MOST ONE thread at a time.
   *
   * <p>The caller elects itself drainer only if no other thread holds the drain; otherwise it
   * returns at once and its notification is delivered by the drainer that is already running. The
   * standard decrement-and-recheck loop closes the race between a drain finishing and an append
   * arriving, so no notification is ever stranded. Uncontended — the common case — the publishing
   * thread delivers its own notification before returning.
   *
   * <p>Called with NO store lock held, and it must stay that way: a delivery re-enters the
   * producer, which takes the committee-lifecycle lock.
   */
  private void driveDelivery() {
    if (observerWip.getAndIncrement() != 0L) {
      return; // a drainer is already running and will pick this up, in order
    }
    drainOwned();
  }

  /**
   * Run the drain this thread has already been elected to (it took {@link #observerWip} 0→1) to
   * completion, then hand the election back.
   *
   * <p>The decrement-and-recheck loop is what closes the race between a drain finishing and an
   * append arriving: the appends counted since we started are subtracted in one step, and a
   * non-zero remainder means work arrived while we were delivering, so we go round again rather
   * than leaving it stranded for the next publisher.
   */
  private void drainOwned() {
    long missed = 1L;
    for (; ; ) {
      drainLinked();
      missed = observerWip.addAndGet(-missed);
      if (missed == 0L) {
        return;
      }
      // Appends are counted only AFTER they are linked, so the work `missed` accounts for is
      // reachable — except during the few instructions between another appender's tail swap and
      // its link, where the chain is momentarily broken. That appender blocks on nothing, so this
      // resolves immediately.
      Thread.onSpinWait();
    }
  }

  /** Deliver every node already linked after the cursor. Never throws: each delivery is guarded. */
  private void drainLinked() {
    NotificationNode cursor = deliveryCursor;
    for (NotificationNode node = cursor.next.getNow(null);
        node != null;
        node = cursor.next.getNow(null)) {
      cursor = node;
      deliveryCursor = cursor;
      deliver(node);
    }
  }

  /**
   * Run ONE node's local delivery. Called only by the elected drainer, in log order, and never
   * under a store lock. Never throws.
   */
  private static void deliver(NotificationNode node) {
    if (node.delivery == null) {
      return; // an EB offer: subscribers care, the local consumer does not
    }
    try {
      node.delivery.run();
    } catch (RuntimeException failed) {
      // One consumer's failure must not strand the log for every other consumer: the drain owns
      // the ORDER, and dropping it would stall the whole Leios layer on one bad callback.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ LEIOS notification delivery failed (%s: %s) — continuing in order",
              failed.getClass().getSimpleName(), failed.getMessage()));
    }
  }

  @Override
  public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
    return Optional.ofNullable(ebs.get(point));
  }

  /**
   * A point at or after the newest EB stored here can be the EB of a block just appended: its body
   * is published by the commit callback shortly after ChainSync has announced the block. A point
   * older than the newest stored EB is a genuine miss (pruned or never held) and is answered at
   * once.
   */
  @Override
  public boolean bodyMayArriveSoon(DemoPoint point) {
    return point.slot() >= newestEbSlot;
  }

  @Override
  public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
    List<byte[]> all = ebTxs.getOrDefault(point, List.of());
    int total = 0;
    for (DemoLeiosFetch.ChunkBitmap cb : bitmaps) {
      total += Long.bitCount(cb.bitmap());
    }
    List<byte[]> out = new ArrayList<>(total);
    for (DemoLeiosFetch.ChunkBitmap cb : bitmaps) {
      // MSB-first within a chunk (bit 63-j ⇒ index chunk*64+j): reversing puts chunk bit j at
      // position j, so trailing-zero iteration visits indices ascending, exactly the order
      // DemoLeiosFetch.selectedIndices yields.
      long reversed = Long.reverse(cb.bitmap());
      while (reversed != 0) {
        int j = Long.numberOfTrailingZeros(reversed);
        reversed &= reversed - 1;
        int idx = cb.chunk() * 64 + j;
        if (idx >= 0 && idx < all.size()) {
          out.add(all.get(idx));
        }
      }
    }
    return out;
  }

  /**
   * Whether this store already holds the full tx closure for {@code point} — the
   * proactive-closure-pull "skip EBs already complete" gate (WP4).
   */
  public boolean hasTxs(DemoPoint point) {
    return haveTxs.contains(point);
  }

  /**
   * W50 (consensus#2513): whether the held closure may be OFFERED as {@code BlockTxsOffer} —
   * i.e. whether this store holds the EB's FULL closure, not a partial deposit. Every production
   * caller deposits only hash-verified complete closures ({@code LeiosEbFollower.pullClosure}
   * deposits solely at {@code missing == 0}; the producer mirrors its own forged EB), but {@link
   * #putTxs} itself did not check, so a partial or short deposit was offered downstream exactly
   * like a complete one. When the EB body is held the count is verifiable without hashing — the
   * held list must be non-empty and exactly the reference count (an empty-reference EB is never
   * offered; cf. ZD48) — and a mismatch suppresses the offer at every emission point. When no
   * body is held the count cannot be judged here and the depositing caller's completeness
   * contract stands, as before. Hash verification remains the depositor's duty on the way in
   * and {@link #txsFor}'s at the fold boundary.
   */
  private boolean holdsFullClosure(DemoPoint point) {
    if (!haveTxs.contains(point)) {
      return false;
    }
    List<byte[]> txs = ebTxs.get(point);
    if (txs == null || txs.isEmpty()) {
      return false;
    }
    DemoLeiosFetch.Block eb = ebs.get(point);
    if (eb == null) {
      return true;
    }
    return !eb.references().isEmpty() && txs.size() == eb.references().size();
  }

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): the stored transaction bodies of the EB
   * <b>{@code ebHash} announced at {@code slot}</b>, if held — the source an {@code
   * EbFoldingBlockSink} uses to fold a certified EB's spends into the UTxO at RB adoption. Returns
   * the bodies in EB reference order (all chunks), or empty when that exact EB's closure is not
   * held.
   *
   * <p><b>P1 — the identity is (slot, EB hash), never the slot alone</b> ({@code
   * lode/plan/leios-fork-recovery.md}). Two EBs can share an announce slot (a slot battle, an
   * equivocating announcer, two announcing RBs on competing branches). The previous slot-only
   * lookup returned whichever EB was stored first, so a CertRB could have the <em>wrong</em> EB's
   * transactions validated and folded — divergent state, or a phase-1 false-reject that PARKs a
   * good CertRB (the fork factory of {@code lode/research/leios/eb-park-cascade.md}). {@link
   * DemoPoint} already <em>is</em> the (slot, hash) pair the wire addresses an EB by, so this is an
   * exact map lookup.
   *
   * <p>The closure is additionally checked against the held EB body's <b>ordered references</b>
   * before it is served (count + per-index {@code Blake2b256(body) == reference}); a mismatch is
   * loud and resolves to empty, so the caller takes the WP9 body-only fallback rather than folding
   * a closure that is not the certified EB's. (The fetch path already verifies each body on deposit
   * — {@code LeiosEbFollower.pullClosure} — so this is defence in depth at the fold boundary, and
   * it also covers a closure deposited by any other route.)
   */
  public Optional<List<byte[]>> txsFor(long slot, byte[] ebHash) {
    if (ebHash == null) {
      return Optional.empty();
    }
    DemoPoint point = new DemoPoint(slot, ebHash);
    List<byte[]> txs = ebTxs.get(point);
    if (txs == null || txs.isEmpty()) {
      return Optional.empty();
    }
    DemoLeiosFetch.Block eb = ebs.get(point);
    if (eb != null) {
      VerifiedClosure verified = verifiedClosures.get(point);
      if (verified == null || verified.eb() != eb || verified.txs() != txs) {
        if (!referencesMatch(eb, txs)) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚠️ LEIOS closure/EB reference mismatch for %s — refusing to serve it for the"
                      + " fold",
                  point));
          return Optional.empty();
        }
        verifiedClosures.put(point, new VerifiedClosure(eb, txs));
      }
    }
    return Optional.of(txs);
  }

  /**
   * The size of the held closure as {@code {txCount, totalBytes}}, without {@link #txsFor}'s
   * reference check (no hashing): for statistics that only need how big the closure is, never to
   * fold or serve it. Empty when no closure is held.
   */
  public Optional<long[]> closureSize(long slot, byte[] ebHash) {
    if (ebHash == null) {
      return Optional.empty();
    }
    List<byte[]> txs = ebTxs.get(new DemoPoint(slot, ebHash));
    if (txs == null || txs.isEmpty()) {
      return Optional.empty();
    }
    long bytes = 0;
    for (byte[] tx : txs) {
      bytes += tx.length;
    }
    return Optional.of(new long[] {txs.size(), bytes});
  }

  /** Whether {@code txs} are exactly the EB's ordered references, by hash and position. */
  private static boolean referencesMatch(DemoLeiosFetch.Block eb, List<byte[]> txs) {
    List<DemoLeiosFetch.TxRef> refs = eb.references();
    if (refs.size() != txs.size()) {
      return false;
    }
    for (int i = 0; i < refs.size(); i++) {
      if (!java.util.Arrays.equals(
          com.zw3rk.bean.crypto.Blake2b.hash256(txs.get(i)), refs.get(i).txHash())) {
        return false;
      }
    }
    return true;
  }

  /**
   * PRODUCER EGRESS instrumentation. Until now this store had no counters at all, so whether ANY
   * peer pulls votes directly from the producer — bypassing the relay hop entirely — was completely
   * unmeasured, and the fastest available path to a certifier was invisible.
   *
   * <p>Two numbers, deliberately: {@code subscriptionsOpen} counts sources handed out, and {@code
   * votesServed} counts {@code Votes} notifications a subscriber actually consumed. They are NOT
   * interchangeable. On the relay side the equivalent subscriber gauge overstates real pullers by
   * roughly ten-fold, because a source is taken eagerly on every inbound handshake before the peer
   * sends its first {@code RequestNext} — a connected peer that never pulls is indistinguishable
   * from an active one on that gauge alone. {@code votesServed} only advances when bytes are
   * genuinely delivered, so a large gap between the two is the signature of connected-but-idle
   * consumers.
   */
  private final AtomicLong subscriptionsOpened = new AtomicLong();

  private final AtomicLong subscriptionsClosed = new AtomicLong();

  private final AtomicLong votesServed = new AtomicLong();

  /**
   * Egress fragment for the producer status line: opened/open subscriptions and votes delivered.
   */
  public String egressStatus() {
    long opened = subscriptionsOpened.get();
    long closed = subscriptionsClosed.get();
    LeiosVoteRelayFilter relay = voteRelay;
    return "vote-egress: subs-open="
        + (opened - closed)
        + " opened="
        + opened
        + " votes-served="
        + votesServed.get()
        + (relay == null
            ? ""
            : " "
                + relay.status()
                + " decode-refused="
                + DemoLeiosNotify.uncompressedSignaturesRefused())
        + (lateVoteGate == null ? "" : " " + lateVoteGate.status());
  }

  /** Votes actually delivered to a downstream subscriber (tests/ops). */
  public long votesServed() {
    return votesServed.get();
  }

  /** Subscriptions currently held open (tests/ops). */
  public long subscriptionsOpen() {
    return subscriptionsOpened.get() - subscriptionsClosed.get();
  }

  /**
   * Register a new downstream subscriber and return its notification {@link
   * DemoLeiosNotifyServer.Source}. The subscription is <b>seeded</b> with a {@code BlockOffer} (and
   * a {@code BlockTxsOffer} where the txs are held) for every EB the relay already has, and with
   * every vote batch published in the last {@link #VOTE_SEED_MAX_AGE_MILLIS} — peer-forwarded
   * ({@link #putVotes}) and this node's own ({@link #publishOwnVotes}) alike — so a peer that
   * connects late still learns both; thereafter it walks the shared notification log from the
   * position it subscribed at, which is the same order every other consumer sees.
   *
   * <p><b>Each seed is taken together with the starting cursor</b>, so an item is either seeded or
   * ahead of the cursor, never both (the subscriber would be sent it twice) and never neither (the
   * subscriber would never be sent it at all). The two seeds are guarded by different locks and for
   * different reasons — the EB offers by the store monitor, which is why {@link #putEb} appends
   * under it; the votes by {@link #votePublication}, which a vote publisher can take while holding
   * a lifecycle lock and the store monitor cannot. Both are held across the {@code logTail} read
   * below, which is what makes the one cursor consistent with both.
   *
   * <p>Ageing bounds only the VOTE seed, because a vote is worthless once its window closes; {@link
   * #SEED_OFFER_EBS} bounds the EB seed by count for the same reason.
   */
  public synchronized DemoLeiosNotifyServer.Source notificationSource() {
    return notificationSource(WireGeneration.W36);
  }

  /**
   * {@link #notificationSource()} for a subscriber that speaks {@code wire}'s LeiosNotify. {@link
   * WireGeneration#W36} is that method exactly. {@link WireGeneration#W41} holds every offer to
   * {@link LeiosOfferDiscipline} on this connection (see the class doc) and seeds votes only: an
   * offer needs its announcement on the same connection first, and upstream replays no earlier
   * announcement or offer to a new peer ({@code dupTChan} in {@code subscribeEbNotifications},
   * {@code Storage/LeiosDB/Impl/InMemory.hs:151-152}; an empty queue at {@code insertPeerCentral},
   * {@code LeiosDemoLogic/Announcements.hs:295-306}), whose receive bound (600 s) an old one could
   * exceed.
   */
  public synchronized DemoLeiosNotifyServer.Source notificationSource(WireGeneration wire) {
    return notificationSource(wire, false);
  }

  /**
   * As {@link #notificationSource(WireGeneration)}; with {@code replayOwn} (the producer's backhaul
   * to its relay, on every (re)connect) the new session also re-offers what this node originated
   * and the previous session may have lost:
   *
   * <ul>
   *   <li>W41 and later: the own announcements younger than {@link
   *       #OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS} whose RB is still on our chain, each followed by
   *       its held body / closure offers, newest first. They rank as EB-class: behind live EB-class
   *       messages, ahead of deferred live votes and the vote seed, with one vote batch let through
   *       after {@link #MAX_EB_RUN} EB-class messages, as on the live path. A repeat on a
   *       NEW connection is not a repeat to the receiver: its discipline state is per connection,
   *       and the relay's offer book and vote gate dedup across connections.
   *   <li>every wire: own vote batches younger than {@link #OWN_VOTE_REPLAY_MAX_AGE_MILLIS} (all
   *       other batches keep the {@link #VOTE_SEED_MAX_AGE_MILLIS} seed).
   * </ul>
   *
   * Bounded by count and bytes; logs one line with what was queued.
   */
  public synchronized DemoLeiosNotifyServer.Source notificationSource(
      WireGeneration wire, boolean replayOwn) {
    subscriptionsOpened.incrementAndGet();
    Queue<DemoLeiosNotify> seed = new ArrayDeque<>();
    ArrayDeque<ReplayEntry> replay = new ArrayDeque<>();
    if (replayOwn && wire != WireGeneration.W36) {
      long now = clock.getAsLong();
      java.util.function.Predicate<byte[]> onChain = replayRbOnChain;
      int bytes = 0;
      java.util.ArrayList<ReplayEntry> newestFirst = new java.util.ArrayList<>();
      java.util.Iterator<OwnAnnouncement> it = ownAnnouncements.descendingIterator();
      while (it.hasNext() && newestFirst.size() < MAX_REPLAY_ANNOUNCEMENTS) {
        OwnAnnouncement o = it.next();
        if (now - o.publishedAtMillis()
            > Math.min(
                OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS, MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS)) {
          break; // oldest first in the deque, so everything further back is older still
        }
        if (onChain != null && o.rbHash() != null && !onChain.test(o.rbHash())) {
          continue;
        }
        bytes += o.announcement().rbHeader().length;
        if (bytes > MAX_REPLAY_ANNOUNCEMENT_BYTES) {
          break;
        }
        newestFirst.add(
            new ReplayEntry(
                new NotificationNode(o.announcement(), null, o.point()), o.publishedAtMillis()));
      }
      replay.addAll(newestFirst); // newest first: the freshest EB is the one still certifiable
    }
    if (wire == WireGeneration.W36) {
      // R3-S3-013: newest-first walk over the arrival-ordered set, then seed oldest-first —
      // the same last-SEED window in the same order as the old subList tail.
      java.util.List<DemoPoint> newestFirst =
          new java.util.ArrayList<>(Math.min(ebOrder.size(), SEED_OFFER_EBS));
      int taken = 0;
      for (DemoPoint p : ebOrder.reversed()) {
        if (taken >= SEED_OFFER_EBS) {
          break;
        }
        newestFirst.add(p);
        taken++;
      }
      for (DemoPoint p : newestFirst.reversed()) {
        DemoLeiosFetch.Block eb = ebs.get(p);
        if (eb != null) {
          EbSizes sizes = ebSizes.get(p);
          seed.add(
              new DemoLeiosNotify.BlockOffer(
                  p, sizes == null ? eb.totalTxBytes() : sizes.totalTxBytes()));
          if (holdsFullClosure(p)) {
            seed.add(new DemoLeiosNotify.BlockTxsOffer(p));
          }
        }
      }
    }
    synchronized (votePublication) {
      // Votes published just before this subscription opened. A reconnecting consumer would
      // otherwise never see them: the cursor below starts at the CURRENT tail. Read under the
      // publication monitor TOGETHER with that cursor, so a batch racing this call is on exactly
      // one side of it — see publishVotes.
      long now = clock.getAsLong();
      long cutoff = now - VOTE_SEED_MAX_AGE_MILLIS;
      java.util.ArrayList<SeededVotes> candidates = new java.util.ArrayList<>();
      for (SeededVotes v : recentVotes) { // oldest first
        // Replay: own batches come from their own deque below, so peer churn cannot evict them.
        if (v.publishedAtMillis() >= cutoff && !(replayOwn && v.own())) {
          candidates.add(v);
        }
      }
      if (replayOwn) {
        long ownCutoff = now - OWN_VOTE_REPLAY_MAX_AGE_MILLIS;
        for (SeededVotes v : ownVotes) {
          if (v.publishedAtMillis() >= ownCutoff) {
            candidates.add(v);
          }
        }
        candidates.sort(java.util.Comparator.comparingLong(SeededVotes::publishedAtMillis));
      }
      java.util.ArrayList<DemoLeiosNotify.Votes> eligible = new java.util.ArrayList<>();
      for (SeededVotes v : candidates) {
        eligible.add(v.notification());
      }
      // The newest batches win the cap: the plain seed keeps its 16, a replay up to 2048 votes.
      int votes = 0;
      int from = eligible.size();
      while (from > 0) {
        int size = eligible.get(from - 1).votes().size();
        boolean full =
            replayOwn
                ? votes + size > MAX_REPLAY_VOTES
                : eligible.size() - from >= SEED_VOTE_BATCHES;
        if (full) {
          break;
        }
        votes += size;
        from--;
      }
      for (DemoLeiosNotify.Votes v : eligible.subList(from, eligible.size())) {
        seed.add(v);
      }
      if (replayOwn && (!replay.isEmpty() || votes > 0)) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🔁 backhaul reconnect: re-offered %d EB(s), %d vote(s)", replay.size(), votes));
      }
      Subscription sub =
          new Subscription(
              seed,
              logTail.get(),
              appendedWeight.get(),
              wire,
              replay,
              replayOwn && wire != WireGeneration.W36);
      subscriptions.add(new SubRef(sub, sub.released));
      return sub;
    }
  }

  /**
   * A <b>votes-only</b> view of {@link #notificationSource()}: wraps a fresh subscription and skips
   * every non-{@code Votes} notification INSIDE {@link DemoLeiosNotifyServer.Source#next()}, so a
   * caller that only wants to carry votes (the authenticated producer→relay backhaul,
   * PLAN-RELAY-leios-carriage.md §2.1.A) never sees this store's up-to-{@code 2 x SEED_OFFER_EBS}
   * EB-offer seed — it is consumed locally, at zero wire cost to the peer on the other end of that
   * link. {@code close()} delegates to the wrapped subscription.
   */
  public DemoLeiosNotifyServer.Source voteNotificationSource() {
    return new VotesOnlySource(notificationSource());
  }

  /**
   * {@link #voteNotificationSource()}'s wrapper: filters {@link #notificationSource()} down to
   * {@code Votes} only, and delegates {@link #close()} to the wrapped subscription so its retained
   * log tail is released promptly (mirrors {@link Subscription#close()}).
   */
  private static final class VotesOnlySource
      implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private final DemoLeiosNotifyServer.Source underlying;

    private VotesOnlySource(DemoLeiosNotifyServer.Source underlying) {
      this.underlying = underlying;
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      DemoLeiosNotify notification = underlying.next();
      while (!(notification instanceof DemoLeiosNotify.Votes)) {
        notification = underlying.next();
      }
      return notification;
    }

    @Override
    public void close() {
      if (underlying instanceof AutoCloseable closeable) {
        try {
          closeable.close();
        } catch (Exception ignored) {
          // best-effort cleanup
        }
      }
    }
  }

  /**
   * A votes-only {@link LeiosServable} view of this store (PLAN-RELAY-leios-carriage.md §2.1.A):
   * {@link LeiosServable#notificationSource()} is {@link #voteNotificationSource()}; {@link
   * #block}/{@link #txs} are always the empty hold, so a caller wiring this onto a link that must
   * carry no bodies (the authenticated backhaul, which does not even admit mux 19) structurally
   * cannot leak one even if that ever changed.
   */
  public LeiosServable votesOnlyLayer() {
    LeiosRelayStore self = this;
    return new LeiosServable() {
      @Override
      public DemoLeiosNotifyServer.Source notificationSource() {
        return self.voteNotificationSource();
      }

      @Override
      public DemoLeiosNotifyServer.Source notificationSource(WireGeneration wire) {
        return new VotesOnlySource(self.notificationSource(wire));
      }

      @Override
      public DemoLeiosNotifyServer.Source notificationSource(
          WireGeneration wire, boolean replayOwn) {
        return new VotesOnlySource(self.notificationSource(wire, replayOwn));
      }

      @Override
      public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
        return Optional.empty();
      }

      @Override
      public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
        return List.of();
      }
    };
  }

  /**
   * Default-off measurement ({@code -Dcardano.bean.leios.notify.ebLagTrace=true}): how long an
   * announcement or offer sat between being appended to the log and being handed to a subscriber's
   * serving thread. It separates this node's queueing from the consumer's own round trips.
   */
  /** Most consecutive EB-class messages sent before one deferred vote batch is let through. */
  static final int MAX_EB_RUN = 4;

  private static final boolean EB_LAG_TRACE =
      Boolean.getBoolean("cardano.bean.leios.notify.ebLagTrace");

  private static void traceEbLag(String kind, DemoPoint point, long appendedNanos) {
    if (EB_LAG_TRACE) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "notify EB-class %s slot=%d lagMs=%d",
              kind, point.slot(), (System.nanoTime() - appendedNanos) / 1_000_000L));
    }
  }

  /** A W41 offer part: the body ({@code MsgLeiosBlockOffer}). */
  private static final int OFFERED_BODY = 1;

  /** A W41 offer part: the closure ({@code MsgLeiosBlockTxsOffer}). */
  private static final int OFFERED_CLOSURE = 2;

  /** One part of one EB, to offer on a W41 connection. */
  private record HeldPart(DemoPoint point, int part, long appendedNanos) {}

  /**
   * A downstream peer's notification subscription: the held-EB seed, then a cursor over the shared
   * log. Single-threaded by contract — {@link DemoLeiosNotifyServer} calls {@link #next} and {@link
   * #close} from its one serving thread.
   *
   * <p>There is no subscriber registry to leave, so a peer that drops leaks nothing: the
   * subscription is the only thing holding its cursor, and the log behind the slowest live cursor
   * is collectable.
   */
  /**
   * W49: one connection's record of what its LeiosNotify receiver has seen from us — the announcing
   * RBs (hash to slot, upstream {@code lnpsAnnouncedRbHashes}) and the (slot, seat) of every vote
   * ({@code lnpsVotes}). Pruned at {@code max(immutableTipSlot, maxSlot - MAX_VOTE_RETENTION_SLOTS)}
   * and bounded. Upstream prunes to the immutable tip ({@code pruneLeiosNotifyToImmTip}, {@code
   * Network/NodeToNode/LeiosNotify.hs:242-255}), but on Mainnet the immutable tip lags by {@code
   * k=2160} slots (~12h), so tip-only pruning retained votes for half a day (ouroboros-consensus
   * #2590/#2589 heap-bomb). A vote is only useful while its EB can still be certified — well inside
   * {@code maxAnnouncementAgeRecv} (600s) — so retention is keyed to the newest slot seen instead.
   * Seats are a {@link BitSet} per slot rather than a boxed-integer set per slot per peer. Not
   * thread-safe: the serving thread owns it.
   */
  static final class W49VoteDiscipline {
    /** What to do with one vote on this connection. */
    enum Verdict {
      SEND,
      UNANNOUNCED,
      REPEATED
    }

    /** Most announcing slots tracked; far above what one immutable-tip window holds. */
    static final int MAX_SLOTS = LeiosOfferDiscipline.MAX_TRACKED_POINTS;

    /**
     * Slots of history kept behind the highest announced slot: {@code maxAnnouncementAgeRecv}
     * (600s at 1s/slot), well above any legitimate vote deadline plus skew, and 70x tighter than
     * Mainnet's 12h immutable-tip lag.
     */
    static final long MAX_VOTE_RETENTION_SLOTS = 600L;

    /**
     * Largest voter id admitted to a slot's {@link BitSet}. Seats are Word16 on the wire, so this
     * is generous headroom; anything beyond (or negative) is refused without allocating.
     */
    static final int MAX_VOTER_ID = 1_000_000;

    private final java.util.HashMap<java.nio.ByteBuffer, Long> slotOfRb = new java.util.HashMap<>();
    private final TreeMap<Long, java.util.Set<java.nio.ByteBuffer>> rbsBySlot = new TreeMap<>();
    private final TreeMap<Long, BitSet> seatsBySlot = new TreeMap<>();

    /** The highest announced slot seen on this connection ({@code Long.MIN_VALUE} until one is). */
    private long maxSlot = Long.MIN_VALUE;

    /** Record an announcement that goes out; one that names no parsable RB header is ignored. */
    void announced(DemoLeiosNotify.BlockAnnouncement announcement, long immutableTipSlot) {
      if (!announcement.hasRbHeader()) {
        return;
      }
      long slot;
      java.nio.ByteBuffer rb;
      try {
        com.zw3rk.bean.network.protocols.chainsync.BlockHeader header =
            com.zw3rk.bean.network.protocols.chainsync.BlockHeader.decode(
                announcement.rbHeader());
        if (!header.isParsed()) {
          return;
        }
        slot = header.slot();
        // The hash votes name (BlockHeader#headerHash: the W49 Dijkstra rule when armed).
        rb = java.nio.ByteBuffer.wrap(header.headerHash());
      } catch (RuntimeException malformed) {
        return;
      }
      announcedRb(rb, slot, immutableTipSlot);
    }

    /** Record one announced RB hash at its slot; the shared core of {@link #announced}. */
    void announcedRb(java.nio.ByteBuffer rb, long slot, long immutableTipSlot) {
      if (slot > maxSlot) {
        maxSlot = slot;
      }
      if (slotOfRb.putIfAbsent(rb, slot) == null) {
        rbsBySlot.computeIfAbsent(slot, k -> new java.util.HashSet<>()).add(rb);
        while (rbsBySlot.size() > MAX_SLOTS) {
          forget(rbsBySlot.firstKey());
        }
      }
      prune(immutableTipSlot);
    }

    /** Whether {@code vote} may go out now, recording it when it may. */
    Verdict admit(DemoLeiosNotify.Vote vote, long immutableTipSlot) {
      prune(immutableTipSlot);
      Long slot = slotOfRb.get(java.nio.ByteBuffer.wrap(vote.rbHash()));
      if (slot == null) {
        return Verdict.UNANNOUNCED;
      }
      int voterId = vote.voterId();
      if (voterId < 0 || voterId > MAX_VOTER_ID) {
        // Fail closed without touching a BitSet: setting a huge bit would allocate a giant array
        // (the heap-bomb shape), and a negative/huge seat is never a legitimate Word16 voter.
        return Verdict.REPEATED;
      }
      BitSet seats = seatsBySlot.computeIfAbsent(slot, k -> new BitSet());
      if (seats.get(voterId)) {
        return Verdict.REPEATED;
      }
      seats.set(voterId);
      return Verdict.SEND;
    }

    /**
     * Forget what lies below {@code max(immutableTipSlot, maxSlot - MAX_VOTE_RETENTION_SLOTS)}:
     * upstream judges a vote there too late anyway, and on Mainnet the immutable tip alone would
     * retain nearly half a day of votes.
     */
    private void prune(long immutableTipSlot) {
      long effectiveFloor = immutableTipSlot;
      if (maxSlot != Long.MIN_VALUE) {
        effectiveFloor = Math.max(effectiveFloor, maxSlot - MAX_VOTE_RETENTION_SLOTS);
      }
      while (!rbsBySlot.isEmpty() && rbsBySlot.firstKey() < effectiveFloor) {
        forget(rbsBySlot.firstKey());
      }
      seatsBySlot.headMap(effectiveFloor).clear();
    }

    /** Test seam: the highest announced slot seen so far. */
    long maxSlotForTest() {
      return maxSlot;
    }

    /** Test seam: how many announcing slots are currently retained. */
    int trackedSlotCountForTest() {
      return rbsBySlot.size();
    }

    /** Test seam: how many slots currently have a recorded seat set. */
    int trackedSeatSlotCountForTest() {
      return seatsBySlot.size();
    }

    private void forget(long slot) {
      java.util.Set<java.nio.ByteBuffer> rbs = rbsBySlot.remove(slot);
      if (rbs != null) {
        for (java.nio.ByteBuffer rb : rbs) {
          slotOfRb.remove(rb);
        }
      }
      seatsBySlot.remove(slot);
    }
  }

  private final class Subscription implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private final Queue<DemoLeiosNotify> seed;
    private volatile NotificationNode cursor;
    private volatile boolean dropped;

    /** The appended weight at which this subscription started, plus the weight it has taken. */
    private volatile long consumed;

    private final AtomicBoolean released = new AtomicBoolean();

    /** The LeiosNotify this subscriber speaks; {@link WireGeneration#W41} adds the discipline. */
    private final WireGeneration wire;

    /**
     * W41: every point announced on this connection, with the parts offered on it ({@code
     * OFFERED_BODY}, {@code OFFERED_CLOSURE}); upstream's {@code olnAnnounced}. Pruned to the
     * immutable tip and bounded. Serving thread only.
     */
    private final TreeMap<DemoPoint, Integer> announcedHere =
        new TreeMap<>(LeiosOfferDiscipline.POINT_ORDER);

    /** W41: the slot {@link #announcedHere} is pruned up to. */
    private long prunedTo;

    /**
     * W41: offers of the parts this store already held when their announcement went out on this
     * connection, sent before the next log entry (upstream re-emits them from the database when an
     * announcement arrives, {@code writeEbPoint}, {@code LeiosDemoLogic.hs:1827-1832}).
     */
    private final ArrayDeque<HeldPart> heldOffers = new ArrayDeque<>();

    /** W41+: vote batches passed over by {@link #nextEbClassOrDeferredVotes}, oldest first. */
    private final ArrayDeque<NotificationNode> deferredVotes = new ArrayDeque<>();

    /** Own batches in {@link #deferredVotes}; the own-first pass is skipped when there are none. */
    private int ownDeferred;

    /**
     * W49: the vote discipline of this connection's receiver. Serving thread only. See {@link
     * #disciplineW49}.
     */
    private final W49VoteDiscipline w49Votes = new W49VoteDiscipline();

    /** W41+: EB-class messages sent since the last vote batch (see {@link #MAX_EB_RUN}). */
    private int ebRun;

    /**
     * Own announcements to send first on this connection (backhaul replay), newest first; each goes
     * through {@link #announce}, so its held offers follow and a repeat of one is dropped.
     */
    private final ArrayDeque<ReplayEntry> replay;

    private Subscription(
        Queue<DemoLeiosNotify> seed,
        NotificationNode cursor,
        long baseline,
        WireGeneration wire,
        ArrayDeque<ReplayEntry> replay,
        boolean replaying) {
      this.replay = replay;
      this.replaying = replaying;
      this.seed = seed;
      this.cursor = cursor;
      this.consumed = baseline;
      this.wire = java.util.Objects.requireNonNull(wire, "wire");
    }

    /** Count the release exactly once, whether it comes from drop() or close(). */
    private void markReleased() {
      if (released.compareAndSet(false, true)) {
        subscriptionsClosed.incrementAndGet();
      }
    }

    private long consumedUpTo() {
      return consumed;
    }

    private boolean finished() {
      return dropped || cursor == null;
    }

    /** Called from an appender: release the cursor of a subscriber that fell too far behind. */
    private void drop() {
      dropped = true; // before the release, so next() cannot re-pin the log unnoticed
      markReleased();
      cursor = null;
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      while (true) {
        DemoLeiosNotify message = nextUndisciplined();
        if (!wire.atLeast(WireGeneration.W49)) {
          return message;
        }
        DemoLeiosNotify kept = disciplineW49(message);
        if (kept != null) {
          return kept;
        }
      }
    }

    /**
     * W49: hold what goes out on this connection to the rules its receiver enforces per connection
     * ({@code checkLeiosVotes}, ouroboros-consensus {@code a65b396b} {@code
     * MiniProtocol/LeiosNotify/Client/State.hs:469-480}). A vote must name an RB whose announcement
     * went out on THIS connection ({@code lnpsAnnouncedRbHashes}, {@code :337-340}), and at most one
     * vote per (election slot, seat) goes out on it ({@code lnpsVotes}); either violation makes the
     * receiver throw and drop the whole connection. Bean's vote seed (votes only), its backhaul
     * replay, and the echo of its own vote coming back from a peer could each break one of them
     * (w49devnet run 20261204-214052: 27 cardano-node disconnects, {@code ExnLeiosRepeatedVote} and
     * {@code ExnLeiosVoteWithoutAnnouncement}). Upstream's server never does: it relays one log in
     * which an announcement precedes its votes and each vote appears once. Returns {@code message}
     * itself, a batch holding only the votes that may go out, or {@code null} when none may.
     */
    private DemoLeiosNotify disciplineW49(DemoLeiosNotify message) {
      long immutableTip = offerLead.immutableTipSlot().getAsLong();
      if (message instanceof DemoLeiosNotify.BlockAnnouncement announcement) {
        w49Votes.announced(announcement, immutableTip);
        return message;
      }
      if (!(message instanceof DemoLeiosNotify.Votes votes)) {
        return message;
      }
      List<DemoLeiosNotify.Vote> kept = new ArrayList<>(votes.votes().size());
      for (DemoLeiosNotify.Vote vote : votes.votes()) {
        switch (w49Votes.admit(vote, immutableTip)) {
          case SEND -> kept.add(vote);
          case UNANNOUNCED -> votesWithheldUnannounced.incrementAndGet();
          case REPEATED -> votesWithheldRepeated.incrementAndGet();
        }
      }
      if (kept.size() == votes.votes().size()) {
        return message;
      }
      return kept.isEmpty() ? null : new DemoLeiosNotify.Votes(kept);
    }

    private DemoLeiosNotify nextUndisciplined() throws InterruptedException {
      if (replaying) {
        DemoLeiosNotify replayed = nextReplaying();
        if (replayed != null) {
          return replayed;
        }
      }
      DemoLeiosNotify seeded = seed.poll();
      if (seeded != null) {
        // A seeded batch is a genuine delivery: count it, or `votes-served` under-reports
        // exactly when the vote seed is doing its job.
        if (seeded instanceof DemoLeiosNotify.Votes votes) {
          votesServed.addAndGet(votes.votes().size());
        }
        return seeded;
      }
      while (true) {
        if (wire != WireGeneration.W36) {
          DemoLeiosNotify starved = starvedVote();
          if (starved != null) {
            return starved;
          }
        }
        HeldPart held = heldOffers.poll();
        if (held != null) {
          ebRun++;
          DemoLeiosNotify offer = offer(held.point(), held.part());
          if (offer != null) {
            traceEbLag(
                held.part() == OFFERED_BODY ? "body offer (held)" : "closure offer (held)",
                held.point(),
                held.appendedNanos());
            return offer;
          }
          continue;
        }
        if (wire != WireGeneration.W36) {
          DemoLeiosNotify ahead = nextEbClassOrDeferredVotes();
          if (ahead != null) {
            return ahead;
          }
        }
        DemoLeiosNotify presented = present(take());
        if (presented != null) {
          return presented;
        }
      }
    }

    /**
     * The backhaul replay. A replayed own announcement is EB-class. Per call, in order: one vote
     * batch if {@link #MAX_EB_RUN} EB-class messages went out in a row; a held offer (of a live or
     * a replayed announcement); a LIVE EB-class message already linked in the log (non-blocking);
     * the next replayed announcement, newest first (dropped if it has aged out by now); a deferred
     * live vote batch; a seeded vote batch. So the replay is behind fresh EB-class traffic but
     * cannot be postponed forever by steady live votes. {@code null} when the replay is spent,
     * which hands over to the ordinary path.
     */
    private DemoLeiosNotify nextReplaying() {
      while (!replay.isEmpty() || !seed.isEmpty()) {
        if (ebRun >= MAX_EB_RUN) {
          DemoLeiosNotify vote = starvedVote();
          if (vote == null) {
            vote = pollSeed();
          }
          if (vote != null) {
            ebRun = 0;
            return vote;
          }
        }
        HeldPart held = heldOffers.poll();
        if (held != null) {
          ebRun++;
          DemoLeiosNotify offer = offer(held.point(), held.part());
          if (offer != null) {
            return offer;
          }
          continue;
        }
        // Live EB-class messages first. Deliberately NOT the deferred live votes: under steady peer
        // votes one is always linked, which would postpone the replay forever.
        DemoLeiosNotify live = scanLog(false);
        if (live != null) {
          return live;
        }
        // A replayed announcement is EB-class: behind live EB-class, ahead of deferred votes.
        ReplayEntry entry = replay.poll();
        if (entry != null) {
          // Age at SEND time too: the first next() can come long after the subscribe.
          if (clock.getAsLong() - entry.publishedAtMillis()
              > Math.min(
                  OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS, MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS)) {
            continue;
          }
          DemoLeiosNotify announcement = present(entry.node());
          if (announcement != null) {
            ebRun++;
            return announcement;
          }
          continue;
        }
        live = pollDeferredVote();
        if (live != null) {
          return live;
        }
        DemoLeiosNotify vote = pollSeed();
        if (vote != null) {
          return vote;
        }
      }
      return null;
    }

    /** The next seeded notification, counted as a delivery when it is a vote batch. */
    private DemoLeiosNotify pollSeed() {
      DemoLeiosNotify seeded = seed.poll();
      if (seeded instanceof DemoLeiosNotify.Votes votes) {
        votesServed.addAndGet(votes.votes().size());
      }
      return seeded;
    }

    /** True when this subscription is a W41+ backhaul replay. */
    private final boolean replaying;

    /**
     * W41+: the next thing to send that is ALREADY in the log, with the EB-class messages (the
     * announcement and the offers) ahead of the vote batches that sit before them.
     *
     * <p>The notify consumer asks for one message per round trip, and a relay's backhaul round
     * trip is ~130-180 ms while vote batches reach the log at about the same rate per second. One
     * FIFO therefore left the announcement and the two offers of a freshly forged EB queued
     * behind however many vote batches (of other EBs) were pending, each costing a full round
     * trip. Votes are not delayed overall: they are only sent after every EB-class message that
     * is already linked. Order is kept within each class, and an announcement still precedes its
     * offers ({@link #offer} drops an offer whose announcement did not go out first), so the
     * discipline is untouched: this only moves announcements and offers EARLIER relative to
     * votes, never later.
     *
     * <p>Only nodes that are already linked are looked at, so this never blocks. Scanned vote
     * batches move to {@link #deferredVotes}, scanned once each; their backlog weight is counted
     * when they are sent, so a subscriber that stops reading is still dropped for lag.
     *
     * @return the message to send, or {@code null} when nothing is ready (the caller blocks)
     */
    private DemoLeiosNotify nextEbClassOrDeferredVotes() {
      return scanLog(true);
    }

    /**
     * The non-blocking log scan behind {@link #nextEbClassOrDeferredVotes}. With {@code
     * takeDeferredVote} false it stops at the end of the linked log WITHOUT releasing a deferred
     * vote batch (a vote still goes out when the K rule demands one), so the caller can place
     * something between the EB-class messages and the votes.
     */
    private DemoLeiosNotify scanLog(boolean takeDeferredVote) {
      while (true) {
        if (dropped) {
          deferredVotes.clear();
          ownDeferred = 0;
          throw new DemoLeiosNotifyServer.SubscriptionDroppedException();
        }
        NotificationNode current = cursor;
        if (current == null) {
          throw new IllegalStateException("notification source used after close");
        }
        NotificationNode node = current.next.getNow(null);
        if (node == null) {
          break;
        }
        cursor = node;
        if (dropped) {
          cursor = null; // an appender dropped us while we were scanning
          deferredVotes.clear();
          ownDeferred = 0;
          throw new DemoLeiosNotifyServer.SubscriptionDroppedException();
        }
        if (node.notification instanceof DemoLeiosNotify.Votes) {
          deferredVotes.add(node);
          if (node.own) {
            ownDeferred++;
          }
          DemoLeiosNotify starved = starvedVote();
          if (starved != null) {
            return starved;
          }
          continue;
        }
        consumed += node.weight;
        DemoLeiosNotify presented = present(node);
        if (presented != null) {
          ebRun++;
          return presented;
        }
      }
      return takeDeferredVote ? pollMergedVotes() : null;
    }

    /**
     * The hard bound against vote starvation: after {@link #MAX_EB_RUN} consecutive EB-class
     * messages, one deferred vote batch goes out if there is one. A relay catching up can link
     * dozens of announcements at once; without this the live votes would wait behind all of them.
     */
    private DemoLeiosNotify starvedVote() {
      return ebRun >= MAX_EB_RUN ? pollDeferredVote() : null;
    }

    /** The oldest deferred vote batch, or {@code null}; resets the EB-class run. */
    private DemoLeiosNotify pollDeferredVote() {
      NotificationNode votes = deferredVotes.poll();
      if (votes == null) {
        return null;
      }
      ebRun = 0;
      if (votes.own) {
        ownDeferred--;
      }
      consumed += votes.weight;
      DemoLeiosNotify.Votes batch = (DemoLeiosNotify.Votes) votes.notification;
      votesServed.addAndGet(batch.votes().size());
      return batch;
    }

    /**
     * The vote message sent once every linked EB-class message has gone out ({@link #scanLog}), or
     * {@code null}; resets the EB-class run.
     *
     * <p>Before W49 this is {@link #pollDeferredVote}, unchanged. Under W49 it is one message
     * of up to {@link DemoLeiosNotify#MAX_VOTES_W49} votes: this node's own batches first, then the
     * forwarded ones oldest first, each batch whole and each class in its own order. Measured on
     * magic-164 (2026-12-09, darwin-2): the consumer keeps ~8 requests outstanding and every batch
     * here holds one vote, so a link moved ~8 votes per round trip. At the vote deadline ~50 other
     * pools' votes are queued, and our 20, cast a few ms later, reached the relays 52-104 ms (p50)
     * after the cast, about when quorum forms; over the LAN to darwin-5 the same queue cost 3 ms.
     * Upstream aggregates a certificate once, at its first quorum crossing, so a vote that arrives
     * later is never in that certificate. Merging up to the frozen cap moves 16 votes per request
     * instead of one, and own-first puts ours on the wire, and into each receiver's serial
     * verification, ahead of the forwarded burst.
     *
     * <p>Only this path merges: here every announcement linked before the deferred votes has been
     * sent, so {@link #disciplineW49} withholds nothing it would not have withheld before. The
     * starvation and replay paths ({@link #starvedVote}, {@link #nextReplaying}) may still have an
     * announcement to send, and keep one batch per message. Merging changes no vote: the
     * discipline still checks each one, and the backlog weight is counted as before.
     */
    private DemoLeiosNotify pollMergedVotes() {
      if (!MERGE_VOTE_BATCHES || !wire.atLeast(WireGeneration.W49)) {
        return pollDeferredVote();
      }
      if (deferredVotes.isEmpty()) {
        return null;
      }
      ebRun = 0;
      List<DemoLeiosNotify.Vote> merged = new ArrayList<>(DemoLeiosNotify.MAX_VOTES_W49);
      if (ownDeferred == 0 || mergeDeferred(merged, true)) {
        mergeDeferred(merged, false); // forwarded votes only behind every own vote
      }
      votesServed.addAndGet(merged.size());
      return new DemoLeiosNotify.Votes(merged);
    }

    /**
     * Move whole deferred batches of one class ({@code own} or forwarded), oldest first, into
     * {@code merged} until the next would exceed the W49 cap. The first batch always goes, so a
     * message is never empty; a batch never splits, so each keeps its order and its weight. The
     * forwarded pass runs only once no own batch is left, so it stops within the first 16 nodes;
     * the own pass walks the deque only while own batches are deferred.
     *
     * @return whether every deferred batch of that class was taken
     */
    private boolean mergeDeferred(List<DemoLeiosNotify.Vote> merged, boolean own) {
      for (java.util.Iterator<NotificationNode> it = deferredVotes.iterator(); it.hasNext(); ) {
        NotificationNode node = it.next();
        if (node.own != own) {
          continue;
        }
        List<DemoLeiosNotify.Vote> votes = ((DemoLeiosNotify.Votes) node.notification).votes();
        if (!merged.isEmpty() && merged.size() + votes.size() > DemoLeiosNotify.MAX_VOTES_W49) {
          return false;
        }
        it.remove();
        if (own) {
          ownDeferred--;
        }
        consumed += node.weight;
        merged.addAll(votes);
        if (own && ownDeferred == 0) {
          return true;
        }
      }
      return true;
    }

    /** {@code message}, after reporting an EB-class message that goes out (default off). */
    private DemoLeiosNotify traced(
        String kind, DemoPoint point, NotificationNode node, DemoLeiosNotify message) {
      if (message != null) {
        traceEbLag(kind, point, node.appendedNanos);
      }
      return message;
    }

    /** The next log entry, blocking until there is one. */
    private NotificationNode take() throws InterruptedException {
      NotificationNode current = cursor;
      if (dropped) {
        throw new DemoLeiosNotifyServer.SubscriptionDroppedException();
      }
      if (current == null) {
        throw new IllegalStateException("notification source used after close");
      }
      NotificationNode node;
      try {
        // Interruptible by contract: a notify responder parked here on an idle relay is woken by
        // the interrupt its server sends on peer disconnect (task #26).
        node = current.next.get();
      } catch (ExecutionException impossible) {
        throw new IllegalStateException(
            "the notification log never completes exceptionally", impossible);
      }
      cursor = node;
      if (dropped) {
        cursor = null; // an appender dropped us while we were taking this node
        throw new DemoLeiosNotifyServer.SubscriptionDroppedException();
      }
      consumed += node.weight;
      // Count only what a subscriber genuinely consumed. This is the number that distinguishes a
      // peer that pulls from one that merely connected.
      if (node.notification instanceof DemoLeiosNotify.Votes votes) {
        votesServed.addAndGet(votes.votes().size());
      }
      return node;
    }

    /**
     * What this subscriber is sent for {@code node}, or {@code null} for nothing. W36: every
     * notification as it is, except an announcement, which that wire never carried from here. W41:
     * an announcement once per point, and an offer only as {@link #offer} allows.
     */
    private DemoLeiosNotify present(NotificationNode node) {
      DemoLeiosNotify notification = node.notification;
      if (notification == null) {
        return null; // a delivery-only node: the local observer's, nothing to serve
      }
      if (wire == WireGeneration.W36) {
        if (notification instanceof DemoLeiosNotify.BlockAnnouncement) {
          return null;
        }
        // W50: a closure offer logged before its EB body arrived (or since found short against
        // it) is suppressed at delivery time, not only at deposit — consensus#2513.
        if (notification instanceof DemoLeiosNotify.BlockTxsOffer t
            && !holdsFullClosure(t.point())) {
          return null;
        }
        return notification;
      }
      return switch (notification) {
        case DemoLeiosNotify.BlockAnnouncement announcement ->
            announce(node.announced, announcement, node.appendedNanos);
        case DemoLeiosNotify.BlockOffer o ->
            traced("body offer", o.point(), node, offer(o.point(), OFFERED_BODY));
        case DemoLeiosNotify.BlockTxsOffer t ->
            traced("closure offer", t.point(), node, offer(t.point(), OFFERED_CLOSURE));
        default -> notification;
      };
    }

    /**
     * W41: send an announcement the first time its point comes up on this connection, and queue
     * offers of the parts already held (upstream's queue view records the point as announced in the
     * step that enqueues the announcement, {@code NodeToNode.hs:794-806}). An announcement below
     * the immutable tip is not sent: it is far older than the 600 s a receiver accepts ({@code
     * maxAnnouncementAgeRecv}, {@code LeiosDemoLogic.hs:2079-2080, 2326-2327}), and this store has
     * no wall clock to apply upstream's 300 s send bound with.
     */
    private DemoLeiosNotify announce(
        DemoPoint point, DemoLeiosNotify.BlockAnnouncement announcement, long appendedNanos) {
      prune();
      if (point == null || point.slot() < prunedTo || announcedHere.containsKey(point)) {
        return null;
      }
      announcedHere.put(point, 0);
      while (announcedHere.size() > MAX_RETAINED_EBS) {
        announcedHere.pollFirstEntry();
      }
      if (ebs.containsKey(point)) {
        heldOffers.add(new HeldPart(point, OFFERED_BODY, appendedNanos));
      }
      if (holdsFullClosure(point)) {
        heldOffers.add(new HeldPart(point, OFFERED_CLOSURE, appendedNanos));
      }
      traceEbLag("announcement", point, appendedNanos);
      return announcement;
    }

    /**
     * W41: the offer of {@code part} of {@code point}, or {@code null} when it may not go out: its
     * announcement did not go out on this connection, this part was offered on it already, the lead
     * does not hold, or the store no longer holds the part. Upstream drops such an offer ({@code
     * offer}, {@code NodeToNode.hs:886-895}). A body offer states the reference-list size.
     */
    private DemoLeiosNotify offer(DemoPoint point, int part) {
      prune();
      Integer parts = announcedHere.get(point);
      if (parts == null || (parts & part) != 0) {
        return null;
      }
      OfferLead lead = offerLead;
      if (!LeiosOfferDiscipline.mayOffer(
          point.slot(), lead.immutableTipSlot().getAsLong(), lead.minOfferLead())) {
        offersHeldByLead.incrementAndGet(); // W43-OPS-2: the lead decision, counted where taken
        return null;
      }
      DemoLeiosNotify message;
      if (part == OFFERED_BODY) {
        DemoLeiosFetch.Block eb = ebs.get(point);
        if (eb == null) {
          return null; // evicted since: an offer would promise a body this store cannot serve
        }
        EbSizes sizes = ebSizes.get(point);
        long offered = sizes == null ? LeiosOfferDiscipline.offeredSize(eb) : sizes.offeredSize();
        message = new DemoLeiosNotify.BlockOffer(point, offered);
      } else {
        if (!holdsFullClosure(point)) {
          return null; // W50: never offer a partial closure (consensus#2513)
        }
        message = new DemoLeiosNotify.BlockTxsOffer(point);
      }
      announcedHere.put(point, parts | part); // recorded as it goes out, as upstream's recordOffer
      offersSent.incrementAndGet();
      return message;
    }

    /**
     * W41: drop what lies below the immutable tip ({@code pruneAnnounced}, {@code
     * NodeToNode.hs:867-876}). Nothing there is offered anyway: the lead holds offers above it.
     */
    private void prune() {
      long tip = offerLead.immutableTipSlot().getAsLong();
      if (tip > prunedTo) {
        prunedTo = tip;
        announcedHere.headMap(LeiosOfferDiscipline.floor(tip)).clear();
      }
    }

    @Override
    public void close() {
      markReleased();
      cursor = null; // release the retained log tail promptly; the subscription is done
    }
  }
}
