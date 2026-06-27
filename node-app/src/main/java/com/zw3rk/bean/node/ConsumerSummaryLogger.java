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

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Periodically logs a one-line summary of who is consuming our chain, from a {@link
 * ConsumerRegistry}: how many consumers are connected, how many are parked at our tip, how many
 * blocks were fetched in the last window, and the median RequestNext interval (poll cadence). This
 * is the human-readable counterpart to {@code forge-diffusion.csv}'s {@code ready_consumers} column
 * — a live heartbeat of diffusion fan-in. Observability only; it changes no behaviour.
 *
 * <p>Throttled to {@link #SUMMARY_INTERVAL_MILLIS} (mirrors {@code LoggingChainReader}'s throttle so
 * the log is not flooded). {@code fetched-last-window} is a <em>delta</em> of the registry's
 * monotonic total-served between summaries, so it reads as "blocks pulled since the last line", not
 * a running total. The only mutable state is that previous-total watermark, confined to this
 * instance and read/written from the single summary thread.
 */
public final class ConsumerSummaryLogger {

  /** Spacing between summary lines (≈30s) — matches the periodic-heartbeat cadence. */
  static final long SUMMARY_INTERVAL_MILLIS = 30_000;

  private final ConsumerRegistry registry;
  private final Consumer<String> log;
  // Watermark for the served-this-window delta. Written/read only from the summary thread (and the
  // test thread, single-threaded), so a plain AtomicLong is ample.
  private final AtomicLong lastTotalServed = new AtomicLong();

  /** Production: read the registry, log to stdout. */
  public ConsumerSummaryLogger(ConsumerRegistry registry) {
    this(registry, System.out::println);
  }

  /** Test seam: inject the log sink. */
  ConsumerSummaryLogger(ConsumerRegistry registry, Consumer<String> log) {
    this.registry = registry;
    this.log = log;
  }

  /**
   * Start a daemon virtual thread that logs {@link #summaryLine()} every {@link
   * #SUMMARY_INTERVAL_MILLIS} while {@code running} holds. Returns immediately. Convenience for the
   * node wiring (the logger owns its own throttle/loop).
   */
  public static void start(ConsumerRegistry registry, BooleanSupplier running) {
    ConsumerSummaryLogger logger = new ConsumerSummaryLogger(registry);
    Thread.ofVirtual()
        .name("consumer-summary")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(SUMMARY_INTERVAL_MILLIS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                logger.logOnce();
              }
            });
  }

  /** Compute and emit one summary line (advancing the window watermark). */
  void logOnce() {
    log.accept(summaryLine());
  }

  /**
   * Build the summary line and advance the served-this-window watermark. Each call reports the
   * blocks served <em>since the previous call</em>, so successive calls partition the served stream
   * into windows.
   */
  String summaryLine() {
    int consumers = registry.size();
    int parked = registry.parkedAtTipCount();
    long total = registry.totalBlocksServed();
    long fetchedThisWindow = total - lastTotalServed.getAndSet(total);
    String median =
        registry
            .medianRequestNextInterval()
            .map(d -> d.toMillis() + "ms")
            .orElse("n/a");
    return String.format(
        "👥 [consumers] consumers=%d parked=%d fetched-last-window=%d"
            + " median RequestNext interval=%s",
        consumers, parked, fetchedThisWindow, median);
  }
}
