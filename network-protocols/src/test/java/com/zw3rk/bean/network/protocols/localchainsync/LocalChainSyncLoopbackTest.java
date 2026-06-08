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
package com.zw3rk.bean.network.protocols.localchainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end LocalChainSync (N2C id 5): a client intersects at origin, is rolled back, then streams
 * two whole blocks forward and hits AwaitReply at the tip — the shape {@code cardano-db-sync}
 * drives. RollForward carries the block CBOR-in-CBOR wrapped (`#6.24(block)`). Runs over a real
 * loopback socket pair (many round-trips).
 */
final class LocalChainSyncLoopbackTest {

  private static final int LOCAL_CHAIN_SYNC = 5; // N2C mini-protocol id

  private final byte[] block0 = {(byte) 0xab, (byte) 0xcd};
  private final byte[] block1 = {(byte) 0x12, (byte) 0x34, (byte) 0x56};
  private final Point p0 = Point.at(10, new byte[] {1});
  private final Point p1 = Point.at(20, new byte[] {2});

  /** A two-block chain: origin → p0 → p1 (the tip). */
  private final ChainReader reader =
      new ChainReader() {
        @Override
        public Tip tip() {
          return new Tip(p1, 2);
        }

        @Override
        public Optional<Point> findIntersect(List<Point> points) {
          return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
        }

        @Override
        public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
          if (cursor.equals(Point.ORIGIN)) {
            return Optional.of(new ChainReader.ServedHeader(p0, new byte[0]));
          }
          if (cursor.equals(p0)) {
            return Optional.of(new ChainReader.ServedHeader(p1, new byte[0]));
          }
          return Optional.empty(); // at the tip
        }

        @Override
        public Optional<byte[]> block(Point point) {
          if (point.equals(p0)) {
            return Optional.of(block0);
          }
          if (point.equals(p1)) {
            return Optional.of(block1);
          }
          return Optional.empty();
        }
      };

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @AfterEach
  void tearDown() throws IOException {
    for (AutoCloseable c :
        new AutoCloseable[] {clientMux, serverMux, clientChannel, serverChannel}) {
      if (c != null) {
        try {
          c.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
    }
  }

  private void connect() throws IOException {
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(30)
  void intersectRollbackStreamBlocksThenAwaitAtTip() throws IOException {
    connect();
    Thread.ofVirtual()
        .start(new LocalChainSyncServer(serverMux.responderChannel(LOCAL_CHAIN_SYNC), reader)::run);
    MuxChannel ch = clientMux.channel(LOCAL_CHAIN_SYNC);

    // Intersect at origin.
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, ch.receive(ChainSync::decode));

    // First requestNext rolls back to the intersection.
    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.RollBackward.class, ch.receive(ChainSync::decode));

    // Then the two blocks roll forward, each CBOR-in-CBOR wrapped.
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward f0 = (ChainSyncMessage.RollForward) ch.receive(ChainSync::decode);
    assertArrayEquals(new CborWriter().writeCborInCbor(block0).toByteArray(), f0.header());

    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward f1 = (ChainSyncMessage.RollForward) ch.receive(ChainSync::decode);
    assertArrayEquals(new CborWriter().writeCborInCbor(block1).toByteArray(), f1.header());
    assertEquals(20, f1.tip().point().slotNo());

    // At the tip: AwaitReply (the server then holds the reply open; closing the connection in
    // tearDown unblocks its poll loop).
    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, ch.receive(ChainSync::decode));
  }
}
