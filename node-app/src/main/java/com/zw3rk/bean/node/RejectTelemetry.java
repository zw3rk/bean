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

import java.util.function.Consumer;

/**
 * Structured reject/divergence telemetry + a divergence-rate alarm (HE-E1, {@code
 * lode/plan/honest-enforcing-node.md}). Every validation divergence — whether logged in monitor
 * mode or rejected in enforce mode — emits a single greppable, parseable line so an operator can
 * see exactly what diverged and where, and an alarm fires if the rate crosses a threshold (a
 * sustained divergence stream means bean and the network disagree — investigate before trusting an
 * enforce flip, or revert one in production).
 *
 * <p>The structured line format is stable: {@code bean.reject layer=<L> verdict=<V> slot=<S>
 * id=<hex> peer=<P> mode=<monitor|enforce>}. Counting is confined to the single follow thread that
 * calls {@link #record}; the alarm callback is invoked inline on the crossing event.
 */
public final class RejectTelemetry {

  private static final System.Logger LOG = System.getLogger(RejectTelemetry.class.getName());

  /** Which validation layer produced the divergence. */
  public enum Layer {
    HEADER,
    PHASE1,
    PHASE2
  }

  private final int alarmThreshold;
  private final Consumer<String> sink;
  private final Consumer<String> alarm;

  private long total;
  private long sinceAlarm;
  private boolean alarmed;

  /**
   * @param alarmThreshold number of divergences after which {@link #alarm} fires (≤ 0 disables it)
   * @param sink where structured lines go (e.g. {@code System.err::println})
   * @param alarm invoked once when the threshold is crossed (e.g. a pager hook); re-armed by {@link
   *     #resetAlarm})
   */
  public RejectTelemetry(int alarmThreshold, Consumer<String> sink, Consumer<String> alarm) {
    this.alarmThreshold = alarmThreshold;
    this.sink = sink;
    this.alarm = alarm;
  }

  /** A production default: structured lines to stderr, the alarm a loud stderr banner. */
  public static RejectTelemetry stderr(int alarmThreshold) {
    return new RejectTelemetry(
        alarmThreshold,
        System.err::println,
        msg -> LOG.log(System.Logger.Level.WARNING, "🚨 ALARM: " + msg));
  }

  /**
   * Emit a structured divergence event and advance the counters. {@code enforce} distinguishes a
   * rejected divergence (enforce) from a logged one (monitor). {@code identityHex} is the txid or
   * header hash; {@code peer} the source peer (or {@code "self"}/{@code "-"}).
   */
  public void record(
      Layer layer, String verdict, long slot, String identityHex, String peer, boolean enforce) {
    total++;
    sinceAlarm++;
    sink.accept(
        "bean.reject layer="
            + layer.name().toLowerCase()
            + " verdict="
            + verdict
            + " slot="
            + slot
            + " id="
            + identityHex
            + " peer="
            + peer
            + " mode="
            + (enforce ? "enforce" : "monitor"));
    if (alarmThreshold > 0 && !alarmed && sinceAlarm >= alarmThreshold) {
      alarmed = true;
      alarm.accept(
          sinceAlarm
              + " validation divergences (layer="
              + layer.name().toLowerCase()
              + ", latest verdict="
              + verdict
              + " at slot "
              + slot
              + ") — bean disagrees with the network; investigate before/again an enforce flip");
    }
  }

  /** Total divergences recorded since construction. */
  public long total() {
    return total;
  }

  /** Whether the alarm has fired (and not been reset). */
  public boolean alarmed() {
    return alarmed;
  }

  /** Re-arm the alarm and reset its window counter (e.g. after an operator acknowledges). */
  public void resetAlarm() {
    alarmed = false;
    sinceAlarm = 0;
  }
}
