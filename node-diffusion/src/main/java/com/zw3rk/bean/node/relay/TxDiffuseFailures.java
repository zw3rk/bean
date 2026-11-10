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
package com.zw3rk.bean.node.relay;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * ZD224: the visible side of a {@code tx-diffuse} thread that ended on a {@link RuntimeException}.
 * Upstream's RethrowPolicy closes the connection on an application exception, and so does bean
 * since 96336c4dc; a deterministic fault in our own tx provider would then flap the egress to the
 * peer. That loudness is intended, so it is made diagnosable: every failure is counted by cause
 * ({@code bean_n2n_tx_diffuse_failures_total{cause}}) and the first one per peer in each window is
 * logged at WARNING with its stack. The cause label is the exception class, never a peer address,
 * so the label set stays bounded.
 *
 * <p>Process-wide like {@code PeerThreadFailures.shared()}: one registry read per scrape.
 */
public final class TxDiffuseFailures {

  private static final System.Logger LOG = System.getLogger(TxDiffuseFailures.class.getName());

  /** One stack per peer per window; the counter still takes every failure. */
  static final long LOG_WINDOW_NANOS = 60_000_000_000L;

  /** Peers remembered for rate limiting; the map is reset past this (bounded memory). */
  private static final int MAX_PEERS = 4096;

  private static final TxDiffuseFailures SHARED = new TxDiffuseFailures();

  private final ConcurrentHashMap<String, LongAdder> byCause = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> lastLogged = new ConcurrentHashMap<>();
  private final LongAdder warnings = new LongAdder();

  TxDiffuseFailures() {}

  /** The process-wide registry {@code /metrics} reads. */
  public static TxDiffuseFailures shared() {
    return SHARED;
  }

  /** Count {@code cause} and, at most once per peer per window, log it with its stack. */
  public void record(String peer, Throwable cause) {
    record(peer, cause, System.nanoTime());
  }

  void record(String peer, Throwable cause, long nowNanos) {
    byCause
        .computeIfAbsent(cause.getClass().getSimpleName(), c -> new LongAdder())
        .increment();
    if (lastLogged.size() > MAX_PEERS) {
      lastLogged.clear();
    }
    boolean[] first = {false};
    lastLogged.compute(
        peer,
        (p, last) -> {
          if (last == null || nowNanos - last >= LOG_WINDOW_NANOS) {
            first[0] = true;
            return nowNanos;
          }
          return last;
        });
    if (first[0]) {
      warnings.increment();
      try {
        LOG.log(
            System.Logger.Level.WARNING,
            "tx-diffuse to "
                + peer
                + " failed: "
                + cause
                + " — the connection is closed and the follow loop redials; a repeating fault"
                + " here is a provider bug (bean_n2n_tx_diffuse_failures_total{cause=\""
                + cause.getClass().getSimpleName()
                + "\"}); further failures for this peer are counted, not logged, for 60 s",
            cause);
      } catch (Throwable logFailed) {
        // counted; nothing else to do
      }
    }
  }

  /** WARNING lines emitted so far (the rate-limited subset of the failures). */
  public long warningsLogged() {
    return warnings.sum();
  }

  /** Failures per cause class, sorted (a stable exposition order). */
  public Map<String, Long> counts() {
    Map<String, Long> out = new TreeMap<>();
    byCause.forEach((cause, n) -> out.put(cause, n.sum()));
    return out;
  }

  /** Failures of {@code cause} so far (0 when none). */
  public long failures(String cause) {
    LongAdder n = byCause.get(cause);
    return n == null ? 0 : n.sum();
  }
}
