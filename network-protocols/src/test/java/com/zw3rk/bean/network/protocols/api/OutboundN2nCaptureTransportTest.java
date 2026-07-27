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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class OutboundN2nCaptureTransportTest {
  private static final PeerDeliveryObserver.Peer PEER =
      new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

  @Test
  void deterministicLinkIsOwnedAndClosedWithoutDialing() {
    AtomicBoolean closed = new AtomicBoolean();
    OutboundN2nCaptureTransport.Link link =
        new OutboundN2nCaptureTransport.Link() {
          @Override
          public PeerDeliveryObserver.Peer peer() {
            return PEER;
          }

          @Override
          public void activate() {}

          @Override
          public void deactivate() {}

          @Override
          public List<PeerDeliveryObserver.Peer> discover(int limit) {
            return List.of();
          }

          @Override
          public boolean isAlive() {
            return !closed.get();
          }

          @Override
          public boolean supportsPeerSharing() {
            return false;
          }

          @Override
          public Optional<byte[]> fetchBlock(N2nResponderSession.Point point) {
            return Optional.of(new byte[] {1, 2, 3});
          }

          @Override
          public void close() {
            closed.set(true);
          }
        };
    OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(settings(), (peer, ignored) -> Optional.of(link));

    assertTrue(transport.connect(PEER).isPresent());
    byte[] block =
        transport.fetchBlock(PEER, N2nResponderSession.Point.at(1, new byte[32])).orElseThrow();
    block[0] = 9;
    assertArrayEquals(
        new byte[] {1, 2, 3},
        transport.fetchBlock(PEER, N2nResponderSession.Point.at(1, new byte[32])).orElseThrow());
    transport.close();
    assertTrue(closed.get());
    assertInstanceOf(
        OutboundN2nCaptureTransport.Event.Closed.class,
        transport.poll(Duration.ZERO).orElseThrow());
  }

  @Test
  void settingsBoundEveryUntrustedCollectionAndResource() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OutboundN2nCaptureTransport.Settings(
                2,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Integer.MAX_VALUE,
                1,
                List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OutboundN2nCaptureTransport.Settings(
                2,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                32,
                Integer.MAX_VALUE,
                List.of()));
  }

  @Test
  void eventValuesOwnRawHeaders() {
    byte[] raw = {1, 2};
    OutboundN2nCaptureTransport.Event.RollForward event =
        new OutboundN2nCaptureTransport.Event.RollForward(
            PEER,
            N2nResponderSession.Point.at(1, new byte[32]),
            new N2nResponderSession.Tip(N2nResponderSession.Point.at(2, new byte[32]), 2),
            raw,
            Instant.EPOCH);
    raw[0] = 9;
    event.rawHeaderCbor()[1] = 9;
    assertArrayEquals(new byte[] {1, 2}, event.rawHeaderCbor());
  }

  @Test
  void closingReturnedCapabilityReleasesTransportCapacityForRedial() {
    AtomicInteger dials = new AtomicInteger();
    OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            new OutboundN2nCaptureTransport.Settings(
                2,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                32,
                1,
                List.of()),
            (peer, ignored) -> {
              dials.incrementAndGet();
              return Optional.of(link(peer));
            });

    transport.connect(PEER).orElseThrow().close();

    assertTrue(
        transport.connect(PEER).isPresent(), "closed links must not consume transport slots");
    assertTrue(dials.get() >= 2);
    transport.close();
  }

  private static OutboundN2nCaptureTransport.Link link(PeerDeliveryObserver.Peer peer) {
    AtomicBoolean closed = new AtomicBoolean();
    return new OutboundN2nCaptureTransport.Link() {
      @Override
      public PeerDeliveryObserver.Peer peer() {
        return peer;
      }

      @Override
      public void activate() {}

      @Override
      public void deactivate() {}

      @Override
      public List<PeerDeliveryObserver.Peer> discover(int limit) {
        return List.of();
      }

      @Override
      public boolean isAlive() {
        return !closed.get();
      }

      @Override
      public boolean supportsPeerSharing() {
        return false;
      }

      @Override
      public Optional<byte[]> fetchBlock(N2nResponderSession.Point point) {
        return Optional.empty();
      }

      @Override
      public void close() {
        closed.set(true);
      }
    };
  }

  private static OutboundN2nCaptureTransport.Settings settings() {
    return new OutboundN2nCaptureTransport.Settings(
        2,
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        32,
        2,
        List.of());
  }
}
