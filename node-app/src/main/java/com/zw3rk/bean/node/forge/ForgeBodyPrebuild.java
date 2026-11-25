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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;

/**
 * One pool's pre-built forge body for the next known leader slot.
 *
 * <p>The block's body (the RB transactions and the EB overflow split) is packed at slot time, which
 * costs ~250 ms under a full mempool and is the whole forge latency. For a leader slot the schedule
 * already knows, {@link #prebuild} runs the SAME computation shortly before the boundary, for the
 * target slot, and stores it under a {@link ForgeBodyKey}. At the slot, {@link #take} returns it
 * only when the key read now equals the key read before the build; otherwise the caller builds
 * fresh, exactly as without this class. Never blocks: a pre-build still running at the boundary is
 * a miss ({@code inflight}).
 *
 * <p>Single-use: {@link #take} removes the entry, so a second consultation for the same slot (the
 * TIP_MOVED re-forge) always builds fresh. Memory is bounded to one entry.
 *
 * <p>Re-arm (plan item 4a, {@link #REARM_PROPERTY}, default off): {@link #prebuild(long,
 * java.time.Instant, java.time.InstantSource)} also arms a watcher on the mempool's reconcile
 * counter ({@link RearmSignal}). When it moves before the boundary and the key of the slot now
 * differs from what is cached or building (and the mempool is reconciled at the tip), the pre-build
 * is requested again. Requests coalesce (one build in flight, one pending follow-up, latest request
 * generation publishes), a slot consumed by {@link #take} is tombstoned (never re-armed, a late
 * worker never publishes), and a re-arm with less time left than a build needs ({@link
 * #REARM_MIN_PROPERTY} or the last measured build) is skipped so the slot packs fresh.
 */
public final class ForgeBodyPrebuild {

  private static final System.Logger LOG = System.getLogger(ForgeBodyPrebuild.class.getName());

  /** System property: milliseconds before the boundary to start the pre-build; 0 disables. */
  public static final String PROPERTY = "cardano.bean.forge.prebuildMs";

  public static final long DEFAULT_PREBUILD_MS = 400L;

  /**
   * System property: also pre-build the Endorser Block with the RB body (default off, plan item 2).
   * Read at each use so a test can toggle it.
   */
  public static final String EB_PROPERTY = "cardano.bean.forge.prebuildEb";

  /** Whether {@link #EB_PROPERTY} asks for the EB to be pre-built (default false). */
  public static boolean ebPrebuildConfigured() {
    return Boolean.getBoolean(EB_PROPERTY);
  }

  /**
   * System property: re-run the pre-build when the mempool reconciles to a new point after a
   * pre-build and before the slot (plan item 4a, default off). Read at each use so a test can
   * toggle it.
   */
  public static final String REARM_PROPERTY = "cardano.bean.forge.prebuildRearm";

  /**
   * System property: the least time (ms) a re-armed build is assumed to need; a re-arm with less
   * time left before the boundary is skipped and the slot packs fresh. The larger of this and the
   * last measured build is used. Default 150 (darwin-2 flood builds measured 134-155 ms).
   */
  public static final String REARM_MIN_PROPERTY = "cardano.bean.forge.prebuildRearmMinMs";

  public static final long DEFAULT_REARM_MIN_MS = 150L;

  /** Whether {@link #REARM_PROPERTY} asks for the re-arm (default false). */
  public static boolean rearmConfigured() {
    return Boolean.getBoolean(REARM_PROPERTY);
  }

  private static long rearmMinMs() {
    try {
      return Math.max(
          0L,
          Long.parseLong(
              System.getProperty(REARM_MIN_PROPERTY, Long.toString(DEFAULT_REARM_MIN_MS))));
    } catch (NumberFormatException e) {
      return DEFAULT_REARM_MIN_MS;
    }
  }

