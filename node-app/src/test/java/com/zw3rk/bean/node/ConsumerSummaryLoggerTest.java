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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.ConsumerSummaryLogger.PeerGauge;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The periodic consumer-summary line ({@link ConsumerSummaryLogger}). */
final class ConsumerSummaryLoggerTest {

  @Test
  void summaryLineReportsCountParkedFetchedAndMedianInterval() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    ConsumerRegistry registry = new ConsumerRegistry(now::get);
    registry.register("a");
    registry.register("b");
    registry.register("c");
    registry.setParked("a", true);
    registry.setParked("b", true);
    // RequestNext intervals: a=200ms, b=600ms ⇒ median 400ms; c has only one ⇒ excluded.
    now.set(Instant.ofEpochMilli(0));
    registry.markRequestNext("a");
    registry.markRequestNext("b");
    registry.markRequestNext("c");
    now.set(Instant.ofEpochMilli(200));
    registry.markRequestNext("a");
    now.set(Instant.ofEpochMilli(600));
    registry.markRequestNext("b");
    registry.recordServed("a", 100L, 5);
    registry.recordServed("b", 100L, 2); // 7 served so far this window

    ConsumerSummaryLogger logger = new ConsumerSummaryLogger(registry);
    String line = logger.summaryLine();

    assertTrue(line.contains("consumers=3"), line);
    assertTrue(line.contains("parked=2"), line);
    assertTrue(line.contains("fetched-last-window=7"), line);
    assertTrue(line.contains("median RequestNext interval=400ms"), line);
  }

  @Test
  void fetchedLastWindowIsADeltaBetweenSummaries() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    ConsumerRegistry registry = new ConsumerRegistry(now::get);
    registry.register("a");
    registry.recordServed("a", 1L, 4);

    ConsumerSummaryLogger logger = new ConsumerSummaryLogger(registry);
    assertTrue(logger.summaryLine().contains("fetched-last-window=4"), "first window: all 4");

    // No new blocks served since the last summary ⇒ delta is 0, not the cumulative 4.
    assertTrue(
        logger.summaryLine().contains("fetched-last-window=0"),
        "second window with no new serves reports 0 (a delta, not the running total)");

    registry.recordServed("a", 2L, 3);
    assertTrue(
        logger.summaryLine().contains("fetched-last-window=3"), "third window: just the new 3");
  }

  @Test
  void absentMedianIntervalRendersAsDash() {
    // No consumer has a second RequestNext yet ⇒ no interval is known.
    ConsumerRegistry registry = new ConsumerRegistry();
    registry.register("a");
    ConsumerSummaryLogger logger = new ConsumerSummaryLogger(registry);
    String line = logger.summaryLine();
    assertTrue(line.contains("consumers=1"), line);
    assertTrue(line.contains("median RequestNext interval=n/a"), line);
  }

  @Test
  void noConsumersStillFormatsCleanly() {
    ConsumerRegistry registry = new ConsumerRegistry();
    String line = new ConsumerSummaryLogger(registry).summaryLine();
    assertEquals(true, line.contains("consumers=0"), line);
    assertTrue(line.contains("parked=0"), line);
    assertTrue(line.contains("fetched-last-window=0"), line);
    // P3.2 (6.2): the by-path gauge is always present (all buckets zero, warm zero) — greppable.
    assertTrue(line.contains("by-path in=0(hot 0) out=0(hot 0) relay=0(hot 0) warm=0"), line);
  }

  // --- P3.2 (6.2): by-path hot/warm connectivity gauge -----------------------------------------

  @Test
  void connectivityGaugeBucketsByLabelPrefixAndCountsHotWarm() {
    // Pure bucketing: in/out/relay by label prefix, "other" only when non-empty, warm is global.
    List<PeerGauge> peers =
        List.of(
            new PeerGauge("inbound:/1.2.3.4:1", true, false), // in, hot
            new PeerGauge("inbound:/1.2.3.4:2", false, true), // in, warm
            new PeerGauge("outbound:5.6.7.8:3", true, false), // out, hot
            new PeerGauge("relay-egress:9.9.9.9:4", false, false), // relay, neither
            new PeerGauge("weird-label", false, true)); // other, warm
    assertEquals(
        "in=2(hot 1) out=1(hot 1) relay=1(hot 0) other=1(hot 0) warm=2",
        ConsumerSummaryLogger.connectivityGauge(peers));
  }

  @Test
  void connectivityGaugeHotIsPerWindowAndWarmIsParkedZeroServed() {
    // Live wiring: "hot" is served-≥1-block SINCE the last summary (a window delta, not
    // cumulative),
    // and "warm" is parked-at-tip with nothing served this window. A second summary with no new
    // serves must flip the hot consumers to cold — proving the per-consumer watermark advances.
    AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    ConsumerRegistry registry = new ConsumerRegistry(now::get);
    registry.register("inbound:/a:1");
    registry.register("inbound:/b:2");
    registry.register("outbound:c:3");
    registry.register("relay-egress:d:4");
    registry.setParked("inbound:/b:2", true); // parked, will serve nothing ⇒ warm
    registry.recordServed("inbound:/a:1", 100L, 3); // a served ⇒ hot
    registry.recordServed("outbound:c:3", 100L, 2); // c served ⇒ hot

    ConsumerSummaryLogger logger = new ConsumerSummaryLogger(registry);
    String first = logger.summaryLine();
    assertTrue(first.contains("by-path in=2(hot 1) out=1(hot 1) relay=1(hot 0) warm=1"), first);

    // Second window: no new serves ⇒ the previously-hot peers are no longer hot; b stays warm.
    String second = logger.summaryLine();
    assertTrue(second.contains("by-path in=2(hot 0) out=1(hot 0) relay=1(hot 0) warm=1"), second);
  }
}
