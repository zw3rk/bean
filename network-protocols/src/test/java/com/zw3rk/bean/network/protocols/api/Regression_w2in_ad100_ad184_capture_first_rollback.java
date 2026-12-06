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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * AD100: the capture follower swallowed the first RollBackward unconditionally, so a rollback to an
 * ancestor of the intersect point was dropped. Only a rollback TO the intersect point is the
 * protocol's initial echo. AD184: a RollBackward carrying a 1..31-byte hash point is peer
 * corruption (a CORRUPTION violation), not an IllegalArgumentException out of the follower.
 */
final class Regression_w2in_ad100_ad184_capture_first_rollback {

  private static final long MAGIC = 2;
  private static final Point TIP = Point.at(100, filled(32, 0x11));
  private static final Point ANCESTOR = Point.at(90, filled(32, 0x0A));

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void firstRollbackToTheIntersectIsSilent() throws Exception {
    // (+) the initial echo is still swallowed
    List<OutboundN2nCaptureTransport.Event> seen = run(TIP);
    assertTrue(
        seen.stream().noneMatch(OutboundN2nCaptureTransport.Event.Rollback.class::isInstance),
        "an echo of the intersect point is not a rollback, saw " + seen);
    assertTrue(
        seen.stream().anyMatch(OutboundN2nCaptureTransport.Event.RollForward.class::isInstance));
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void firstRollbackToAnAncestorIsEmitted() throws Exception {
    // (-) and AD100 regression
    List<OutboundN2nCaptureTransport.Event> seen = run(ANCESTOR);
    OutboundN2nCaptureTransport.Event.Rollback rollback =
        seen.stream()
            .filter(OutboundN2nCaptureTransport.Event.Rollback.class::isInstance)
            .map(OutboundN2nCaptureTransport.Event.Rollback.class::cast)
            .findFirst()
            .orElseThrow(() -> new AssertionError("the ancestor rollback was dropped: " + seen));
    assertEquals(90L, rollback.point().slot());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void shortHashRollbackIsACorruptionViolation() throws Exception {
    // AD184 regression
    List<OutboundN2nCaptureTransport.Event> seen = run(Point.at(90, new byte[] {1, 2, 3}));
    OutboundN2nCaptureTransport.Event.Violation violation =
        seen.stream()
            .filter(OutboundN2nCaptureTransport.Event.Violation.class::isInstance)
            .map(OutboundN2nCaptureTransport.Event.Violation.class::cast)
            .findFirst()
            .orElseThrow(() -> new AssertionError("no violation: " + seen));
    assertEquals(OutboundN2nCaptureTransport.FailureKind.CORRUPTION, violation.kind());
    assertTrue(
        seen.stream().anyMatch(OutboundN2nCaptureTransport.Event.RollForward.class::isInstance),
        "the stream carries on after the corrupt rollback");
  }

  /** Runs one session whose first RequestNext is answered RollBackward(first); returns events. */
  private static List<OutboundN2nCaptureTransport.Event> run(Point first) throws Exception {
    try (OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings());
        ScriptedPeer peer = new ScriptedPeer(first)) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();
      List<OutboundN2nCaptureTransport.Event> seen = new ArrayList<>();
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (System.nanoTime() < deadline) {
        var event = transport.poll(Duration.ofMillis(25)).orElse(null);
        if (event == null) {
          continue;
        }
        seen.add(event);
        if (event instanceof OutboundN2nCaptureTransport.Event.RollForward) {
          return seen;
        }
      }
      throw new AssertionError("no RollForward; saw " + seen);
    }
  }

  private static OutboundN2nCaptureTransport.Settings settings() {
    return new OutboundN2nCaptureTransport.Settings(
        MAGIC,
        Duration.ofSeconds(5),
        Duration.ofSeconds(5),
        Duration.ofSeconds(20),
        Duration.ofSeconds(5),
        32,
        2,
        true,
        List.of());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] liveHeader() {
    byte[] inner =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(7)
            .writeUInt(456)
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(4096)
            .writeBytes(filled(32, 0xEE))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeCborInCbor(inner)
        .toByteArray();
  }

  /**
   * Handshake, keep-alive, and ChainSync: every FindIntersect is found (the peer-tip probe at
   * ORIGIN, then the tip point), the first RequestNext is a RollBackward to {@code first}, the
   * second a live RollForward, then AwaitReply.
   */
  private static final class ScriptedPeer implements AutoCloseable {
    private final ServerSocket listener;
    private final Point first;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicReference<Mux> mux = new AtomicReference<>();
    private final Thread server;

    private ScriptedPeer(Point first) throws Exception {
      this.first = first;
      listener = LoopbackBind.serverSocket();
      server = Thread.ofVirtual().name("w2in-ad100-peer").start(this::serve);
    }

    private PeerDeliveryObserver.Peer peer() {
      return new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
    }

    private void serve() {
      try (Socket socket = listener.accept()) {
        Mux accepted = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.set(accepted);
        accepted.start();
        HandshakeServer.respond(accepted.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        Thread.ofVirtual()
            .start(new KeepAliveServer(accepted.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        chainSync(accepted.responderChannel(MiniProtocolId.CHAIN_SYNC));
        accepted.close();
      } catch (Throwable ignored) {
        // teardown races (closing) are expected; assertions run on the transport's events.
      }
    }

    private void chainSync(MuxChannel chainSync) {
      Tip tip = new Tip(TIP, 1);
      int nexts = 0;
      while (true) {
        ChainSyncRequest request;
        try {
          request = chainSync.receive(ChainSync::decodeRequest);
        } catch (RuntimeException closed) {
          return;
        }
        if (request instanceof ChainSyncRequest.FindIntersect find) {
          chainSync.send(
              ChainSync.intersectFound(
                  find.points().isEmpty() ? Point.ORIGIN : find.points().get(0), tip));
        } else if (request instanceof ChainSyncRequest.RequestNext) {
          nexts++;
          try {
            if (nexts == 1) {
              chainSync.send(ChainSync.rollBackward(first, tip));
            } else if (nexts == 2) {
              chainSync.send(ChainSync.rollForward(liveHeader(), tip));
            } else {
              chainSync.send(ChainSync.awaitReply());
            }
          } catch (RuntimeException closed) {
            return;
          }
        } else {
          return;
        }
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
      server.join(3_000);
    }
  }
}
