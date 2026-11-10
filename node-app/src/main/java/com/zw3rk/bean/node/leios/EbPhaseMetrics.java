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

import com.zw3rk.bean.network.protocols.leios.demo.EbPhaseTimers;
import com.zw3rk.bean.node.leios.LeiosClosureLatency.Histogram;
import com.zw3rk.bean.node.perf.MetricsSections;

/**
 * Prometheus histograms for {@link EbPhaseTimers} (default off, together with the timers): one
 * observation per announced EB, rendered through {@link MetricsSections}. Nothing is registered
 * unless {@code -Dcardano.bean.leios.ebPhaseTimers=true}.
 */
final class EbPhaseMetrics {

  private static final long[] MILLIS = {10, 50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 30_000};
  private static final long[] MICROS = {10, 50, 100, 500, 1_000, 5_000, 20_000, 100_000};
  private static final long[] TXS = {100, 500, 1_000, 2_000, 3_000, 4_000, 6_000, 10_000};

  private static MetricsSections.Registration registration;

  private final Histogram txs =
      new Histogram("bean_leios_eb_phase_txs", "Transactions in an announced EB.", TXS);
  private final Histogram build =
      new Histogram(
          "bean_leios_eb_phase_build_millis", "Milliseconds to select and build an EB.", MILLIS);
  private final Histogram store =
      new Histogram(
          "bean_leios_eb_phase_store_millis",
          "Milliseconds to publish an EB to the producer and demo stores.",
          MILLIS);
  private final Histogram firstOffer =
      new Histogram(
          "bean_leios_eb_phase_first_offer_millis",
          "Median milliseconds from announcement to the first offer sent to a peer.",
          MILLIS);
  private final Histogram requestMax =
      new Histogram(
          "bean_leios_eb_phase_serve_request_max_millis",
          "Slowest LeiosFetch tx-batch reply (lookup + encode + write) per EB.",
          MILLIS);
  private final Histogram perTx =
      new Histogram(
          "bean_leios_eb_phase_serve_per_tx_micros",
          "Microseconds of serve work per tx body served, per EB.",
          MICROS);
  private final Histogram lastServed =
      new Histogram(
          "bean_leios_eb_phase_last_served_millis",
          "Milliseconds from announcement to the last tx body served to any peer.",
          MILLIS);

  private EbPhaseMetrics() {}

  /** Install the process-wide timers and export their histograms. */
  static void installAndRegister() {
    EbPhaseTimers timers = new EbPhaseTimers();
    EbPhaseMetrics metrics = new EbPhaseMetrics();
    timers.setReportListener(metrics::observe);
    EbPhaseTimers.install(timers);
    synchronized (EbPhaseMetrics.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-eb-phases", metrics::prometheus);
    }
  }

  void observe(EbPhaseTimers.Report r) {
    txs.observe(r.txs());
    observeIf(build, r.buildMs());
    observeIf(store, r.storeMs());
    observeIf(firstOffer, r.firstOfferMs());
    observeIf(requestMax, r.requestMaxMs());
    observeIf(perTx, r.perTxUs());
    observeIf(lastServed, r.lastServedMs());
  }

  private static void observeIf(Histogram h, long value) {
    if (value >= 0) {
      h.observe(value);
    }
  }

  String prometheus() {
    StringBuilder out = new StringBuilder();
    Histogram[] all = {txs, build, store, firstOffer, requestMax, perTx, lastServed};
    for (Histogram h : all) {
      h.render(out);
    }
    return out.toString();
  }
}
