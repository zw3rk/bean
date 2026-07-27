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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class InboundN2nListenerTest {

  @Test
  void settingsBoundUntrustedResourceInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(0, 2, 0, false, false, false, true, 32));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(65_536, 2, 1, false, false, false, true, 32));
  }

  @Test
  void testControllerProvesStartCapShedAndIdempotentCloseWithoutBinding() throws Exception {
    AtomicBoolean started = new AtomicBoolean();
    AtomicBoolean closed = new AtomicBoolean();
    AtomicInteger cap = new AtomicInteger(8);
    InboundN2nListener.Controller controller =
        new InboundN2nListener.Controller() {
          @Override
          public void start() {
            started.set(true);
          }

          @Override
          public int port() {
            return 3001;
          }

          @Override
          public N2nResponderSession.Snapshot snapshot() {
            return new N2nResponderSession.Snapshot(3, 8, cap.get(), 0, !closed.get());
          }

          @Override
          public void setConnectionLimit(int limit) {
            cap.set(limit);
          }

          @Override
          public int shedTo(int target) {
            return Math.max(0, 3 - target);
          }

          @Override
          public Optional<N2nResponderSession.Event> poll(Duration timeout) {
            return Optional.empty();
          }

          @Override
          public void close() {
            closed.set(true);
          }
        };

    N2nResponderSession session = InboundN2nListener.fromController(controller);
    assertFalse(started.get(), "constructing a listener must not race ahead of the owner's start");
    session.start();
    assertTrue(started.get());
    assertEquals(3001, session.port());
    session.setConnectionLimit(4);
    assertEquals(4, session.snapshot().effectiveConnectionLimit());
    assertEquals(2, session.shedTo(1));
    assertFalse(session.isClosed());
    session.close();
    session.close();
    assertTrue(session.isClosed());
    assertTrue(closed.get());
    assertInstanceOf(
        N2nResponderSession.Event.Closed.class,
        session.poll(Duration.ZERO).orElseThrow(),
        "close must be an explicit terminal event, not an ambiguous empty poll");
  }

  @Test
  void chainViewIsStrictlyReadOnlyAtTheBoundary() {
    assertEquals(
        4,
        java.util.Arrays.stream(InboundN2nListener.ChainView.class.getDeclaredMethods())
            .filter(method -> java.lang.reflect.Modifier.isAbstract(method.getModifiers()))
            .count());
  }

  @Test
  void settingsHaveDefensibleHardUpperBounds() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(
                0, 2, Integer.MAX_VALUE, false, false, false, true, 32));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, Integer.MAX_VALUE));
    List<PeerDeliveryObserver.Peer> tooManyPeers =
        java.util.stream.IntStream.range(0, 256)
            .mapToObj(
                i ->
                    new PeerDeliveryObserver.Peer(
                        new byte[] {1, 2, (byte) (i >>> 8), (byte) i}, 3001))
            .toList();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(
                0, 2, 1, false, false, false, true, 32, tooManyPeers, true));
  }

  @Test
  void explicitTransactionDeliveryBypassesTheBoundedObservationBufferAndOwnsBytes() {
    byte[][] delivered = new byte[1][];
    AtomicInteger fallbackEvents = new AtomicInteger();
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            0,
            2,
            1,
            false,
            false,
            true,
            false,
            1,
            List.of(),
            false,
            Optional.of(raw -> delivered[0] = raw));
    var consumer =
        InboundN2nListener.transactionConsumer(
            settings, ignored -> fallbackEvents.incrementAndGet());
    byte[] raw = {1, 2, 3};

    consumer.receive(raw);
    raw[0] = 9;

    assertEquals(
        0, fallbackEvents.get(), "explicit lossless delivery must bypass observation queue");
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {1, 2, 3}, delivered[0]);
  }
}
