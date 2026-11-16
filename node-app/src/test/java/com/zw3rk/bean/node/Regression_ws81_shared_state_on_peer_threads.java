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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.localclient.GenTx;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS81 item 4 (owner decision 2026-10-01): shared state that a per-connection thread mutates. Under
 * WS78 an {@link Error} on such a thread ends only that peer's connection, so the question per site
 * is whether the Error can leave NODE-shared state half-changed while the node runs on. Each test
 * injects an Error inside the mutation and shows what is left; the fix makes the section atomic or
 * treats it as node-wide.
 *
 * <ul>
 *   <li><b>Mempool admission</b> (TxSubmission2 ingest, N2C LocalTxSubmission): {@code
 *       Mempool.store} writes the held set, the TTL stamps, the local-origin set, the byte count
 *       and the change version in sequence, with no undo for an Error. Proven half-changed below (a
 *       held transaction whose bytes are not counted). Treated as NODE-WIDE: making it atomic would
 *       need an undo for every structure admission touches, and upstream's mempool is a value
 *       restored as a whole on any exception ({@code withTMVarAnd}, ouroboros-consensus {@code
 *       release-ouroboros-consensus-4.2.0.0} {@code Util/STM.hs:236-262}, used by {@code
 *       Mempool/Update.hs:205}). A restart rebuilds the mempool, as upstream's is not persisted
 *       either.
 *   <li><b>The inbound connection slots</b> (relay {@code relay-connection}): the global slot and
 *       the per-IP slot are released at the end of a {@code finally} after an observability
 *       callback that caught only {@code RuntimeException}. Made ATOMIC: the release always runs.
 *   <li><b>The outbound consumer registration</b> (multi-peer dial): the connection is registered
 *       as a chain consumer before the KeepAlive probe, but only a returned session unregisters it.
 *       Made ATOMIC: a dial that fails after registering unregisters and closes the mux (proven
 *       with an ordinary exception — a peer that drops after the handshake — which is the common
 *       case; an Error takes the same path).
 * </ul>
 */
final class Regression_ws81_shared_state_on_peer_threads {

  private static final long MAGIC = 42L;

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;

  @BeforeEach
  void arm() {
    previousHalter = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  // ---- mempool admission: node-wide ------------------------------------------------------------

  /**
   * A relaxed mempool whose TTL clock throws {@code failure} only when {@code Mempool.store} reads
   * it — after the transaction is held, before its bytes are counted.
   */
  private static Mempool mempoolFailingInsideStore(Error failure) {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setWallClockSlot(
        () -> {
          boolean inStore =
              StackWalker.getInstance()
                  .walk(
                      frames ->
                          frames.anyMatch(
                              f ->
                                  f.getClassName().equals(Mempool.class.getName())
                                      && f.getMethodName().equals("store")));
          if (inStore) {
            throw failure;
          }
          return 100L;
        });
    return mempool;
  }

  /** + Control: the same transaction is admitted and counted when nothing fails. */
  @Test
  void theTransactionIsAdmittedAndCountedWhenNothingFails() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    new MempoolTxConsumer(mempool).receive(tx(0x11));
    assertEquals(1, mempool.snapshot().size());
    assertTrue(mempool.byteSize() > 0, "its bytes are counted");
  }

