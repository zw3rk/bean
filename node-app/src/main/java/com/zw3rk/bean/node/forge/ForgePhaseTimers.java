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

import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.leios.PhaseMarks;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

/**
 * Default-off per-phase timers for the forge body build and the EB reservation (measure-first
 * instrumentation, no behaviour change). Enabled with {@code
 * -Dcardano.bean.forge.phaseTimers=true}.
 *
 * <p>Disabled, {@link #start} returns the shared {@link #NOOP}: {@code mark} does nothing and no
 * clock is read. Enabled, a {@link Phases} is bound to the calling thread; each {@code mark(name)}
 * charges the time since the previous mark to {@code name} (repeated names accumulate), so the
 * fields partition the wall time of the run. {@link Phases#finish} emits ONE line through the given
 * {@link ForgeTelemetrySink} (never inline logging on the forge thread) and unbinds. Every declared
 * field is printed, 0.0 when its step did not run.
 */
public final class ForgePhaseTimers {

  /** System property that switches the timers on. */
  public static final String PROP = "cardano.bean.forge.phaseTimers";

  /** Line tag and ordered fields of the RB body build. */
  public static final String BODY_TAG = "forge-phases";

  /*
   * Reading the fields: the timers partition the wall time, so a step with no mark of its own is
   * charged to the NEXT mark. {@code packPre} therefore includes the setup that runs before the
   * pack (the test probe, the argument handling) and any small unlabelled step ahead of it, and
   * {@code ebTail} (EB_FIELDS) takes whatever follows the last labelled EB step. Neither is a
   * single operation: when one of them grows, split it with a new mark before trusting it.
   */
  public static final String[] BODY_FIELDS = {
    "snapshot",
    "reservedFilter",
    "rebase",
    "poisonFilter",
    "validAtSlot",
    "descendants",
    "forgeState",
    "rulesForSlot",
    "rejudge",
    "refScriptBudget",
    "packPre",
    "pack",
    "retainForgeable",
    "repack",
    "packTail",
    "ebShare",
    "ebRefScriptCap",
    "ebCompose"
  };

  /**
   * Counter fields of the RB body line, printed after the timed fields and before {@code gc}: the
   * candidate txs and UTxO lookups of the two reference-script walks (RB and EB), and the time
   * spent inside the underlying {@code base().get} (ms).
   */
  public static final String[] BODY_COUNTERS = {
    "rbWalkTxs",
    "rbLookups",
    "rbLookupHits",
    "rbLookupMs",
    "ebWalkTxs",
    "ebLookups",
    "ebLookupHits",
    "ebLookupMs"
  };

  /** Line tag and ordered fields of the EB reservation. */
  public static final String EB_TAG = "forge-eb-phases";

  public static final String[] EB_FIELDS = {
    "ebPrep",
    "lockWait",
    "releaseExpired",
    "ebLoop",
    "ebStandalone",
    "ebClosure",
    "ebRefHash",
    "ebForge",
    "ebCopyId",
    "ebReserve",
    "ebDemoBlock",
    "ebHash",
    "ebAnnouncedSize",
    "ebTail"
  };

  /**
   * Line tag and ordered fields of the EB announcement commit (the {@code onCommit} callback that
   * runs after the announcing RB appended): producer-store publish, bookkeeping, demo-store mirror
   * and the notifier commit. {@code storeLockWait}, {@code demoEbMonitor}, {@code demoTxsMonitor}
   * and {@code notifierWait} are lock/monitor acquisition waits; {@code demoTxsObserver} is the
   * durable EB-tx observer run under the demo store monitor. {@code preNotifier} is the residual
   * between the last publish step and the notifier call. The line also carries {@code thread=} and
   * {@code notifierHolder=} (see {@link Phases#note}), then {@code gc} and {@code total}.
   */
  public static final String COMMIT_TAG = "forge-eb-commit";

  /**
   * Line tag and field of the opt-in full-vote certificate embed ({@code LeiosCertEmbed}): {@code
   * certFull} is the forge-thread wall time of snapshot assembly plus synchronous verification.
   */
  public static final String CERT_TAG = "forge-cert-embed";

  public static final String[] CERT_FIELDS = {"certFull"};

