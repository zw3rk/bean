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
package com.zw3rk.bean.network.mux;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * The node-global egress budget shared by every scheduled N2N connection: ouroboros-network's
 * scheduled egress ({@code network-mux/src/Network/Mux/Egress/Bucket.hs}, {@code Floor.hs}, {@code
 * Egress.hs} at {@code 2f1c154f}) in bean's thread-per-writer mux.
 *
 * <h2>What it mirrors</h2>
 *
 * <ul>
 *   <li>A token bucket at the budget rate (default 250 Mb/s, {@code
 *       ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:119-141}) with a
 *       capacity of two batches (2 × 128 KiB). The state is the instant the bucket is full again; a
 *       request larger than the capacity waits for a full bucket and goes into debt.
 *   <li>Strict priority by {@link EgressTier}: a queued request is served in {@code (rank, ticket)}
 *       order, where the rank is the tier in the top byte and, in the partner, pool and stranger
 *       tiers, a place dealt from a node-local seed and re-dealt every rotation period (599 s).
 *       Local roots and the rest take turns (place 0, FIFO). A connection's tier is asked of its
 *       {@link EgressRule} as it queues, every {@link #TIER_REFRESH_NANOS} while it waits, and in
 *       the grant itself, so a credit spent by another grant moves it before it is served.
 *   <li>The fast path: with nobody queued and the tokens there, a request is served at once
 *       whatever its tier, and charged at the tier its rule answers then.
 *   <li>The floor: 10% of the rate in its own bucket, shared by start-time fair queuing in bytes
 *       across three classes (partner, pool, stranger), FIFO within a class, for queued credited
 *       requests the strict order does not reach. The budget is charged on credit for a floor
 *       grant, so the floor redistributes the budget and never adds to it.
 *   <li>The lanes ({@link EgressLane}): {@link Connection#chargeDirect} takes the node's own
 *       requests on credit after their write; {@link Connection#awaitSlice} serves the
 *       tx-submission bodies from a 15% slice bucket (charged to the budget on credit) or, when the
 *       budget has nobody queued, from the budget's idle capacity; {@link
 *       Connection#awaitScheduled} serves what the node answers, ranked.
 * </ul>
 *
 * <h2>bean deviation: local-root express</h2>
 *
 * With {@link Config#localRootExpress} (bean's default) a request whose rule answers {@link
 * EgressTier#LOCAL_ROOT} does not wait while the budget's debt is small: it is taken on credit like
 * the direct lane, so the producer's own blocks and EBs to its own relays and configured upstreams
 * are not delayed by the budget. The debt express may run up is bounded by {@link
 * #EXPRESS_MAX_DEBT_CAPACITIES} bucket capacities (1 MiB, about 34 ms at 250 Mb/s); beyond it a
 * local root queues at the head of the cascade exactly as upstream, so a local root sending above
 * the budget cannot push the tiers below into an unbounded wait. Off, a local root always queues at
 * the head (upstream: it waits only for tokens, at most one batch of debt).
 *
 * <h2>bean deviation: keep-alive bound</h2>
 *
 * A keep-alive reply ({@link #KEEP_ALIVE}) that has waited {@link #KEEP_ALIVE_MAX_WAIT_NANOS} is
 * served on credit. The peer's keep-alive client allows the reply 60 s ({@code StServer = Just 60},
 * {@code ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/KeepAlive/Codec.hs:108-116} at
 * {@code 2f1c154f}, with a TODO #2505 to make it 10 s); upstream lets a rest peer's keep-alive
 * lapse under saturation ({@code Floor.hs:13-16}). bean bounds the wait at 10 s instead, so neither
 * our own direct-lane debt nor a saturating tier above can make a peer drop us. A reply is a few
 * bytes.
 *
 * <p>All state is guarded by one lock; the rule and the credit buckets it reads are called under
 * it. A waiting request blocks on its own condition and is woken by the request granted ahead of it
 * (the head), by a floor grant (the floor's pick), or by its own timer (tokens due, or a refresh).
 */
public final class EgressBudget {

  /** Two batches of 128 KiB (Configuration.hs:126). */
  public static final int DEFAULT_CAPACITY_BYTES = 2 * 131_072;

  /** The slice lane's reserved share, percent (Configuration.hs:127). */
  public static final int DEFAULT_SLICE_PERCENT = 15;

  /** The floor's share, percent (Configuration.hs:128). */
  public static final int DEFAULT_FLOOR_PERCENT = 10;

  /** How often the order within a tier is re-dealt (Configuration.hs:129). */
  public static final long DEFAULT_ROTATION_PERIOD_NANOS = TimeUnit.SECONDS.toNanos(599);

  /** How often a queued request asks its rule again (Bucket.hs {@code tierRefresh} = 7 s). */
  public static final long TIER_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(7);

  /** Bean's express may run the budget this many bucket capacities into debt, no further. */
  public static final int EXPRESS_MAX_DEBT_CAPACITIES = 4;

  /** The keep-alive mini-protocol (8), whose replies are served within a bound. */
  static final int KEEP_ALIVE = MiniProtocolId.KEEP_ALIVE.number();

  /**
   * The longest a keep-alive reply waits before it is served on credit: 10 s, the reply limit
   * upstream intends ({@code KeepAlive/Codec.hs:115}, TODO #2505) and a sixth of the 60 s it
   * enforces today.
   */
  public static final long KEEP_ALIVE_MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);

  /** Queue-wait bounds the over-counters count against: 1 ms .. 10 s (Bucket.hs waitBounds). */
  static final long[] WAIT_BOUNDS_NANOS = EgressMeter.WAIT_BOUNDS_NANOS;

  private static final int SLOTS = EgressTier.values().length + 1; // + unranked

  /** The scheduler's knobs. */
  public record Config(
      double bytesPerSecond,
      int capacityBytes,
      int slicePercent,
      int floorPercent,
      long rotationPeriodNanos,
      boolean localRootExpress,
      long seed) {

    /** Upstream's defaults at {@code mbps}, with bean's local-root express on. */
    public static Config defaults(double mbps, long seed) {
      return new Config(
          mbps * 1e6 / 8,
          DEFAULT_CAPACITY_BYTES,
          DEFAULT_SLICE_PERCENT,
          DEFAULT_FLOOR_PERCENT,
          DEFAULT_ROTATION_PERIOD_NANOS,
          true,
          seed);
    }

    public Config withLocalRootExpress(boolean on) {
      return new Config(
          bytesPerSecond, capacityBytes, slicePercent, floorPercent, rotationPeriodNanos, on, seed);
    }

    public Config withFloorPercent(int pct) {
      return new Config(
          bytesPerSecond,
          capacityBytes,
          slicePercent,
          pct,
          rotationPeriodNanos,
          localRootExpress,
          seed);
    }

    public Config withRotationPeriodNanos(long nanos) {
      return new Config(
          bytesPerSecond, capacityBytes, slicePercent, floorPercent, nanos, localRootExpress, seed);
    }

    /** The budget in Mb/s. */
    public double mbps() {
      return bytesPerSecond * 8 / 1e6;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Token bucket (pure arithmetic over the full instant; Bucket.hs grantAt / chargeAt)
  // ---------------------------------------------------------------------------------------------

  /** A token bucket whose state is the instant it is full again. Guarded by the budget's lock. */
  static final class TokenBucket {
    final double rate; // bytes/s; <= 0 disables
    final int capacity;
    long fullAt;

    TokenBucket(double rate, int capacity, long now) {
      this.rate = rate;
      this.capacity = capacity;
      this.fullAt = now;
    }

    long accrual(long bytes) {
      return (long) Math.ceil(bytes / rate * 1e9);
    }

    /** The token level at {@code now}, negative in debt. */
    double level(long now) {
      return rate <= 0 ? capacity : capacity - rate * Math.max(0L, fullAt - now) / 1e9;
    }

    /**
     * When {@code need} bytes are there ({@code now} if already); a request over capacity waits for
     * a full bucket.
     */
    long readyAt(long now, int need) {
      if (rate <= 0) {
        return now;
      }
      int target = Math.min(need, capacity);
      return Math.max(now, fullAt - accrual(capacity - target));
    }

    /** Take {@code need} bytes if they are there at {@code now}. */
    boolean tryTake(long now, int need) {
      if (readyAt(now, need) > now) {
        return false;
      }
      charge(now, need);
      return true;
    }

    /** Take without waiting: a short bucket goes into debt, a full one starts from now. */
    void charge(long now, int need) {
      if (rate > 0) {
        fullAt = Math.max(fullAt, now) + accrual(need);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The floor's fair queuing (Floor.hs): start-time fair queuing in bytes over three classes
  // ---------------------------------------------------------------------------------------------

  /** The floor class of a tier number: partner 0, pool 1, stranger 2, otherwise -1. */
  static int floorClass(int tierNumber) {
    if (tierNumber == EgressTier.PARTNER.number()) {
      return 0;
    }
    if (tierNumber == EgressTier.POOL.number()) {
      return 1;
    }
    if (tierNumber == EgressTier.STRANGER.number()) {
      return 2;
    }
    return -1;
  }

  /** The virtual clock in bytes: the start of the last grant and each class's finish. */
  static final class FloorState {
    long virtual;
    final long[] finish = new long[3];

    /** When a grant to the class would start: after its last, not before the present. */
    long startTag(int cls) {
      return Math.max(virtual, finish[cls]);
    }

    /** A grant of {@code need} to the class started at its tag, which becomes the present. */
    void granted(int cls, int need) {
      long s = startTag(cls);
      virtual = s;
      finish[cls] = s + need;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Queue keys, rotation
  // ---------------------------------------------------------------------------------------------

  /** Where a waiter queues: its rank, then when it joined. */
  record Key(long rank, long ticket) implements Comparable<Key> {
    @Override
    public int compareTo(Key o) {
      int c = Long.compare(rank, o.rank);
      return c != 0 ? c : Long.compare(ticket, o.ticket);
    }
  }

  /** A floor waiter's key: its class, then its ticket. */
  record FloorKey(int cls, long ticket) implements Comparable<FloorKey> {
    @Override
    public int compareTo(FloorKey o) {
      int c = Integer.compare(cls, o.cls);
      return c != 0 ? c : Long.compare(ticket, o.ticket);
    }
  }

  /** SplitMix64's finaliser: a well-mixed 64-bit hash. */
  static long mix64(long z) {
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return z ^ (z >>> 31);
  }

  /**
   * Bucket.hs {@code queueRank}: the tier in the top byte and below it the place the rotation deals
   * the bearer for the period containing {@code sinceOrigin}; place 0 for local roots, for the rest
   * and above (they take turns), and without rotation.
   */
  static long queueRank(int tierNumber, long bearerId, long sinceOrigin, long seed, long period) {
    long place = 0;
    if (period > 0
        && tierNumber != EgressTier.LOCAL_ROOT.number()
        && tierNumber < EgressTier.REST.number()) {
      long p = Math.floorDiv(sinceOrigin, period);
      place = mix64(mix64(seed ^ p) ^ bearerId) & 0x00ff_ffffL;
    }
    return ((long) (tierNumber & 0xff) << 24) | place;
  }

  // ---------------------------------------------------------------------------------------------
  // State
  // ---------------------------------------------------------------------------------------------

  private final Config config;
  private final LongSupplier clock;
  private final long origin;
  private final ReentrantLock lock = new ReentrantLock();
  private final TokenBucket budget;
  private final TokenBucket floor; // null without a floor
  private final TokenBucket slice; // null without a slice
  private final FloorState floorState = new FloorState();
  private final TreeMap<Key, Waiter> waiters = new TreeMap<>();
  private final TreeMap<FloorKey, Waiter> floorWaiters = new TreeMap<>();
  private final ArrayDeque<Waiter> sliceWaiters = new ArrayDeque<>();
  private long tickets;
  private long bearers;

  // Counters (guarded by lock), per tier slot (five tiers, unranked last).
  private final long[] tierBytes = new long[SLOTS];
  private final long[] tierGrants = new long[SLOTS];
  private final long[] tierFloorBytes = new long[SLOTS];
  private final long[] tierWaitNanos = new long[SLOTS];
  private final long[] tierWaitsOver = new long[SLOTS * WAIT_BOUNDS_NANOS.length];
  private long expressBytes;
  private long keepAliveBoundBytes;
  private long directBytes;
  private long sliceBytes;
  private long sliceBorrowedBytes;

  public EgressBudget(Config config) {
    this(config, System::nanoTime);
  }

  /** With an injected monotonic clock (nanoseconds), for deterministic tests. */
  public EgressBudget(Config config, LongSupplier clock) {
    if (!(config.bytesPerSecond() > 0)) {
      throw new IllegalArgumentException("egress budget must be positive: " + config);
    }
    this.config = config;
    this.clock = clock;
    long now = clock.getAsLong();
    this.origin = now;
    this.budget = new TokenBucket(config.bytesPerSecond(), config.capacityBytes(), now);
    this.floor =
        config.floorPercent() > 0
            ? new TokenBucket(
                config.bytesPerSecond() * config.floorPercent() / 100.0,
                config.capacityBytes(),
                now)
            : null;
    this.slice =
        config.slicePercent() > 0
            ? new TokenBucket(
                config.bytesPerSecond() * config.slicePercent() / 100.0,
                config.capacityBytes(),
                now)
            : null;
  }

  public Config config() {
    return config;
  }

  /** One line naming the effective schedule, for the boot log. */
  public String describe() {
    return String.format(
        Locale.ROOT,
        "budget=%.1fMb/s capacity=%dB slice=%d%% floor=%d%% rotation=%ds localRootExpress=%s",
        config.mbps(),
        config.capacityBytes(),
        config.slicePercent(),
        config.floorPercent(),
        TimeUnit.NANOSECONDS.toSeconds(config.rotationPeriodNanos()),
        config.localRootExpress());
  }

  /** Register a connection with its rank rule; {@code null} queues it unranked (after all). */
  public Connection register(EgressRule rule) {
    lock.lock();
    try {
      return new Connection(bearers++, rule);
    } finally {
      lock.unlock();
    }
  }

  /** A queued request. */
  private final class Waiter {
    final Connection conn;
    final int need;
    final int protocolId;
    final long ticket;
    final long queuedAt;
    final Condition cond = lock.newCondition();
    Key key;
    int tier;
    FloorKey floorKey; // null when not at the floor
    long nextRefresh;
    boolean granted;

    Waiter(Connection conn, int need, int protocolId, long ticket, long now) {
      this.conn = conn;
      this.need = need;
      this.protocolId = protocolId;
      this.ticket = ticket;
      this.queuedAt = now;
      this.nextRefresh = now + TIER_REFRESH_NANOS;
    }
  }

  /** A connection's handle on the budget. Thread-safe; one per N2N mux. */
  public final class Connection {
    private final long id;
    private final EgressRule rule;
    private volatile int lastTier = EgressTier.UNRANKED_NUMBER;
    private volatile boolean closed;

    private Connection(long id, EgressRule rule) {
      this.id = id;
      this.rule = rule;
    }

    /** The tier its rule last answered (unranked before the first ask or without a rule). */
    public int lastTierNumber() {
      return lastTier;
    }

    /** The budget this connection draws on. */
    public EgressBudget budget() {
      return EgressBudget.this;
    }

    /**
     * Block until {@code bytes} of the scheduled lane are granted, ranked by tier. Returns the
     * nanoseconds waited.
     *
     * @throws MuxException if the connection is closed, or the thread interrupted, while queued
     */
    public long awaitScheduled(int protocolId, int bytes) {
      return acquireScheduled(this, protocolId, bytes);
    }

    /** Block until {@code bytes} of the slice lane are granted. Returns the nanoseconds waited. */
    public long awaitSlice(int protocolId, int bytes) {
      return slice == null ? acquireScheduled(this, protocolId, bytes) : acquireSlice(this, bytes);
    }

    /** The direct lane: {@code bytes} the node's own request wrote, taken on credit. */
    public void chargeDirect(int bytes) {
      lock.lock();
      try {
        budget.charge(clock.getAsLong(), bytes);
        directBytes += bytes;
      } finally {
        lock.unlock();
      }
    }

    /** The connection is gone: every request it has queued fails fast. Idempotent. */
    public void close() {
      closed = true;
      lock.lock();
      try {
        for (Waiter w : waiters.values()) {
          if (w.conn == this) {
            w.cond.signal();
          }
        }
        for (Waiter w : sliceWaiters) {
          if (w.conn == this) {
            w.cond.signal();
          }
        }
      } finally {
        lock.unlock();
      }
    }

    int askTier(long now) {
      int t = rule == null ? EgressTier.UNRANKED_NUMBER : rule.tierAt(now).number();
      lastTier = t;
      return t;
    }

    void charge(long now, int protocolId, int bytes) {
      if (rule != null) {
        rule.charge(now, protocolId, bytes);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The scheduled lane
  // ---------------------------------------------------------------------------------------------

  private static final long GRANTED = Long.MIN_VALUE;
  private static final long ON_SIGNAL = Long.MAX_VALUE;

  /**
   * Serve a scheduled request at once (express, or the fast path with nobody queued) or queue it.
   * Returns the queued waiter, or null when served. Called under the lock.
   */
  private Waiter serveOrQueue(Connection c, int protocolId, int need, long now) {
    int tier = c.askTier(now);
    if (tier == EgressTier.LOCAL_ROOT.number() && expressAllowed(now, need)) {
      express(c, now, protocolId, need, tier, 0L);
      return null;
    }
    // the fast path only with nobody queued: a newcomer never jumps a waiter
    if (waiters.isEmpty() && budget.tryTake(now, need)) {
      c.charge(now, protocolId, need);
      count(tier, need, 0L, false);
      return null;
    }
    Waiter w = new Waiter(c, need, protocolId, tickets++, now);
    place(w, tier, now);
    return w;
  }

  /** Whether express may take {@code need} on credit now without passing the debt bound. */
  private boolean expressAllowed(long now, int need) {
    return config.localRootExpress()
        && budget.level(now) - need >= -(double) EXPRESS_MAX_DEBT_CAPACITIES * budget.capacity;
  }

  private long acquireScheduled(Connection c, int protocolId, int need) {
    lock.lock();
    try {
      long now = clock.getAsLong();
      if (c.closed) {
        throw new MuxException("egress budget: connection closed");
      }
      Waiter w = serveOrQueue(c, protocolId, need, now);
      if (w == null) {
        return 0L;
      }
      try {
        for (; ; ) {
          if (c.closed) {
            throw new MuxException("egress budget: connection closed while queued");
          }
          now = clock.getAsLong();
          if (now >= w.nextRefresh) {
            reAsk(w, now, true);
            w.nextRefresh = now + TIER_REFRESH_NANOS;
          }
          long until = attempt(w, now);
          if (until == GRANTED) {
            return now - w.queuedAt;
          }
          long wake = Math.min(until, w.nextRefresh);
          if (w.protocolId == KEEP_ALIVE) {
            wake = Math.min(wake, w.queuedAt + KEEP_ALIVE_MAX_WAIT_NANOS);
          }
          w.cond.awaitNanos(Math.max(1_000L, wake - now));
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new MuxException("egress budget: interrupted while queued");
      } finally {
        if (!w.granted) {
          leave(w);
        }
      }
    } finally {
      lock.unlock();
    }
  }

  // --- Test seams (package-private): the blocking loop above, one step at a time, so a test with
  // an injected clock can arrange a queue and see who is granted without threads or sleeps.

  /** A request as {@link #acquireScheduled} queues it, or null when it was served at once. */
  Object queueForTest(Connection c, int protocolId, int need) {
    lock.lock();
    try {
      return serveOrQueue(c, protocolId, need, clock.getAsLong());
    } finally {
      lock.unlock();
    }
  }

  /** One attempt of a queued request at the clock's now (a refresh first, if due). */
  boolean attemptForTest(Object queued) {
    lock.lock();
    try {
      Waiter w = (Waiter) queued;
      if (w.granted) {
        return true;
      }
      long now = clock.getAsLong();
      if (now >= w.nextRefresh) {
        reAsk(w, now, true);
        w.nextRefresh = now + TIER_REFRESH_NANOS;
      }
      return attempt(w, now) == GRANTED;
    } finally {
      lock.unlock();
    }
  }

  /** The tier a queued request now waits at. */
  int queuedTierForTest(Object queued) {
    lock.lock();
    try {
      return ((Waiter) queued).tier;
    } finally {
      lock.unlock();
    }
  }

  /** Requests queued on the scheduled lane. */
  int queuedForTest() {
    lock.lock();
    try {
      return waiters.size();
    } finally {
      lock.unlock();
    }
  }

  /** Bean's local-root express: taken on credit, never waiting. */
  private void express(Connection c, long now, int protocolId, int need, int tier, long waited) {
    budget.charge(now, need);
    c.charge(now, protocolId, need);
    expressBytes += need;
    count(tier, need, waited, false);
  }

  /** Queue {@code w} at the place {@code tier} gives it now, and at the floor if credited. */
  private void place(Waiter w, int tier, long now) {
    w.tier = tier;
    w.key =
        new Key(
            queueRank(tier, w.conn.id, now - origin, config.seed(), config.rotationPeriodNanos()),
            w.ticket);
    waiters.put(w.key, w);
    int cls = floor == null ? -1 : floorClass(tier);
    if (cls >= 0) {
      w.floorKey = new FloorKey(cls, w.ticket);
      floorWaiters.put(w.floorKey, w);
    } else {
      w.floorKey = null;
    }
  }

  /** Leave both queues; whoever is now the head or the floor's pick is woken. */
  private void leave(Waiter w) {
    Key head = waiters.isEmpty() ? null : waiters.firstKey();
    waiters.remove(w.key);
    if (w.floorKey != null) {
      floorWaiters.remove(w.floorKey);
    }
    if (w.key.equals(head)) {
      wakeHead();
    }
    wakeFloorPick();
  }

  /**
   * Ask the rule again: if the place differs (the tier, or with {@code redeal} a new period's
   * deal), move there keeping the ticket. Returns whether it moved.
   */
  private boolean reAsk(Waiter w, long now, boolean redeal) {
    int tier = w.conn.askTier(now);
    if (tier == w.tier && !redeal) {
      return false;
    }
    long rank =
        queueRank(tier, w.conn.id, now - origin, config.seed(), config.rotationPeriodNanos());
    if (tier == w.tier && rank == w.key.rank()) {
      return false;
    }
    Key oldHead = waiters.firstKey();
    waiters.remove(w.key);
    if (w.floorKey != null) {
      floorWaiters.remove(w.floorKey);
    }
    place(w, tier, now);
    if (!waiters.firstKey().equals(oldHead)) {
      wakeHead();
    }
    wakeFloorPick();
    return true;
  }

  /** Try to grant {@code w} at {@code now}: GRANTED, an instant to try again, or ON_SIGNAL. */
  private long attempt(Waiter w, long now) {
    // the rule asked again as a grant is about to be made: a request is never served at a tier
    // it no longer has (Bucket.hs tierMoved)
    reAsk(w, now, false);
    if (w.tier == EgressTier.LOCAL_ROOT.number() && expressAllowed(now, w.need)) {
      leave(w);
      w.granted = true;
      express(w.conn, now, w.protocolId, w.need, w.tier, now - w.queuedAt);
      return GRANTED;
    }
    if (w.protocolId == KEEP_ALIVE && now - w.queuedAt >= KEEP_ALIVE_MAX_WAIT_NANOS) {
      // bean's keep-alive bound: the reply goes on credit before the peer gives up on us
      leave(w);
      w.granted = true;
      budget.charge(now, w.need);
      w.conn.charge(now, w.protocolId, w.need);
      keepAliveBoundBytes += w.need;
      count(w.tier, w.need, now - w.queuedAt, false);
      return GRANTED;
    }
    boolean head = waiters.firstKey().equals(w.key);
    boolean pick = w.floorKey != null && floorPick() == w;
    if (head) {
      if (budget.tryTake(now, w.need)) {
        grant(w, now, false);
        return GRANTED;
      }
      long ready = budget.readyAt(now, w.need);
      if (pick) {
        if (floor.tryTake(now, w.need)) {
          floorGrant(w, now);
          return GRANTED;
        }
        ready = Math.min(ready, floor.readyAt(now, w.need));
      }
      return ready;
    }
    if (pick) {
      if (floor.tryTake(now, w.need)) {
        floorGrant(w, now);
        return GRANTED;
      }
      return floor.readyAt(now, w.need);
    }
    return ON_SIGNAL;
  }

  private void grant(Waiter w, long now, boolean fromFloor) {
    w.granted = true;
    leave(w);
    w.conn.charge(now, w.protocolId, w.need);
    count(w.tier, w.need, now - w.queuedAt, fromFloor);
  }

  /** The floor serves {@code w}: the budget pays on credit, the class's virtual time advances. */
  private void floorGrant(Waiter w, long now) {
    budget.charge(now, w.need);
    floorState.granted(w.floorKey.cls(), w.need);
    grant(w, now, true);
  }

  /** Each class's head; the class with the earliest start tag (lower class on a tie). */
  private Waiter floorPick() {
    Waiter best = null;
    long bestTag = Long.MAX_VALUE;
    for (int cls = 0; cls < 3; cls++) {
      Map.Entry<FloorKey, Waiter> e = floorWaiters.ceilingEntry(new FloorKey(cls, Long.MIN_VALUE));
      if (e == null || e.getKey().cls() != cls) {
        continue;
      }
      long tag = floorState.startTag(cls);
      if (tag < bestTag) {
        bestTag = tag;
        best = e.getValue();
      }
    }
    return best;
  }

  private void wakeHead() {
    if (!waiters.isEmpty()) {
      waiters.firstEntry().getValue().cond.signal();
    }
  }

  private void wakeFloorPick() {
    Waiter p = floor == null ? null : floorPick();
    if (p != null) {
      p.cond.signal();
    }
  }

  private void count(int tier, int need, long waited, boolean fromFloor) {
    int t = EgressMeter.tierSlot(tier);
    tierBytes[t] += need;
    tierGrants[t]++;
    if (fromFloor) {
      tierFloorBytes[t] += need;
    }
    tierWaitNanos[t] += waited;
    for (int i = 0; i < WAIT_BOUNDS_NANOS.length && waited > WAIT_BOUNDS_NANOS[i]; i++) {
      tierWaitsOver[t * WAIT_BOUNDS_NANOS.length + i]++;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The slice lane: its own bucket, charged to the budget; or the budget's idle capacity
  // ---------------------------------------------------------------------------------------------

  private long acquireSlice(Connection c, int need) {
    lock.lock();
    try {
      long now = clock.getAsLong();
      if (c.closed) {
        throw new MuxException("egress budget: connection closed");
      }
      if (sliceWaiters.isEmpty() && sliceTake(now, need)) {
        return 0L;
      }
      Waiter w = new Waiter(c, need, MiniProtocolId.TX_SUBMISSION2.number(), tickets++, now);
      sliceWaiters.addLast(w);
      try {
        for (; ; ) {
          if (c.closed) {
            throw new MuxException("egress budget: connection closed while queued");
          }
          now = clock.getAsLong();
          long sleep = TIER_REFRESH_NANOS;
          if (sliceWaiters.peekFirst() == w) {
            if (sliceTake(now, need)) {
              w.granted = true;
              sliceWaiters.removeFirst();
              Waiter next = sliceWaiters.peekFirst();
              if (next != null) {
                next.cond.signal();
              }
              return now - w.queuedAt;
            }
            long ready = slice.readyAt(now, need);
            if (waiters.isEmpty()) {
              ready = Math.min(ready, budget.readyAt(now, need));
            }
            sleep = Math.min(sleep, ready - now);
          }
          w.cond.awaitNanos(Math.max(1_000L, sleep));
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new MuxException("egress budget: interrupted while queued");
      } finally {
        if (!w.granted) {
          boolean wasHead = sliceWaiters.peekFirst() == w;
          sliceWaiters.remove(w);
          Waiter next = sliceWaiters.peekFirst();
          if (wasHead && next != null) {
            next.cond.signal();
          }
        }
      }
    } finally {
      lock.unlock();
    }
  }

  /** The slice's own bytes (charged to the budget on credit), or the idle budget's. */
  private boolean sliceTake(long now, int need) {
    if (slice.tryTake(now, need)) {
      budget.charge(now, need);
      sliceBytes += need;
      return true;
    }
    if (waiters.isEmpty() && budget.tryTake(now, need)) {
      sliceBytes += need;
      sliceBorrowedBytes += need;
      return true;
    }
    return false;
  }

  // ---------------------------------------------------------------------------------------------
  // Counters
  // ---------------------------------------------------------------------------------------------

  /** Cumulative counters, the token level and the queue at an instant. */
  public record Stats(
      long atNanos,
      long[] tierBytes,
      long[] tierGrants,
      long[] tierFloorBytes,
      long[] tierWaitNanos,
      long[] tierWaitsOver,
      long expressBytes,
      long keepAliveBoundBytes,
      long directBytes,
      long sliceBytes,
      long sliceBorrowedBytes,
      double level,
      int[] queuedByTier,
      int sliceQueued) {

    /** Bytes granted on the scheduled lane (every tier, floor and express included). */
    public long scheduledBytes() {
      long s = 0;
      for (long b : tierBytes) {
        s += b;
      }
      return s;
    }

    /** Everything charged to the budget: scheduled, direct and slice. */
    public long chargedBytes() {
      return scheduledBytes() + directBytes + sliceBytes;
    }
  }

  public Stats stats() {
    lock.lock();
    try {
      long now = clock.getAsLong();
      int[] queued = new int[SLOTS];
      for (Waiter w : waiters.values()) {
        queued[EgressMeter.tierSlot(w.tier)]++;
      }
      return new Stats(
          now,
          tierBytes.clone(),
          tierGrants.clone(),
          tierFloorBytes.clone(),
          tierWaitNanos.clone(),
          tierWaitsOver.clone(),
          expressBytes,
          keepAliveBoundBytes,
          directBytes,
          sliceBytes,
          sliceBorrowedBytes,
          budget.level(now),
          queued,
          sliceWaiters.size());
    } finally {
      lock.unlock();
    }
  }

  /**
   * One line for the interval between two snapshots: utilisation of the budget (everything charged
   * to it, over the interval), per tier the bytes granted, floor share, grants and mean wait, then
   * express, direct and slice bytes, and the queue now. Marginal, never cumulative.
   */
  public String describe(Stats prev, Stats cur) {
    double secs = Math.max(1e-9, (cur.atNanos() - prev.atNanos()) / 1e9);
    long charged = cur.chargedBytes() - prev.chargedBytes();
    StringBuilder sb =
        new StringBuilder(
            String.format(
                Locale.ROOT,
                "egress-budget interval=%.0fs util=%.1f%% level=%.0fB",
                secs,
                100.0 * charged / secs / config.bytesPerSecond(),
                cur.level()));
    for (int t = 0; t < SLOTS; t++) {
      long g = cur.tierGrants()[t] - prev.tierGrants()[t];
      if (g == 0 && cur.queuedByTier()[t] == 0) {
        continue;
      }
      long w = cur.tierWaitNanos()[t] - prev.tierWaitNanos()[t];
      sb.append(' ')
          .append(EgressTier.labelOf(t == SLOTS - 1 ? EgressTier.UNRANKED_NUMBER : t))
          .append("={b=")
          .append(cur.tierBytes()[t] - prev.tierBytes()[t])
          .append(" floor=")
          .append(cur.tierFloorBytes()[t] - prev.tierFloorBytes()[t])
          .append(" n=")
          .append(g)
          .append(String.format(Locale.ROOT, " wait=%.2fms", g == 0 ? 0.0 : w / 1e6 / g))
          .append(" queued=")
          .append(cur.queuedByTier()[t])
          .append('}');
    }
    sb.append(" express=")
        .append(cur.expressBytes() - prev.expressBytes())
        .append(" keepAliveBound=")
        .append(cur.keepAliveBoundBytes() - prev.keepAliveBoundBytes())
        .append(" direct=")
        .append(cur.directBytes() - prev.directBytes())
        .append(" slice=")
        .append(cur.sliceBytes() - prev.sliceBytes())
        .append(" borrowed=")
        .append(cur.sliceBorrowedBytes() - prev.sliceBorrowedBytes());
    return sb.toString();
  }
}