  /**
   * − TxSubmission2 ingest ({@code txsub2-server}'s consumer): an Error inside the admission leaves
   * the mempool half-changed, so it halts the node instead of ending only the connection.
   */
  @Test
  void anErrorInsideAPeersAdmissionHaltsTheNode() {
    Mempool mempool = mempoolFailingInsideStore(new OutOfMemoryError("injected in Mempool.store"));
    assertThrows(OutOfMemoryError.class, () -> new MempoolTxConsumer(mempool).receive(tx(0x12)));
    // The proof that the state is half-changed: held, but not counted against the budget.
    assertEquals(1, mempool.snapshot().size(), "the transaction is held");
    assertEquals(0, mempool.byteSize(), "but its bytes are not counted");
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "a half-changed mempool is node-wide");
  }

  /** − N2C LocalTxSubmission ({@code local-txsubmission-server}): the same admission, the same. */
  @Test
  @Timeout(30)
  void anErrorInsideALocalSubmissionHaltsTheNode() throws Exception {
    Mempool mempool = mempoolFailingInsideStore(new OutOfMemoryError("injected in Mempool.store"));
    Path socket = Path.of("/tmp", "cb-ws81-" + System.nanoTime() + ".sock");
    try (NodeToClientServer server = new NodeToClientServer(socket, MAGIC, mempool)) {
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        Mux mux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(channel), Channels.newOutputStream(channel)));
        mux.start();
        assertTrue(NodeToClientHandshake.negotiate(mux.channel(0), MAGIC).accepted());
        mux.channel(LOCAL_TX_SUBMISSION)
            .send(LocalTxSubmission.submitTx(GenTx.wrapConwayInCbor(tx(0x13))));
        await(() -> !halts.isEmpty(), "the local admission's Error reaches NodeFatal");
        assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
      }
    }
  }

  // ---- inbound connection slots: atomic --------------------------------------------------------

  /**
   * − An Error in the relay's disconnect callback skipped the release of the connection's global
   * and per-IP slots: with one slot, the next connection was refused for good.
   */
  @Test
  @Timeout(30)
  void anErrorTearingDownAnInboundConnectionStillReleasesItsSlot() throws Exception {
    long before = PeerThreadFailures.shared().failures("relay-connection");
    CountDownLatch served = new CountDownLatch(1);
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(
            MAGIC,
            emptyReader(),
            null,
            (base, peer) -> base,
            peer -> served.countDown(),
            peer -> {
              throw new StackOverflowError("injected in the disconnect callback");
            },
            1,
            false)) {
      relay.start();
      Mux first = dialAndHandshake(relay.port());
      // The client has the Accept before the server registers the connection as served. A hang-up
      // in between ends it as a dropped connection, which never reaches the disconnect callback
      // (CI run 43860442392, a 2-vCPU runner), so wait until the server serves it.
      await(() -> served.getCount() == 0, "the server serves the first connection");
      first.close();
      await(
          () -> PeerThreadFailures.shared().failures("relay-connection") > before,
          "the first connection's teardown Error is counted");
      Mux second = dialAndHandshake(relay.port());
      assertTrue(!second.isClosed(), "the one slot was released: a new peer is served");
      second.close();
    }
  }

  // ---- outbound consumer registration: atomic --------------------------------------------------

  /**
   * − A dial whose peer drops after the handshake (the KeepAlive probe fails) left the connection
   * registered as a chain consumer for good, and its mux open with the duplex responders on it.
   */
  @Test
  @Timeout(30)
  void aDialThatFailsAfterRegisteringLeavesNoConsumerBehind() throws Exception {
    ConsumerRegistry consumers = new ConsumerRegistry();
    try (ServerSocket upstream = NodeAppLoopbackBind.serverSocket()) {
      Thread.ofVirtual()
          .start(
              () -> {
                try (Socket s = upstream.accept()) {
                  Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
                  mux.start();
                  HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
                  // The dialler registered before it probes: drop it on the probe, unanswered.
                  mux.responderChannel(MiniProtocolId.KEEP_ALIVE).receiveItem();
                  mux.close();
                } catch (Exception ended) {
                  // the test is over
                }
              });
      MultiPeerFollower.PeerSessionFactory factory =
          MultiPeerFollower.tcpFactory(
              MAGIC,
              emptyReader(),
              Mempool.witnessesValid(1 << 20),
              DiffusionObserver.NOOP,
              consumers);
      assertThrows(
          RuntimeException.class,
          () -> factory.connect(NodeAppLoopbackBind.host() + ":" + upstream.getLocalPort()));
      assertEquals(0, consumers.size(), "the failed dial left no consumer registered");
    }
  }

  // ---- fixtures
  // ----------------------------------------------------------------------------------

  /** N2C LocalTxSubmission mini-protocol number. */
  private static final int LOCAL_TX_SUBMISSION = 6;

  private static Mux dialAndHandshake(int port) throws IOException {
    Socket socket = new Socket();
    socket.connect(NodeAppLoopbackBind.address(port), 5000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  /** A standalone Conway transaction {@code [body, {}, true, null]}, distinct per {@code tag}. */
  private static byte[] tx(int tag) {
    byte[] txIn = new byte[32];
    Arrays.fill(txIn, (byte) tag);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0x22);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txIn)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(4_000_000L)
        .writeUInt(2)
        .writeUInt(200_000L)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