  /**
   * The mempool's reconcile signal (the same counter and blocking wait the pending-block wait's
   * readiness uses), so the re-arm blocks on a publication instead of polling.
   */
  public interface RearmSignal {
    /** Change counter, bumped by every reconciled-point publication. */
    long version();

    /** Block until the counter moves past {@code lastSeen} or the timeout elapses. */
    void await(long lastSeen, java.time.Duration timeout);
  }

  /**
   * A computed body: the RB txs, the EB overflow, and every slot-time effect the computation would
   * have had (log lines, the forge tick line, one-shot flags, run against the live telemetry sink)
   * plus the registration-refusal counts it earned. A pre-build records them; a hit applies them
   * once at the slot; a miss never does.
   *
   * <p>{@code preparedEb} is the opaque, unreserved EB built from {@code ebOverflow} (null when the
   * EB pre-build is off or there is nothing to announce); the wiring that built it is the only
   * consumer, and it re-proves validity at the slot.
   */
  public record Built(
      List<RawTx> txs,
      List<Mempool.Tx> ebOverflow,
      List<java.util.function.Consumer<com.zw3rk.bean.consensus.ForgeTelemetrySink>> effects,
      Mempool.RegistrationRefusals refusalsDelta,
      Object preparedEb) {

    public Built(
        List<RawTx> txs,
        List<Mempool.Tx> ebOverflow,
        List<java.util.function.Consumer<com.zw3rk.bean.consensus.ForgeTelemetrySink>> effects,
        Mempool.RegistrationRefusals refusalsDelta) {
      this(txs, ebOverflow, effects, refusalsDelta, null);
    }
  }

  /**
   * The EB half of a pre-build, supplied by the wiring (the forge package has no Leios dependency).
   */
  public interface EbPrebuilder {
    /**
     * Build the EB for {@code overflow} at {@code slot} without reserving anything; null when there
     * is nothing to announce. Runs on the pre-build thread.
     */
    Object prepare(long slot, List<Mempool.Tx> overflow);

    /**
     * Hand the prepared EB of a pre-build hit to the slot-time announce path, or null (any non-hit
     * forge) to clear a stale one. Runs on the forge thread, before the announce source is read.
     */
    void deliver(Object prepared);
  }

  /** The outcome of consulting the cache: a body (hit) or null with the miss status. */
  public record Take(Built built, String status) {}

  /** Process-wide hit/miss accounting, shared by every pool. */
  public static final class Stats {
    private final AtomicLong hits = new AtomicLong();
    private final Map<String, AtomicLong> misses = new ConcurrentHashMap<>();

    void hit() {
      hits.incrementAndGet();
    }

    void miss(String reason) {
      misses.computeIfAbsent(reason, r -> new AtomicLong()).incrementAndGet();
    }

    private final Map<String, AtomicLong> rearms = new ConcurrentHashMap<>();

    void rearm(String result) {
      rearms.computeIfAbsent(result, r -> new AtomicLong()).incrementAndGet();
    }

    /**
     * Re-arm decisions by result: {@code started} (a rebuild was requested), {@code late} (not
     * enough time left, either at the trigger or when the queued follow-up came up) and {@code
     * dropped} (the follow-up's slot was consumed, or the pre-build closed). Follow-ups that did
     * not run are counted on top of their {@code started}, so rebuilds = started - late(follow-up)
     * - dropped.
     */
    public long rearms(String result) {
      AtomicLong n = rearms.get(result);
      return n == null ? 0L : n.get();
    }

    public long hits() {
      return hits.get();
    }

    public long misses(String reason) {
      AtomicLong n = misses.get(reason);
      return n == null ? 0L : n.get();
    }