  public static final String[] COMMIT_FIELDS = {
    "storeEncode",
    "storeLockWait",
    "storeInsert",
    "storeUnlock",
    "ebBookkeeping",
    "demoTrack",
    "demoEbMonitor",
    "demoEbInsert",
    "demoEbDrive",
    "demoStoreLookup",
    "demoTxsClone",
    "demoTxsMonitor",
    "demoTxsInsert",
    "demoTxsObserver",
    "demoTxsDrive",
    "preNotifier",
    "notifierWait",
    "notifierCommit"
  };

  /** Notifier monitor waits above this many ms name the (pre-call) holder on the commit line. */
  public static final double HOLDER_REPORT_MS = 100.0;

  private static final System.Logger LOG = System.getLogger(ForgePhaseTimers.class.getName());

  private static volatile boolean enabled = Boolean.getBoolean(PROP);
  private static volatile LongSupplier clock = System::nanoTime;
  private static volatile LongSupplier gcMillis = ForgePhaseTimers::jvmGcMillis;
  private static final ThreadLocal<Phases> CURRENT = new ThreadLocal<>();
  private static volatile ExecutorService asyncExecutor;
  private static volatile java.util.function.Consumer<String> lineTap;

  /** The phases object of a disabled run: every method is a no-op and no clock is read. */
  public static final Phases NOOP = new Phases(null, 0, null, new String[0]);

  private ForgePhaseTimers() {}

  /** Test seam: force the switch, the clock (ns) and the cumulative GC time (ms). */
  public static void configureForTest(boolean on, LongSupplier nanoClock, LongSupplier gcMs) {
    enabled = on;
    clock = nanoClock == null ? System::nanoTime : nanoClock;
    gcMillis = gcMs == null ? ForgePhaseTimers::jvmGcMillis : gcMs;
  }

  /** Test seam: also hand every emitted line to {@code tap} (runs on the sink's thread). */
  public static void tapLinesForTest(java.util.function.Consumer<String> tap) {
    lineTap = tap;
  }

  /** Test seam: restore the property-driven defaults. */
  public static void resetForTest() {
    enabled = Boolean.getBoolean(PROP);
    clock = System::nanoTime;
    gcMillis = ForgePhaseTimers::jvmGcMillis;
    lineTap = null;
    CURRENT.remove();
  }

  public static boolean enabled() {
    return enabled;
  }

  /**
   * Begin a measured run and bind it to this thread. Returns {@link #NOOP} when disabled (no clock
   * read, nothing bound).
   */
  public static Phases start(String tag, String[] fields, long slot, ForgeTelemetrySink sink) {
    if (!enabled) {
      return NOOP;
    }
    Phases p = new Phases(tag, slot, sink, fields);
    p.begin();
    CURRENT.set(p);
    return p;
  }

  /** The run bound to this thread, or {@link #NOOP}. */
  public static Phases current() {
    if (!enabled) {
      return NOOP;
    }
    Phases p = CURRENT.get();
    return p == null ? NOOP : p;
  }

  /** A single-consumer daemon sink for callers that have no telemetry sink of their own. */
  public static ForgeTelemetrySink asyncSink() {
    ExecutorService e = asyncExecutor;
    if (e == null) {
      synchronized (ForgePhaseTimers.class) {
        e = asyncExecutor;
        if (e == null) {
          e =
              Executors.newSingleThreadExecutor(
                  r -> {
                    Thread t = new Thread(r, "forge-phase-timers");
                    t.setDaemon(true);
                    // WS78: node-wide: an unhandled failure halts (task failures are dropped
                    // below).
                    t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
                    return t;
                  });
          asyncExecutor = e;
        }
      }
    }
    final ExecutorService exec = e;
    return task -> {
      try {
        exec.execute(
            () -> {
              try {
                task.run();
              } catch (RuntimeException failed) {
                // telemetry must never halt the node (WS78 handler on this thread)
              }
            });
      } catch (RuntimeException rejected) {
        // telemetry must never break a forge
      }
    };
  }

