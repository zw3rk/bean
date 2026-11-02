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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbInline;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbWithoutEbTxs;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Accounting for the N2C LocalChainSync CertRB serve (rc-2026w44).
 *
 * <ul>
 *   <li>{@code bean_n2c_certrb_without_eb_txs_total{reason}}: client connections ended because a
 *       CertRB could not be sent with its EB's transactions. Always exported.
 *   <li>One WARNING per (CertRB, reason) per {@link #LOG_EVERY_NANOS}: a client that reconnects
 *       into the same conceded CertRB is counted, not logged again.
 *   <li>Timers, <b>default off</b> ({@code -D}{@value #TIMERS_PROPERTY}{@code =true}): histograms
 *       of the time to build an inlined CertRB, of the closure lookup (the wait for the fold plus
 *       the {@code eb-txs} read), and of the bytes served. Off, nothing is recorded.
 * </ul>
 */
final class N2cCertRbStats implements CertRbInline.ServeObserver {

  /** Switches the serve timers on; default false. */
  static final String TIMERS_PROPERTY = "cardano.bean.n2c.certRbTimers";

  private static final System.Logger LOG = System.getLogger(N2cCertRbStats.class.getName());

  /** A repeat of the same (CertRB, reason) is logged again after this long. */
  static final long LOG_EVERY_NANOS = 10L * 60 * 1_000_000_000L;

  /** How many distinct (CertRB, reason) keys the log limiter remembers. */
  private static final int LOG_KEYS = 256;

  private final boolean timers;
  private final Map<CertRbWithoutEbTxs.Reason, LongAdder> ended =
      new EnumMap<>(CertRbWithoutEbTxs.Reason.class);
  private final Map<String, Long> lastLogged =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
          return size() > LOG_KEYS;
        }
      };
  private final Histogram serveMicros =
      new Histogram(
          "bean_n2c_certrb_serve_micros",
          "Microseconds to build an inlined CertRB for LocalChainSync (closure lookup included).",
          100,
          1_000,
          10_000,
          100_000,
          1_000_000,
          10_000_000);
  private final Histogram lookupMicros =
      new Histogram(
          "bean_n2c_certrb_closure_lookup_micros",
          "Microseconds of a CertRB's closure lookup: the wait for the fold plus the eb-txs read.",
          100,
          1_000,
          10_000,
          100_000,
          1_000_000,
          10_000_000,
          60_000_000);
  private final Histogram servedBytes =
      new Histogram(
          "bean_n2c_certrb_served_bytes",
          "Bytes of an inlined CertRB sent over LocalChainSync.",
          1_000,
          10_000,
          100_000,
          600_000,
          2_000_000,
          16_000_000);

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration registration;

  N2cCertRbStats() {
    this(Boolean.getBoolean(TIMERS_PROPERTY));
  }

  /**
   * A fresh instance as the property says, exported on {@code /metrics} (replacing a previous one).
   */
  static N2cCertRbStats exported() {
    N2cCertRbStats stats = new N2cCertRbStats();
    synchronized (N2cCertRbStats.class) {
      if (registration != null) {
        try {
          registration.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
      registration =
          com.zw3rk.bean.node.perf.MetricsSections.shared()
              .register("n2c-certrb", stats::prometheus);
    }
    if (stats.timers) {
      LOG.log(
          System.Logger.Level.INFO,
          "n2c LocalChainSync: CertRB serve timers ON (-D"
              + TIMERS_PROPERTY
              + "): serve time, closure lookup time and bytes are exported as histograms.");
    }
    return stats;
  }

  N2cCertRbStats(boolean timers) {
    this.timers = timers;
    for (CertRbWithoutEbTxs.Reason r : CertRbWithoutEbTxs.Reason.values()) {
      ended.put(r, new LongAdder());
    }
  }

  @Override
  public void served(Point point, long nanos, int bytes) {
    if (timers) {
      serveMicros.observe(nanos / 1_000);
      servedBytes.observe(bytes);
    }
  }

  /** The closure lookup for one CertRB took {@code nanos}. */
  void lookedUp(long nanos) {
    if (timers) {
      lookupMicros.observe(nanos / 1_000);
    }
  }

  @Override
  public void ended(CertRbWithoutEbTxs failure) {
    ended.get(failure.reason()).increment();
    Point p = failure.point();
    String key =
        (p == null ? "?" : p.slotNo() + ":" + HexFormat.of().formatHex(p.hash()))
            + "/"
            + failure.reason();
    long now = System.nanoTime();
    boolean log;
    synchronized (lastLogged) {
      Long last = lastLogged.get(key);
      log = last == null || now - last >= LOG_EVERY_NANOS;
      if (log) {
        lastLogged.put(key, now);
      }
    }
    if (log) {
      LOG.log(
          failure.reason() == CertRbWithoutEbTxs.Reason.INTERRUPTED
              ? System.Logger.Level.INFO
              : System.Logger.Level.WARNING,
          "n2c LocalChainSync: ended a client's connection rather than send a CertRB without its"
              + " EB's transactions: "
              + failure.getMessage()
              + ". "
              + why(failure.reason())
              + " Repeats for this block are counted in bean_n2c_certrb_without_eb_txs_total, not"
              + " logged, for 10 min.");
    }
  }

  /** What the reason means for an operator, and whether upstream would do the same. */
  static String why(CertRbWithoutEbTxs.Reason reason) {
    return switch (reason) {
      case NO_ANNOUNCEMENT, UNDECODABLE, EB_TXS_UNAVAILABLE ->
          "Upstream does the same (CertRbWithoutEbTxs).";
      case TIMED_OUT ->
          "bean only: the fold did not finish this block within -D"
              + N2cCertRbClosures.WAIT_PROPERTY
              + ", so it is not known whether the closure is coming (a stuck or parked fold?).";
      case INTERRUPTED -> "bean only: the wait was interrupted (shutdown).";
      case LEFT_CHAIN ->
          "bean only: the block kept leaving the chain while its closure was awaited.";
    };
  }

  long endedCount(CertRbWithoutEbTxs.Reason reason) {
    return ended.get(reason).sum();
  }

  long lookupCount() {
    return lookupMicros.count.get();
  }

  long servedCount() {
    return serveMicros.count.get();
  }

  /** The Prometheus lines: the counter always, the histograms when the timers are on. */
  String prometheus() {
    StringBuilder out = new StringBuilder();
    out.append(
            "# HELP bean_n2c_certrb_without_eb_txs_total Client connections ended because a CertRB")
        .append(" could not be sent with its EB's transactions.\n")
        .append("# TYPE bean_n2c_certrb_without_eb_txs_total counter\n");
    for (Map.Entry<CertRbWithoutEbTxs.Reason, LongAdder> e : ended.entrySet()) {
      out.append("bean_n2c_certrb_without_eb_txs_total{reason=\"")
          .append(e.getKey().name().toLowerCase(Locale.ROOT))
          .append("\"} ")
          .append(e.getValue().sum())
          .append('\n');
    }
    if (timers) {
      serveMicros.render(out);
      lookupMicros.render(out);
      servedBytes.render(out);
    }
    return out.toString();
  }

  /** A cumulative-bucket histogram in Prometheus shape. */
  private static final class Histogram {
    private final String name;
    private final String help;
    private final long[] bounds;
    private final AtomicLongArray counts;
    private final AtomicLong sum = new AtomicLong();
    private final AtomicLong count = new AtomicLong();

    Histogram(String name, String help, long... bounds) {
      this.name = name;
      this.help = help;
      this.bounds = bounds;
      this.counts = new AtomicLongArray(bounds.length + 1);
    }

    void observe(long value) {
      int i = 0;
      while (i < bounds.length && value > bounds[i]) {
        i++;
      }
      counts.incrementAndGet(i);
      sum.addAndGet(value);
      count.incrementAndGet();
    }

    void render(StringBuilder out) {
      out.append("# HELP ").append(name).append(' ').append(help).append('\n');
      out.append("# TYPE ").append(name).append(" histogram\n");
      long cumulative = 0;
      for (int i = 0; i < bounds.length; i++) {
        cumulative += counts.get(i);
        out.append(
            String.format(Locale.ROOT, "%s_bucket{le=\"%d\"} %d%n", name, bounds[i], cumulative));
      }
      cumulative += counts.get(bounds.length);
      out.append(String.format(Locale.ROOT, "%s_bucket{le=\"+Inf\"} %d%n", name, cumulative));
      out.append(
          String.format(
              Locale.ROOT, "%s_sum %d%n%s_count %d%n", name, sum.get(), name, count.get()));
    }
  }
}
