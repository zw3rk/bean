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
package com.zw3rk.bean.network.protocols.txsubmission2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The state the tx-submission V2 inbound sessions of one node share: which txids are being fetched
 * from whom, which were just resolved, and each peer's fetch tier. After ouroboros-network {@code
 * 2f1c154f} {@code TxSubmission/Inbound/V2/State.hs} and {@code Registry.hs}.
 *
 * <p><b>Tx table.</b> A txid a peer advertises that is neither in the mempool nor recently resolved
 * gets an entry ({@code handleReceivedTxIds}, {@code State.hs:1569-1747}). A peer may fetch it when
 * it can claim it ({@code txSelectable}, {@code :766-789}): nobody is submitting it, this peer has
 * no attempt on it, fewer than the entry's cap ({@code txInflightMultiplicity}, 2) are attempting
 * it, and either the peer holds the lease or the entry's ready time plus the peer's score delay has
 * passed. A claim leases the entry for {@code interTxSpace} (250 ms) and counts an attempt ({@code
 * claimTx}, {@code :665-675}). So a second advertiser waits out the first claimant's lease, then
 * may fetch in parallel; a lease held past {@code inflightTimeout} while the cap binds raises the
 * cap by one ({@code bumpStuckEntries}, {@code :725-756}). An omitted body releases the lease
 * ({@code handleReceivedTxs}, {@code :1374-1396}); an accepted one moves the txid to the retained
 * set for {@code bufferedTxsMinLifetime} (2 s), and a rejected one releases the lease for the other
 * advertisers ({@code handleSubmittedTxs}, {@code :1408-1527}).
 *
 * <p><b>Tiers.</b> See {@link TxInboundV2Tiers}. A peer joins the salted order once its initial
 * delay has passed ({@code V2.hs:165-172}); a placement runs on every join, leave and rotation
 * ({@code Registry.hs:480-532}).
 *
 * <p><b>Bean differences.</b> No thread of its own: the salt rotates, and the retained set is
 * swept, on the next access after they are due (upstream's counters thread, {@code
 * Registry.hs:183-330}). An entry no peer advertises any more, and nobody attempts or submits, is
 * dropped at once rather than after upstream's doom-and-review grace ({@code State.hs:923-1066}):
 * nobody can claim it either way.
 */
public final class TxInboundV2Registry {

  /** A txid as a map key. */
  public record Key(byte[] id) {
    public Key {
      Objects.requireNonNull(id, "id");
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key k && Arrays.equals(id, k.id);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(id);
    }
  }

  /** What a delivered body is to the shared state. */
  public enum Delivery {
    /** The body answers this peer's claim: hold it for submission. */
    BUFFERED,
    /** The txid was resolved meanwhile, or this peer no longer attempts it: drop the body. */
    LATE
  }

  /** One active tx-table entry ({@code TxEntry}, {@code V2/Types.hs}). */
  private static final class Entry {
    boolean leased;
    long leaseOwner = -1;
    long readyAtNanos; // leased: lease deadline; claimable: when it became claimable
    int attempts;
    int cap;
    boolean inSubmission;
    final Set<Long> advertisers = new HashSet<>();
    // CN176: peers that still hold the txid in their unacknowledged queue (State.hs pifAcksPending)
    final Set<Long> ackPending = new HashSet<>();

    Entry(long now, int cap) {
      this.readyAtNanos = now;
      this.cap = cap;
    }
  }

  private final TxInboundV2Policy policy;
  private final LongSupplier clock;
  private final Predicate<String> localRoot;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final Map<Key, Entry> table = new HashMap<>();
  private final Map<Key, Long> retained = new HashMap<>();
  private final Map<Long, Peer> peers = new LinkedHashMap<>();
  private long generation;
  private long nextRegistration;
  private long rngSeed;
  private long salt;
  private long nextRotationNanos;
  private long nextSweepNanos;

