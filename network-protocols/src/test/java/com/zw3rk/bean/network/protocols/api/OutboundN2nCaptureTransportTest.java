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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class OutboundN2nCaptureTransportTest {
  private static final PeerDeliveryObserver.Peer PEER =
      new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

  @Test
  void deterministicLinkIsOwnedAndClosedWithoutDialing() throws Exception {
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

  @Test
  @Timeout(20)
  void handshakeWillingnessIsIndependentOfAdvertisedPeerContents() throws Exception {
    assertEquals(
        Handshake.PEER_SHARING_ENABLED, observedRequestedPeerSharing(settings(true, List.of())));
    assertEquals(
        Handshake.PEER_SHARING_DISABLED,
        observedRequestedPeerSharing(settings(false, List.of(PEER))));
  }

  private static int observedRequestedPeerSharing(OutboundN2nCaptureTransport.Settings settings)
      throws Exception {
    try (ServerSocket listener = new ServerSocket(0)) {
      AtomicReference<Integer> requestedPeerSharing = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread server =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket socket = listener.accept()) {
                      Mux mux =
                          new Mux(
                              new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
                      try {
                        mux.start();
                        var channel = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                        var proposal = channel.receive(Handshake::decodeProposal);
                        int version = proposal.lastKey();
                        requestedPeerSharing.set(proposal.get(version).peerSharing());
                        channel.send(
                            Handshake.acceptVersion(
                                version,
                                new VersionData(
                                    settings.networkMagic(),
                                    false,
                                    Handshake.PEER_SHARING_ENABLED,
                                    false)));
                      } finally {
                        mux.close();
                      }
                    } catch (Throwable serverFailure) {
                      failure.set(serverFailure);
                    }
                  });
      PeerDeliveryObserver.Peer peer =
          new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
      try (OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings)) {
        transport.connect(peer).ifPresent(PeerSelectionRuntime.Connection::close);
      }
      server.join(5_000);
      assertFalse(server.isAlive());
      if (failure.get() != null) {
        throw new AssertionError("handshake server failed", failure.get());
      }
      return requestedPeerSharing.get();
    }
  }

  private static OutboundN2nCaptureTransport.Settings settings(
      boolean peerSharingWilling, List<PeerDeliveryObserver.Peer> advertisedPeers)
      throws ReflectiveOperationException {
    return OutboundN2nCaptureTransport.Settings.class
        .getConstructor(
            long.class,
            Duration.class,
            Duration.class,
            Duration.class,
            Duration.class,
            int.class,
            int.class,
            boolean.class,
            List.class)
        .newInstance(
            2L,
            Duration.ofSeconds(1),
            Duration.ofSeconds(1),
            Duration.ofSeconds(1),
            Duration.ofSeconds(1),
            32,
            2,
            peerSharingWilling,
            advertisedPeers);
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
