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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (NET-3, security audit 2026-10) — <b>inbound N2N slot exhaustion by long-parked synced
 * peers</b>.
 *
 * <p>Once a peer caught up to our tip, its ChainSync responder parked indefinitely while the peer's
 * own KeepAlives defeated the steady-state read timeout, and the listener had no aging or eviction:
 * ~8 source IPs (or one behind a forwarder) could hold all inbound slots forever. Now a newcomer
 * arriving at a full listener retires the longest tip-parked connection first.
 *
 * <p>Two peers sync to the tip and park (their next {@code RequestNext} blocks in {@code
 * AwaitReply}); a third connection arrives at the 2-slot listener. Pre-fix the newcomer is refused
 * and both parkers stay; post-fix the longest-parked peer is evicted (its blocked {@code
 * RequestNext} fails) and {@link RelayServer#parkedEvictions()} counts it.
 */
final class Regression_net3_parked_peer_eviction {

  private static final long MAGIC = 164;

  /** One header past origin, then the tip: peers sync it and park. */
  private static final class OneHeaderChain implements ChainReader {
    private final Point point = Point.at(100L, new byte[32]);
    // A single valid CBOR item (a byte string): the client's RollForward decode captures the
    // header verbatim with readRawItem, so raw non-CBOR bytes would desync the stream.
    private final byte[] header =
        new com.zw3rk.bean.cbor.CborWriter().writeBytes(new byte[] {1, 2, 3}).toByteArray();

    @Override
    public Tip tip() {
      return new Tip(point, 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return cursor.isOrigin() ? Optional.of(new ServedHeader(point, header)) : Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.of(new byte[] {9});
    }
  }

  /** A connected, handshaked peer with a ChainSync client, driven to the tip-park. */
  private static final class ParkedPeer implements AutoCloseable {
    final Socket socket;
    final Mux mux;
    final ChainSyncClient chainsync;
    final AtomicReference<Object> parkedOutcome = new AtomicReference<>();

    ParkedPeer(int port) throws Exception {
      socket = new Socket();
      socket.connect(LoopbackBind.address(port), 5_000);
      mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      assertInstanceOf(HandshakeResult.Accepted.class, handshake);
      chainsync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      // Intersect at origin, roll back to it, roll the one header forward.
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, chainsync.findIntersect(List.of(Point.ORIGIN)));
      assertInstanceOf(ChainSyncMessage.RollBackward.class, chainsync.requestNext());
      assertInstanceOf(ChainSyncMessage.RollForward.class, chainsync.requestNext());
      // The next RequestNext parks in AwaitReply until the chain grows or we are evicted.
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  parkedOutcome.set(chainsync.requestNext());
                } catch (RuntimeException e) {
                  parkedOutcome.set(e);
                }
              });
    }

    @Override
    public void close() {
      mux.close();
      try {
        socket.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  private static void await(String what, java.util.function.BooleanSupplier cond, long millis)
      throws InterruptedException {
    long deadline = System.nanoTime() + millis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        throw new AssertionError(what + " not met within " + millis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(60)
  void fullListenerEvictsTheLongestParkedPeer() throws Exception {
    try (RelayServer relay =
        LoopbackBind.relay(
            MAGIC,
            new OneHeaderChain(),
            null,
            (base, peer) -> base,
            p -> {},
            p -> {},
            2,
            false,
            false)) {
      relay.handshakeTimeoutMillis(120_000);
      relay.start();

      ParkedPeer first = new ParkedPeer(relay.port());
      await("first peer parked", () -> relay.parkedAtTipCount() == 1, 10_000);
      // Park the second peer strictly after the first, so "longest-parked" is unambiguous.
      Thread.sleep(300);
      ParkedPeer second = new ParkedPeer(relay.port());
      try {
        await("both peers parked", () -> relay.parkedAtTipCount() == 2, 10_000);
        assertEquals(2, relay.activeConnections());

        // The third connection finds the listener full.
        try (Socket newcomer = new Socket()) {
          newcomer.connect(LoopbackBind.address(relay.port()), 5_000);
          await("eviction counted", () -> relay.parkedEvictions() == 1, 10_000);
        }

        // The longest-parked (first) peer was retired: its blocked RequestNext fails instead of
        // ever receiving a RollForward.
        await(
            "victim observes the eviction",
            () -> first.parkedOutcome.get() instanceof RuntimeException,
            10_000);
        // The second peer is undisturbed and still parked.
        assertEquals(1, relay.parkedAtTipCount());
      } finally {
        first.close();
        second.close();
      }
    }
  }

  // AD118 (-) and regression: a victim whose park instant changed since the scan is spared; (+) the
  // matching park instant still evicts it.
  @Test
  @Timeout(60)
  void ad118_victimThatReparkedSinceTheScanIsSpared() throws Exception {
    try (RelayServer relay =
        LoopbackBind.relay(
            MAGIC, new OneHeaderChain(), null, (base, peer) -> base, p -> {}, p -> {}, 2, false,
            false)) {
      relay.handshakeTimeoutMillis(120_000);
      relay.start();
      ParkedPeer peer = new ParkedPeer(relay.port());
      try {
        await("peer parked", () -> relay.parkedAtTipCount() == 1, 10_000);
        var entry = relay.parkedAtTipSnapshot().entrySet().iterator().next();
        // A stale park instant (the peer unparked/re-parked since the scan): spared.
        assertEquals(false, relay.closeIfStillParked(entry.getKey(), entry.getValue() - 1));
        Thread.sleep(200);
        assertEquals(null, peer.parkedOutcome.get(), "the active peer was not closed");
        assertEquals(0, relay.parkedEvictions());
        // The instant the scan saw: evicted.
        assertEquals(true, relay.closeIfStillParked(entry.getKey(), entry.getValue()));
        await(
            "victim observes the eviction",
            () -> peer.parkedOutcome.get() instanceof RuntimeException,
            10_000);
        assertEquals(1, relay.parkedEvictions());
      } finally {
        peer.close();
      }
    }
  }

  // AD119 (+/-) and regression: a throwing perPeerReader decorator does not convict the peer; it
  // is served with the plain reader.
  @Test
  @Timeout(60)
  void ad119_throwingPerPeerReaderDecoratorStillServesThePeer() throws Exception {
    try (RelayServer relay =
        LoopbackBind.relay(
            MAGIC,
            new OneHeaderChain(),
            null,
            (base, peer) -> {
              throw new IllegalStateException("decorator bug");
            },
            p -> {},
            p -> {},
            2,
            false,
            false)) {
      relay.handshakeTimeoutMillis(120_000);
      relay.start();
      ParkedPeer peer = new ParkedPeer(relay.port()); // handshake + sync to the tip succeeded
      try {
        await("peer parked at tip", () -> relay.parkedAtTipCount() == 1, 10_000);
      } finally {
        peer.close();
      }
    }
  }
}
