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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * OWNER 2026-12-18: a peer's tx-submission2 protocol violation closes the whole connection, as
 * upstream does, so the peer side redials and tx-submission2 starts afresh. Ending only the
 * responder left nothing that restarted it: 2026-12-16 one undecodable tx on each relay backhaul
 * link silenced darwin-2's only tx feed for 31 h. The violation also names the tx (era arm,
 * length, a bounded hex prefix) and the decoder's cause, which the 12-16 line did not.
 */
final class Regression_txsub2_violation_closes_bearer {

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

  /** A well-formed Conway tx: [{0: n}, {}, true, null]. */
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

  /** A truncated tx: an array of four whose body map ends after its header. No decoder reads it. */
  private static byte[] undecodableTx() {
    return new byte[] {(byte) 0x84, (byte) 0xa1, 0x00};
  }

  /** The id the peer advertises for the undecodable tx: any 32 bytes (no body hash exists). */
  private static byte[] advertisedId() {
    byte[] id = new byte[32];
    java.util.Arrays.fill(id, (byte) 0x5a);
    return id;
  }

  private static byte[] firstItemHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxConsumer recording(List<byte[]> received) {
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return false;
      }

      @Override
      public void receive(byte[] tx) {
        received.add(tx);
      }
    };
  }

  /**
   * A loopback TCP pair, not piped streams: a {@code PipedInputStream} reports its writer gone once
   * the writing thread ends, which closes the mux by itself and would pass the close assertion
   * without the fix.
   */
  private void connect() throws IOException {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      Socket server = listener.accept();
      clientMux = new Mux(new StreamBearer(client.getInputStream(), client.getOutputStream()));
      serverMux = new Mux(new StreamBearer(server.getInputStream(), server.getOutputStream()));
    }
    clientMux.start();
    serverMux.start();
  }

  /** Run one provider exchange: Init, offer {@code tx} under {@code id}, serve it on request. */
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

  private static Runnable serverOf(
      MuxChannel channel, TxConsumer consumer, String peer, ProtocolViolationLog log) {
    return new TxSubmission2Server(channel, consumer, peer, log)::run;
  }

  private static void awaitClosed(Mux mux) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!mux.isClosed() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  /** (+) An undecodable body closes the bearer, and the violation names the cause and the tx. */
  @Test
  @Timeout(20)
  void anUndecodableBodyClosesTheConnection() throws Exception {
    connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    List<byte[]> received = new CopyOnWriteArrayList<>();
    TxSubmission2Server server =
        new TxSubmission2Server(
            serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            recording(received),
            "test-peer",
            ProtocolViolationLog.counting(violations::add));
    Thread serving = Thread.ofVirtual().start(server::run);

    byte[] bad = undecodableTx();
    offer(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), advertisedId(), bad);
    serving.join(10_000);
    awaitClosed(serverMux);

    assertTrue(serverMux.isClosed(), "the violation must close the whole connection");
    assertTrue(received.isEmpty(), "the undecodable tx is never admitted");
    assertEquals(1, violations.size(), "one violation, attributed to the peer");
    String detail = violations.getFirst().detail();
    assertTrue(detail.contains("tx-submission2"), detail);
    assertTrue(detail.contains("arm="), "names the era arm: " + detail);
    assertTrue(detail.contains("len=" + bad.length), "names the length: " + detail);
    assertTrue(
        detail.contains("prefix=" + HexFormat.of().formatHex(bad)), "names the bytes: " + detail);
  }

  /** (−) A well-formed tx keeps the connection: the next request follows on the same bearer. */
  @Test
  @Timeout(20)
  void aWellFormedTxKeepsTheConnection() throws Exception {
    connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Thread serving =
        Thread.ofVirtual()
            .start(
                serverOf(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    recording(received),
                    "test-peer",
                    ProtocolViolationLog.counting(violations::add)));

    byte[] tx = conwayTx(5);
    MuxChannel prov = clientMux.channel(MiniProtocolId.TX_SUBMISSION2);
    offer(prov, firstItemHash(tx), tx);
    // The session goes on: the responder asks for more ids on the same connection.
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));

    assertEquals(1, received.size(), "the well-formed tx reaches the consumer");
    assertTrue(violations.isEmpty(), "no violation");
    assertFalse(serverMux.isClosed(), "the connection stays open");
    serving.interrupt();
  }

  /** (−) Our own fault (the consumer throws) ends only the responder, never the connection. */
  @Test
  @Timeout(20)
  void ourOwnFaultKeepsTheConnection() throws Exception {
    connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    TxConsumer failing =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            throw new IllegalStateException("mempool bug");
          }
        };
    Thread serving =
        Thread.ofVirtual()
            .start(
                serverOf(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    failing,
                    "test-peer",
                    ProtocolViolationLog.counting(violations::add)));

    byte[] tx = conwayTx(6);
    offer(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), firstItemHash(tx), tx);
    serving.join(10_000);

    assertFalse(serving.isAlive(), "the responder ends");
    assertTrue(violations.isEmpty(), "not attributed to the peer");
    assertFalse(serverMux.isClosed(), "our fault never closes the connection");
  }

  /** The violation message of {@link TxSubmission2Server#txIdOf} is bounded to 64 bytes. */
  @Test
  void theTxPrefixIsBounded() {
    byte[] big = new byte[500];
    big[0] = (byte) 0x84; // an array of four, then zeros: undecodable
    ProtocolException e =
        assertThrows(ProtocolException.class, () -> TxSubmission2Server.txIdOf(big, 1));
    String msg = e.getMessage();
    int from = msg.indexOf("prefix=") + "prefix=".length();
    int to = msg.indexOf('…', from);
    assertTrue(to > from, "a truncated prefix is marked: " + msg);
    assertEquals(TxSubmission2Server.VIOLATION_TX_PREFIX_BYTES * 2, to - from, msg);
    assertTrue(msg.contains("len=500"), msg);
  }
}
