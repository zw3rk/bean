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
package com.zw3rk.bean.network.protocols.txsubmission2.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * L4: {@code TxSubmission2Server.txIdOf} on a body that does not decode. A peer that answers
 * {@code MsgReplyTxs} with an undecodable transaction ends only its own responder, cleanly: the
 * violation is charged to that peer, the responder thread ends without an uncaught exception, the
 * body never reaches the consumer, and a second peer's session is not affected.
 */
final class Regression_l4_txsubmission2_undecodable_tx_body_ends_only_that_peer {

  private final List<Mux> muxes = new ArrayList<>();
  private final List<Throwable> uncaught = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static TxSubmission2Message.TxIdAndSize idAndSize(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    byte[] id = Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    return new TxSubmission2Message.TxIdAndSize(id, TxSubmission2.txWireSize(tx.length));
  }

  private record Session(
      MuxChannel provider, Thread thread, List<byte[]> received, List<ProtocolViolation> charged) {}

  private Session start(String peer) throws IOException {
    List<byte[]> received = new CopyOnWriteArrayList<>();
    List<ProtocolViolation> charged = new CopyOnWriteArrayList<>();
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
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();
    TxSubmission2Server server =
        new TxSubmission2Server(
            serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            consumer,
            peer,
            ProtocolViolationLog.counting(charged::add));
    Thread t =
        Thread.ofVirtual().unstarted(server::run);
    t.setUncaughtExceptionHandler((th, e) -> uncaught.add(e));
    t.start();
    return new Session(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), t, received, charged);
  }

  private static TxSubmission2Message.RequestTxs advertise(
      MuxChannel provider, List<TxSubmission2Message.TxIdAndSize> advertised) {
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, provider.receive(TxSubmission2::decode));
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(advertised)));
    return assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, provider.receive(TxSubmission2::decode));
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) an undecodable tx body ends that peer's responder: charged, clean, undelivered")
  void anUndecodableBodyEndsOnlyThatPeer() throws Exception {
    byte[] good = tx(1);
    Session bad = start("bad-peer");
    Session honest = start("honest-peer");

    advertise(bad.provider(), new ArrayList<>(List.of(idAndSize(good))));
    // The announced id is genuine, the body is not a transaction at all.
    bad.provider()
        .send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(new byte[] {0x01, 0x02}))));

    bad.thread().join(15_000);
    assertFalse(bad.thread().isAlive(), "the responder of the faulty peer ends");
    assertTrue(uncaught.isEmpty(), "and it ends cleanly, with no uncaught exception: " + uncaught);
    assertEquals(1, bad.charged().size(), "one violation is charged: " + bad.charged());
    assertEquals("bad-peer", bad.charged().get(0).peer(), "to the peer that sent the body");
    assertTrue(bad.received().isEmpty(), "the body never reaches the consumer");

    // The other peer is unaffected: it still delivers a valid tx.
    advertise(honest.provider(), new ArrayList<>(List.of(idAndSize(good))));
    honest.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(good))));
    for (int i = 0; i < 300 && honest.received().isEmpty(); i++) {
      Thread.sleep(50);
    }
    assertEquals(1, honest.received().size(), "the honest peer's tx is delivered");
    assertTrue(honest.thread().isAlive(), "the honest peer's responder keeps running");
    assertTrue(honest.charged().isEmpty(), "and no violation is charged to it");
  }
}
