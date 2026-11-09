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
import com.zw3rk.bean.observability.tip.TipEventSinkV1;
import com.zw3rk.bean.observability.tip.TipEventV1;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Bridges the retained {@link TipEvents} bus to optional, neutral {@link TipEventSinkV1}s.
 *
 * <p>The running node knows only the zw3rk-owned versioned event contract. Destination-specific
 * reporting lives in separately distributed service providers.
 */
final class TipEventSinkWiring {

  private static final System.Logger LOG =
      System.getLogger(TipEventSinkWiring.class.getName());

  /**
   * How long {@link TipEvents#awaitNext} blocks before re-checking {@code running} — a liveness
   * bound, not a poll interval (a real adoption wakes the wait immediately via signalAll).
   */
  private static final long AWAIT_TIMEOUT_MILLIS = 5_000L;

  private TipEventSinkWiring() {}

  /**
   * Start the subscriber loop on a virtual thread. A no-op if {@code sinks} is empty. Each time
   * the published tip advances, the LATEST tip is fanned out to every sink. {@link TipEvents} is a
   * single-slot bus, so tips published while a dispatch is in flight coalesce into the newest one
   * (the same latest-wins semantics the producer's late-spin relies on); intermediate tips are not
   * delivered (ZD167). A sink that needs every adoption must hook the follow, not this bridge.
   */
  static void start(TipEvents tipEvents, List<TipEventSinkV1> sinks, BooleanSupplier running) {
    start(tipEvents, sinks, running, AWAIT_TIMEOUT_MILLIS);
  }

  static void start(
      TipEvents tipEvents,
      List<TipEventSinkV1> sinks,
      BooleanSupplier running,
      long awaitTimeoutMillis) {
    if (sinks.isEmpty()) {
      return;
    }
    if (awaitTimeoutMillis <= 0L) {
      throw new IllegalArgumentException("awaitTimeoutMillis must be positive");
    }
    Thread.ofVirtual()
        .name("tip-event-sinks")
        // WS78: node-wide: a sink's RuntimeException is logged per sink; anything else halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              TipEvents.Snapshot observed = tipEvents.snapshot();
              long dispatchedGeneration = 0L;
              while (running.getAsBoolean()) {
                TipEvent tip = observed.event();
                if (tip != null && observed.generation() > dispatchedGeneration) {
                  TipEventV1 event =
                      new TipEventV1(tip.slot(), tip.blockNo(), tip.hash(), tip.adoptedAtMillis());
                  for (TipEventSinkV1 sink : sinks) {
                    try {
                      sink.accept(event);
                    } catch (RuntimeException e) {
                      LOG.log(System.Logger.Level.WARNING, "tip-event sink failed softly: " + e);
                    }
                  }
                  dispatchedGeneration = observed.generation();
                }
                observed = tipEvents.awaitNext(dispatchedGeneration, awaitTimeoutMillis);
              }
            });
  }
}
