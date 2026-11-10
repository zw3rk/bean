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
package com.zw3rk.bean.network.protocols.chainsync;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * ZD222 (review): the visible side of a ChainSync reply timeout. The follower closes and evicts the
 * session on the {@code MuxException} a timeout throws and logs only exceptions that are not plain
 * {@code MuxException}s, so an eviction by timeout was silent. Every one is now counted by the
 * state it timed out in ({@code bean_chainsync_timeout_evictions_total{state}}: {@code intersect},
 * {@code can_await}, {@code must_reply}) and logged at INFO, at most once per state per window.
 * The state label is a fixed small set, never a peer address.
 *
 * <p>Process-wide like {@code PeerThreadFailures.shared()}: one registry read per scrape.
 */
public final class ChainSyncTimeoutEvictions {

  private static final System.Logger LOG =
      System.getLogger(ChainSyncTimeoutEvictions.class.getName());

  /** One INFO line per state per window; the counter still takes every eviction. */
  static final long LOG_WINDOW_NANOS = 10_000_000_000L;

  private static final ChainSyncTimeoutEvictions SHARED = new ChainSyncTimeoutEvictions();

  private final ConcurrentHashMap<String, LongAdder> byState = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> lastLogged = new ConcurrentHashMap<>();

  ChainSyncTimeoutEvictions() {}

  /** The process-wide registry {@code /metrics} reads. */
  public static ChainSyncTimeoutEvictions shared() {
    return SHARED;
  }

  /** Count one eviction in {@code state}; log it unless one was logged for it in this window. */
  public void record(String state, String peer, long timeoutNanos) {
    record(state, peer, timeoutNanos, System.nanoTime());
  }

  void record(String state, String peer, long timeoutNanos, long nowNanos) {
    byState.computeIfAbsent(state, s -> new LongAdder()).increment();
    boolean[] first = {false};
    lastLogged.compute(
        state,
        (s, last) -> {
          if (last == null || nowNanos - last >= LOG_WINDOW_NANOS) {
            first[0] = true;
            return nowNanos;
          }
          return last;
        });
    if (first[0]) {
      try {
        LOG.log(
            System.Logger.Level.INFO,
            "chainsync timeout eviction: peer "
                + peer
                + " sent no reply within "
                + (timeoutNanos / 1_000_000L)
                + " ms in state "
                + state
                + "; the session is closed and evicted (bean_chainsync_timeout_evictions_total"
                + "{state=\""
                + state
                + "\"}); further evictions in this state are counted, not logged, for 10 s");
      } catch (Throwable logFailed) {
        // counted; nothing else to do
      }
    }
  }

  /** Evictions per state, sorted (a stable exposition order). */
  public Map<String, Long> counts() {
    Map<String, Long> out = new TreeMap<>();
    byState.forEach((state, n) -> out.put(state, n.sum()));
    return out;
  }

  /** Evictions in {@code state} so far (0 when none). */
  public long evictions(String state) {
    LongAdder n = byState.get(state);
    return n == null ? 0 : n.sum();
  }
}