    /** Prometheus text for the two counters. */
    public String prometheus() {
      StringBuilder sb = new StringBuilder();
      sb.append("# HELP bean_forge_prebuild_hits_total Forges that reused a pre-built body\n")
          .append("# TYPE bean_forge_prebuild_hits_total counter\n")
          .append("bean_forge_prebuild_hits_total ")
          .append(hits.get())
          .append('\n')
          .append(
              "# HELP bean_forge_prebuild_misses_total Forges that built the body at slot time,"
                  + " by reason\n")
          .append("# TYPE bean_forge_prebuild_misses_total counter\n");
      misses.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(
              e ->
                  sb.append("bean_forge_prebuild_misses_total{reason=\"")
                      .append(e.getKey())
                      .append("\"} ")
                      .append(e.getValue().get())
                      .append('\n'));
      if (!rearms.isEmpty()) {
        sb.append(
                "# HELP bean_forge_prebuild_rearm_total Pre-build re-arms, by result: started"
                    + " (requested), late (too little time), dropped (slot consumed or closed);"
                    + " rebuilds = started - late(follow-up) - dropped\n")
            .append("# TYPE bean_forge_prebuild_rearm_total counter\n");
        rearms.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(
                e ->
                    sb.append("bean_forge_prebuild_rearm_total{result=\"")
                        .append(e.getKey())
                        .append("\"} ")
                        .append(e.getValue().get())
                        .append('\n'));
      }
      return sb.toString();
    }
  }

  private record Entry(long slot, ForgeBodyKey key, Built built) {}

  private final long prebuildMs;
  private final LongFunction<ForgeBodyKey> keyAt;
  private final LongFunction<Built> compute;
  private final Stats stats;
  private final AtomicReference<Entry> entry = new AtomicReference<>();

  /**
   * The slot whose pre-build finished a body and discarded it because its key moved while it
   * computed; {@link #NONE} when none. Read and cleared by {@link #take}.
   */
  private final AtomicLong discarded = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong inflightSlot = new AtomicLong(Long.MIN_VALUE);
  private volatile String lastStatus = "off";
  private ExecutorService executor; // lazily created, guarded by this
  private ExecutorService watcher; // the re-arm watcher thread, lazily created, guarded by this
  private final java.util.concurrent.Executor runner; // null in production: the lazy worker

  // ---- item 4a: re-arm state --------------------------------------------------------------
  private static final long NONE = Long.MIN_VALUE;

  /** Guards the request/pending/inflight transitions below (never held while a build runs). */
  private final Object lock = new Object();

  /** Request generation; every accepted build request takes the next one. Guarded by lock. */
  private long latestGen;

  /** At most one follow-up request, run after the current build. Guarded by lock. */
  private long pendingSlot = NONE;

  /** Highest slot {@link #take} consulted: a consumed slot is never re-armed or published. */
  private volatile long consumedSlot = NONE;

  /** Bumped by every {@link #take}; a build that sees it move before publishing was overtaken. */
  private final AtomicLong takeSeq = new AtomicLong();

  /** The key the in-flight build read before packing; null before it read it. */
  private volatile ForgeBodyKey inflightKey;

  private volatile long lastBuildNanos;

  /** The monotonic source that times a build ({@code lastBuildNanos}); tests inject a fake. */
  private volatile java.util.function.LongSupplier buildNanoSource = System::nanoTime;

  /**
   * Replaces the monotonic source that measures how long a build took. The re-arm's "can a rebuild
   * still finish" test compares the injected slot clock against that measured duration, so a test
   * driving a hand-set clock must also fix the duration; production never calls this.
   */
  public void setBuildNanoSource(java.util.function.LongSupplier source) {
    this.buildNanoSource = java.util.Objects.requireNonNull(source);
  }
  private volatile RearmSignal rearmSignal;

  // ---- item 3: the speculative shadow shares this executor ---------------------------------
  /** Called once per armed slot, right after the plain pre-build was requested; null = none. */
  private volatile ArmHook speculativeArm;

  /** The certifying variant, armed by {@link #armCertifying}; null = none. */
  private volatile ArmHook certifyingArm;

  /** The certifying variant's lead (ms); null = none wired. */
  private volatile java.util.function.LongSupplier certifyingLeadMs;

