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
 * NET18-1: {@code OutboundN2nCaptureTransport.RealLink.follow} retried a missed tip intersection a
 * second time but discarded the retry's result, so a peer that answered {@code IntersectNotFound}
 * twice left its server-side cursor at {@code ORIGIN} while the link entered the {@code
 * requestNext} loop — letting the peer stream the entire chain history from genesis into the
 * capture consumer. The retry must throw {@code ProtocolException("peer refused tip intersection
 * twice")} on a second miss, routing through the existing {@code Event.Violation(PROTOCOL)} + close
 * path instead of streaming from origin.
 */
final class Regression_net18_1_capture_follow_refuses_double_intersect_miss {

  private static final long MAGIC = 2;

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void doubleIntersectMissEmitsProtocolViolationAndStreamsNothing() throws Exception {
    Point tipPoint = Point.at(100, filled(32, 0x11));
    try (ScriptedPeer peer = ScriptedPeer.doubleMiss(tipPoint);
        OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings())) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();

      List<OutboundN2nCaptureTransport.Event> seen = new ArrayList<>();
      OutboundN2nCaptureTransport.Event.Violation violation =
          awaitViolation(transport, seen, Duration.ofSeconds(10));
      assertEquals(
          OutboundN2nCaptureTransport.FailureKind.PROTOCOL,
          violation.kind(),
          "a twice-refused intersection is a protocol violation");
      assertTrue(
          violation.detail().contains("peer refused tip intersection twice"),
          "the violation must name the double refusal, saw: " + violation.detail());
      assertTrue(
          seen.stream().noneMatch(OutboundN2nCaptureTransport.Event.RollForward.class::isInstance),
          "no genesis RollForward may be delivered once the peer refuses the tip twice");
      assertTrue(awaitClosed(connection, Duration.ofSeconds(5)), "the link must be closed");
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void intersectMissThenFoundOnRetryStreamsLiveRollForward() throws Exception {
    Point tip1 = Point.at(100, filled(32, 0x11));
    Point tip2 = Point.at(200, filled(32, 0x22));
    // Close order: the peer (server side, sets closing) tears down before the transport (which
    // closes the client socket), so the serve loop observes the peer's clean shutdown first.
    try (OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings());
        ScriptedPeer peer = ScriptedPeer.missThenFound(tip1, tip2)) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();

      OutboundN2nCaptureTransport.Event.RollForward rollForward =
          awaitEvent(
              transport,
              OutboundN2nCaptureTransport.Event.RollForward.class,
              Duration.ofSeconds(10));
      assertEquals(
          456L, rollForward.point().slot(), "the live header after the retry must be delivered");
      assertTrue(connection.isAlive(), "a recovered intersection keeps the link up");
      peer.assertFindIntersectSequence(
          List.of(List.of(Point.ORIGIN), List.of(tip1), List.of(Point.ORIGIN), List.of(tip2)));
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

  private static OutboundN2nCaptureTransport.Event.Violation awaitViolation(
      OutboundN2nCaptureTransport transport,
      List<OutboundN2nCaptureTransport.Event> seen,
      Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      OutboundN2nCaptureTransport.Event event = transport.poll(Duration.ofMillis(25)).orElse(null);
      if (event == null) {
        continue;
      }
      seen.add(event);
      if (event instanceof OutboundN2nCaptureTransport.Event.Violation violation) {
        return violation;
      }
    }
    throw new AssertionError("timed out awaiting a Violation; saw: " + seen);
  }

  private static <T extends OutboundN2nCaptureTransport.Event> T awaitEvent(
      OutboundN2nCaptureTransport transport, Class<T> type, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      OutboundN2nCaptureTransport.Event event = transport.poll(Duration.ofMillis(25)).orElse(null);
      if (event != null && type.isInstance(event)) {
        return type.cast(event);
      }
    }
    throw new AssertionError("timed out awaiting " + type.getSimpleName());
  }

  private static boolean awaitClosed(PeerSelectionRuntime.Connection connection, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (!connection.isAlive()) {
        return true;
      }
      Thread.sleep(10);
    }
    return !connection.isAlive();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal Conway Praos header body; decodes via {@link BlockHeader#tryDecode} as parsed. */
  private static byte[] liveHeader() {
    byte[] inner =
        new CborWriter()
            .writeArrayHeader(2) // [header_body, body_signature]
            .writeArrayHeader(10)
            .writeUInt(7) // blockNo
            .writeUInt(456) // slot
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

  /** A scripted loopback N2N peer: handshake, keep-alive, and a canned ChainSync dialogue. */
  private static final class ScriptedPeer implements AutoCloseable {
    private final ServerSocket listener;
    private final Script script;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicReference<Mux> mux = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final List<List<Point>> findIntersectPoints =
        java.util.Collections.synchronizedList(new ArrayList<>());
    private final Thread server;

    private enum Script {
      DOUBLE_MISS,
      MISS_THEN_FOUND
    }

    private final Point firstTip;
    private final Point secondTip;

    private ScriptedPeer(Script script, Point firstTip, Point secondTip) throws Exception {
      this.script = script;
      this.firstTip = firstTip;
      this.secondTip = secondTip;
      listener = LoopbackBind.serverSocket();
      server = Thread.ofVirtual().name("net18-1-scripted-peer").start(this::serve);
    }

    static ScriptedPeer doubleMiss(Point tipPoint) throws Exception {
      return new ScriptedPeer(Script.DOUBLE_MISS, tipPoint, tipPoint);
    }

    static ScriptedPeer missThenFound(Point tip1, Point tip2) throws Exception {
      return new ScriptedPeer(Script.MISS_THEN_FOUND, tip1, tip2);
    }

    private PeerDeliveryObserver.Peer peer() {
      return new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
    }

    private void assertFindIntersectSequence(List<List<Point>> expected) {
      assertEquals(expected, List.copyOf(findIntersectPoints), "the intersect dialogue must match");
    }

    private void serve() {
      try (Socket socket = listener.accept()) {
        Mux accepted = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.set(accepted);
        accepted.start();
        HandshakeServer.respond(accepted.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        Thread.ofVirtual()
            .start(new KeepAliveServer(accepted.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        if (script == Script.DOUBLE_MISS) {
          serveDoubleMiss(accepted.responderChannel(MiniProtocolId.CHAIN_SYNC));
        } else {
          serveMissThenFound(accepted.responderChannel(MiniProtocolId.CHAIN_SYNC));
        }
        accepted.close();
      } catch (Throwable serverFailure) {
        if (!closing.get()) {
          failure.set(serverFailure);
        }
      }
    }

    /**
     * Answers {@code IntersectFound(ORIGIN)} to the {@code [ORIGIN]} peer-tip probes and {@code
     * IntersectNotFound} to both tip attempts. A pre-fix client then sends {@code RequestNext} and
     * is served a header from the origin cursor (the exploit); a fixed client closes instead.
     */
    private void serveDoubleMiss(MuxChannel chainSync) {
      Tip tip = new Tip(firstTip, 1);
      while (true) {
        ChainSyncRequest request;
        try {
          request = chainSync.receive(ChainSync::decodeRequest);
        } catch (RuntimeException closed) {
          return;
        }
        if (request instanceof ChainSyncRequest.FindIntersect find) {
          findIntersectPoints.add(List.copyOf(find.points()));
          if (find.points().equals(List.of(Point.ORIGIN))) {
            chainSync.send(ChainSync.intersectFound(Point.ORIGIN, tip));
          } else {
            chainSync.send(ChainSync.intersectNotFound(tip));
          }
        } else if (request instanceof ChainSyncRequest.RequestNext) {
          chainSync.send(ChainSync.rollForward(liveHeader(), tip));
        } else {
          return;
        }
      }
    }

    /**
     * Simulates a tip advance between the peer-tip probe and the follow-up intersect: the first tip
     * attempt misses, the retry after a fresh probe hits, and live headers follow.
     */
    private void serveMissThenFound(MuxChannel chainSync) {
      Tip tip1 = new Tip(firstTip, 1);
      Tip tip2 = new Tip(secondTip, 2);
      int finds = 0;
      int nexts = 0;
      while (true) {
        ChainSyncRequest request;
        try {
          request = chainSync.receive(ChainSync::decodeRequest);
        } catch (RuntimeException closed) {
          return;
        }
        if (request instanceof ChainSyncRequest.FindIntersect find) {
          findIntersectPoints.add(List.copyOf(find.points()));
          finds++;
          switch (finds) {
            case 1 -> chainSync.send(ChainSync.intersectFound(Point.ORIGIN, tip1));
            case 2 -> chainSync.send(ChainSync.intersectNotFound(tip2));
            case 3 -> chainSync.send(ChainSync.intersectFound(Point.ORIGIN, tip2));
            default -> chainSync.send(ChainSync.intersectFound(secondTip, tip2));
          }
        } else if (request instanceof ChainSyncRequest.RequestNext) {
          nexts++;
          if (nexts == 1) {
            chainSync.send(ChainSync.rollBackward(secondTip, tip2));
          } else if (nexts == 2) {
            chainSync.send(ChainSync.rollForward(liveHeader(), tip2));
          } else {
            // Close-order race: test teardown (transport.close()) can close the client socket
            // while this AwaitReply is in flight, after the live RollForward was already
            // delivered — a send failure then is the expected shutdown, not a test failure.
            try {
              chainSync.send(ChainSync.awaitReply());
            } catch (RuntimeException closed) {
              return;
            }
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
      assertFalse(server.isAlive(), "scripted peer must terminate");
      if (failure.get() != null) {
        throw new AssertionError("scripted peer failed", failure.get());
      }
    }
  }
}