  /**
   * @param policy the decision policy
   * @param clock monotonic nanoseconds (the test seam)
   * @param seed the seed of the salt and jitter generators
   * @param localRoot whether a peer label names a local root, read at each placement and decision,
   *     as upstream reads the governor's flag ({@code pteLocalRoot}, {@code Registry.hs})
   */
  public TxInboundV2Registry(
      TxInboundV2Policy policy, LongSupplier clock, long seed, Predicate<String> localRoot) {
    this.policy = Objects.requireNonNull(policy, "policy");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.localRoot = Objects.requireNonNull(localRoot, "localRoot");
    this.rngSeed = seed;
    long now = clock.getAsLong();
    this.salt = TxInboundV2Tiers.salt(nextSeed());
    this.nextRotationNanos = now + policy.txTierRotationNanos();
    this.nextSweepNanos = now;
  }

  /** The decision policy. */
  public TxInboundV2Policy policy() {
    return policy;
  }

  /** One V2 inbound session's registration and peer-local state. Close it when the session ends. */
  public final class Peer implements AutoCloseable {
    private final long registration;
    private final String label;
    private boolean coinFast;
    private List<Long> novelAt = List.of();
    private long slowGateUntil;
    private boolean slowGateSet;
    private long jitterSeed;
    private double score;
    private long scoreTs;
    private final Map<Key, Entry> advertised = new HashMap<>();
    private final Map<Key, Entry> attempting = new HashMap<>();
    private final Map<Key, Entry> submitting = new HashMap<>();
    // CN176: txids advertised and not yet acknowledged; keeps their entry alive in the table
    private final Map<Key, Entry> ackPending = new HashMap<>();
    private boolean closed;

    private Peer(long registration, String label, long jitterSeed) {
      this.registration = registration;
      this.label = label;
      this.jitterSeed = jitterSeed;
    }

    /** The peer label this registration was made under. */
    public String label() {
      return label;
    }

    /** Leave the registry: release everything this peer holds, and place the tiers. */
    @Override
    public void close() {
      leave(this);
    }
  }

  /** Census of the live peers' standings ({@code TierCensus}, {@code Tier.hs:144-150}). */
  public record Census(int fastByRoot, int fastByCoin, int fastBySource, int slow) {}

  // ----- peers and tiers ---------------------------------------------------------------------

  /** Register a peer in the salted order ({@code joinTiers}). */
  public Peer join(String label) {
    lock.lock();
    try {
      Peer p = new Peer(nextRegistration++, Objects.requireNonNull(label, "label"), nextSeed());
      peers.put(p.registration, p);
      place();
      return p;
    } finally {
      lock.unlock();
    }
  }

  private void leave(Peer p) {
    lock.lock();
    try {
      if (p.closed) {
        return;
      }
      p.closed = true;
      // scrub this peer's contributions (upstream's withPeer bracket, Registry.hs)
      for (Map.Entry<Key, Entry> a : p.attempting.entrySet()) {
        Entry e = a.getValue();
        e.attempts = Math.max(0, e.attempts - 1);
        releaseLeaseOf(e, p);
      }
      for (Map.Entry<Key, Entry> s : p.submitting.entrySet()) {
        Entry e = s.getValue();
        e.inSubmission = false;
        releaseLeaseOf(e, p);
      }
      Set<Key> keys = new HashSet<>(p.advertised.keySet());
      keys.addAll(p.attempting.keySet());
      keys.addAll(p.submitting.keySet());
      keys.addAll(p.ackPending.keySet());
      for (Entry e : p.ackPending.values()) {
        e.ackPending.remove(p.registration);
      }
      p.ackPending.clear();
      p.attempting.clear();
      p.submitting.clear();
      for (Key k : keys) {
        Entry e = p.advertised.remove(k);
        if (e != null) {
          e.advertisers.remove(p.registration);
        }
        collect(k);
      }
      peers.remove(p.registration);
      place();
      signal();
    } finally {
      lock.unlock();
    }
  }

  /** The tier the peer is served on now ({@code effectiveTier}, {@code Tier.hs:55-59}). */
  public TxInboundV2Tiers.Tier effectiveTier(Peer p) {
    lock.lock();
    try {
      return tierOf(p, now());
    } finally {
      lock.unlock();
    }
  }