  /** The plain variant's adaptive lead (sized from this object's own builds). */
  private volatile ForgePrebuildLead lead;

  /** Called when any plain build is requested (a speculative build then stops at a checkpoint). */
  private volatile Runnable plainRequestHook;

  private final java.util.concurrent.CopyOnWriteArrayList<Runnable> closers =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /** What the speculative shadow is told when a slot is armed. */
  @FunctionalInterface
  public interface ArmHook {
    void arm(long slot, java.time.Instant slotStart, java.time.InstantSource clock);
  }

  /** What the re-arm watches: the slot, its boundary, the clock, the last reconcile count seen. */
  private record Armed(
      long slot, java.time.Instant start, java.time.InstantSource clock, long lastSeen) {
    Armed seen(long version) {
      return new Armed(slot, start, clock, version);
    }
  }

  private final AtomicReference<Armed> armed = new AtomicReference<>();
  private final java.util.concurrent.atomic.AtomicInteger watching =
      new java.util.concurrent.atomic.AtomicInteger();
  private volatile boolean closed;

  /**
   * @param prebuildMs lead time before the boundary; {@code <= 0} disables everything
   * @param keyAt reads the current dependency key for a slot, or null when it cannot be read
   * @param compute the body computation for a slot; null result = not eligible, nothing cached
   */
  public ForgeBodyPrebuild(
      long prebuildMs, LongFunction<ForgeBodyKey> keyAt, LongFunction<Built> compute, Stats stats) {
    this(prebuildMs, keyAt, compute, stats, null);
  }

  /**
   * As above, running the pre-build on {@code runner} instead of the worker thread (tests pass a
   * same-thread executor to make the trigger instant deterministic); null keeps the worker.
   */
  public ForgeBodyPrebuild(
      long prebuildMs,
      LongFunction<ForgeBodyKey> keyAt,
      LongFunction<Built> compute,
      Stats stats,
      java.util.concurrent.Executor runner) {
    this.runner = runner;
    this.prebuildMs = Math.max(0L, prebuildMs);
    this.lead = new ForgePrebuildLead(this.prebuildMs);
    this.keyAt = keyAt;
    this.compute = compute;
    this.stats = stats == null ? new Stats() : stats;
  }

  /** The configured lead time from {@link #PROPERTY} (default 400, 0 disables). */
  public static long configuredPrebuildMs() {
    try {
      return Math.max(
          0L, Long.parseLong(System.getProperty(PROPERTY, Long.toString(DEFAULT_PREBUILD_MS))));
    } catch (NumberFormatException e) {
      return DEFAULT_PREBUILD_MS;
    }
  }

  public boolean enabled() {
    return prebuildMs > 0;
  }

  /**
   * How long before the boundary the trigger starts the PLAIN pre-build (ms): its own adaptive
   * lead, never below {@link #prebuildMs}. The certifying variant has its own ({@link
   * #certifyingLeadMs}) and never moves this one.
   */
  public long leadMs() {
    return lead.leadMs();
  }

  /** The certifying variant's lead (ms), or 0 when none is wired. */
  public long certifyingLeadMs() {
    java.util.function.LongSupplier cert = certifyingLeadMs;
    return cert == null ? 0L : cert.getAsLong();
  }

  /** Whether a certifying variant is wired ({@link #onCertifyingArm}). */
  public boolean certifyingWired() {
    return certifyingArm != null;
  }

  /**
   * Arm the certifying variant for {@code slot} (the trigger calls this at the variant's own lead;
   * the variant decides whether the slot is certifiable). Nothing when none is wired or off.
   */
  public void armCertifying(long slot, java.time.Instant slotStart, java.time.InstantSource clock) {
    ArmHook cert = certifyingArm;
    if (enabled() && cert != null) {
      cert.arm(slot, slotStart, clock);
    }
  }

  /** The plain variant's lead estimator (tests and the boot line). */
  public ForgePrebuildLead plainLead() {
    return lead;
  }

