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
      return sb.toString();
    }
  }

  private record Entry(long slot, ForgeBodyKey key, Built built) {}

  private final long prebuildMs;
  private final LongFunction<ForgeBodyKey> keyAt;
  private final LongFunction<Built> compute;
  private final Stats stats;
  private final AtomicReference<Entry> entry = new AtomicReference<>();
  private final AtomicLong inflightSlot = new AtomicLong(Long.MIN_VALUE);
  private volatile String lastStatus = "off";
  private ExecutorService executor; // lazily created, guarded by this
  private final java.util.concurrent.Executor runner; // null in production: the lazy worker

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
  ForgeBodyPrebuild(
      long prebuildMs,
      LongFunction<ForgeBodyKey> keyAt,
      LongFunction<Built> compute,
      Stats stats,
      java.util.concurrent.Executor runner) {
    this.runner = runner;
    this.prebuildMs = Math.max(0L, prebuildMs);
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

  /** Start a pre-build for {@code slot} on the dedicated thread; returns at once. */
  public void prebuild(long slot) {
    if (!enabled() || !inflightSlot.compareAndSet(Long.MIN_VALUE, slot)) {
      return;
    }
    try {
      (runner != null ? runner : executor()).execute(() -> prebuildNow(slot));
    } catch (RuntimeException e) {
      inflightSlot.set(Long.MIN_VALUE);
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

  /** The pre-build itself, synchronously: what the worker runs, and what tests call directly. */
  public void prebuildNow(long slot) {
    inflightSlot.set(slot);
    try {
      ForgeBodyKey before = keyAt.apply(slot);
      if (before == null) {
        return;
      }
      Built built = compute.apply(slot);
      if (built == null) {
        return;
      }
      // The world may have moved while we packed: store only a body whose inputs are unchanged.
      if (!before.equals(keyAt.apply(slot))) {
        return;
      }
      entry.set(new Entry(slot, before, built));
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "forge pre-build for slot " + slot + " failed: " + e);
    } finally {
      inflightSlot.set(Long.MIN_VALUE);
    }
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
    Entry e = entry.getAndSet(null);
    String reason;
    if (e == null) {
      reason = inflightSlot.get() == slot ? "inflight" : "none";
    } else if (e.slot() != slot) {
      // A leftover for another slot: this slot's own pre-build cached nothing.
      reason = "none";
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
    entry.set(null);
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }
}
