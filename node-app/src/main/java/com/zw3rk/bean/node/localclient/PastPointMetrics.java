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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * HC21: the past-point mode, the shadow's counters ({@link PastPointShadow}) and the pin gauges on
 * {@code /metrics}, so the flip's evidence can be read off a live node: "0 disagreements" means
 * something only next to the number compared, and held pins must stay bounded. Registered by the
 * node whatever the mode (an off node reports mode {@code off} and zeros).
 */
public final class PastPointMetrics {

  private static volatile MetricsSections.Registration registration;

  private PastPointMetrics() {}

  /**
   * Register (or replace) the section. {@code mode} is {@code off}, {@code shadow} or {@code
   * serving}; the suppliers are read at each scrape and must not block.
   */
  public static synchronized void register(
      String mode,
      IntSupplier ledgerPins,
      BooleanSupplier typedPriors,
      LongSupplier utxoPins,
      LongSupplier utxoPinLogEntries,
      LongSupplier utxoPinLogBytes) {
    register(mode, ledgerPins, () -> 0L, typedPriors, utxoPins, utxoPinLogEntries, utxoPinLogBytes);
  }

  /**
   * As {@link #register(String, IntSupplier, BooleanSupplier, LongSupplier, LongSupplier,
   * LongSupplier)}, with the entries the ledger pins' merged prior overlays copied (F6).
   */
  public static synchronized void register(
      String mode,
      IntSupplier ledgerPins,
      LongSupplier ledgerPinOverlayEntries,
      BooleanSupplier typedPriors,
      LongSupplier utxoPins,
      LongSupplier utxoPinLogEntries,
      LongSupplier utxoPinLogBytes) {
    if (registration != null) {
      registration.close();
    }
    registration =
        MetricsSections.shared()
            .register(
                "lsq-past-points",
                () ->
                    render(
                        mode,
                        ledgerPins.getAsInt(),
                        ledgerPinOverlayEntries.getAsLong(),
                        typedPriors.getAsBoolean(),
                        utxoPins.getAsLong(),
                        utxoPinLogEntries.getAsLong(),
                        utxoPinLogBytes.getAsLong()));
  }

  /** The Prometheus text; package-visible for tests. */
  static String render(
      String mode,
      int ledgerPins,
      boolean typedPriors,
      long utxoPins,
      long utxoPinLogEntries,
      long utxoPinLogBytes) {
    return render(mode, ledgerPins, 0, typedPriors, utxoPins, utxoPinLogEntries, utxoPinLogBytes);
  }

