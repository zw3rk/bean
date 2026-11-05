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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * rc-2026w44 over the wire: the N2C LocalChainSync server rolls a CertRB forward with its certified
 * EB's transactions inlined; when it does not hold them it ends the client's connection rather than
 * send the block as stored (ouroboros-consensus {@code ef057f7b}, {@code
 * ChainSync/Server.hs:188-246} at {@code 2416493b}); {@value
 * LocalChainSyncServer#INLINE_PROPERTY}{@code =false} restores the earlier as-stored serve. Real
 * magic-164 CertRB 30708 over a loopback socket pair, the harness of {@code
 * LocalChainSyncLoopbackTest}.
 */
final class Regression_w44_n2c_certrb_inline {

  private static final int LOCAL_CHAIN_SYNC = 5;
  private static final Point P0 = Point.at(664674, new byte[] {7});
  private static final long ANNOUNCE_SLOT = 664_600;
  private static final byte[] EB_HASH = new byte[32];
  private static final byte[] TX0 = HexFormat.of().parseHex("84a10000a0f6f5");
  private static final byte[] TX1 = HexFormat.of().parseHex("84a10001a0f6f4");

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @BeforeEach
  void liveHeaderRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  @AfterEach
  void tearDown() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    System.clearProperty(LocalChainSyncServer.INLINE_PROPERTY);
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

  private static byte[] certRb() throws IOException {
    try (InputStream in =
        Regression_w44_n2c_certrb_inline.class.getResourceAsStream(
            "/leios/magic164-certrb-664674.cbor")) {
      return in.readAllBytes();
    }
  }

  /** The CertRB's prev_hash (header_body field 2), the block whose announcement it certifies. */
  private static byte[] prevHash(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    r.readArrayHeader();
    r.readArrayHeader();
    r.readUInt();
    r.readUInt();
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static CertRbInline.ClosureSource source(byte[] parent, List<byte[]> closure) {
    return new CertRbInline.ClosureSource() {
      @Override
      public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
        return Arrays.equals(parent, blockHash)
            ? Optional.of(new CertRbInline.Announcement(ANNOUNCE_SLOT, EB_HASH))
            : Optional.empty();
      }

      @Override
      public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
        return slot == ANNOUNCE_SLOT ? Optional.ofNullable(closure) : Optional.empty();
      }
    };
  }

  private static ChainReader oneBlock(byte[] block) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(P0, 1);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return cursor.equals(Point.ORIGIN)
            ? Optional.of(new ServedHeader(P0, new byte[0]))
            : Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return point.equals(P0) ? Optional.of(block) : Optional.empty();
      }
    };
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

  /**
   * Run {@code server} as NodeToClientServer does: an exception out of {@code run} closes the
   * connection (PeerThreadFailures.endsConnection). Completes with what {@code run} threw.
   */
  private CompletableFuture<Throwable> serve(LocalChainSyncServer server) {
    CompletableFuture<Throwable> outcome = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                server.run();
                outcome.complete(null);
              } catch (Throwable failure) {
                serverMux.close();
                outcome.complete(failure);
              }
            });
    return outcome;
  }

  /** Intersect at origin, take the rollback, then ask for the first block. */
  private MuxChannel toFirstBlock() {
    MuxChannel ch = clientMux.channel(LOCAL_CHAIN_SYNC);
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, ch.receive(ChainSync::decode));
    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.RollBackward.class, ch.receive(ChainSync::decode));
    ch.send(ChainSync.requestNext());
    return ch;
  }

  @Test
  @Timeout(30)
  void aCertRbRollsForwardWithItsEbTransactions() throws Exception {
    byte[] stored = certRb();
    connect();
    CertRbInline.ClosureSource source = source(prevHash(stored), List.of(TX0, TX1));
    serve(
        new LocalChainSyncServer(
            serverMux.responderChannel(LOCAL_CHAIN_SYNC), oneBlock(stored), source, true));

    ChainSyncMessage.RollForward f =
        (ChainSyncMessage.RollForward) toFirstBlock().receive(ChainSync::decode);

    byte[] inlined = CertRbInline.forServe(stored, P0, source);
    assertArrayEquals(new CborWriter().writeCborInCbor(inlined).toByteArray(), f.header());
    // The stored body [[], cert, nil] became [[tx0, tx1], cert, nil]: two closure txs longer.
    assertEquals(stored.length + TX0.length + TX1.length, inlined.length);
  }

  @Test
  @Timeout(30)
  void aCertRbWithoutItsEbTransactionsEndsTheConnection() throws Exception {
    byte[] stored = certRb();
    connect();
    CompletableFuture<Throwable> outcome =
        serve(
            new LocalChainSyncServer(
                serverMux.responderChannel(LOCAL_CHAIN_SYNC),
                oneBlock(stored),
                source(prevHash(stored), null),
                true));

    MuxChannel ch = toFirstBlock();
    // No RollForward: the connection ends instead.
    assertThrows(MuxException.class, () -> ch.receive(ChainSync::decode));
    Throwable thrown = outcome.get(10, TimeUnit.SECONDS);
    CertRbWithoutEbTxs e = assertInstanceOf(CertRbWithoutEbTxs.class, thrown);
    assertEquals(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE, e.reason());
    assertEquals(P0, e.point());
  }

  @Test
  @Timeout(30)
  void theDefaultServerWithNoEbSourceEndsTheConnectionAtACertRb() throws Exception {
    byte[] stored = certRb();
    connect();
    CompletableFuture<Throwable> outcome =
        serve(
            new LocalChainSyncServer(
                serverMux.responderChannel(LOCAL_CHAIN_SYNC), oneBlock(stored)));

    MuxChannel ch = toFirstBlock();
    assertThrows(MuxException.class, () -> ch.receive(ChainSync::decode));
    CertRbWithoutEbTxs e =
        assertInstanceOf(CertRbWithoutEbTxs.class, outcome.get(10, TimeUnit.SECONDS));
    assertEquals(CertRbWithoutEbTxs.Reason.NO_ANNOUNCEMENT, e.reason());
  }

  @Test
  @Timeout(30)
  void theOverrideSendsTheCertRbAsStored() throws Exception {
    System.setProperty(LocalChainSyncServer.INLINE_PROPERTY, "false");
    assertFalse(LocalChainSyncServer.inlineEnabled());
    byte[] stored = certRb();
    connect();
    // The public constructor reads the property: no EB source, yet the block goes out as stored.
    CompletableFuture<Throwable> outcome =
        serve(
            new LocalChainSyncServer(
                serverMux.responderChannel(LOCAL_CHAIN_SYNC), oneBlock(stored)));

    ChainSyncMessage.RollForward f =
        (ChainSyncMessage.RollForward) toFirstBlock().receive(ChainSync::decode);
    assertArrayEquals(new CborWriter().writeCborInCbor(stored).toByteArray(), f.header());
    assertFalse(outcome.isDone(), "the server keeps serving");
  }

  @Test
  @Timeout(30)
  void withAnEndConnectionActionTheServerReportsOnceAndClosesInsteadOfThrowing() throws Exception {
    byte[] stored = certRb();
    connect();
    java.util.List<CertRbWithoutEbTxs> reported = new java.util.concurrent.CopyOnWriteArrayList<>();
    java.util.concurrent.atomic.AtomicInteger served =
        new java.util.concurrent.atomic.AtomicInteger();
    CertRbInline.ServeObserver observer =
        new CertRbInline.ServeObserver() {
          @Override
          public void served(Point point, long nanos, int bytes) {
            served.incrementAndGet();
          }

          @Override
          public void ended(CertRbWithoutEbTxs failure) {
            reported.add(failure);
          }
        };
    java.util.concurrent.atomic.AtomicInteger closes =
        new java.util.concurrent.atomic.AtomicInteger();
    CompletableFuture<Throwable> outcome =
        serve(
            new LocalChainSyncServer(
                serverMux.responderChannel(LOCAL_CHAIN_SYNC),
                oneBlock(stored),
                source(prevHash(stored), null),
                observer,
                () -> {
                  closes.incrementAndGet();
                  serverMux.close();
                }));

    MuxChannel ch = toFirstBlock();
    assertThrows(MuxException.class, () -> ch.receive(ChainSync::decode));
    assertEquals(null, outcome.get(10, TimeUnit.SECONDS), "run() returns; it does not throw");
    assertEquals(1, closes.get());
    assertEquals(1, reported.size());
    assertEquals(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE, reported.get(0).reason());
    assertEquals(0, served.get());
  }

  @Test
  @Timeout(30)
  void aCertRbThatKeepsLeavingTheChainEndsTheConnectionWithItsOwnReason() throws Exception {
    byte[] stored = certRb();
    connect();
    java.util.concurrent.atomic.AtomicInteger asked =
        new java.util.concurrent.atomic.AtomicInteger();
    CertRbInline.ClosureSource flapping =
        new CertRbInline.ClosureSource() {
          @Override
          public Optional<CertRbInline.Announcement> announcementOf(byte[] blockHash) {
            return Optional.of(new CertRbInline.Announcement(ANNOUNCE_SLOT, EB_HASH));
          }

          @Override
          public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
            asked.incrementAndGet();
            throw new CertRbWithdrawn(certRb); // the reader still serves it: it came back
          }
        };
    CompletableFuture<Throwable> outcome =
        serve(
            new LocalChainSyncServer(
                serverMux.responderChannel(LOCAL_CHAIN_SYNC), oneBlock(stored), flapping, true));

    MuxChannel ch = toFirstBlock();
    assertThrows(MuxException.class, () -> ch.receive(ChainSync::decode));
    CertRbWithoutEbTxs e =
        assertInstanceOf(CertRbWithoutEbTxs.class, outcome.get(10, TimeUnit.SECONDS));
    assertEquals(CertRbWithoutEbTxs.Reason.LEFT_CHAIN, e.reason());
    assertEquals(LocalChainSyncServer.MAX_WITHDRAWALS + 1, asked.get(), "answered again, bounded");
    assertFalse(e.reason().upstream());
  }

  @Test
  void theOverrideDefaultsToInlining() {
    System.clearProperty(LocalChainSyncServer.INLINE_PROPERTY);
    assertTrue(LocalChainSyncServer.inlineEnabled());
    System.setProperty(LocalChainSyncServer.INLINE_PROPERTY, "true");
    assertTrue(LocalChainSyncServer.inlineEnabled());
    System.setProperty(LocalChainSyncServer.INLINE_PROPERTY, " FALSE ");
    assertFalse(LocalChainSyncServer.inlineEnabled());
  }
}
