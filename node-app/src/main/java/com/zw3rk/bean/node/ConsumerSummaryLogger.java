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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * <p>Throttled to {@link #SUMMARY_INTERVAL_MILLIS} (mirrors {@code LoggingChainReader}'s throttle
 * so the log is not flooded). {@code fetched-last-window} is a <em>delta</em> of the registry's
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
  // P3.2 (6.2): per-consumer served watermark, for the by-path hot/warm gauge. "Hot this window"
  // means a consumer served ≥1 block since the previous summary — computed as blocksServed minus
  // this watermark, then the watermark is advanced. Confined to the single summary thread (same
  // contract as lastTotalServed above); pruned to the connected set each summary so it stays
  // bounded across connect/disconnect churn.
  private Map<String, Long> servedWatermark = new HashMap<>();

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
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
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
        registry.medianRequestNextInterval().map(d -> d.toMillis() + "ms").orElse("n/a");
    return String.format(
        "👥 [consumers] consumers=%d parked=%d fetched-last-window=%d"
            + " median RequestNext interval=%s | by-path %s",
        consumers, parked, fetchedThisWindow, median, connectivityGauge());
  }

  /**
   * P3.2 (6.2): the by-path hot/warm connectivity gauge. Buckets every connected consumer by its
   * label prefix ({@code inbound:} → in, {@code outbound:} → out, {@code relay-egress:} → relay,
   * anything else → other) and, per bucket, counts how many are <b>hot</b> — served ≥1 block since
   * the previous summary. A separate global <b>warm</b> count is the consumers parked at our tip
   * that served nothing this window (connected, caught up, awaiting the next block). This surfaces
   * the missing warm tier (P2.3) and answers "who is actually fetching vs just parked" per path.
   *
   * <p>Advances the per-consumer served watermark and prunes it to the currently-connected set, so
   * a subsequent summary reports the next window's deltas. Confined to the single summary thread.
   */
  String connectivityGauge() {
    List<ConsumerRegistry.ConsumerSnapshot> snaps = registry.snapshot();
    Map<String, Long> next = new HashMap<>(snaps.size() * 2);
    List<PeerGauge> peers = new ArrayList<>(snaps.size());
    for (ConsumerRegistry.ConsumerSnapshot s : snaps) {
      long prev = servedWatermark.getOrDefault(s.id(), 0L);
      long served = s.blocksServed();
      next.put(s.id(), served);
      boolean hot = served - prev >= 1; // ≥1 block served since the previous summary
      boolean warm = s.parked() && !hot; // parked at tip, served nothing this window
      peers.add(new PeerGauge(s.id(), hot, warm));
    }
    servedWatermark = next; // advance + prune stale (disconnected) ids in one swap
    return connectivityGauge(peers);
  }

  /** One consumer's gauge inputs: its connection label, and whether it is hot/warm this window. */
  record PeerGauge(String label, boolean hot, boolean warm) {}

  /**
   * Pure bucketing: render {@code in=<n>(hot <h>) out=… relay=… [other=…] warm=<w>} from the
   * per-consumer gauges. {@code warm} is a global count (consumers parked with nothing served this
   * window); the {@code other} bucket is emitted only when non-empty so the common line stays tidy.
   * Side-effect-free so it is unit-testable without a registry.
   */
  static String connectivityGauge(List<PeerGauge> peers) {
    // Buckets: 0=in, 1=out, 2=relay, 3=other.
    int[] total = new int[4];
    int[] hot = new int[4];
    int warm = 0;
    for (PeerGauge p : peers) {
      int b = bucketIndex(p.label());
      total[b]++;
      if (p.hot()) {
        hot[b]++;
      }
      if (p.warm()) {
        warm++;
      }
    }
    StringBuilder sb = new StringBuilder(64);
    sb.append("in=").append(total[0]).append("(hot ").append(hot[0]).append(')');
    sb.append(" out=").append(total[1]).append("(hot ").append(hot[1]).append(')');
    sb.append(" relay=").append(total[2]).append("(hot ").append(hot[2]).append(')');
    if (total[3] > 0) {
      sb.append(" other=").append(total[3]).append("(hot ").append(hot[3]).append(')');
    }
    sb.append(" warm=").append(warm);
    return sb.toString();
  }

  /** Map a consumer label to its path bucket index (0=in, 1=out, 2=relay, 3=other). */
  private static int bucketIndex(String label) {
    if (label.startsWith("inbound:")) {
      return 0;
    }
    if (label.startsWith("outbound:")) {
      return 1;
    }
    if (label.startsWith("relay-egress:")) {
      return 2;
    }
    return 3;
  }
}
