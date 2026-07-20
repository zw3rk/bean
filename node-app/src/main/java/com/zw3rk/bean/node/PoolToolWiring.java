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

import com.zw3rk.bean.node.pooltool.PoolToolReporter;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Bridges the {@link TipEvents} bus (#137 — the SAME event every adopted block publishes for the
 * producer's late-spin) to one or more {@link PoolToolReporter}s, so PoolTool's public tip/health
 * dashboard reflects bean's own adopted tip with no polling: no socket query, no external process.
 *
 * <p>{@link TipEvent}/{@link TipEvents} are package-confined to {@code com.zw3rk.bean.node}
 * (by design — see their javadoc), so this tiny glue class lives here too; {@link PoolToolReporter}
 * itself knows nothing about the event bus — it is a plain {@code (blockNo, slotNo, hash, at) ->
 * POST} reporter, fully testable without threads (see {@code PoolToolReporterTest}).
 */
final class PoolToolWiring {

  /** How long {@link TipEvents#awaitNext} blocks before re-checking {@code running} — a liveness
   * bound, not a poll interval (a real adoption wakes the wait immediately via signalAll). */
  private static final long AWAIT_TIMEOUT_MILLIS = 5_000L;

  private PoolToolWiring() {}

  /**
   * Start the subscriber loop on a virtual thread. A no-op if {@code reporters} is empty. Every
   * published tip is fanned out to every reporter (one per configured pool — see {@code
   * NodeBootstrap#ownPoolIds}); each reporter dedups/rate-limits independently.
   */
  static void start(TipEvents tipEvents, List<PoolToolReporter> reporters, BooleanSupplier running) {
    if (reporters.isEmpty()) {
      return;
    }
    Thread.ofVirtual()
        .name("pooltool-report")
        .start(
            () -> {
              // #137/TipEvents' own contract: capture the generation BEFORE inspecting the tip,
              // so a publish racing with subscriber startup is never missed. Reading latest()
              // FIRST (before the first awaitNext) matters: without it, a tip published before
              // this virtual thread got scheduled would only surface after the NEXT adoption (or
              // the AWAIT_TIMEOUT_MILLIS liveness-check wakeup) — a real, if usually harmless,
              // reporting-latency bug caught by PoolToolWiringTest.
              long generation = tipEvents.generation();
              TipEvent tip = tipEvents.latest();
              while (running.getAsBoolean()) {
                if (tip != null) {
                  for (PoolToolReporter reporter : reporters) {
                    reporter.report(tip.blockNo(), tip.slot(), tip.hash(), tip.adoptedAtMillis());
                  }
                }
                tip = tipEvents.awaitNext(generation, AWAIT_TIMEOUT_MILLIS);
                generation = tipEvents.generation();
              }
            });
  }
}
