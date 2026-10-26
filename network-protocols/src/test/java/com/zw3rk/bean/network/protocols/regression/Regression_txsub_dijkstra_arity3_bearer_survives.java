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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: a Dijkstra (pv-12) peer sends transactions over TxSubmission2 in the native
 * <b>3-element</b> {@code [transaction_body, transaction_witness_set, auxiliary_data/null]} shape
 * (Dijkstra dropped the top-level {@code is_valid} bool, which moved to the block's {@code
 * invalid_transactions}). {@code transaction_body} is still the first element, so the txid {@code
 * Blake2b256(body)} is unchanged from Conway's 4-element form.
 *
 * <p>Two defects this pins:
 *
 * <ol>
 *   <li><b>Arity.</b> {@code TxSubmission2Server.txIdOf} rejected any arity {@code != 4} with a
 *       fatal {@code ProtocolException} ("provider returned tx with arity 3, expected 4"), so a
 *       valid Dijkstra tx was mis-treated as a protocol violation. It must accept arity 3
 *       (Dijkstra) <em>and</em> 4 (Conway) and compute the same txid over the first element.
 *   <li><b>Error isolation (the more important half).</b> The TxSubmission2 responder is an
 *       <em>additive</em> mempool-pull multiplexed onto the same bearer that carries bean's block
 *       diffusion (ChainSync + BlockFetch). A bad tx from a peer ended the tx-sub responder, and
 *       {@code RelayServer}'s MUX-W2 supervisor then closed the <em>whole</em> mux — killing block
 *       diffusion on that connection. On a live Leios-testnet producer this destroyed the very
 *       egress path that had delivered bean's one leios block to the network. A tx-submission2
 *       error must drop only the tx-submission2 mini-protocol, never the bearer.
 * </ol>
 *
 * <p>RED against the pre-fix code: {@code txIdOf}'s {@code arity != 4} throw makes {@link
 * #arity3DijkstraTxOverRelayBearerKeepsBlockDiffusionAlive} tear the bearer down (the KeepAlive
 * round-trip throws), and {@link #genuinelyMalformedTxDropsOnlyTxSubmission2NotTheWholeBearer}
 * shows even a lying tx killed diffusion.
 */
final class Regression_txsub_dijkstra_arity3_bearer_survives {

  private static final long MAGIC = 42L;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  // A Dijkstra transaction: the native 3-element [body, witness_set, auxiliary_data/null].
  private static byte[] dijkstraTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body) // transaction_body
        .writeMapHeader(0) // transaction_witness_set
        .writeNull() // auxiliary_data
        .toByteArray();
  }

  // A Conway transaction: the 4-element [body, witness_set, is_valid, auxiliary_data/null].
  private static byte[] conwayTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The txid is Blake2b-256 over the first array element (the body) — same for arity 3 and 4. */
  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxConsumer recording(List<byte[]> received, CountDownLatch pulled) {
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return false; // never already-have, so every advertised tx is requested
      }

      @Override
      public void receive(byte[] tx) {
        received.add(tx);
        pulled.countDown();
      }
    };
  }

  /** A dormant chain reader; the peer never drives ChainSync/BlockFetch, so it is never queried. */
  private enum EmptyReader implements ChainReader {
    INSTANCE;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /**
   * Unit-level (loopback): our provider offers an arity-3 Dijkstra tx; the consumer responder pulls
   * it, proving {@code txIdOf} accepts arity 3 and computes the matching txid — the tx is handled
   * per its era, not rejected as a violation.
   */
  @Test
  @Timeout(20)
  void dijkstraArity3TxIsPulledNotRejectedAsAViolation() throws IOException, InterruptedException {
    byte[] tx = dijkstraTx(3);
    TxProvider.Entry entry =
        new TxProvider.Entry(bodyHash(tx), TxSubmission2.txWireSize(tx.length), tx);
    TxProvider provider = (fromIndex, max) -> fromIndex == 0 ? List.of(entry) : List.of();

    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch pulled = new CountDownLatch(1);
    TxConsumer consumer = recording(received, pulled);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread serverThread =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(
                    clientMux.channel(MiniProtocolId.TX_SUBMISSION2),
                    provider,
                    () -> TxSubmission2.DIJKSTRA_ERA)
                ::run);

    assertTrue(
        pulled.await(10, TimeUnit.SECONDS),
        "an arity-3 Dijkstra tx must be pulled, not rejected as a violation");
    assertArrayEquals(tx, received.get(0), "the consumer receives the exact arity-3 tx bytes");
    assertTrue(
        serverThread.isAlive(), "the consumer responder keeps running (no violation raised)");
  }

  /**
   * The headline regression: an arity-3 Dijkstra tx over a real {@link RelayServer} bearer is
   * accepted <em>and</em> block diffusion survives. Drives the tx-submission2 provider side
   * manually, then proves the bearer that carries ChainSync/BlockFetch/KeepAlive is still alive
   * with a KeepAlive round-trip.
   */
  @Test
  @Timeout(20)
  void arity3DijkstraTxOverRelayBearerKeepsBlockDiffusionAlive() throws Exception {
    byte[] tx = dijkstraTx(7);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch pulled = new CountDownLatch(1);

    try (RelayServer relay =
        LoopbackBind.relay(MAGIC, EmptyReader.INSTANCE, recording(received, pulled))) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        MuxChannel prov = mux.channel(MiniProtocolId.TX_SUBMISSION2);
        prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
        prov.send(
            TxSubmission2.encode(
                new TxSubmission2Message.ReplyTxIds(
                    List.of(
                        new TxSubmission2Message.TxIdAndSize(
                            bodyHash(tx), TxSubmission2.txWireSize(tx.length)))),
                TxSubmission2.DIJKSTRA_ERA));
        TxSubmission2Message.RequestTxs req =
            assertInstanceOf(
                TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
        assertEquals(
            TxSubmission2.DIJKSTRA_ERA,
            req.eraOf(0),
            "RequestTxs must preserve the announced Dijkstra era arm");
        prov.send(
            TxSubmission2.encode(
                new TxSubmission2Message.ReplyTxs(List.of(tx)), TxSubmission2.DIJKSTRA_ERA));

        assertTrue(
            pulled.await(10, TimeUnit.SECONDS),
            "the relay's consumer must accept the arity-3 Dijkstra tx");
        assertArrayEquals(tx, received.get(0));

        // The bearer that carries block diffusion (ChainSync/BlockFetch/KeepAlive) must still live.
        assertEquals(
            0x51,
            new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(0x51),
            "block diffusion survives — a KeepAlive round-trip still completes");
      }
    }
  }

  /**
   * The isolation property proper: a <em>genuinely</em> malformed tx (a well-formed body advertised
   * under the wrong txid — a lie no arity fix rescues) ends the tx-submission2 mini-protocol but
   * must NOT tear the bearer down. Block diffusion keeps serving.
   */
  @Test
  @Timeout(20)
  void genuinelyMalformedTxDropsOnlyTxSubmission2NotTheWholeBearer() throws Exception {
    byte[] realTx = conwayTx(9); // a well-formed tx...
    byte[] lyingTxId = bodyHash(conwayTx(999)); // ...advertised under a DIFFERENT txid (a lie)
    List<byte[]> received = new CopyOnWriteArrayList<>();

    try (RelayServer relay =
        LoopbackBind.relay(
            MAGIC, EmptyReader.INSTANCE, recording(received, new CountDownLatch(1)))) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        MuxChannel prov = mux.channel(MiniProtocolId.TX_SUBMISSION2);
        prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
        prov.send(
            TxSubmission2.encode(
                new TxSubmission2Message.ReplyTxIds(
                    List.of(
                        new TxSubmission2Message.TxIdAndSize(
                            lyingTxId, TxSubmission2.txWireSize(realTx.length))))));
        TxSubmission2Message.RequestTxs req =
            assertInstanceOf(
                TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
        assertEquals(
            TxSubmission2.CONWAY_ERA,
            req.eraOf(0),
            "RequestTxs must preserve the announced Conway era arm");
        // The body hashes to a different id than advertised: a genuine tx-submission2 violation.
        prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(realTx))));

        // Let the relay process the bad tx (and, on the buggy path, tear the bearer down).
        Thread.sleep(500);
        assertTrue(received.isEmpty(), "the lying tx is never admitted");
        // The KEY property: only tx-submission2 is dropped — block diffusion survives.
        assertEquals(
            0x33,
            new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(0x33),
            "a genuinely malformed tx must NOT kill the block-diffusion bearer");
      }
    }
  }
}
