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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * OWNER 2026-12-18 (B): a relay that re-offers the tx whose body broke the last session must not
 * cycle the backhaul. The producer keeps that txid as poison and never asks for its body again, so
 * the redialled session runs clean and still delivers good transactions; and repeated violation
 * closes back the redial off instead of cycling at the base delay.
 */
final class Regression_txsub_poison_no_flap_backhaul {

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

  @BeforeEach
  void installPoison() {
    com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds.install(
        new com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds(4096, 60_000_000_000L));
  }

  @AfterEach
  void tearDown() throws Exception {
    com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds.install(null);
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

  @Test
  @Timeout(60)
  void aReOfferedPoisonTxCostsExactlyOneClose() throws Exception {
    relayListener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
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
    byte[] poisonId = new byte[32];
    new java.util.Random().nextBytes(poisonId); // unique: the poison set is process-wide
    byte[] poisonBody = {(byte) 0x84, (byte) 0xa1, 0x00};

    // Session 1: the poison breaks it; the producer closes.
    Mux first = acceptAndAuthenticate();
    MuxChannel p1 = first.channel(MiniProtocolId.TX_SUBMISSION2);
    p1.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, p1.receive(TxSubmission2::decode));
    offerIds(p1, poisonId, poisonBody.length);
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, p1.receive(TxSubmission2::decode));
    p1.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(poisonBody))));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (!first.isClosed() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(first.isClosed(), "the poison closes session 1");

    // Session 2: the relay re-offers the poison first. It is acknowledged, never fetched; the good
    // tx that follows is fetched and delivered, and the link stays up.
    try (Mux second = acceptAndAuthenticate()) {
      MuxChannel p2 = second.channel(MiniProtocolId.TX_SUBMISSION2);
      p2.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      assertInstanceOf(TxSubmission2Message.RequestTxIds.class, p2.receive(TxSubmission2::decode));
      offerIds(p2, poisonId, poisonBody.length);
      assertInstanceOf(
          TxSubmission2Message.RequestTxIds.class,
          p2.receive(TxSubmission2::decode),
          "the re-offered poison is not requested");
      byte[] tx = conwayTx(77);
      offerIds(p2, bodyHash(tx), TxSubmission2.txWireSize(tx.length));
      assertInstanceOf(TxSubmission2Message.RequestTxs.class, p2.receive(TxSubmission2::decode));
      p2.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx))));
      assertArrayEquals(tx, received.poll(15, TimeUnit.SECONDS), "the good tx is delivered");
      Thread.sleep(500);
      assertFalse(second.isClosed(), "session 2 stays up: exactly one close");
      relayListener.setSoTimeout(1_000);
      assertThrows(
          java.net.SocketTimeoutException.class,
          relayListener::accept,
          "no third dial while session 2 runs");
    }
    first.close();
  }

  private static void offerIds(MuxChannel prov, byte[] id, long size) {
    prov.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(id, size)))));
  }

  /** Repeated violation closes back off from the base; a long clean session resets the count. */
  @Test
  void violationClosesBackTheRedialOff() {
    assertEquals(1, RelayUpstreamClient.nextViolationCloses(0, true, 5));
    assertEquals(3, RelayUpstreamClient.nextViolationCloses(2, true, 5));
    assertEquals(2, RelayUpstreamClient.nextViolationCloses(2, false, 5_000), "short: kept");
    assertEquals(0, RelayUpstreamClient.nextViolationCloses(2, false, 600_000), "clean: reset");
    assertEquals(400, RelayUpstreamClient.violationBackoffMillis(200, 1, 0));
    assertEquals(800, RelayUpstreamClient.violationBackoffMillis(200, 2, 0));
    assertEquals(300_000, RelayUpstreamClient.violationBackoffMillis(200, 40, 0), "capped");
    assertEquals(450_000, RelayUpstreamClient.violationBackoffMillis(200, 40, 1.0), "jitter");
  }
}