  private TxInboundV2Tiers.Tier tierOf(Peer p, long now) {
    maybeRotate(now);
    if (localRoot.test(p.label) || p.coinFast) {
      return TxInboundV2Tiers.Tier.FAST;
    }
    return TxInboundV2Tiers.isSource(policy, now, p.novelAt)
        ? TxInboundV2Tiers.Tier.FAST
        : TxInboundV2Tiers.Tier.SLOW;
  }

  /**
   * How long the slow tier's gate still holds the peer's next txid request, {@code 0} when it does
   * not ({@code slowGate}, {@code State.hs:274-279}).
   */
  public long gateWaitNanos(Peer p) {
    lock.lock();
    try {
      long now = now();
      if (tierOf(p, now) == TxInboundV2Tiers.Tier.FAST || !p.slowGateSet) {
        return 0;
      }
      return Math.max(0, p.slowGateUntil - now);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Record a txid request: on the slow tier it sets the gate for the next one, at the cadence
   * jittered by a draw from the peer's own generator ({@code applyRequestTxIdsChoice}, {@code
   * State.hs:369-379}).
   */
  public void noteTxIdRequest(Peer p) {
    lock.lock();
    try {
      long now = now();
      if (tierOf(p, now) == TxInboundV2Tiers.Tier.SLOW) {
        TxInboundV2Tiers.Draw d = TxInboundV2Tiers.nextJitter(p.jitterSeed);
        p.jitterSeed = d.nextSeed();
        p.slowGateUntil = now + TxInboundV2Tiers.slowWaitNanos(policy, d.u());
        p.slowGateSet = true;
      }
    } finally {
      lock.unlock();
    }
  }

  /** The live peers by standing: root first, coin before source ({@code standingOf}). */
  public Census census() {
    lock.lock();
    try {
      long now = now();
      int root = 0;
      int coin = 0;
      int source = 0;
      int slow = 0;
      for (Peer p : peers.values()) {
        if (localRoot.test(p.label)) {
          root++;
        } else if (p.coinFast) {
          coin++;
        } else if (TxInboundV2Tiers.isSource(policy, now, p.novelAt)) {
          source++;
        } else {
          slow++;
        }
      }
      return new Census(root, coin, source, slow);
    } finally {
      lock.unlock();
    }
  }

  private void maybeRotate(long now) {
    if (now - nextRotationNanos >= 0) {
      salt = TxInboundV2Tiers.salt(nextSeed());
      nextRotationNanos = now + policy.txTierRotationNanos();
      place();
    }
  }

  /**
   * Place the tiers: the first {@code txFastPeers} of the non-root peers in the salted order are
   * fast by the coin ({@code placeTiers}, {@code Registry.hs:515-532}).
   */
  private void place() {
    List<TxInboundV2Tiers.Ranked> candidates = new ArrayList<>();
    for (Peer p : peers.values()) {
      if (!localRoot.test(p.label)) {
        candidates.add(new TxInboundV2Tiers.Ranked(p.label, p.registration));
      }
    }
    Set<Long> fast = new HashSet<>();
    for (TxInboundV2Tiers.Ranked r :
        TxInboundV2Tiers.orderFast(policy.txFastPeers(), salt, candidates)) {
      fast.add(r.registration());
    }
    for (Peer p : peers.values()) {
      p.coinFast = fast.contains(p.registration);
    }
  }

  /**
   * Record novel accepted txs: what the mempool accepted from this peer it had from no one else.
   * Not while the coin or a root standing has it fast ({@code State.hs:1431-1441}).
   */
  public void recordAccepted(Peer p, int count) {
    lock.lock();
    try {
      if (!(p.coinFast || localRoot.test(p.label))) {
        p.novelAt = TxInboundV2Tiers.recordNovel(policy, now(), count, p.novelAt);
      }
    } finally {
      lock.unlock();
    }
  }

