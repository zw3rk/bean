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

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The per-slot forge gate's verdicts: their log wording and the {@code /metrics} counter.
 *
 * <p>The gate ({@code ProducerWiring} {@code chainMayForge}) runs BEFORE the leadership check, so
 * its skip lines fire on ordinary slots. The lines therefore say "forge gate: slot S: ..." and not
 * "not leading slot S", which read as missed leader slots. Every evaluation is counted once under
 * its verdict, pass included, in {@link #METRIC}.
 */
final class ForgeGateVerdicts {

  /** Prometheus counter, one sample per {@link Verdict}. */
  static final String METRIC = "bean_forge_gate_verdicts_total";

  /** What one evaluation of the per-slot gate decided. */
  enum Verdict {
    PASS("pass"),
    BEHIND_NETWORK("behind_network"),
    TIP_TOO_STALE("tip_too_stale"),
    ON_WORSE_FORK("on_worse_fork"),
    AHEAD_FORK_VETO("ahead_fork_veto"),
    NO_DELIVERY_VETO("no_delivery_veto"),
    PROTOCOL_TOO_OLD("protocol_too_old"),
    RELAY_HEALTH("relay_health"),
    HEADER_DIVERGED("header_diverged");

    private final String label;

    Verdict(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }
  }

  private final AtomicLong[] counts = new AtomicLong[Verdict.values().length];

  ForgeGateVerdicts() {
    for (int i = 0; i < counts.length; i++) {
      counts[i] = new AtomicLong();
    }
  }

  /** Count one gate evaluation under {@code v}. */
  void count(Verdict v) {
    counts[v.ordinal()].incrementAndGet();
  }

  long get(Verdict v) {
    return counts[v.ordinal()].get();
  }

  /** Prometheus text; every verdict prints its zero. */
  String prometheus() {
    StringBuilder sb = new StringBuilder();
    sb.append("# HELP ")
        .append(METRIC)
        .append(
            " Evaluations of the per-slot forge gate by verdict (it runs before the leadership"
                + " check, so a skip is not a missed leader slot)\n# TYPE ")
        .append(METRIC)
        .append(" counter\n");
    for (Verdict v : Verdict.values()) {
      sb.append(METRIC)
          .append("{verdict=\"")
          .append(v.label())
          .append("\"} ")
          .append(get(v))
          .append('\n');
    }
    return sb.toString();
  }

  static String behindNetworkLine(
      long slot, long beanTip, long netTip, long wallClock, boolean netFresh) {
    return String.format(
        Locale.ROOT,
        "⚒️  forge gate: slot %d: bean tip %d behind network %d / wall-clock %d"
            + " (net signal %s) — catching up before forging",
        slot,
        beanTip,
        netTip,
        wallClock,
        netFresh ? "fresh" : "STALE");
  }

  static String tipTooStaleLine(long slot, long ourBlockNo, long candBlk) {
    return String.format(
        Locale.ROOT,
        "⚒️  forge gate: slot %d: bean tip block %d is behind a validated peer"
            + " chain at block %d — provably behind the network by height, skipping"
            + " rather than forging a born-orphan",
        slot,
        ourBlockNo,
        candBlk);
  }

  static String worseForkLine(
      long slot, long ourBlockNo, long candBlk, String hashHex, String why) {
    return String.format(
        Locale.ROOT,
        "⚒️  forge gate: slot %d: bean tip block %d loses to candidate block %d"
            + " (%s…) — %s, skipping rather than forging a born-orphan",
        slot,
        ourBlockNo,
        candBlk,
        hashHex.substring(0, Math.min(16, hashHex.length())),
        why);
  }

  static String noDeliveryVetoLine(long slot, long droughtSeconds, long windowSeconds) {
    return String.format(
        Locale.ROOT,
        "⚒️  forge gate: slot %d: no network-delivered block for %ds (window %ds)"
            + " — skipping rather than forging a born-orphan on a silent follow",
        slot,
        droughtSeconds,
        windowSeconds);
  }
}
