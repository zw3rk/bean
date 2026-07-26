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

  /**
   * How long {@link TipEvents#awaitNext} blocks before re-checking {@code running} — a liveness
   * bound, not a poll interval (a real adoption wakes the wait immediately via signalAll).
   */
  private static final long AWAIT_TIMEOUT_MILLIS = 5_000L;

  private TipEventSinkWiring() {}

  /**
   * Start the subscriber loop on a virtual thread. A no-op if {@code sinks} is empty. Every
   * published tip is fanned out to every sink.
   */
  static void start(TipEvents tipEvents, List<TipEventSinkV1> sinks, BooleanSupplier running) {
    if (sinks.isEmpty()) {
      return;
    }
    Thread.ofVirtual()
        .name("tip-event-sinks")
        .start(
            () -> {
              // #137/TipEvents' own contract: capture the generation BEFORE inspecting the tip,
              // so a publish racing with subscriber startup is never missed. Reading latest()
              // FIRST (before the first awaitNext) matters: without it, a tip published before
              // this virtual thread got scheduled would only surface after the NEXT adoption (or
              // the AWAIT_TIMEOUT_MILLIS liveness-check wakeup) — a real, if usually harmless,
              // reporting-latency bug caught by TipEventSinkWiringTest.
              long generation = tipEvents.generation();
              TipEvent tip = tipEvents.latest();
              while (running.getAsBoolean()) {
                if (tip != null) {
                  TipEventV1 event =
                      new TipEventV1(tip.slot(), tip.blockNo(), tip.hash(), tip.adoptedAtMillis());
                  for (TipEventSinkV1 sink : sinks) {
                    try {
                      sink.accept(event);
                    } catch (RuntimeException e) {
                      System.err.println("tip-event sink failed softly: " + e);
                    }
                  }
                }
                tip = tipEvents.awaitNext(generation, AWAIT_TIMEOUT_MILLIS);
                generation = tipEvents.generation();
              }
            });
  }
}
