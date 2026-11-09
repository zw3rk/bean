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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD44 (overflow replacement loses events and the marker), ZD146 (routine disconnect reported as a
 * PROTOCOL violation), ZD147 (default keepalive deadline above the read timeout) and the ZD43
 * unparseable-header bound constant.
 */
final class Regression_zd43_44_146_147_capture_transport {

  private static final PeerDeliveryObserver.Peer PEER =
      new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

  private static OutboundN2nCaptureTransport.Settings settings(
      Duration readTimeout, int eventCapacity) {
    return new OutboundN2nCaptureTransport.Settings(
        2,
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        readTimeout,
        Duration.ofSeconds(1),
        eventCapacity,
        2,
        List.of());
  }

  private static OutboundN2nCaptureTransport.Event disconnected(int i) {
    return new OutboundN2nCaptureTransport.Event.Disconnected(PEER, "d" + i, Instant.EPOCH);
  }

  private static List<OutboundN2nCaptureTransport.Event> drain(
      OutboundN2nCaptureTransport transport) throws InterruptedException {
    List<OutboundN2nCaptureTransport.Event> out = new ArrayList<>();
    Optional<OutboundN2nCaptureTransport.Event> next;
    while ((next = transport.poll(Duration.ZERO)).isPresent()) {
      out.add(next.get());
    }
    return out;
  }

  // ---- ZD44 ----

  @Test
  void overflowCountsEveryLostEventAndReportsTheTotal() throws Exception {
    OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settings(Duration.ofSeconds(1), 1), (peer, s) -> Optional.empty());
    for (int i = 0; i < 5; i++) {
      transport.emit(disconnected(i));
    }
    assertEquals(5, transport.droppedEvents());
    List<OutboundN2nCaptureTransport.Event> left = drain(transport);
    assertEquals(1, left.size());
    OutboundN2nCaptureTransport.Event.Violation marker =
        (OutboundN2nCaptureTransport.Event.Violation) left.get(0);
    assertEquals(OutboundN2nCaptureTransport.FailureKind.OVERFLOW, marker.kind());
    assertTrue(marker.detail().contains("5 events dropped"), marker.detail());
  }

  @Test
  @Timeout(60)
  void concurrentEmittersNeverLeaveAnOverflowWithoutItsMarker() throws Exception {
    OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settings(Duration.ofSeconds(1), 2), (peer, s) -> Optional.empty());
    int threads = 8;
    int each = 2_000;
    CountDownLatch go = new CountDownLatch(1);
    List<Thread> workers = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      Thread worker =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      go.await();
                    } catch (InterruptedException e) {
                      return;
                    }
                    for (int i = 0; i < each; i++) {
                      transport.emit(disconnected(i));
                    }
                  });
      workers.add(worker);
    }
    go.countDown();
    for (Thread worker : workers) {
      assertTrue(worker.join(Duration.ofSeconds(50)));
    }
    long dropped = transport.droppedEvents();
    assertTrue(dropped > 0);
    List<OutboundN2nCaptureTransport.Event> left = drain(transport);
    long markers =
        left.stream()
            .filter(
                e ->
                    e instanceof OutboundN2nCaptureTransport.Event.Violation v
                        && v.kind() == OutboundN2nCaptureTransport.FailureKind.OVERFLOW)
            .count();
    assertTrue(markers >= 1, "an overflow that dropped " + dropped + " events left no marker");
    // Every emitted event is queued, or dropped and counted (markers are extra, never counted).
    long data = left.size() - markers;
    assertEquals((long) threads * each, data + dropped);
  }

  // ---- ZD146 ----

  @Test
  void routineTransportFailuresAreNotProtocolViolations() {
    assertTrue(
        OutboundN2nCaptureTransport.routineDisconnect(MuxException.peerClosed(0, 8), true));
    assertTrue(
        OutboundN2nCaptureTransport.routineDisconnect(MuxException.peerClosed(3, 8), true));
    assertTrue(
        OutboundN2nCaptureTransport.routineDisconnect(MuxException.channelClosed(2), true));
    assertTrue(
        OutboundN2nCaptureTransport.routineDisconnect(
            new MuxException("bearer write failed", new java.io.IOException("broken pipe")),
            true));
    // Any mux failure while the link is already closing is just the teardown.
    assertTrue(
        OutboundN2nCaptureTransport.routineDisconnect(new MuxException("anything"), false));
  }

  @Test
  void frameViolationsAndNonMuxFailuresStillCount() {
    assertFalse(
        OutboundN2nCaptureTransport.routineDisconnect(
            new MuxException("SDU for mini-protocol 9 not valid on this bearer"), true));
    assertFalse(
        OutboundN2nCaptureTransport.routineDisconnect(new IllegalStateException("bug"), false));
  }

  // ---- ZD147 ----

  @Test
  void defaultKeepAliveDeadlineNeverExceedsReadTimeout() {
    OutboundN2nCaptureTransport.KeepAlivePolicy shortRead =
        OutboundN2nCaptureTransport.defaultKeepAlivePolicy(settings(Duration.ofSeconds(5), 4));
    assertEquals(Duration.ofSeconds(5), shortRead.responseDeadline());
    OutboundN2nCaptureTransport.KeepAlivePolicy longRead =
        OutboundN2nCaptureTransport.defaultKeepAlivePolicy(settings(Duration.ofMinutes(5), 4));
    assertEquals(Duration.ofSeconds(60), longRead.responseDeadline());
    assertEquals(Duration.ofMinutes(5), longRead.interval());
  }

  // ---- ZD43 ----

  @Test
  void unparseableHeaderStreakIsBounded() {
    int streak = 0;
    for (int i = 0; i < OutboundN2nCaptureTransport.MAX_CONSECUTIVE_UNPARSEABLE_HEADERS; i++) {
      streak = OutboundN2nCaptureTransport.nextUnparseableStreak(streak);
    }
    int atBound = streak;
    assertThrows(
        ProtocolException.class, () -> OutboundN2nCaptureTransport.nextUnparseableStreak(atBound));
  }
}
