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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.forge.ForgeBodyKey;
import com.zw3rk.bean.node.forge.ForgePrebuildLead;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * The CERTIFYING variant of one pool's forge-body pre-build (OWNER 2026-11-03): when the slot about
 * to be led will likely certify its parent's EB, the RB that slot forges carries only the
 * certificate and announces a fresh EB from the held set rebased onto the certified closure. That
 * EB build ran synchronously at the slot (250-360 ms on darwin-2, r26). This class decodes the
 * closure and runs the same build ahead of the boundary, on ONE extra low-priority daemon worker,
 * in parallel with the plain pre-build ({@link com.zw3rk.bean.node.forge.ForgeBodyPrebuild}).
 *
 * <p>The slot still decides: {@code certifyFor} runs as before. If it certifies, the announce path
 * {@link #take takes} this variant (and the plain one is never consulted); if it does not, the
 * plain path takes its own and this one is dropped at the next arm or take. Neither variant ever
 * reserves a transaction: the EB is reserved at the slot, under the notifier monitor, exactly as
 * without a pre-build, so dropping a variant leaks nothing.
 *
 * <p>Validity is the existing pre-build rule: the variant is used only when the dependency key read
 * at the slot equals the one read before the build ({@link ForgeBodyKey#forEbOnly}: tip, reconciled
 * point, mempool generation, epochs, rules, EB caps, reservation view, poison bench), the parent is
 * the same, and the closure the slot holds is byte-for-byte the one decoded ({@link
 * LeiosProducerService#reserveCertifyingAnnouncement(long, byte[],
 * LeiosProducerService.PreparedClosure, Function, java.util.function.BooleanSupplier)}). Anything
 * else is a miss and the slot builds fresh, under the certifying EB budget.
 *
 * <p>Idle unless a certifying slot is coming: the worker is created on the first build, and a slot
 * whose parent the ahead predicate ({@link LeiosProducerService#certifyAheadReason}) rejects costs
 * that predicate and one log line.
 */
final class CertifyingPrebuild {

  private static final System.Logger LOG = System.getLogger(CertifyingPrebuild.class.getName());

  private static final long NONE = Long.MIN_VALUE;

  /** System property: {@code false} turns the certifying variant off (default on). */
  static final String PROPERTY = "cardano.bean.forge.prebuildCertifying";

  /** Whether {@link #PROPERTY} leaves the certifying variant on (default true). */
  static boolean configured() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY, "true").trim());
  }

  /** The parent the slot would certify, or why there is none; evaluated on the trigger thread. */
  record Candidate(byte[] parentHash, String skip) {
    static Candidate skip(String why) {
      return new Candidate(null, why);
    }
  }

  /** Where the candidate parent and its closure come from (the wiring: tip + Leios service). */
  interface Source {
    /** The parent the RB at {@code slot} would certify, or a skip reason. */
    Candidate candidate(long slot);

    /** The parent's held closure, decoded now; null when not held or not decodable. */
    LeiosProducerService.PreparedClosure decode(byte[] parentHash);
  }

  /** A usable pre-built certifying share. */
  record Hit(
      LeiosProducerService.PreparedClosure closure, ProducerWiring.CertifyingPrebuilt built) {}

  /** The outcome of consulting the variant at the slot: a hit, or null with the miss status. */
  record Take(Hit hit, String status) {}

  private record Entry(
      long slot,
      byte[] parentHash,
      ForgeBodyKey key,
      LeiosProducerService.PreparedClosure closure,
      ProducerWiring.CertifyingPrebuilt built) {}

  private final ProducerWiring.CertifyingEb certifyingEb;
  private final Source source;
  private final Executor runner; // null in production: the lazy low-priority worker
  private final AtomicReference<Entry> entry = new AtomicReference<>();
  private final AtomicLong inflightSlot = new AtomicLong(NONE);
  private final AtomicLong takes = new AtomicLong();
  // Highest slot taken: a build that finishes after its slot was taken never publishes.
  private final AtomicLong consumedSlot = new AtomicLong(NONE);

  /**
   * Process-wide outcomes of the certifying variant at the slot, by what the announce path did with
   * it ({@link #noteOutcome}): {@code hit} only when the pre-built share was really used.
   */
  static final class Stats {
    private final AtomicLong hits = new AtomicLong();
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> misses =
        new java.util.concurrent.ConcurrentHashMap<>();

    void note(String status) {
      if ("hit".equals(status)) {
        hits.incrementAndGet();
        return;
      }
      String reason =
          status.startsWith("miss(") && status.endsWith(")")
              ? status.substring(5, status.length() - 1)
              : status;
      misses.computeIfAbsent(reason, r -> new AtomicLong()).incrementAndGet();
    }

    long hits() {
      return hits.get();
    }

    long misses(String reason) {
      AtomicLong n = misses.get(reason);
      return n == null ? 0L : n.get();
    }

    /** Prometheus text for the hit and miss counters. */
    String prometheus() {
      StringBuilder sb =
          new StringBuilder(
              "# HELP bean_forge_prebuild_certifying_hits_total Certifying RBs whose EB came"
                  + " from the certifying pre-build\n"
                  + "# TYPE bean_forge_prebuild_certifying_hits_total counter\n"
                  + "bean_forge_prebuild_certifying_hits_total "
                  + hits.get()
                  + "\n# HELP bean_forge_prebuild_certifying_misses_total Certifying RBs that"
                  + " built their EB at the slot, by why the pre-build was not used\n"
                  + "# TYPE bean_forge_prebuild_certifying_misses_total counter\n");
      misses.entrySet().stream()
          .sorted(java.util.Map.Entry.comparingByKey())
          .forEach(
              e ->
                  sb.append("bean_forge_prebuild_certifying_misses_total{reason=\"")
                      .append(e.getKey())
                      .append("\"} ")
                      .append(e.getValue().get())
                      .append('\n'));
      return sb.toString();
    }
  }

  /** The node's counters (registered once with the metrics sections by the wiring). */
  static final Stats STATS = new Stats();

  private static final java.util.concurrent.atomic.AtomicBoolean METRICS_REGISTERED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Register {@link #STATS} with the node's metrics sections, once per process. */
  static void registerMetrics() {
    if (METRICS_REGISTERED.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-prebuild-certifying", STATS::prometheus);
    }
  }

  private final Stats stats;
  private volatile ForgePrebuildLead lead;
  private volatile String lastSkip; // "<slot>:<reason>" of the last arm that built nothing
  private ExecutorService worker; // guarded by this
  private volatile boolean closed;

  CertifyingPrebuild(
      ProducerWiring.CertifyingEb certifyingEb, Source source, long baseLeadMs, Executor runner) {
    this(certifyingEb, source, baseLeadMs, runner, new Stats());
  }

  CertifyingPrebuild(
      ProducerWiring.CertifyingEb certifyingEb,
      Source source,
      long baseLeadMs,
      Executor runner,
      Stats stats) {
    this.stats = stats;
    this.certifyingEb = certifyingEb;
    this.source = source;
    this.runner = runner;
    this.lead = new ForgePrebuildLead(baseLeadMs);
  }

  /** This variant's lead (ms); the trigger arms the variant this long before the slot. */
  long leadMs() {
    return lead.leadMs();
  }

  ForgePrebuildLead lead() {
    return lead;
  }

  void useLeadForTest(ForgePrebuildLead replacement) {
    this.lead = replacement;
  }

  /**
   * The trigger (the producer loop, at the slot's lead): when the slot will likely certify, start
   * the certifying build on the worker; otherwise record why not. Never blocks on the build.
   */
  void arm(long slot) {
    if (closed) {
      return;
    }
    entry.set(null); // a leftover for an earlier slot is never used
    Candidate c;
    try {
      c = source.candidate(slot);
    } catch (RuntimeException e) {
      c = Candidate.skip("predicate failed: " + e);
    }
    if (c == null || c.parentHash() == null) {
      String why = c == null ? "no candidate" : c.skip();
      lastSkip = slot + ":" + why;
      note(slot, "skipped: the slot will not certify (" + why + ")", NONE);
      return;
    }
    if (!inflightSlot.compareAndSet(NONE, slot)) {
      note(slot, "not started: a build for slot " + inflightSlot.get() + " is in flight", NONE);
      return;
    }
    final byte[] parent = c.parentHash().clone();
    try {
      executor().execute(() -> build(slot, parent));
    } catch (RuntimeException e) {
      inflightSlot.set(NONE); // shut down
    }
  }

  /** Whether {@code slot} was taken (or closed) already: its build is then of no use. */
  private boolean taken(long slot) {
    return closed || slot <= consumedSlot.get();
  }

  private void build(long slot, byte[] parent) {
    final long t0 = System.nanoTime();
    try {
      if (taken(slot)) {
        note(slot, "cached nothing: the slot was taken first", t0);
        return;
      }
      ForgeBodyKey before = certifyingEb.keyAt(slot);
      if (before == null) {
        note(slot, "cached nothing: no key (rebuild owed or no tip)", t0);
        return;
      }
      // The key's tip is the block the build would extend; the candidate parent was read on the
      // trigger thread a moment earlier. A tip that moved between the two builds nothing.
      if (!java.util.HexFormat.of().formatHex(parent).equals(before.tip())) {
        note(slot, "cached nothing: the tip is not the candidate parent", t0);
        return;
      }
      LeiosProducerService.PreparedClosure closure = source.decode(parent);
      if (closure == null) {
        note(slot, "cached nothing: closure not held or not decodable", t0);
        return;
      }
      if (taken(slot)) {
        note(slot, "cached nothing: the slot was taken first", t0);
        return;
      }
      ProducerWiring.CertifyingPrebuilt built =
          certifyingEb.prebuild(slot, closure.decoded(), () -> taken(slot));
      if (built == null && taken(slot)) {
        note(slot, "cached nothing: cancelled, the slot was taken first", t0);
        return; // a cancelled build is not a measured build
      }
      lead.record(System.nanoTime() - t0); // decode + build: what the slot would have run
      if (built == null) {
        note(slot, "cached nothing: not eligible (unarmed, rebuild owed or boundary)", t0);
        return;
      }
      ForgeBodyKey after = certifyingEb.keyAt(slot);
      if (!before.equals(after)) {
        note(
            slot,
            "cached nothing: moved while building ("
                + (after == null ? "no-key" : before.firstDifference(after))
                + ")",
            t0);
        return;
      }
      synchronized (this) {
        if (slot <= consumedSlot.get()) {
          note(slot, "cached nothing: the slot was taken first", t0);
          return;
        }
        entry.set(new Entry(slot, parent, before, closure, built));
      }
      note(slot, "cached (" + built.overflow().size() + " EB candidates)", t0);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "forge pre-build slot=" + slot + " variant=certifying failed: " + e);
    } finally {
      inflightSlot.set(NONE);
    }
  }

  /**
   * Consult the variant at the slot (the certifying announce path, forge thread). Removes the
   * entry, so a re-forge of the slot builds fresh. Never waits for a build in flight.
   */
  Take take(long slot, byte[] parentHash) {
    Entry e;
    synchronized (this) {
      consumedSlot.accumulateAndGet(slot, Math::max);
      e = entry.getAndSet(null);
    }
    String reason;
    if (e == null) {
      String skip = lastSkip;
      reason =
          inflightSlot.get() == slot
              ? "inflight"
              : skip != null && skip.startsWith(slot + ":") ? "not-armed" : "none";
    } else if (e.slot() != slot) {
      reason = "none";
    } else if (!Arrays.equals(e.parentHash(), parentHash)) {
      reason = "parent";
    } else {
      ForgeBodyKey now = certifyingEb.keyAt(slot);
      String diff = now == null ? "no-key" : e.key().firstDifference(now);
      if (diff == null) {
        return new Take(new Hit(e.closure(), e.built()), "hit");
      }
      reason = diff;
    }
    return new Take(null, "miss(" + reason + ")");
  }

  /**
   * Count what the slot did with the variant: {@code hit} when the pre-built share was used,
   * otherwise the miss status (including {@code miss(closure)}: a hit whose closure no longer
   * matched).
   */
  void noteOutcome(String status) {
    takes.incrementAndGet();
    stats.note(status);
  }

  /** Slots consulted at the slot (tests and diagnostics). */
  long takes() {
    return takes.get();
  }

  Stats stats() {
    return stats;
  }

  /** Whether an entry is cached (tests). */
  boolean cachedForTest() {
    return entry.get() != null;
  }

  synchronized void close() {
    closed = true;
    entry.set(null);
    if (worker != null) {
      worker.shutdownNow();
      worker = null;
    }
  }

  private synchronized Executor executor() {
    if (closed) {
      throw new java.util.concurrent.RejectedExecutionException("certifying pre-build closed");
    }
    if (runner != null) {
      return runner;
    }
    if (worker == null) {
      worker =
          Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "forge-prebuild-certifying");
                t.setDaemon(true);
                // Below the plain pre-build and the forge: darwin-2 runs three producers on one
                // box, so this build yields the CPU to anything that is on the slot's path.
                t.setPriority(Thread.MIN_PRIORITY);
                t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
                return t;
              });
    }
    return worker;
  }

  private void note(long slot, String outcome, long startNanos) {
    String took =
        startNanos == NONE
            ? ""
            : String.format(
                java.util.Locale.ROOT, " in %.1f ms", (System.nanoTime() - startNanos) / 1e6);
    LOG.log(
        System.Logger.Level.INFO,
        "⚒️  forge pre-build slot="
            + slot
            + " variant=certifying lead="
            + lead.leadMs()
            + "ms "
            + outcome
            + took);
  }
}
