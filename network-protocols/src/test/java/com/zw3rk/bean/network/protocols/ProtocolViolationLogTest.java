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
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests for the {@link ProtocolViolationLog} observer: per-type counting, the NOOP default, and
 * thread-safe accumulation across the many peer-serving virtual threads that emit into it.
 */
final class ProtocolViolationLogTest {

  @Test
  void recordsAndCountsPerType() {
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    ProtocolViolationLog log = ProtocolViolationLog.counting(seen::set);

    log.record(
        new ProtocolViolation("peerA", ProtocolViolationType.HANDSHAKE_REFUSED, "wrong magic"));
    log.record(
        new ProtocolViolation("peerB", ProtocolViolationType.PROTOCOL_STATE, "out of order"));
    log.record(
        new ProtocolViolation("peerC", ProtocolViolationType.PROTOCOL_STATE, "again"));

    assertEquals(3, log.total());
    assertEquals(1, log.count(ProtocolViolationType.HANDSHAKE_REFUSED));
    assertEquals(2, log.count(ProtocolViolationType.PROTOCOL_STATE));
    assertEquals(0, log.count(ProtocolViolationType.HEADER_CRYPTO));
    // The most recent event reached the configured emitter.
    assertEquals("peerC", seen.get().peer());
  }

  @Test
  void noopSwallowsButIsNeverNull() {
    // NOOP must be safe to wire everywhere as the default: it records nothing and counts nothing.
    ProtocolViolationLog.NOOP.record(
        new ProtocolViolation("p", ProtocolViolationType.MALFORMED_CBOR, "junk"));
    assertEquals(0, ProtocolViolationLog.NOOP.total());
    assertSame(ProtocolViolationLog.NOOP, ProtocolViolationLog.NOOP);
  }

  @Test
  @Timeout(15)
  void countsAreThreadSafe() throws InterruptedException {
    // Many peer-serving virtual threads emit concurrently — the per-type tallies must not lose
    // updates (mirrors how RelayServer fans connections across virtual threads).
    ProtocolViolationLog log = ProtocolViolationLog.counting(v -> {});
    int threads = 16;
    int perThread = 1000;
    CountDownLatch go = new CountDownLatch(1);
    List<Thread> workers =
        java.util.stream.IntStream.range(0, threads)
            .mapToObj(
                t ->
                    Thread.ofVirtual()
                        .unstarted(
                            () -> {
                              try {
                                go.await();
                              } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                              }
                              for (int i = 0; i < perThread; i++) {
                                log.record(
                                    new ProtocolViolation(
                                        "peer" + t,
                                        ProtocolViolationType.MALFORMED_CBOR,
                                        "frame " + i));
                              }
                            }))
            .toList();
    workers.forEach(Thread::start);
    go.countDown();
    for (Thread w : workers) {
      w.join(TimeUnit.SECONDS.toMillis(10));
    }
    assertEquals((long) threads * perThread, log.total());
    assertEquals((long) threads * perThread, log.count(ProtocolViolationType.MALFORMED_CBOR));
  }
}
