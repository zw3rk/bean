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

import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * W43-2: closure-latency instrumentation, <b>default off</b> (the performance rule: instrument
 * first, then measure, then change anything). Per voted EB it records
 *
 * <ul>
 *   <li>the closure-complete time: milliseconds from the first sight of the announcement to the
 *       first moment the whole closure was held;
 *   <li>the closure-validation time: microseconds the vote-time closure check took;
 *   <li>the margin to the vote deadline: slots between the cast and {@link
 *       com.zw3rk.bean.consensus.leios.LeiosParams#fixedVoteDeadlineSlot};
 *   <li>the closure size: transactions and bytes, as histograms.
 * </ul>
 *
 * Why: upstream's EBs get fuller and earlier, and the graduation plan allows closures of 2 MB and
 * more, while validation is linear in the closure (the comment in upstream {@code LeiosVoting.hs}
 * reports about 1.5 s for 13.5 k transactions). Whether the window is at risk is a measurement.
 *
 * <p>Switched on with {@code -D}{@value #PROPERTY}{@code =true}. Off, every {@code record} method
 * returns before touching anything, nothing is registered on {@code /metrics}, and the cost on the
 * vote path is one boolean read. It changes no decision when on.
 */
public final class LeiosClosureLatency {

  /** The switch; default false. */
  public static final String PROPERTY = "cardano.bean.leios.closureLatency";

  private static final System.Logger LOG = System.getLogger(LeiosClosureLatency.class.getName());

  /** A cumulative-bucket histogram in Prometheus shape. */
  static final class Histogram {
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

    long count() {
      return count.get();
    }

    long sum() {
      return sum.get();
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

  private final boolean enabled;

  private final Histogram completeMillis =
      new Histogram(
          "bean_leios_closure_complete_millis",
          "Milliseconds from first sight of an EB announcement to its closure being held.",
          50,
          100,
          250,
          500,
          1_000,
          2_000,
          3_000,
          4_000,
          5_000,
          7_000,
          10_000);
  private final Histogram validationMicros =
      new Histogram(
          "bean_leios_closure_validation_micros",
          "Microseconds the vote-time closure check took.",
          1_000,
          10_000,
          100_000,
          300_000,
          1_000_000,
          2_000_000,
          5_000_000);
  private final Histogram marginSlots =
      new Histogram(
          "bean_leios_vote_deadline_margin_slots",
          "Slots between the vote cast and the vote deadline slot (0 = cast in the deadline slot).",
          0,
          1,
          2,
          3,
          4);
  private final Histogram closureTxs =
      new Histogram(
          "bean_leios_closure_txs",
          "Transactions in a voted EB's closure.",
          1,
          10,
          100,
          1_000,
          5_000,
          15_000);
  private final Histogram closureBytes =
      new Histogram(
          "bean_leios_closure_bytes",
          "Bytes in a voted EB's closure.",
          10_000,
          100_000,
          300_000,
          600_000,
          1_000_000,
          2_000_000,
          5_000_000);

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  /** As the property says. */
  public LeiosClosureLatency() {
    this(Boolean.getBoolean(PROPERTY));
  }

  /** An explicit switch, for tests. */
  public LeiosClosureLatency(boolean enabled) {
    this.enabled = enabled;
  }

  /** Whether the timers are on. */
  public boolean enabled() {
    return enabled;
  }

  /**
   * The closure became complete {@code millisSinceAnnounce} after the announcement was seen (a
   * negative value: the sighting time is unknown, only the size is recorded).
   */
  public void closureComplete(long millisSinceAnnounce, long txs, long bytes) {
    if (!enabled) {
      return;
    }
    if (millisSinceAnnounce >= 0) {
      completeMillis.observe(millisSinceAnnounce);
    }
    closureTxs.observe(txs);
    closureBytes.observe(bytes);
  }

  /** The vote-time closure check took {@code micros}. */
  public void closureValidated(long micros) {
    if (!enabled) {
      return;
    }
    validationMicros.observe(micros);
  }

  /** A vote for an EB was cast {@code slots} before its deadline slot. */
  public void voteMargin(long slots) {
    if (!enabled) {
      return;
    }
    marginSlots.observe(Math.max(0, slots));
  }

  /** The Prometheus lines; empty while off. */
  public String prometheus() {
    if (!enabled) {
      return "";
    }
    StringBuilder out = new StringBuilder();
    completeMillis.render(out);
    validationMicros.render(out);
    marginSlots.render(out);
    closureTxs.render(out);
    closureBytes.render(out);
    return out.toString();
  }

  /** Export on {@code /metrics}, replacing a previous one. Off: nothing is registered. */
  public void register() {
    synchronized (LeiosClosureLatency.class) { // the registration is static: the class lock
      if (registration != null) {
        registration.close();
        registration = null;
      }
      if (!enabled) {
        return;
      }
      registration = MetricsSections.shared().register("leios-closure-latency", this::prometheus);
    }
    LOG.log(
        System.Logger.Level.INFO,
        "🌿 [leios] closure-latency timers ON (-D"
            + PROPERTY
            + "): closure-complete, validation, vote-deadline margin and closure size are"
            + " exported as histograms.");
  }

  long completeCount() {
    return completeMillis.count();
  }

  long validationCount() {
    return validationMicros.count();
  }

  long marginCount() {
    return marginSlots.count();
  }

  long sizeCount() {
    return closureTxs.count() + closureBytes.count();
  }

  boolean registered() {
    synchronized (LeiosClosureLatency.class) {
      return registration != null;
    }
  }
}
