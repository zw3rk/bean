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
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * The opt-in that lets a chosen pool embed the FULL-VOTE certificate (owner decision 2026-10-29, a
 * one-slot canary). Default is {@link Mode#PROVEN}: today's behaviour exactly, where only the
 * WS93-proven bits are embedded.
 *
 * <ul>
 *   <li>{@code -Dcardano.bean.leios.certEmbed=proven|full} (default {@code proven}).
 *   <li>{@code -Dcardano.bean.leios.certEmbedPools=<list>}: comma-separated pool ids (56 hex) or
 *       8-hex prefixes; empty means none, {@code *} means all. Read only in {@code full} mode.
 *   <li>{@code -Dcardano.bean.leios.certEmbedBudgetMs=<n>} (default 50): the wall-clock budget for
 *       assembling and verifying the full-vote certificate on the forge path.
 * </ul>
 *
 * Also holds the decision counters ({@code bean_leios_cert_embed_*}). {@code plain} counts every
 * decision that embedded nothing, so the four {@code full-fallback} reasons are a subset of it.
 */
public final class LeiosCertEmbed {

  /** Which certificate a forging pool may embed. */
  public enum Mode {
    PROVEN,
    FULL
  }

  /** Why the full-vote path left a plain RB. */
  public enum Fallback {
    BUDGET("budget"),
    INVALID("invalid"),
    BELOW_TAU("below-tau"),
    NO_VERIFIER("no-verifier");

    final String label;

    Fallback(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  public static final long DEFAULT_BUDGET_MS = 50;

  private static final System.Logger LOG = System.getLogger(LeiosCertEmbed.class.getName());

  private final Mode mode;
  private final boolean allPools;
  private final Set<String> pools;
  private final long budgetMs;

  private final AtomicLong provenEmbedded = new AtomicLong();
  private final AtomicLong fullEmbedded = new AtomicLong();
  private final AtomicLong fbBudget = new AtomicLong();
  private final AtomicLong fbInvalid = new AtomicLong();
  private final AtomicLong fbBelowTau = new AtomicLong();
  private final AtomicLong fbNoVerifier = new AtomicLong();
  private final AtomicLong plain = new AtomicLong();
  private final AtomicLong verifyMaxNanos = new AtomicLong();

  private static MetricsSections.Registration registration;

  public LeiosCertEmbed(Mode mode, String poolList, long budgetMs) {
    this.mode = mode == null ? Mode.PROVEN : mode;
    this.budgetMs = budgetMs <= 0 ? DEFAULT_BUDGET_MS : budgetMs;
    Set<String> parsed = new TreeSet<>();
    boolean all = false;
    if (poolList != null) {
      for (String raw : poolList.split(",")) {
        String p = raw.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) {
          continue;
        }
        if (p.equals("*")) {
          all = true;
        } else if (p.length() >= 8 && p.length() <= 56 && p.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
          parsed.add(p);
        } else {
          // A short prefix would match many pools; a non-hex entry (e.g. bech32 pool1...) can
          // never match the hex pool id. Either is a silent no-op or over-match: drop and say so.
          LOG.log(
              System.Logger.Level.WARNING,
              "🏅 cert-embed: certEmbedPools entry \"{0}\" dropped: need 8 to 56 hex chars or *",
              p);
        }
      }
    }
    this.allPools = all;
    this.pools = Set.copyOf(parsed);
  }

  /** The default: today's proven-only behaviour. */
  public static LeiosCertEmbed proven() {
    return new LeiosCertEmbed(Mode.PROVEN, "", DEFAULT_BUDGET_MS);
  }

  /** Read the three system properties through {@code props}. */
  public static LeiosCertEmbed fromProperties(UnaryOperator<String> props) {
    String m = props.apply("cardano.bean.leios.certEmbed");
    Mode mode = m != null && m.trim().equalsIgnoreCase("full") ? Mode.FULL : Mode.PROVEN;
    long budget = DEFAULT_BUDGET_MS;
    String b = props.apply("cardano.bean.leios.certEmbedBudgetMs");
    if (b != null) {
      try {
        budget = Long.parseLong(b.trim());
      } catch (NumberFormatException ignored) {
        // keep the default
      }
    }
    return new LeiosCertEmbed(mode, props.apply("cardano.bean.leios.certEmbedPools"), budget);
  }

  public Mode mode() {
    return mode;
  }

  public long budgetMs() {
    return budgetMs;
  }

  /** True when {@code full} mode is on AND {@code poolIdHex} (may be null) is allowlisted. */
  public boolean fullFor(String poolIdHex) {
    if (mode != Mode.FULL) {
      return false;
    }
    if (allPools) {
      return true;
    }
    if (poolIdHex == null || poolIdHex.isEmpty()) {
      return false;
    }
    String id = poolIdHex.toLowerCase(Locale.ROOT);
    for (String p : pools) {
      if (id.startsWith(p)) {
        return true;
      }
    }
    return false;
  }

  /** The allowlist as printed on the boot line. */
  public String poolsLabel() {
    if (allPools) {
      return "*";
    }
    if (pools.isEmpty()) {
      return "(none)";
    }
    StringBuilder b = new StringBuilder();
    for (String p : pools) {
      if (b.length() > 0) {
        b.append(',');
      }
      b.append(p.length() > 8 ? p.substring(0, 8) : p);
    }
    return b.toString();
  }

  public String bootLine() {
    return "certEmbed="
        + mode.name().toLowerCase(Locale.ROOT)
        + " certEmbedPools="
        + poolsLabel()
        + " certEmbedBudgetMs="
        + budgetMs;
  }

  public void countProven() {
    provenEmbedded.incrementAndGet();
  }

  public void countFull(long verifyNanos) {
    fullEmbedded.incrementAndGet();
    noteVerify(verifyNanos);
  }

  public void countPlain() {
    plain.incrementAndGet();
  }

  public void countFallback(Fallback why) {
    switch (why) {
      case BUDGET -> fbBudget.incrementAndGet();
      case INVALID -> fbInvalid.incrementAndGet();
      case BELOW_TAU -> fbBelowTau.incrementAndGet();
      case NO_VERIFIER -> fbNoVerifier.incrementAndGet();
    }
  }

  public void noteVerify(long nanos) {
    verifyMaxNanos.accumulateAndGet(nanos, Math::max);
  }

  public long provenEmbeddedCount() {
    return provenEmbedded.get();
  }

  public long fullEmbeddedCount() {
    return fullEmbedded.get();
  }

  /** Worst full-vote assemble+verify wall time seen, in milliseconds. */
  public double verifyMaxMillis() {
    return verifyMaxNanos.get() / 1e6;
  }

  public long plainCount() {
    return plain.get();
  }

  public long fallbackCount(Fallback why) {
    return switch (why) {
      case BUDGET -> fbBudget.get();
      case INVALID -> fbInvalid.get();
      case BELOW_TAU -> fbBelowTau.get();
      case NO_VERIFIER -> fbNoVerifier.get();
    };
  }

  /** The counters as one log line. */
  public String summaryLine() {
    return "🏅 cert-embed: "
        + bootLine()
        + " proven-embedded="
        + provenEmbedded.get()
        + " full-embedded="
        + fullEmbedded.get()
        + " full-fallback{budget="
        + fbBudget.get()
        + ",invalid="
        + fbInvalid.get()
        + ",below-tau="
        + fbBelowTau.get()
        + ",no-verifier="
        + fbNoVerifier.get()
        + "} plain="
        + plain.get();
  }

  /** The Prometheus lines ({@code bean_leios_cert_embed_*}). */
  public String prometheus() {
    StringBuilder b = new StringBuilder();
    counter(b, "proven_embedded_total", "RBs that embedded the proven-bit certificate.", provenEmbedded.get());
    counter(b, "full_embedded_total", "RBs that embedded the verified full-vote certificate.", fullEmbedded.get());
    counter(b, "plain_total", "Certify decisions that embedded nothing (includes fallbacks).", plain.get());
    String m = "bean_leios_cert_embed_full_fallback_total";
    b.append("# HELP ").append(m).append(" Full-vote embeds that fell back to a plain RB.\n");
    b.append("# TYPE ").append(m).append(" counter\n");
    b.append(m).append("{reason=\"budget\"} ").append(fbBudget.get()).append('\n');
    b.append(m).append("{reason=\"invalid\"} ").append(fbInvalid.get()).append('\n');
    b.append(m).append("{reason=\"below-tau\"} ").append(fbBelowTau.get()).append('\n');
    b.append(m).append("{reason=\"no-verifier\"} ").append(fbNoVerifier.get()).append('\n');
    String g = "bean_leios_cert_embed_verify_max_ms";
    b.append("# HELP ").append(g).append(" Worst full-vote assemble+verify time.\n");
    b.append("# TYPE ").append(g).append(" gauge\n");
    b.append(g).append(' ').append(verifyMaxNanos.get() / 1e6).append('\n');
    return b.toString();
  }

  private static void counter(StringBuilder b, String name, String help, long v) {
    String metric = "bean_leios_cert_embed_" + name;
    b.append("# HELP ").append(metric).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(metric).append(" counter\n");
    b.append(metric).append(' ').append(v).append('\n');
  }

  /** Export on {@code /metrics}, replacing a previous registration. */
  public void register() {
    synchronized (LeiosCertEmbed.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-cert-embed", this::prometheus);
    }
  }
}
