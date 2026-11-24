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
package com.zw3rk.bean.node.sync;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The overdue hedge of the peer sync's head unit: when the unit the in-order store waits for has
 * been in its current fetch attempt for {@code k} times the median latency of recent successful
 * fetches (and at least {@code minMillis}), another copy is handed to another worker; the first
 * finisher deposits, as with the reorder hedge ({@code FromGenesisSync.acceptDeposit}). Each
 * further copy waits one more such period; at most {@code maxCopies} per unit.
 *
 * <p>DEFAULT OFF (owner decision 2026-11-24: flip only after a long-span A/B shows it is faster).
 * Configured by {@code -Dcardano.bean.sync.hedge.overdue} ({@code false} default; {@code true}
 * enables), {@code .k} (3), {@code .minMillis} (10000), {@code .maxCopies} (3) under {@code
 * cardano.bean.sync.hedge}, and {@code cardano.bean.sync.hedge.abPeriodSec} (0): when positive, the
 * run alternates OFF and ON arms every that many seconds (OFF first), whatever the default or
 * {@code .overdue} say, so an A/B on the same network needs only that one property.
 *
 * <p>Thread-safe: workers record attempts and latencies; the store decides.
 */
final class OverdueHedge {

  private static final int WINDOW = 128;

  private final boolean on;
  private final double k;
  private final long minNanos;
  private final int maxCopies;
  private final long abPeriodNanos;
  private final long origin = System.nanoTime();
  private final long[] recent = new long[WINDOW];
  private int recentCount;
  private int recentNext;
  private final ConcurrentHashMap<Long, Long> attemptStart = new ConcurrentHashMap<>();

  OverdueHedge(boolean on, double k, long minMillis, int maxCopies, long abPeriodSec) {
    this.on = on;
    this.k = k;
    this.minNanos = minMillis * 1_000_000L;
    this.maxCopies = maxCopies;
    this.abPeriodNanos = abPeriodSec * 1_000_000_000L;
  }

  static OverdueHedge fromProperties() {
    String p = "cardano.bean.sync.hedge.";
    long ab = Long.getLong(p + "abPeriodSec", 0L);
    return new OverdueHedge(
        configuredOn(System.getProperty(p + "overdue"), ab),
        Double.parseDouble(System.getProperty(p + "k", "3")),
        Long.getLong(p + "minMillis", 10_000L),
        Integer.getInteger(p + "maxCopies", 3),
        ab);
  }

  /**
   * Whether the hedge is configured on: off unless {@code overdue} is {@code "true"}; a positive A/B
   * period selects the A/B schedule (both arms) regardless. Pure.
   */
  static boolean configuredOn(String overdue, long abPeriodSec) {
    return abPeriodSec > 0 || Boolean.parseBoolean(overdue);
  }

  /**
   * Whether the head unit's current attempt is overdue: pure. {@code copies} are the hedge copies
   * already issued for it; the {@code n}-th copy is due after {@code n} overdue periods.
   */
  static boolean overdue(
      long ageNanos, long medianNanos, int copies, double k, long minNanos, int maxCopies) {
    if (copies >= maxCopies || medianNanos <= 0) {
      return false;
    }
    long period = Math.max(minNanos, (long) (k * medianNanos));
    return ageNanos >= period * (copies + 1L);
  }

  /** Whether the A/B schedule has the hedge on at {@code nowNanos}. Pure. */
  static boolean armOn(long nowNanos, long originNanos, long abPeriodNanos) {
    if (abPeriodNanos <= 0) {
      return true;
    }
    return ((nowNanos - originNanos) / abPeriodNanos) % 2 == 1;
  }

  /** Whether the hedge is active now (configured on, and in an "on" period of the A/B schedule). */
  boolean active(long nowNanos) {
    return on && armOn(nowNanos, origin, abPeriodNanos);
  }

  /** The schedule origin, for tests that place instants inside a given A/B period. */
  long originNanosForTest() {
    return origin;
  }

  void attemptStarted(long seq, long nowNanos) {
    attemptStart.put(seq, nowNanos);
  }

  void attemptEnded(long seq, long startNanos) {
    attemptStart.remove(seq, startNanos);
  }

  synchronized void recordOk(long latencyNanos) {
    recent[recentNext] = latencyNanos;
    recentNext = (recentNext + 1) % WINDOW;
    recentCount = Math.min(WINDOW, recentCount + 1);
  }

  /** The median latency of the last {@value #WINDOW} successful fetches; 0 before the first. */
  synchronized long median() {
    if (recentCount == 0) {
      return 0;
    }
    long[] c = Arrays.copyOf(recent, recentCount);
    Arrays.sort(c);
    return c[recentCount / 2];
  }

  /**
   * Whether the store should issue another copy of head unit {@code seq} now, having issued {@code
   * copies}. False while no attempt on it is running (it waits in the queue, or no unit exists).
   */
  boolean shouldCopy(long seq, int copies, long nowNanos) {
    if (!active(nowNanos)) {
      return false;
    }
    Long start = attemptStart.get(seq);
    if (start == null) {
      return false;
    }
    return overdue(nowNanos - start, median(), copies, k, minNanos, maxCopies);
  }

  void forget(long seq) {
    attemptStart.remove(seq);
  }
}
