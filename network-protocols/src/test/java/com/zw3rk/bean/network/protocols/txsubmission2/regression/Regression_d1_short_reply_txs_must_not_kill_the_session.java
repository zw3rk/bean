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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>A peer that legally omits a requested transaction had its session destroyed, permanently.</b>
 *
 * <p>{@code TxSubmission2Server.pull} required {@code MsgReplyTxs} to carry EXACTLY the requested
 * transactions, in order, and threw {@link
 * com.zw3rk.bean.network.protocols.ProtocolException} otherwise. Because the responder is not
 * restarted for that connection, one short reply ended tx ingest from that peer for the life of the
 * connection.
 *
 * <p>Omission is legitimate: a transaction can be committed or evicted between announcing its id
 * and the body being requested. <b>bean's own provider does exactly this</b> — {@code
 * TxSubmission2Client.serve} skips an entry it no longer holds ("a tx we no longer hold is simply
 * omitted (allowed)") and stops early once the reply exceeds its byte budget ("the consumer can
 * re-request the remainder"). So bean's provider and bean's consumer disagreed about the same wire
 * behaviour: <b>two bean nodes peering would tear each other down under load.</b>
 *
 * <p>Observed on magic-164, 2026-08-29: 46 such teardowns during a flood, and the measured
 * "pulled 532 transactions then stopped requesting" stall.
 *
 * <p>Fixing the count check alone would not be enough — the body/txid binding was POSITIONAL
 * ({@code verifyReturnedTx(toRequest.get(i), tx)}), so a hole anywhere but the tail would check
 * every later body against the wrong id. Bodies must be matched by their RECOMPUTED txid.
 *
 * <p>(&minus;) a short reply must not end the session and the delivered bodies must still arrive.
 * (+) an unrequested body is still refused — omission is tolerated, spoofing is not.
 */
final class Regression_d1_short_reply_txs_must_not_kill_the_session {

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

  private static byte[] txIdOf(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    return Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxSubmission2Message.TxIdAndSize idAndSize(byte[] tx) {
    return new TxSubmission2Message.TxIdAndSize(txIdOf(tx), TxSubmission2.txWireSize(tx.length));
  }

  private record Session(MuxChannel provider, Thread thread, List<byte[]> received) {}

  private Session start(CountDownLatch pulled, List<byte[]> received) throws IOException {
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            received.add(tx);
            pulled.countDown();
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread t =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    return new Session(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), t, received);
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
  @Timeout(30)
  @DisplayName("(-) omitting a requested tx must not end the session; the rest still arrive")
  void aShortReplyIsToleratedAndTheSessionSurvives() throws IOException, InterruptedException {
    byte[] a = tx(1);
    byte[] b = tx(2);
    byte[] c = tx(3);
    // Two of the three survive to the reply; the MIDDLE one is dropped, so a positional binding
    // would check c's body against b's id — the hole is deliberately not at the tail.
    CountDownLatch pulled = new CountDownLatch(2);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(pulled, received);

    List<TxSubmission2Message.TxIdAndSize> advertised =
        new ArrayList<>(List.of(idAndSize(a), idAndSize(b), idAndSize(c)));
    TxSubmission2Message.RequestTxs request = advertise(s.provider(), advertised);
    assertEquals(3, request.txIds().size(), "all three are unknown to the consumer");

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, c))));

    assertTrue(
        pulled.await(15, TimeUnit.SECONDS),
        "both delivered bodies must reach the consumer despite the omission");
    assertEquals(2, received.size());

    // The session must still be usable: the consumer asks for the next window rather than dying.
    TxSubmission2Message next = s.provider().receive(TxSubmission2::decode);
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        next,
        "after a short reply the consumer must continue the protocol, not tear the session down");
    assertTrue(s.thread().isAlive(), "the responder thread must survive a legal omission");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a body that was never requested is still refused — spoofing stays blocked")
  void anUnrequestedBodyIsStillRefused() throws IOException, InterruptedException {
    byte[] a = tx(11);
    byte[] b = tx(12);
    byte[] never = tx(99); // never announced, never requested
    CountDownLatch pulled = new CountDownLatch(1);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(pulled, received);

    advertise(s.provider(), new ArrayList<>(List.of(idAndSize(a), idAndSize(b))));
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(never))));

    // Tolerating omission must not become "accept anything": an unsolicited body ends the session.
    s.thread().join(15_000);
    assertFalse(
        s.thread().isAlive(), "an unrequested body is a peer fault and must end the session");
    assertTrue(received.isEmpty(), "an unrequested body must never reach the consumer");
  }
}