  /** Replace the plain variant's lead estimator (tests pin its cap and adaptivity). */
  public void useLeadForTest(ForgePrebuildLead replacement) {
    this.lead = replacement;
  }

  /**
   * The certifying variant (a second worker): {@code arm} is what {@link #armCertifying} runs, and
   * {@code leadMs} its lead, which the trigger uses for that call only.
   */
  public void onCertifyingArm(ArmHook arm, java.util.function.LongSupplier leadMs) {
    this.certifyingArm = arm;
    this.certifyingLeadMs = leadMs;
  }

  public long prebuildMs() {
    return prebuildMs;
  }

  /**
   * The status of the most recent {@link #take}: {@code hit}, {@code miss(<reason>)}, or {@code
   * off}.
   */
  public String lastStatus() {
    return lastStatus;
  }

  /** Wire the mempool's reconcile signal (plan item 4a); without one the re-arm is inactive. */
  public void armRearm(RearmSignal signal) {
    this.rearmSignal = signal;
  }

  /**
   * Item 3: be told each time {@link #prebuild(long, java.time.Instant, java.time.InstantSource)}
   * arms a slot, AFTER the plain request was made (so speculation can never precede it).
   */
  public void onArm(ArmHook hook) {
    this.speculativeArm = hook;
  }

  /** Item 3: be told whenever a plain build is requested, so speculation yields to it. */
  public void onPlainRequest(Runnable hook) {
    this.plainRequestHook = hook;
  }

  /** Item 3: run {@code closer} when this pre-build closes (the shadow unsubscribes). */
  public void onClose(Runnable closer) {
    closers.add(closer);
  }

  /**
   * Item 3 (M1): run a speculative task on THIS pre-build executor, serialized with the plain
   * pre-builds, so shadow mode adds no concurrent CPU load to the pre-build window. The worker is
   * one thread, so a plain build that is in flight or already queued runs before the task starts,
   * and a plain request that arrives while the task runs queues right behind it (it is never
   * dropped; it waits at most the rest of one speculative build). The shadow only submits after the
   * slot's plain pre-build was requested ({@link #onArm}), so the plain build is always ahead in
   * the queue. The task runs inline on the test runner when one is set.
   */
  public void submitSpeculative(Runnable task) {
    try {
      (runner != null ? runner : executor()).execute(task);
    } catch (RuntimeException e) {
      // shut down: speculation is optional
    }
  }

  /** Whether the re-arm will act: pre-build on, flag set, signal wired. */
  public boolean rearmActive() {
    return enabled() && rearmSignal != null && rearmConfigured();
  }

  /** Start a pre-build for {@code slot} on the dedicated thread; returns at once. */
  public void prebuild(long slot) {
    if (!enabled()) {
      return;
    }
    request(slot, false);
  }

  /**
   * As {@link #prebuild(long)}, additionally arming the re-arm for {@code slot}: until {@code
   * slotStart} (read through {@code clock}) a change of the mempool's reconciled point re-runs the
   * pre-build when the key moved and a build can still finish in time. Identical to {@link
   * #prebuild(long)} when the re-arm is inactive.
   */
  public void prebuild(long slot, java.time.Instant slotStart, java.time.InstantSource clock) {
    if (!enabled()) {
      return;
    }
    RearmSignal signal = rearmSignal;
    if (rearmActive() && slot > consumedSlot) {
      armed.set(new Armed(slot, slotStart, clock, signal.version()));
      if (runner == null) {
        startWatcher(slot);
      }
    }
    request(slot, false);
    ArmHook arm = speculativeArm;
    if (arm != null) {
      arm.arm(slot, slotStart, clock);
    }
  }