  // ----- score -------------------------------------------------------------------------------

  /**
   * Apply accept and reject (or penalty) events to the peer's score: drain by elapsed time, forgive
   * {@code scoreAcceptDecrement} per accept, add the rejections, clamp ({@code applyPeerEvents},
   * {@code State.hs:853-881}).
   */
  public void applyEvents(Peer p, int accepted, int rejected) {
    lock.lock();
    try {
      if (rejected == 0 && p.score == 0) {
        return;
      }
      long now = now();
      double drained = currentScore(p, now);
      p.score =
          Math.min(
              policy.scoreMax(),
              Math.max(0, drained - accepted * policy.scoreAcceptDecrement()) + rejected);
      p.scoreTs = now;
    } finally {
      lock.unlock();
    }
  }

  /** The peer's score after decay ({@code currentPeerScore}, {@code State.hs:802-810}). */
  public double score(Peer p) {
    lock.lock();
    try {
      return currentScore(p, now());
    } finally {
      lock.unlock();
    }
  }

  private double currentScore(Peer p, long now) {
    if (p.score == 0 || now <= p.scoreTs) {
      return p.score;
    }
    return Math.max(0, p.score - (now - p.scoreTs) / 1e9 * policy.scoreRate());
  }

  /**
   * The score's claim delay: zero for a drained score, else linear in the score up to {@code
   * maxPeerClaimDelay}, at least 10 ms ({@code peerClaimDelay}, {@code State.hs:820-828}).
   */
  long claimDelayNanos(Peer p, long now) {
    double s = currentScore(p, now);
    if (s == 0) {
      return 0; // a positive score implies a positive scoreMax (the clamp)
    }
    return Math.max(10_000_000L, (long) (s / policy.scoreMax() * policy.maxPeerClaimDelayNanos()));
  }

  // ----- the tx table ------------------------------------------------------------------------