  /** The Prometheus text, with the ledger pins' overlay entries (F6); package-visible for tests. */
  static String render(
      String mode,
      int ledgerPins,
      long ledgerPinOverlayEntries,
      boolean typedPriors,
      long utxoPins,
      long utxoPinLogEntries,
      long utxoPinLogBytes) {
    StringBuilder out = new StringBuilder();
    out.append("# HELP bean_lsq_past_points_mode LocalStateQuery past points: off, shadow or")
        .append(" serving (1 on the active mode).\n# TYPE bean_lsq_past_points_mode gauge\n");
    for (String m : new String[] {"off", "shadow", "serving"}) {
      out.append("bean_lsq_past_points_mode{mode=\"")
          .append(m)
          .append("\"} ")
          .append(m.equals(mode) ? 1 : 0)
          .append('\n');
    }
    gauge(
        out,
        "bean_ledger_typed_priors",
        "1 when the ledger journal records the typed priors past-point views read.",
        typedPriors ? 1 : 0);
    out.append("# HELP bean_lsq_pin_shadow_queries_total Shadowed queries by result.\n")
        .append("# TYPE bean_lsq_pin_shadow_queries_total counter\n");
    query(out, "compared", PastPointShadow.compared.get());
    query(out, "agreed", PastPointShadow.agreed.get());
    query(out, "disagreed", PastPointShadow.disagreed.get());
    query(out, "skipped_moved", PastPointShadow.skippedMoved.get());
    query(out, "skipped_large", PastPointShadow.skippedLarge.get());
    query(out, "skipped_released", PastPointShadow.skippedReleased.get());
    query(out, "skipped_contended", PastPointShadow.skippedContended.get());
    out.append("# HELP bean_lsq_pin_shadow_acquires_total Shadowed acquires by result.\n")
        .append("# TYPE bean_lsq_pin_shadow_acquires_total counter\n");
    acquire(out, "captured", PastPointShadow.captured.get());
    acquire(out, "live_refused", PastPointShadow.liveRefused.get());
    acquire(out, "outcome_differs", PastPointShadow.outcomeDiffers.get());
    acquire(out, "lost_window", PastPointShadow.lostWindow.get());
    acquire(out, "capture_failed", PastPointShadow.captureFailed.get());
    acquire(out, "released_early", PastPointShadow.releasedEarly.get());
    acquire(out, "released_by_sweep", PastPointShadow.releasedBySweep.get());
    gauge(
        out,
        "bean_lsq_pin_shadow_captures_held",
        "Shadow captures still comparing (each holds a ledger and a UTxO pin).",
        PastPointShadow.capturesHeld.get());
    out.append("# HELP bean_lsq_past_point_fallback_acquires_total Acquires answered through the")
        .append(" tip-only path because the past-point window lost the target (F4), by target.\n")
        .append("# TYPE bean_lsq_past_point_fallback_acquires_total counter\n");
    for (String target : PastPointFallbacks.TARGETS) {
      out.append("bean_lsq_past_point_fallback_acquires_total{target=\"")
          .append(target)
          .append("\"} ")
          .append(PastPointFallbacks.count(target, false))
          .append('\n');
    }
    out.append("# HELP bean_lsq_past_point_lost_refusals_total Past-point acquires refused")
        .append(" (PointTooOld) because the UTxO lost the point (F4).\n")
        .append("# TYPE bean_lsq_past_point_lost_refusals_total counter\n")
        .append("bean_lsq_past_point_lost_refusals_total ")
        .append(PastPointFallbacks.lostRefused.get())
        .append('\n');
    out.append("# HELP bean_lsq_tip_only_refused_acquires_total Acquires the tip-only path")
        .append(" refused PointTooOld that past points (HC21; CN56/CN57) would serve, by kind.\n")
        .append("# TYPE bean_lsq_tip_only_refused_acquires_total counter\n")
        .append("bean_lsq_tip_only_refused_acquires_total{kind=\"past_point\"} ")
        .append(PastPointFallbacks.tipOnlyPastPointRefused.get())
        .append('\n')
        .append("bean_lsq_tip_only_refused_acquires_total{kind=\"immutable_tip\"} ")
        .append(PastPointFallbacks.tipOnlyImmutableTipRefused.get())
        .append('\n');
    gauge(out, "bean_lsq_ledger_pins", "Ledger pins held (sessions and shadow).", ledgerPins);
    gauge(
        out,
        "bean_lsq_ledger_pin_overlay_entries",
        "Entries the ledger pins' merged prior overlays copied for their views (F6).",
        ledgerPinOverlayEntries);
    gauge(out, "bean_lsq_utxo_pins", "UTxO pins held (sessions and shadow).", utxoPins);
    gauge(
        out,
        "bean_lsq_utxo_pin_log_entries",
        "Entries in the UTxO pins' undo logs.",
        utxoPinLogEntries);
    gauge(
        out,
        "bean_lsq_utxo_pin_log_bytes",
        "Estimated bytes of the UTxO pins' undo logs.",
        utxoPinLogBytes);
    return out.toString();
  }

  private static void query(StringBuilder out, String result, long v) {
    out.append("bean_lsq_pin_shadow_queries_total{result=\"")
        .append(result)
        .append("\"} ")
        .append(v)
        .append('\n');
  }

  private static void acquire(StringBuilder out, String result, long v) {
    out.append("bean_lsq_pin_shadow_acquires_total{result=\"")
        .append(result)
        .append("\"} ")
        .append(v)
        .append('\n');
  }

  private static void gauge(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ")
        .append(name)
        .append(' ')
        .append(help)
        .append("\n# TYPE ")
        .append(name)
        .append(" gauge\n")
        .append(name)
        .append(' ')
        .append(v)
        .append('\n');
  }
}
