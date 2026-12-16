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
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * W50 (network#5490): when a peer omits a requested tx (it left the peer's mempool between
 * announce and request) and later RE-ANNOUNCES the same txid, the V1 consumer must request it
 * again and deliver it — no permanent seen-set may suppress the re-fetch. The consumer's only
 * gate is the live {@code hasTx} check ({@code TxSubmission2Server.unknownIds}); this test is
 * the wire-level pin of that confirmation, over and above D1 (which pins only that the omission
 * does not kill the session).
 */
final class Regression_w50_txsub2_refetch_after_omission {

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

  @Test
  @Timeout(30)
  @DisplayName("a tx omitted then re-announced is requested again and delivered")
  void reannouncedTxIsRefetchedAfterAnOmission() throws IOException, InterruptedException {
    byte[] a = tx(1);
    byte[] b = tx(2);
    CountDownLatch pulled = new CountDownLatch(2);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false; // the mempool never holds either tx: the check is live, not a seen-set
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
    Thread thread =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    MuxChannel provider = clientMux.channel(MiniProtocolId.TX_SUBMISSION2);

    // Round 1: announce a+b, deliver only a (b had left the provider's mempool).
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, provider.receive(TxSubmission2::decode));
    provider.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(a), idAndSize(b)))));
    TxSubmission2Message.RequestTxs first =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, provider.receive(TxSubmission2::decode));
    assertEquals(2, first.txIds().size());
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a))));

    // Round 2: the consumer ack/requests; the provider re-announces b (it is back), and the
    // consumer must request b AGAIN rather than treating the txid as seen-and-done.
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, provider.receive(TxSubmission2::decode));
    provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(b)))));
    TxSubmission2Message.RequestTxs second =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, provider.receive(TxSubmission2::decode));
    assertEquals(1, second.txIds().size(), "the re-announced txid is re-requested");
    assertArrayEquals(txIdOf(b), second.txIds().get(0));
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(b))));

    assertTrue(pulled.await(15, TimeUnit.SECONDS), "both bodies must reach the consumer");
    assertEquals(2, received.size());
    assertArrayEquals(a, received.get(0));
    assertArrayEquals(b, received.get(1), "the re-fetched body is delivered, not suppressed");
    assertTrue(thread.isAlive(), "the session survives the omission + re-announce");
  }
}