  /**
   * Accept a build request for {@code slot}. With {@code coalesce} a request that finds a build in
   * flight becomes the one pending follow-up (latest wins); without it the request is dropped, as
   * before the re-arm existed. A slot already consumed by {@link #take} is never started.
   */
  private void request(long slot, boolean coalesce) {
    Runnable yield = plainRequestHook;
    if (yield != null) {
      yield.run(); // a speculative build in flight stops at its next checkpoint
    }
    long gen;
    long busy = NONE;
    final boolean rearm = rearmActive();
    synchronized (lock) {
      if (rearm && slot <= consumedSlot) {
        return;
      }
      final long inflight = inflightSlot.get(); // one read: the test and the log agree
      if (inflight != NONE) {
        if (coalesce) {
          pendingSlot = slot;
          latestGen++;
          return;
        }
        busy = inflight;
        gen = NONE;
      } else {
        gen = ++latestGen;
        inflightSlot.set(slot);
      }
    }
    if (busy != NONE) {
      noteOutcome(slot, "not started: a build for slot " + busy + " is in flight", NONE);
      return;
    }
    try {
      long g = gen;
      (runner != null ? runner : executor()).execute(() -> runLoop(slot, g));
    } catch (RuntimeException e) {
      inflightSlot.set(NONE);
    }
  }

  /**
   * The worker body: build, then run the single coalesced follow-up (if any) until none is left.
   */
  private void runLoop(long slot, long gen) {
    long curSlot = slot;
    long curGen = gen;
    while (true) {
      buildOnce(curSlot, curGen);
      synchronized (lock) {
        long next = pendingSlot;
        pendingSlot = NONE;
        if (next == NONE) {
          inflightSlot.set(NONE);
          return;
        }
        if (next <= consumedSlot || closed) {
          stats.rearm("dropped"); // the slot was taken (or we closed) before the follow-up ran
          inflightSlot.set(NONE);
          return;
        }
        if (!canFinish(next)) {
          stats.rearm("late"); // not enough time left for the follow-up to finish
          inflightSlot.set(NONE);
          return;
        }
        curSlot = next;
        curGen = latestGen;
        inflightSlot.set(curSlot);
      }
    }
  }