  /**
   * Take a peer's announced txids. A retained or mempool-held txid is resolved at once (and a
   * mempool-held one retained); any other becomes or joins an active entry the peer advertises
   * ({@code handleReceivedTxIds}). Returns the active ones, each txid once, in announcement order.
   */
  public List<TxSubmission2Message.TxIdAndSize> advertise(
      Peer p, List<TxSubmission2Message.TxIdAndSize> ids, Predicate<byte[]> mempoolHas) {
    // the mempool is read outside the lock, as upstream reads its snapshot in its own transaction
    boolean[] inMempool = new boolean[ids.size()];
    for (int i = 0; i < ids.size(); i++) {
      inMempool[i] = mempoolHas.test(ids.get(i).txId());
    }
    lock.lock();
    try {
      long now = now();
      sweep(now);
      List<TxSubmission2Message.TxIdAndSize> active = new ArrayList<>();
      Set<Key> seen = new HashSet<>();
      boolean wake = false;
      for (int i = 0; i < ids.size(); i++) {
        TxSubmission2Message.TxIdAndSize id = ids.get(i);
        Key k = new Key(id.txId());
        if (!seen.add(k)) {
          continue; // a txid announced twice is one entry (State.hs:450-455)
        }
        if (retained.containsKey(k)) {
          continue;
        }
        if (inMempool[i]) {
          retain(k, now);
          wake = true;
          continue;
        }
        Entry e = table.computeIfAbsent(k, x -> new Entry(now, policy.txInflightMultiplicity()));
        e.advertisers.add(p.registration);
        e.ackPending.add(p.registration);
        p.advertised.put(k, e);
        p.ackPending.put(k, e);
        active.add(id);
      }
      if (wake) {
        signal();
      }
      return active;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Claim what this peer may fetch now, in announcement order, until the in-flight byte budget is
   * spent: soft by one tx, so the first tx of a batch is always allowed ({@code
   * pickRequestTxsAction}, {@code State.hs:477-557}). {@code buffered} are the bodies this peer
   * holds; a stuck one may raise its entry's cap first ({@code bumpStuckEntries}).
   */
  public List<TxSubmission2Message.TxIdAndSize> claim(
      Peer p, List<TxSubmission2Message.TxIdAndSize> candidates, Collection<Key> buffered) {
    return claim(p, candidates, buffered, 0);
  }

  /**
   * {@link #claim(Peer, List, Collection)} with {@code inFlightBytes} of this peer's earlier body
   * requests still unanswered: the budget is what they leave ({@code sizeBudget}, {@code
   * State.hs:499-502}), and the soft first tx only while they are below the limit ({@code
   * exceedsBudget}, {@code :554-557}).
   */
  public List<TxSubmission2Message.TxIdAndSize> claim(
      Peer p,
      List<TxSubmission2Message.TxIdAndSize> candidates,
      Collection<Key> buffered,
      long inFlightBytes) {
    lock.lock();
    try {
      long now = now();
      bumpStuck(p, buffered, now);
      long claimDelay = claimDelayNanos(p, now);
      long limit = policy.txsSizeInflightPerPeer();
      long budget = Math.max(0, limit - inFlightBytes);
      long selectedSize = 0;
      List<TxSubmission2Message.TxIdAndSize> claimed = new ArrayList<>();
      for (TxSubmission2Message.TxIdAndSize id : candidates) {
        Key k = new Key(id.txId());
        Entry e = table.get(k);
        if (e == null || p.advertised.get(k) != e || !selectable(p, k, e, claimDelay, now)) {
          continue;
        }
        // CN174: the per-batch cap is hard except for the batch's first tx (State.hs:491-494).
        boolean exceeds =
            (selectedSize != 0 && selectedSize + id.size() > policy.txsSizePerBatch())
                || (selectedSize + id.size() > budget
                    && (selectedSize != 0 || inFlightBytes >= limit));
        if (exceeds) {
          break;
        }
        selectedSize += id.size();
        e.leased = true;
        e.leaseOwner = p.registration;
        e.readyAtNanos = now + policy.interTxSpaceNanos();
        e.attempts++;
        p.attempting.put(k, e);
        claimed.add(id);
      }
      return claimed;
    } finally {
      lock.unlock();
    }
  }

  private boolean selectable(Peer p, Key k, Entry e, long claimDelay, long now) {
    if (e.inSubmission || p.attempting.containsKey(k) || p.submitting.containsKey(k)) {
      return false;
    }
    if (e.attempts >= e.cap) {
      return false;
    }
    if (e.leased && e.leaseOwner == p.registration) {
      return true;
    }
    return e.readyAtNanos + claimDelay - now <= 0;
  }

  private void bumpStuck(Peer p, Collection<Key> buffered, long now) {
    boolean bumped = false;
    for (Key k : buffered) {
      Entry e = table.get(k);
      if (e != null && e.leased && e.attempts >= e.cap && !e.inSubmission) {
        long bumpAt = e.readyAtNanos - policy.interTxSpaceNanos() + policy.inflightTimeoutNanos();
        if (now - bumpAt >= 0) {
          e.cap++;
          bumped = true;
        }
      }
    }
    if (bumped) {
      signal();
    }
  }

  /**
   * How long until a txid of {@code pending} becomes claimable by this peer, or a body of {@code
   * buffered} may bump its cap ({@code nextWakeDelay}, {@code State.hs:627-662}); {@code -1} when
   * neither will by time alone.
   */
  public long nextWakeNanos(Peer p, Collection<Key> pending, Collection<Key> buffered) {
    lock.lock();
    try {
      long now = now();
      long claimDelay = claimDelayNanos(p, now);
      long best = Long.MAX_VALUE;
      for (Key k : pending) {
        Entry e = table.get(k);
        if (e != null) {
          long at = e.readyAtNanos + claimDelay;
          if (at - now > 0) {
            best = Math.min(best, at - now);
          }
        }
      }
      for (Key k : buffered) {
        Entry e = table.get(k);
        if (e != null && e.leased && e.attempts >= e.cap && !e.inSubmission) {
          long at = e.readyAtNanos - policy.interTxSpaceNanos() + policy.inflightTimeoutNanos();
          if (at - now >= 0) {
            best = Math.min(best, Math.max(1, at - now));
          }
        }
      }
      return best == Long.MAX_VALUE ? -1 : best;
    } finally {
      lock.unlock();
    }
  }

  /**
   * A body for a claimed txid arrived ({@code handleReceivedTxs}, {@code State.hs:1286-1365}). A
   * body for a txid resolved meanwhile is late, and a mempool-held one is retained; otherwise it is
   * buffered for submission and the attempt stays until {@link #markSubmitting}.
   */
  public Delivery deliver(Peer p, Key k, boolean inMempool) {
    lock.lock();
    try {
      long now = now();
      Entry e = p.attempting.get(k);
      if (retained.containsKey(k) || e == null || table.get(k) != e) {
        dropAttempt(p, k);
        return Delivery.LATE;
      }
      if (inMempool) {
        dropAttempt(p, k);
        table.remove(k);
        retain(k, now);
        signal();
        return Delivery.LATE;
      }
      return Delivery.BUFFERED;
    } finally {
      lock.unlock();
    }
  }

  /**
   * A claimed body was omitted: release this peer's lease so another advertiser can claim it, drop
   * the attempt, and the peer is done with the txid ({@code handleOmitted}, {@code
   * State.hs:1374-1396}).
   */
  public void omit(Peer p, Key k) {
    lock.lock();
    try {
      dropAttempt(p, k);
      signal();
    } finally {
      lock.unlock();
    }
  }

  private void dropAttempt(Peer p, Key k) {
    Entry e = p.attempting.remove(k);
    if (e != null && table.get(k) == e) {
      e.attempts = Math.max(0, e.attempts - 1);
      releaseLeaseOf(e, p);
    }
    unadvertiseOne(p, k);
  }

  /**
   * Mark a buffered body as entering mempool submission ({@code markSubmittingTxs}, {@code
   * State.hs:1543-1559}). {@code false} when the body cannot be submitted now: another peer is
   * submitting the txid (hold it until that resolves), or the entry is gone (drop it).
   */
  public boolean markSubmitting(Peer p, Key k) {
    lock.lock();
    try {
      Entry e = p.attempting.get(k);
      if (e == null || table.get(k) != e || e.inSubmission) {
        return false;
      }
      p.attempting.remove(k);
      e.attempts = Math.max(0, e.attempts - 1);
      e.inSubmission = true;
      p.submitting.put(k, e);
      return true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Whether a body this peer buffered can no longer be submitted by it: its entry is gone (another
   * peer resolved it) or its attempt was dropped.
   */
  public boolean orphaned(Peer p, Key k) {
    lock.lock();
    try {
      Entry e = p.attempting.get(k);
      return e == null || table.get(k) != e || retained.containsKey(k);
    } finally {
      lock.unlock();
    }
  }

  /**
   * The submission's outcome ({@code handleSubmittedTxs}, {@code State.hs:1408-1527}): accepted
   * moves the txid to the retained set; rejected releases this peer's lease and keeps the entry for
   * its other advertisers. Either way this peer is done with it.
   */
  public void submitted(Peer p, Key k, boolean accepted) {
    lock.lock();
    try {
      long now = now();
      Entry e = p.submitting.remove(k);
      if (e != null && table.get(k) == e) {
        if (accepted) {
          table.remove(k);
        } else {
          e.inSubmission = false;
          releaseLeaseOf(e, p);
        }
      }
      if (accepted) {
        retain(k, now);
      }
      unadvertiseOne(p, k);
      signal();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Whether the peer may acknowledge the txid ({@code txIdAckable}, {@code State.hs:899-921}): it
   * is retained, or the peer no longer advertises it, or its entry is gone. A body this peer still
   * holds is the caller's to submit first.
   */
  public boolean ackable(Peer p, Key k) {
    lock.lock();
    try {
      if (retained.containsKey(k)) {
        return true;
      }
      Entry mine = p.advertised.get(k);
      return mine == null || table.get(k) != mine;
    } finally {
      lock.unlock();
    }
  }

  /**
   * The peer acknowledged these txids: it stops advertising them, and an entry nobody advertises,
   * attempts or submits any more is dropped.
   */
  public void unadvertise(Peer p, Collection<Key> keys) {
    lock.lock();
    try {
      for (Key k : keys) {
        Entry pending = p.ackPending.remove(k); // CN176: acknowledged, no longer a live reference
        if (pending != null) {
          pending.ackPending.remove(p.registration);
        }
        if (!p.attempting.containsKey(k) && !p.submitting.containsKey(k)) {
          unadvertiseOne(p, k);
        }
      }
    } finally {
      lock.unlock();
    }
  }

  /** Release an attempt this peer holds but will not complete (a body it gives up on). */
  public void abandon(Peer p, Key k) {
    lock.lock();
    try {
      dropAttempt(p, k);
      signal();
    } finally {
      lock.unlock();
    }
  }

  private void unadvertiseOne(Peer p, Key k) {
    Entry e = p.advertised.remove(k);
    if (e != null) {
      e.advertisers.remove(p.registration);
    }
    collect(k);
  }

  private void releaseLeaseOf(Entry e, Peer p) {
    if (e.leased && e.leaseOwner == p.registration) {
      e.leased = false;
      e.leaseOwner = -1;
      e.readyAtNanos = now();
    }
  }

  private void collect(Key k) {
    Entry e = table.get(k);
    if (e != null
        && e.advertisers.isEmpty()
        && e.ackPending.isEmpty()
        && e.attempts == 0
        && !e.inSubmission) {
      table.remove(k);
    }
  }

  private void retain(Key k, long now) {
    long until = now + policy.bufferedTxsMinLifetimeNanos();
    retained.merge(k, until, Math::max);
  }

  private void sweep(long now) {
    if (now - nextSweepNanos < 0) {
      return;
    }
    // a quarter of the retention lifetime, between 100 ms and 1 s (Registry.hs:331-340)
    long interval =
        Math.min(1_000_000_000L, Math.max(100_000_000L, policy.bufferedTxsMinLifetimeNanos() / 4));
    nextSweepNanos = now + interval;
    Iterator<Map.Entry<Key, Long>> it = retained.entrySet().iterator();
    while (it.hasNext()) {
      if (now - it.next().getValue() > 0) {
        it.remove();
      }
    }
  }

  // ----- waiting -----------------------------------------------------------------------------

  /** The wake counter: it moves whenever another peer may act on something new. */
  public long generation() {
    lock.lock();
    try {
      return generation;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Wait until the generation moves past {@code seen} or {@code timeoutNanos} elapses ({@code
   * awaitSharedChange}). Returns whether it moved.
   */
  public boolean awaitChange(long seen, long timeoutNanos) throws InterruptedException {
    lock.lock();
    try {
      long left = timeoutNanos;
      while (generation == seen && left > 0) {
        left = changed.awaitNanos(left);
      }
      return generation != seen;
    } finally {
      lock.unlock();
    }
  }

  private void signal() {
    generation++;
    changed.signalAll();
  }

  // ----- introspection for tests -------------------------------------------------------------

  /** Whether the txid is in the retained set. */
  public boolean isRetained(byte[] txId) {
    lock.lock();
    try {
      sweep(now());
      Long until = retained.get(new Key(txId));
      return until != null && now() - until <= 0;
    } finally {
      lock.unlock();
    }
  }

  /** The number of active tx-table entries. */
  public int activeEntries() {
    lock.lock();
    try {
      return table.size();
    } finally {
      lock.unlock();
    }
  }

  /** The number of live peers. */
  public int livePeers() {
    lock.lock();
    try {
      return peers.size();
    } finally {
      lock.unlock();
    }
  }

  private long now() {
    return clock.getAsLong();
  }

  private long nextSeed() {
    rngSeed += 0x9e3779b97f4a7c15L;
    long z = rngSeed;
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return z ^ (z >>> 31);
  }
}
