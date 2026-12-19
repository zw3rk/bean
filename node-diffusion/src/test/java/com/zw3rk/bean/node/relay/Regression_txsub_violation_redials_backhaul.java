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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * 2026-12-16: one undecodable tx on each relay backhaul link ended the producer's tx-submission2
 * responder and left the link up with no tx feed, for 31 h. OWNER 2026-12-18: the violation closes
 * the connection, as upstream does. This pins the whole recovery on the dialled backhaul: the
 * producer's {@link RelayUpstreamClient} sees the closed mux, redials, and a fresh tx-submission2
 * session on the new connection delivers transactions again.
 */
final class Regression_txsub_violation_redials_backhaul {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private ServerSocket relayListener;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<>();

  @AfterEach
  void tearDown() throws Exception {
    running.set(false);
    if (relayListener != null) {
      relayListener.close();
    }
  }

  private static final class EmptyChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  private N2nDuplex.TxSide recordingTxSide() {
    TxProvider provider = (fromIndex, max) -> List.of();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            received.add(tx);
          }
        };
    return new N2nDuplex.TxSide(provider, consumer);
  }

  /** Accept one dial-in, complete the handshake and the RelayAuth challenge. */
  private Mux acceptAndAuthenticate() throws Exception {
    Socket socket = relayListener.accept();
    socket.setTcpNoDelay(true);
    Mux mux =
        new Mux(
            new com.zw3rk.bean.network.mux.StreamBearer(
                socket.getInputStream(), socket.getOutputStream()),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            RelayUpstreamProtocols.PROTOCOLS);
    mux.start();
    HandshakeResult handshake =
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertTrue(handshake instanceof HandshakeResult.Accepted, "handshake must be accepted");
    assertTrue(
        RelayAuth.challengeAndVerify(
            mux.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH), coldVKey, MAGIC),
        "the producer must authenticate");
    // Answer the producer's keep-alive probes, so only the violation can end the link (without
    // this the prober drops an unanswered link after ~5 s and the test passes without the fix).
    KeepAliveServer keepAlive =
        new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE));
    Thread.ofVirtual().start(keepAlive::run);
    return mux;
  }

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

  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** The relay as tx provider: Init, offer {@code tx} under {@code id}, serve it on request. */
  private static void offer(MuxChannel prov, byte[] id, byte[] tx) {
    prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
    prov.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(
                    new TxSubmission2Message.TxIdAndSize(
                        id, TxSubmission2.txWireSize(tx.length))))));
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx))));
  }

  @Test
  @Timeout(60)
  void anUndecodableTxCyclesTheBackhaulAndTheNextSessionDeliversTxs() throws Exception {
    relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    RelayUpstreamClient.ServeSpec spec =
        new RelayUpstreamClient.ServeSpec(
            "localhost",
            relayListener.getLocalPort(),
            MAGIC,
            authSecret,
            cert,
            new EmptyChainReader(),
            recordingTxSide(),
            running::get,
            200, // reconnectBackoffMillis
            com.zw3rk.bean.node.DiffusionObserver.NOOP,
            null,
            null,
            null);
    Thread.ofVirtual().start(() -> RelayUpstreamClient.serve(spec));

    // First connection: the relay serves a truncated tx the producer cannot decode.
    Mux first = acceptAndAuthenticate();
    byte[] poison = new byte[32];
    Arrays.fill(poison, (byte) 0x5a);
    offer(
        first.channel(MiniProtocolId.TX_SUBMISSION2),
        poison,
        new byte[] {(byte) 0x84, (byte) 0xa1, 0x00});
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (!first.isClosed() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(first.isClosed(), "the producer closes the connection on the violation, at once");

    // The producer redials; the fresh connection's tx-submission2 session delivers a good tx.
    try (Mux second = acceptAndAuthenticate()) {
      byte[] tx = conwayTx(42);
      offer(second.channel(MiniProtocolId.TX_SUBMISSION2), bodyHash(tx), tx);
      byte[] got = received.poll(15, TimeUnit.SECONDS);
      assertArrayEquals(tx, got, "the redialled backhaul feeds the mempool again");
    }
    first.close();
  }
}