  /**
   * Cumulative JVM collection time in ms over every collector. Also the {@code gc=} source of the
   * adoption-bracket phase line ({@code AdoptionPhaseTimers}), so both lines count GC alike.
   */
  public static long jvmGcMillis() {
    long total = 0;
    for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
      long t = b.getCollectionTime();
      if (t > 0) {
        total += t;
      }
    }
    return total;
  }

  /** One measured run. */
  public static final class Phases implements PhaseMarks {
    private final String tag;
    private final long slot;
    private final ForgeTelemetrySink sink;
    private final Map<String, Long> nanos = new LinkedHashMap<>();
    private final Map<String, long[]> walks = new LinkedHashMap<>();
    private final Map<String, String> notes = new LinkedHashMap<>();
    private final boolean withCounters;
    private long start;
    private long last;
    private long gcStart;

    private Phases(String tag, long slot, ForgeTelemetrySink sink, String[] fields) {
      this.tag = tag;
      this.slot = slot;
      this.sink = sink;
      this.withCounters = BODY_TAG.equals(tag);
      if (COMMIT_TAG.equals(tag)) {
        notes.put("thread", Thread.currentThread().getName());
        notes.put("notifierHolder", "-");
      }
      for (String f : fields) {
        nanos.put(f, 0L);
      }
    }

    private void begin() {
      gcStart = gcMillis.getAsLong();
      start = clock.getAsLong();
      last = start;
    }


    /** Milliseconds charged so far to {@code name} (0.0 if never marked). */
    public double msOf(String name) {
      if (this == NOOP) {
        return 0.0;
      }
      Long n = nanos.get(name);
      return n == null ? 0.0 : n / 1_000_000.0;
    }

    /** Charge the time since the previous mark to {@code name}. */
    @Override
    public void mark(String name) {
      if (this == NOOP) {
        return;
      }
      long now = clock.getAsLong();
      nanos.merge(name, now - last, Long::sum);
      last = now;
    }

    /**
     * Attach a {@code key=value} label (for example {@code ebPrepared=hit}) printed after the timed
     * fields. Absent unless set, so a run that never labels prints exactly as before.
     */
    public void note(String key, String value) {
      if (this == NOOP) {
        return;
      }
      notes.put(key, value);
    }

    /** Count one candidate tx walked by {@code walk} ("rb" or "eb"). No-op when disabled. */
    public void walkTx(String walk) {
      if (this == NOOP) {
        return;
      }
      walks.computeIfAbsent(walk, k -> new long[4])[0]++;
    }

    /**
     * Wrap a UTxO lookup so {@code walk} counts calls, hits and the nanoseconds spent inside {@code
     * base}. Disabled, returns {@code base} itself: no wrapper, no clock read, no allocation.
     */
    public <K, V> java.util.function.Function<K, V> countingLookup(
        String walk, java.util.function.Function<K, V> base) {
      if (this == NOOP) {
        return base;
      }
      final long[] acc = walks.computeIfAbsent(walk, k -> new long[4]);
      return k -> {
        long t0 = System.nanoTime();
        V v = base.apply(k);
        acc[3] += System.nanoTime() - t0;
        acc[1]++;
        if (v != null) {
          acc[2]++;
        }
        return v;
      };
    }

    /** Emit the one line (asynchronously) and unbind from the thread. */
    public void finish() {
      if (this == NOOP) {
        return;
      }
      long end = clock.getAsLong();
      long gc = gcMillis.getAsLong() - gcStart;
      CURRENT.remove();
      StringBuilder sb = new StringBuilder("⏱️  ").append(tag).append(" slot=").append(slot);
      for (Map.Entry<String, Long> e : nanos.entrySet()) {
        sb.append(' ').append(e.getKey()).append('=').append(ms(e.getValue()));
      }
      for (Map.Entry<String, String> e : notes.entrySet()) {
        sb.append(' ').append(e.getKey()).append('=').append(e.getValue());
      }
      if (withCounters) {
        for (String w : new String[] {"rb", "eb"}) {
          long[] c = walks.get(w);
          if (c == null) {
            c = new long[4];
          }
          sb.append(' ').append(w).append("WalkTxs=").append(c[0]);
          sb.append(' ').append(w).append("Lookups=").append(c[1]);
          sb.append(' ').append(w).append("LookupHits=").append(c[2]);
          sb.append(' ').append(w).append("LookupMs=").append(ms(c[3]));
        }
      }
      sb.append(" gc=").append(ms(gc * 1_000_000L));
      sb.append(" total=").append(ms(end - start)).append(" ms");
      final String line = sb.toString();
      try {
        sink.submit(
            () -> {
              LOG.log(System.Logger.Level.INFO, line);
              java.util.function.Consumer<String> tap = lineTap;
              if (tap != null) {
                tap.accept(line);
              }
            });
      } catch (RuntimeException ignored) {
        // telemetry must never break a forge
      }
    }

    private static String ms(long ns) {
      return String.format(java.util.Locale.ROOT, "%.1f", ns / 1_000_000.0);
    }
  }
}
