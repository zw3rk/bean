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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (NET-4, security audit 2026-10) — <b>unaggregated per-violation log emission</b>.
 *
 * <p>Post-handshake mini-protocol violations used to emit one {@code WARNING} line per violation
 * through {@code ProtocolViolationLog.Shared.INSTANCE} with no token bucket or per-peer
 * suppression: a remote peer looping connect-handshake-violate produced unbounded log output. Now
 * the shared-shaped sink ({@link ProtocolViolationLog#throttled}) emits the first violation of each
 * type immediately, counts (but does not emit) repeats, and opens the next window with one summary
 * line per repeated type.
 */
final class Regression_net4_violation_log_aggregation {

  private static ProtocolViolation violation(String peer, ProtocolViolationType type) {
    return new ProtocolViolation(peer, type, "junk frame");
  }

  @Test
  @Timeout(15)
  void repeatBurstEmitsFirstOnlyButCountsAll() {
    List<ProtocolViolation> emitted = new CopyOnWriteArrayList<>();
    AtomicLong now = new AtomicLong(0L);
    ProtocolViolationLog log =
        ProtocolViolationLog.throttled(emitted::add, Duration.ofMinutes(1), now::get);

    for (int i = 0; i < 50; i++) {
      log.record(violation("peerA", ProtocolViolationType.MALFORMED_CBOR));
    }
    assertEquals(50, log.total());
    assertEquals(50, log.count(ProtocolViolationType.MALFORMED_CBOR));
    assertEquals(1, emitted.size(), "a 50-violation burst must emit exactly one line");
    assertEquals("peerA", emitted.get(0).peer());
  }

  @Test
  @Timeout(15)
  void nextWindowOpensWithOneSummaryPerType() {
    List<ProtocolViolation> emitted = new CopyOnWriteArrayList<>();
    AtomicLong now = new AtomicLong(0L);
    ProtocolViolationLog log =
        ProtocolViolationLog.throttled(emitted::add, Duration.ofMinutes(1), now::get);

    for (int i = 0; i < 10; i++) {
      log.record(violation("peerA", ProtocolViolationType.MALFORMED_CBOR));
      log.record(violation("peerB", ProtocolViolationType.PROTOCOL_STATE));
    }
    assertEquals(2, emitted.size(), "one first-line per type in the first window");

    now.addAndGet(Duration.ofMinutes(1).toNanos());
    log.record(violation("peerA", ProtocolViolationType.MALFORMED_CBOR));

    // Two summaries (9 suppressed each) + the newly-logged first of the new window.
    assertEquals(5, emitted.size());
    assertEquals(21, log.total());
    long summaries = emitted.stream().filter(v -> v.peer().equals("<aggregate>")).count();
    assertEquals(2, summaries, "one summary line per repeated type");
    assertTrue(
        emitted.stream()
            .filter(v -> v.peer().equals("<aggregate>"))
            .allMatch(v -> v.detail().contains("9 repeat(s)")),
        "summaries count the suppressed repeats: " + emitted);
  }
}