  private synchronized ExecutorService executor() {
    if (executor == null) {
      executor =
          Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "forge-prebuild");
                t.setDaemon(true);
                // WS78: node-wide: an unhandled failure halts (task failures are caught and
                // logged).
                t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
                return t;
              });
    }
    return executor;
  }

  /** The pre-build itself, synchronously: what tests call directly (no coalescing). */
  public void prebuildNow(long slot) {
    inflightSlot.set(slot);
    try {
      buildOnce(slot, NONE);
    } finally {
      inflightSlot.set(NONE);
    }
  }

  /**
   * One build. {@code gen} is the request generation (or {@link #NONE} for a direct call): a build
   * whose generation was superseded, or whose slot was consumed by {@link #take} while it ran,
   * never publishes.
   */
  private void buildOnce(long slot, long gen) {
    final boolean rearm = rearmActive();
    long takesAtStart = takeSeq.get();
    final long t0 = System.nanoTime();
    try {
      ForgeBodyKey before = keyAt.apply(slot);
      if (before == null) {
        noteOutcome(slot, "cached nothing: no key (rebuild owed or no tip)", t0);
        return;
      }
      if (rearm) {
        inflightKey = before;
      }
      final long tBuild = buildNanoSource.getAsLong();
      Built built = compute.apply(slot);
      final long buildNanos = buildNanoSource.getAsLong() - tBuild;
      if (rearm) {
        lastBuildNanos = buildNanos;
      }
      if (built != null) {
        lead.record(buildNanos); // a build discarded below ran just as long
      }
      if (built == null) {
        noteOutcome(slot, "cached nothing: not eligible (unarmed, rebuild owed or boundary)", t0);
        return;
      }
      // The world may have moved while we packed: store only a body whose inputs are unchanged.
      ForgeBodyKey after = keyAt.apply(slot);
      if (!before.equals(after)) {
        // E18 (g): the body was computed and thrown away; a take for this slot says so, instead of
        // reporting the same miss(none) as a pre-build that was never requested.
        if (slot > consumedSlot) {
          discarded.set(slot); // a slot already taken has had its answer (miss(inflight))
        }
        noteOutcome(
            slot,
            "cached nothing: moved while building ("
                + (after == null ? "no-key" : before.firstDifference(after))
                + ")",
            t0);
        return;
      }
      if (!rearm) {
        entry.set(new Entry(slot, before, built));
        noteOutcome(slot, "cached", t0);
        return;
      }
      synchronized (lock) {
        if (gen != NONE && gen != latestGen) {
          noteOutcome(slot, "cached nothing: superseded by a newer request", t0);
          return; // a newer request owns this slot's entry
        }
        // Tombstone. A requested build (gen set) never publishes for a consumed slot, even when the
        // take landed before this build read its start state; a direct call keeps the weaker rule
        // (only a take that happened while it ran).
        if (slot <= consumedSlot && (gen != NONE || takeSeq.get() != takesAtStart)) {
          noteOutcome(slot, "cached nothing: the slot was taken first", t0);
          return;
        }
        entry.set(new Entry(slot, before, built));
      }
      noteOutcome(slot, "cached", t0);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "forge pre-build for slot " + slot + " failed: " + e);
    } finally {
      inflightKey = null;
    }
  }

  /**
   * Measure-first instrumentation of the {@code miss(none)} case: one line per pre-build attempt
   * saying whether it cached a body and, if not, why (no key, not eligible, a key component that
   * moved while it built (the slot's take then reports {@code miss(discarded)}), superseded,
   * overtaken, or never started), with the build time. A slot
   * whose forge says {@code prebuilt=miss(none)} and that has no such line was never requested.
   * Logged on the pre-build thread (or the requester's for "not started"), never the forge thread.
   */
  private void noteOutcome(long slot, String outcome, long startNanos) {
    String took =
        startNanos == NONE
            ? ""
            : String.format(
                java.util.Locale.ROOT, " in %.1f ms", (System.nanoTime() - startNanos) / 1e6);
    LOG.log(
        System.Logger.Level.INFO,
        "⚒️  forge pre-build slot="
            + slot
            + " variant=plain lead="
            + leadMs()
            + "ms "
            + outcome
            + took);
  }

  // ---- item 4a: re-arm --------------------------------------------------------------------

  /** Whether a build for {@code slot} can still finish before its boundary (true if unarmed). */
  private boolean canFinish(long slot) {
    Armed a = armed.get();
    if (a == null || a.slot() != slot) {
      return true;
    }
    long needNanos = Math.max(rearmMinMs() * 1_000_000L, lastBuildNanos);
    return java.time.Duration.between(a.clock().instant(), a.start()).toNanos() >= needNanos;
  }

  /**
   * One step of the re-arm watcher: if the mempool's reconcile counter moved since the last step,
   * and the key of the armed slot now differs from what is cached or being built, request a
   * rebuild. The watcher thread calls this after each blocking wait; tests (same-thread runner)
   * call it directly. Cheap when nothing moved. Never blocks.
   */
  public void pumpRearm() {
    RearmSignal signal = rearmSignal;
    Armed a = armed.get();
    if (signal == null || a == null || !rearmActive()) {
      return;
    }
    long slot = a.slot();
    long v = signal.version();
    if (v == a.lastSeen()) {
      return;
    }
    if (!armed.compareAndSet(a, a.seen(v))) {
      return; // re-armed for another slot meanwhile; the new arm starts from its own count
    }
    if (slot <= consumedSlot) {
      return; // consumed-slot tombstone: never re-arm a slot already taken
    }
    ForgeBodyKey now = keyAt.apply(slot);
    // Build only on a mempool reconciled AT the tip: a build between append and reconcile would
    // be discarded by the post-build key check (and the slot-time gate demands the same).
    if (now == null || !now.reconciled().endsWith(":" + now.tip())) {
      return;
    }
    Entry e = entry.get();
    if (e != null && e.slot() == slot && e.key().equals(now)) {
      return;
    }
    ForgeBodyKey building = inflightKey;
    if (inflightSlot.get() == slot && building != null && building.equals(now)) {
      return;
    }
    if (!canFinish(slot)) {
      stats.rearm("late");
      return;
    }
    stats.rearm("started");
    request(slot, true);
  }

  private void startWatcher(long slot) {
    ExecutorService w;
    synchronized (this) {
      if (closed) {
        return;
      }
      if (watcher == null) {
        watcher =
            Executors.newSingleThreadExecutor(
                r -> {
                  Thread t = new Thread(r, "forge-prebuild-rearm");
                  t.setDaemon(true);
                  t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
                  return t;
                });
      }
      w = watcher;
    }
    try {
      w.execute(() -> watch(slot));
    } catch (RuntimeException e) {
      // shut down: nothing to watch
    }
  }

  /**
   * Block on the mempool's reconcile signal until the armed slot's boundary, pumping each change.
   */
  private void watch(long slot) {
    RearmSignal signal = rearmSignal;
    watching.incrementAndGet();
    try {
      while (!closed && slot > consumedSlot && rearmActive()) {
        Armed a = armed.get(); // one immutable read: slot, boundary, clock and count agree
        if (a == null || a.slot() != slot) {
          return;
        }
        long untilNanos = java.time.Duration.between(a.clock().instant(), a.start()).toNanos();
        if (untilNanos <= 0) {
          return;
        }
        signal.await(a.lastSeen(), java.time.Duration.ofNanos(untilNanos));
        try {
          pumpRearm();
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING, "forge pre-build re-arm for slot " + slot + ": " + e);
        }
      }
    } finally {
      watching.decrementAndGet();
    }
  }

  /** Watcher threads currently inside {@code watch} (test hook). */
  int watchingForTest() {
    return watching.get();
  }

  /**
   * Consult the cache at the slot. Removes any entry, so it can be used once. Never waits for a
   * pre-build in flight.
   */
  public Take take(long slot) {
    if (!enabled()) {
      lastStatus = "off";
      return new Take(null, "off");
    }
    if (rearmActive()) {
      synchronized (lock) {
        // Tombstone: this slot is consumed. No re-arm starts for it, a pending follow-up is
        // dropped, and a worker still building it will not publish.
        consumedSlot = Math.max(consumedSlot, slot);
        takeSeq.incrementAndGet();
        if (pendingSlot != NONE && pendingSlot <= slot) {
          pendingSlot = NONE;
        }
      }
    }
    Entry e = entry.getAndSet(null);
    final boolean discardedHere = discarded.getAndSet(NONE) == slot;
    String reason;
    if (e == null) {
      reason = inflightSlot.get() == slot ? "inflight" : discardedHere ? "discarded" : "none";
    } else if (e.slot() != slot) {
      // A leftover for another slot: this slot's own pre-build cached nothing (or discarded it).
      reason = discardedHere ? "discarded" : "none";
    } else {
      ForgeBodyKey now = keyAt.apply(slot);
      String diff = now == null ? "no-key" : e.key().firstDifference(now);
      if (diff == null) {
        stats.hit();
        lastStatus = "hit";
        return new Take(e.built(), "hit");
      }
      reason = diff;
    }
    stats.miss(reason);
    lastStatus = "miss(" + reason + ")";
    return new Take(null, lastStatus);
  }

  /** Drop any cached body and stop the worker thread. */
  public synchronized void close() {
    closed = true;
    for (Runnable closer : closers) {
      try {
        closer.run();
      } catch (RuntimeException e) {
        // closing is best effort
      }
    }
    armed.set(null); // a pending follow-up is left for runLoop to count as dropped
    entry.set(null);
    if (watcher != null) {
      watcher.shutdownNow();
      watcher = null;
    }
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }
}
