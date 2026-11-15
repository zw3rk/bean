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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        transport
            .fetchBlock(PEER, N2nResponderSession.Point.at(1, new byte[32]))
            .orElseThrow()
            .bytes();
    block[0] = 9;
    assertArrayEquals(
        new byte[] {1, 2, 3},
        transport
            .fetchBlock(PEER, N2nResponderSession.Point.at(1, new byte[32]))
            .orElseThrow()
            .bytes());
    // HC56: a block that is no block at all is captured and flagged, never thrown away.
    OutboundN2nCaptureTransport.FetchedBlock judged =
        transport.fetchBlock(PEER, N2nResponderSession.Point.at(1, new byte[32])).orElseThrow();
    assertFalse(judged.verified());
    assertFalse(judged.reason().isEmpty());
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
  void eventValuesOwnMutablePayloads() {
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

    List<PeerDeliveryObserver.Peer> discovered = new ArrayList<>(List.of(PEER));
    OutboundN2nCaptureTransport.Event.PeerDiscovery discovery =
        new OutboundN2nCaptureTransport.Event.PeerDiscovery(PEER, discovered, Instant.EPOCH);
    discovered.clear();
    assertEquals(List.of(PEER), discovery.peers());
    assertThrows(UnsupportedOperationException.class, () -> discovery.peers().clear());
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

  @Test
  @Timeout(10)
  void handshakeRefusalIsPublishedAsProviderTelemetry() throws Exception {
    try (ServerSocket listener = LoopbackBind.serverSocket()) {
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
                        var handshake = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                        handshake.receive(Handshake::decodeOffers);
                        handshake.send(Handshake.refuseVersionMismatch(List.of(6)));
                      } finally {
                        mux.close();
                      }
                    } catch (Throwable serverFailure) {
                      failure.set(serverFailure);
                    }
                  });
      PeerDeliveryObserver.Peer refusedPeer =
          new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());

      try (OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings())) {
        assertTrue(transport.connect(refusedPeer).isEmpty());
        OutboundN2nCaptureTransport.Event.HandshakeRefused refused =
            awaitEvent(
                transport,
                OutboundN2nCaptureTransport.Event.HandshakeRefused.class,
                Duration.ofSeconds(1));
        assertEquals(refusedPeer, refused.peer());
        assertTrue(refused.reason().contains("VersionMismatch"), refused.reason());
      }
      awaitServer(server, failure);
    }
  }

  @Test
  @Timeout(10)
  void successfulPeerDiscoveryIsPublishedAsCopiedProviderTelemetry() throws Exception {
    PeerAddress shared = new PeerAddress.Ipv4(0x08080808L, 3001);
    PeerDeliveryObserver.Peer expected =
        new PeerDeliveryObserver.Peer(new byte[] {8, 8, 8, 8}, 3001);
    try (ServerSocket listener = LoopbackBind.serverSocket()) {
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
                        var handshake = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                        var proposal = handshake.receive(Handshake::decodeOffers);
                        int version = proposal.lastKey();
                        handshake.send(
                            Handshake.acceptVersion(
                                version,
                                new VersionData(
                                    settings().networkMagic(),
                                    false,
                                    Handshake.PEER_SHARING_ENABLED,
                                    false)));
                        new PeerSharingServer(
                                mux.responderChannel(MiniProtocolId.PEER_SHARING),
                                amount -> List.of(shared))
                            .run();
                      } finally {
                        mux.close();
                      }
                    } catch (Throwable serverFailure) {
                      failure.set(serverFailure);
                    }
                  });
      PeerDeliveryObserver.Peer source =
          new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());

      try (OutboundN2nCaptureTransport transport =
          OutboundN2nCaptureTransport.open(settings(true, List.of()))) {
        PeerSelectionRuntime.Connection connection = transport.connect(source).orElseThrow();
        assertEquals(List.of(expected), connection.discover(1));
        OutboundN2nCaptureTransport.Event.PeerDiscovery discovery =
            awaitEvent(
                transport,
                OutboundN2nCaptureTransport.Event.PeerDiscovery.class,
                Duration.ofSeconds(1));
        assertEquals(source, discovery.peer());
        assertEquals(List.of(expected), discovery.peers());
        assertThrows(UnsupportedOperationException.class, () -> discovery.peers().clear());
        connection.close();
      }
      awaitServer(server, failure);
    }
  }

  @Test
  void peerDiscoveryOverflowIsAttributedToTheDiscoveringPeer() throws Exception {
    try (OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settingsWithEventCapacity(1), (peer, ignored) -> Optional.of(link(peer)))) {
      PeerSelectionRuntime.Connection connection = transport.connect(PEER).orElseThrow();

      connection.discover(1);
      connection.discover(1);

      OutboundN2nCaptureTransport.Event.Violation overflow =
          assertInstanceOf(
              OutboundN2nCaptureTransport.Event.Violation.class,
              transport.poll(Duration.ZERO).orElseThrow());
      assertEquals(OutboundN2nCaptureTransport.FailureKind.OVERFLOW, overflow.kind());
      assertEquals(PEER, overflow.peer());
    }
  }

  @Test
  @Timeout(10)
  void handshakeRefusalOverflowIsAttributedToTheRefusingPeer() throws Exception {
    try (KeepAlivePeer accepted = KeepAlivePeer.responding();
        ServerSocket listener = LoopbackBind.serverSocket()) {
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
                        var handshake = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                        handshake.receive(Handshake::decodeOffers);
                        handshake.send(Handshake.refuseVersionMismatch(List.of(6)));
                      } finally {
                        mux.close();
                      }
                    } catch (Throwable serverFailure) {
                      failure.set(serverFailure);
                    }
                  });
      PeerDeliveryObserver.Peer refused =
          new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());

      try (OutboundN2nCaptureTransport transport =
          OutboundN2nCaptureTransport.open(settingsWithEventCapacity(1))) {
        assertTrue(transport.connect(accepted.peer()).isPresent());
        assertTrue(transport.connect(refused).isEmpty());
        OutboundN2nCaptureTransport.Event.Violation overflow =
            assertInstanceOf(
                OutboundN2nCaptureTransport.Event.Violation.class,
                transport.poll(Duration.ZERO).orElseThrow());
        assertEquals(OutboundN2nCaptureTransport.FailureKind.OVERFLOW, overflow.kind());
        assertEquals(refused, overflow.peer());
      }
      awaitServer(server, failure);
    }
  }

  @Test
  void callbackModeIsSynchronousOrderedLosslessAndRetainsFetchAndPoll() throws Exception {
    List<OutboundN2nCaptureTransport.CaptureEvent> delivered = new ArrayList<>();
    AtomicReference<byte[]> fetched = new AtomicReference<>();
    AtomicReference<OutboundN2nCaptureTransport.Event> polled = new AtomicReference<>();
    OutboundN2nCaptureTransport[] holder = new OutboundN2nCaptureTransport[1];
    OutboundN2nCaptureTransport.CaptureDelivery delivery =
        event -> {
          delivered.add(event);
          switch (event) {
            case OutboundN2nCaptureTransport.CaptureEvent.RollForward forward ->
                fetched.set(
                    holder[0].fetchBlock(forward.peer(), forward.point()).orElseThrow().bytes());
            case OutboundN2nCaptureTransport.CaptureEvent.Rollback ignored ->
                polled.set(pollUnchecked(holder[0]).orElseThrow());
            case OutboundN2nCaptureTransport.CaptureEvent.TransactionId ignored ->
                throw new AssertionError("this characterization emits only chain events");
            case OutboundN2nCaptureTransport.CaptureEvent.TransactionBody ignored ->
                throw new AssertionError("this characterization emits only chain events");
          }
        };
    try (OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settingsWithEventCapacity(1),
            (peer, ignored) -> Optional.of(link(peer, () -> {}, Optional.of(new byte[] {7, 8, 9}))),
            delivery)) {
      holder[0] = transport;
      PeerSelectionRuntime.Connection connection = transport.connect(PEER).orElseThrow();
      connection.discover(1); // Fill the legacy telemetry queue before either capture delivery.
      byte[] raw = {1, 2, 3};

      transport.emit(rollForward(PEER, 1, raw));
      assertEquals(1, delivered.size(), "delivery is complete before emit returns");
      transport.emit(rollback(PEER, 0));

      assertInstanceOf(
          OutboundN2nCaptureTransport.CaptureEvent.RollForward.class, delivered.get(0));
      assertInstanceOf(OutboundN2nCaptureTransport.CaptureEvent.Rollback.class, delivered.get(1));
      OutboundN2nCaptureTransport.CaptureEvent.RollForward forward =
          (OutboundN2nCaptureTransport.CaptureEvent.RollForward) delivered.getFirst();
      raw[0] = 9;
      forward.rawHeaderCbor()[1] = 9;
      assertArrayEquals(new byte[] {1, 2, 3}, forward.rawHeaderCbor());
      assertArrayEquals(new byte[] {7, 8, 9}, fetched.get(), "delivery may fetch the block");
      assertInstanceOf(
          OutboundN2nCaptureTransport.Event.PeerDiscovery.class,
          polled.get(),
          "delivery may poll legacy telemetry without deadlocking");
      assertTrue(transport.poll(Duration.ZERO).isEmpty(), "capture bypasses the bounded queue");
    }
  }

  @Test
  void callbackFailureIsExplicitlyClassifiedAsDeliveryFailure() throws Exception {
    try (OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settings(),
            (peer, ignored) -> Optional.of(link(peer)),
            event -> {
              throw new IllegalStateException("delivery failed");
            })) {
      assertThrows(RuntimeException.class, () -> transport.emit(rollback(PEER, 0)));
      OutboundN2nCaptureTransport.Event.Violation violation =
          assertInstanceOf(
              OutboundN2nCaptureTransport.Event.Violation.class,
              transport.poll(Duration.ZERO).orElseThrow());
      assertEquals(OutboundN2nCaptureTransport.FailureKind.DELIVERY, violation.kind());
      assertEquals(PEER, violation.peer());
      assertEquals("delivery failed", violation.detail());
    }
  }

  @Test
  @Timeout(10)
  void concurrentPeerCallbacksCanCloseReentrantlyWithoutAJoinCycle() throws Exception {
    PeerDeliveryObserver.Peer other =
        new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 2}, 3002);
    CountDownLatch entered = new CountDownLatch(2);
    Map<PeerDeliveryObserver.Peer, Thread> callbackThreads = new ConcurrentHashMap<>();
    Map<PeerDeliveryObserver.Peer, CountDownLatch> returned =
        Map.of(PEER, new CountDownLatch(1), other, new CountDownLatch(1));
    List<OutboundN2nCaptureTransport.Event> terminalEvents = new CopyOnWriteArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    OutboundN2nCaptureTransport[] holder = new OutboundN2nCaptureTransport[1];
    OutboundN2nCaptureTransport.CaptureDelivery delivery =
        event -> {
          callbackThreads.put(event.peer(), Thread.currentThread());
          entered.countDown();
          awaitUnchecked(entered);
          try {
            holder[0].close();
            pollUnchecked(holder[0]).ifPresent(terminalEvents::add);
          } finally {
            returned.get(event.peer()).countDown();
          }
        };
    OutboundN2nCaptureTransport transport =
        OutboundN2nCaptureTransport.fromDialer(
            settings(),
            (peer, ignored) ->
                Optional.of(
                    link(
                        peer,
                        () -> {
                          if (callbackThreads.get(peer) != Thread.currentThread()) {
                            awaitUnchecked(returned.get(peer));
                          }
                        },
                        Optional.empty())),
            delivery);
    holder[0] = transport;
    transport.connect(PEER).orElseThrow();
    transport.connect(other).orElseThrow();

    Thread first =
        Thread.ofVirtual()
            .start(
                () ->
                    emitCapturingFailure(transport, rollForward(PEER, 1, new byte[] {1}), failure));
    Thread second =
        Thread.ofVirtual()
            .start(() -> emitCapturingFailure(transport, rollback(other, 0), failure));
    first.join(3_000);
    second.join(3_000);

    assertFalse(first.isAlive(), "the first callback must not join itself or its peer");
    assertFalse(second.isAlive(), "the concurrent callback must not await the closing callback");
    assertTrue(failure.get() == null, () -> "callback failed: " + failure.get());
    assertEquals(1, terminalEvents.size(), "callback mode retains exactly one CLOSED queue event");
    assertInstanceOf(OutboundN2nCaptureTransport.Event.Closed.class, terminalEvents.getFirst());
    assertTrue(transport.poll(Duration.ZERO).isEmpty());
  }

  @Test
  @Timeout(10)
  void explicitKeepAlivePolicyProbesImmediatelyThenAtItsOwnInterval() throws Exception {
    Duration interval = Duration.ofSeconds(1);
    try (KeepAlivePeer peer = KeepAlivePeer.responding();
        OutboundN2nCaptureTransport transport =
            OutboundN2nCaptureTransport.open(
                settings(Duration.ofSeconds(2), Duration.ofMillis(500)),
                new OutboundN2nCaptureTransport.KeepAlivePolicy(
                    interval, Duration.ofMillis(250)))) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      long activatedAt = System.nanoTime();
      connection.activate();

      assertTrue(peer.awaitProbes(3, Duration.ofSeconds(4)), "three probes should arrive");
      List<Long> probes = peer.probeNanos();
      assertTrue(
          probes.getFirst() - activatedAt < Duration.ofMillis(500).toNanos(),
          "the first probe is immediate");
      assertTrue(
          probes.get(1) - probes.getFirst() >= Duration.ofMillis(750).toNanos(),
          "the configured interval separates successful probes");
      assertTrue(
          probes.get(1) - probes.getFirst() < Duration.ofMillis(1_750).toNanos(),
          "the probe cadence uses the policy interval instead of the bearer read timeout");
      assertTrue(
          probes.get(2) - probes.get(1) >= Duration.ofMillis(750).toNanos(),
          "the configured interval remains stable");
      assertTrue(
          probes.get(2) - probes.get(1) < Duration.ofMillis(1_750).toNanos(),
          "the policy interval remains the steady-state cadence");
    }
  }

  @Test
  @Timeout(10)
  void keepAliveResponseDeadlineIsIndependentOfTheLongerReadTimeout() throws Exception {
    try (KeepAlivePeer peer = KeepAlivePeer.silent();
        OutboundN2nCaptureTransport transport =
            OutboundN2nCaptureTransport.open(
                settings(Duration.ofSeconds(2), Duration.ofMillis(500)),
                new OutboundN2nCaptureTransport.KeepAlivePolicy(
                    Duration.ofSeconds(1), Duration.ofMillis(100)))) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      long activatedAt = System.nanoTime();
      connection.activate();

      assertTrue(peer.awaitProbes(1, Duration.ofSeconds(1)), "the immediate probe should arrive");
      assertTrue(
          awaitViolation(transport, Duration.ofSeconds(1)),
          "a silent peer must fail at the per-probe deadline");
      assertTrue(
          System.nanoTime() - activatedAt < Duration.ofSeconds(1).toNanos(),
          "the two-second bearer read timeout must not mask the 100 ms keepalive deadline");
    }
  }

  @Test
  @Timeout(10)
  void closeInterruptsAKeepAliveTaskSleepingForALongPolicyInterval() throws Exception {
    try (KeepAlivePeer peer = KeepAlivePeer.responding()) {
      OutboundN2nCaptureTransport transport =
          OutboundN2nCaptureTransport.open(
              settings(Duration.ofSeconds(2), Duration.ofMillis(300)),
              new OutboundN2nCaptureTransport.KeepAlivePolicy(
                  Duration.ofSeconds(30), Duration.ofMillis(250)));
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();
      assertTrue(peer.awaitProbes(1, Duration.ofSeconds(1)), "the initial probe should complete");

      long closeStarted = System.nanoTime();
      assertDoesNotThrow(transport::close);
      assertTrue(
          System.nanoTime() - closeStarted < Duration.ofSeconds(1).toNanos(),
          "close must interrupt the long inter-probe sleep before joining");
    }
  }

  @Test
  void keepAlivePolicyCannotPromiseADeadlineBeyondTheBearerReadTimeout() {
    OutboundN2nCaptureTransport.Settings settings =
        settings(Duration.ofMillis(250), Duration.ofMillis(250));
    OutboundN2nCaptureTransport.KeepAlivePolicy policy =
        new OutboundN2nCaptureTransport.KeepAlivePolicy(
            Duration.ofMillis(100), Duration.ofMillis(500));

    assertThrows(
        IllegalArgumentException.class, () -> OutboundN2nCaptureTransport.open(settings, policy));
  }

  @Test
  void keepAlivePolicyRejectsInvalidIntervalsWithStableExceptionTypes() {
    Duration responseDeadline = Duration.ofMillis(100);

    assertThrows(
        NullPointerException.class,
        () -> new OutboundN2nCaptureTransport.KeepAlivePolicy(null, responseDeadline));
    assertDoesNotThrow(
        () ->
            new OutboundN2nCaptureTransport.KeepAlivePolicy(
                Duration.ofMillis(Integer.MAX_VALUE), responseDeadline));
    for (Duration interval :
        List.of(
            Duration.ZERO,
            Duration.ofNanos(-1),
            Duration.ofMillis((long) Integer.MAX_VALUE + 1),
            Duration.ofSeconds(Long.MAX_VALUE))) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new OutboundN2nCaptureTransport.KeepAlivePolicy(interval, responseDeadline));
    }
  }

  @Test
  void keepAlivePolicyRejectsInvalidResponseDeadlinesWithStableExceptionTypes() {
    Duration interval = Duration.ofMillis(100);

    assertThrows(
        NullPointerException.class,
        () -> new OutboundN2nCaptureTransport.KeepAlivePolicy(interval, null));
    assertDoesNotThrow(
        () ->
            new OutboundN2nCaptureTransport.KeepAlivePolicy(
                interval, Duration.ofMillis(Integer.MAX_VALUE)));
    for (Duration responseDeadline :
        List.of(
            Duration.ZERO,
            Duration.ofNanos(-1),
            Duration.ofMillis((long) Integer.MAX_VALUE + 1),
            Duration.ofSeconds(Long.MAX_VALUE))) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new OutboundN2nCaptureTransport.KeepAlivePolicy(interval, responseDeadline));
    }
  }

  @Test
  void explicitOpenAcceptsAResponseDeadlineEqualToTheReadTimeoutAndRejectsNulls() {
    Duration readTimeout = Duration.ofMillis(250);
    OutboundN2nCaptureTransport.Settings settings = settings(readTimeout, Duration.ofMillis(250));
    OutboundN2nCaptureTransport.KeepAlivePolicy policy =
        new OutboundN2nCaptureTransport.KeepAlivePolicy(Duration.ofMillis(100), readTimeout);

    assertThrows(
        NullPointerException.class,
        () -> OutboundN2nCaptureTransport.open((OutboundN2nCaptureTransport.Settings) null));
    assertThrows(NullPointerException.class, () -> OutboundN2nCaptureTransport.open(null, policy));
    assertThrows(
        NullPointerException.class, () -> OutboundN2nCaptureTransport.open(settings, null));
    try (OutboundN2nCaptureTransport ignored =
        assertDoesNotThrow(() -> OutboundN2nCaptureTransport.open(settings, policy))) {
      // The equality boundary is valid; no connection is opened.
    }
  }

  @Test
  @Timeout(10)
  void legacyOpenStillUsesReadTimeoutAsItsInterProbeInterval() throws Exception {
    Duration readTimeout = Duration.ofMillis(250);
    try (KeepAlivePeer peer = KeepAlivePeer.respondingWithInboundTraffic();
        OutboundN2nCaptureTransport transport =
            OutboundN2nCaptureTransport.open(settings(readTimeout, Duration.ofMillis(500)))) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();
      assertTrue(peer.awaitProbes(1, Duration.ofSeconds(1)), "the first legacy probe is immediate");
      assertFalse(
          peer.awaitProbes(2, Duration.ofMillis(100)),
          "legacy open must not replace readTimeout with the new policy default");
      assertTrue(
          peer.awaitProbes(2, Duration.ofSeconds(1)),
          "legacy open keeps readTimeout as its inter-probe interval");
    }
  }

  private static boolean awaitViolation(OutboundN2nCaptureTransport transport, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      Optional<OutboundN2nCaptureTransport.Event> event = transport.poll(Duration.ofMillis(25));
      if (event.orElse(null) instanceof OutboundN2nCaptureTransport.Event.Violation) {
        return true;
      }
    }
    return false;
  }

  private static <T extends OutboundN2nCaptureTransport.Event> T awaitEvent(
      OutboundN2nCaptureTransport transport, Class<T> type, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      Optional<OutboundN2nCaptureTransport.Event> event = transport.poll(Duration.ofMillis(25));
      if (event.isPresent() && type.isInstance(event.get())) {
        return type.cast(event.get());
      }
    }
    throw new AssertionError("timed out awaiting " + type.getSimpleName());
  }

  private static void awaitServer(Thread server, AtomicReference<Throwable> failure)
      throws InterruptedException {
    server.join(5_000);
    assertFalse(server.isAlive(), "telemetry test peer must terminate");
    if (failure.get() != null) {
      throw new AssertionError("telemetry test peer failed", failure.get());
    }
  }

  private static int observedRequestedPeerSharing(OutboundN2nCaptureTransport.Settings settings)
      throws Exception {
    try (ServerSocket listener = LoopbackBind.serverSocket()) {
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
                        var proposal = channel.receive(Handshake::decodeOffers);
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
    return link(peer, () -> {}, Optional.empty());
  }

  private static OutboundN2nCaptureTransport.Link link(
      PeerDeliveryObserver.Peer peer, Runnable onClose, Optional<byte[]> block) {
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
        return block;
      }

      @Override
      public void close() {
        if (closed.compareAndSet(false, true)) {
          onClose.run();
        }
      }
    };
  }

  private static OutboundN2nCaptureTransport.Event.RollForward rollForward(
      PeerDeliveryObserver.Peer peer, long slot, byte[] raw) {
    N2nResponderSession.Point point = N2nResponderSession.Point.at(slot, new byte[32]);
    return new OutboundN2nCaptureTransport.Event.RollForward(
        peer, point, new N2nResponderSession.Tip(point, slot), raw, Instant.EPOCH);
  }

  private static OutboundN2nCaptureTransport.Event.Rollback rollback(
      PeerDeliveryObserver.Peer peer, long slot) {
    N2nResponderSession.Point point = N2nResponderSession.Point.at(slot, new byte[32]);
    return new OutboundN2nCaptureTransport.Event.Rollback(
        peer, point, new N2nResponderSession.Tip(point, slot), Instant.EPOCH);
  }

  private static Optional<OutboundN2nCaptureTransport.Event> pollUnchecked(
      OutboundN2nCaptureTransport transport) {
    try {
      return transport.poll(Duration.ZERO);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void awaitUnchecked(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void emitCapturingFailure(
      OutboundN2nCaptureTransport transport,
      OutboundN2nCaptureTransport.Event event,
      AtomicReference<Throwable> failure) {
    try {
      transport.emit(event);
    } catch (Throwable callbackFailure) {
      failure.compareAndSet(null, callbackFailure);
    }
  }

  private static OutboundN2nCaptureTransport.Settings settings() {
    return settings(Duration.ofSeconds(1), Duration.ofSeconds(1));
  }

  private static OutboundN2nCaptureTransport.Settings settingsWithEventCapacity(int eventCapacity) {
    return new OutboundN2nCaptureTransport.Settings(
        2,
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        eventCapacity,
        2,
        List.of());
  }

  private static OutboundN2nCaptureTransport.Settings settings(
      Duration readTimeout, Duration shutdownTimeout) {
    return new OutboundN2nCaptureTransport.Settings(
        2,
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        readTimeout,
        shutdownTimeout,
        32,
        2,
        List.of());
  }

  private static final class KeepAlivePeer implements AutoCloseable {
    private final ServerSocket listener;
    private final boolean respond;
    private final boolean driveInboundTraffic;
    private final List<Long> probeNanos = new CopyOnWriteArrayList<>();
    private final AtomicReference<Mux> mux = new AtomicReference<>();
    private final AtomicReference<Thread> inboundKeepAlive = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean handshakeComplete = new AtomicBoolean();
    private final Thread server;

    private KeepAlivePeer(boolean respond, boolean driveInboundTraffic) throws Exception {
      this.listener = LoopbackBind.serverSocket();
      this.respond = respond;
      this.driveInboundTraffic = driveInboundTraffic;
      server = Thread.ofVirtual().name("keepalive-policy-peer").start(this::serve);
    }

    static KeepAlivePeer responding() throws Exception {
      return new KeepAlivePeer(true, false);
    }

    static KeepAlivePeer respondingWithInboundTraffic() throws Exception {
      return new KeepAlivePeer(true, true);
    }

    static KeepAlivePeer silent() throws Exception {
      return new KeepAlivePeer(false, false);
    }

    PeerDeliveryObserver.Peer peer() {
      return new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
    }

    List<Long> probeNanos() {
      return List.copyOf(probeNanos);
    }

    boolean awaitProbes(int count, Duration timeout) throws InterruptedException {
      long deadline = System.nanoTime() + timeout.toNanos();
      while (probeNanos.size() < count) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          return false;
        }
        TimeUnit.NANOSECONDS.sleep(Math.min(remaining, Duration.ofMillis(5).toNanos()));
      }
      return true;
    }

    private void serve() {
      try (Socket socket = listener.accept()) {
        Mux accepted = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.set(accepted);
        accepted.start();
        HandshakeServer.respond(
            accepted.responderChannel(MiniProtocolId.HANDSHAKE), settings().networkMagic());
        handshakeComplete.set(true);
        if (driveInboundTraffic) {
          inboundKeepAlive.set(
              Thread.ofVirtual()
                  .name("keepalive-policy-inbound-traffic")
                  .start(() -> driveInboundKeepAlive(accepted)));
        }
        var keepAlive = accepted.responderChannel(MiniProtocolId.KEEP_ALIVE);
        while (!accepted.isClosed()) {
          switch (keepAlive.receive(KeepAlive::decodeRequest)) {
            case KeepAlive.Request.Probe probe -> {
              probeNanos.add(System.nanoTime());
              if (respond) {
                keepAlive.send(KeepAlive.response(probe.cookie()));
              }
            }
            case KeepAlive.Request.Done ignored -> {
              return;
            }
          }
        }
      } catch (Throwable serverFailure) {
        if (!closing.get() && !handshakeComplete.get()) {
          failure.set(serverFailure);
        }
      }
    }

    private void driveInboundKeepAlive(Mux accepted) {
      KeepAliveClient client = new KeepAliveClient(accepted.channel(MiniProtocolId.KEEP_ALIVE));
      int cookie = 1;
      try {
        while (!accepted.isClosed()) {
          client.probe(cookie++);
          Thread.sleep(Duration.ofMillis(25));
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (RuntimeException closed) {
        // The test/transport close owns this mux and terminates the reverse-direction traffic.
      }
    }

    @Override
    public void close() throws Exception {
      closing.set(true);
      Mux accepted = mux.get();
      if (accepted != null) {
        accepted.close();
      }
      listener.close();
      server.join(2_000);
      assertFalse(server.isAlive(), "keepalive test peer must terminate");
      Thread inbound = inboundKeepAlive.get();
      if (inbound != null) {
        inbound.join(2_000);
        assertFalse(inbound.isAlive(), "reverse keepalive traffic must terminate");
      }
      Throwable serverFailure = failure.get();
      if (serverFailure != null) {
        throw new AssertionError("keepalive test peer failed", serverFailure);
      }
    }
  }
}
