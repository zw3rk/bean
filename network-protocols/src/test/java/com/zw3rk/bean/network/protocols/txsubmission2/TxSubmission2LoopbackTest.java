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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end TxSubmission2 over loopback: our {@link TxSubmission2Client} (provider/initiator)
 * offers a mempool, and our {@link TxSubmission2Server} (consumer/responder) pulls every
 * transaction into a sink — exercising MsgInit, the ack/req window, txid announcement, tx request,
 * and the blocking reply (held open until a tx arrives or the connection closes) across the real
 * mux.
 */
final class TxSubmission2LoopbackTest {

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

  @Test
  @Timeout(20)
  void consumerPullsEveryProviderTransactionInOrder() throws IOException, InterruptedException {
    int n = 5;
    List<TxProvider.Entry> mempool = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] txId = new byte[32];
      txId[31] = (byte) i;
      byte[] tx = ("conway-tx-" + i).getBytes();
      mempool.add(new TxProvider.Entry(txId, tx.length, tx));
    }
    // Provider: hand out the next slice of the static mempool (empty once drained).
    TxProvider provider =
        (fromIndex, max) ->
            fromIndex >= mempool.size()
                ? List.of()
                : List.copyOf(
                    mempool.subList(fromIndex, Math.min(fromIndex + max, mempool.size())));

    // Consumer sink: collect received txs; never already-have, so every tx is requested.
    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch pulled = new CountDownLatch(n);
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

    // Consumer is the responder (pulls); provider is the initiator (offers).
    Thread.ofVirtual()
        .start(
            new TxSubmission2Server(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                ::run);

    assertTrue(pulled.await(10, TimeUnit.SECONDS), "all " + n + " transactions pulled");
    assertEquals(n, received.size());
    for (int i = 0; i < n; i++) {
      assertArrayEquals(
          ("conway-tx-" + i).getBytes(), received.get(i), "transaction " + i + " pulled in order");
    }
  }

  @Test
  @Timeout(20)
  void consumerPullsATransactionThatArrivesAfterAnEmptyBlockingRequest()
      throws IOException, InterruptedException {
    // The mempool is empty when the consumer first issues its blocking RequestTxIds. The provider
    // must hold that reply open and announce the transaction once it is submitted — not end the
    // protocol with Done — so a tx submitted (e.g. over N2C) after the peer is already waiting
    // still
    // diffuses on the live connection.
    List<TxProvider.Entry> mempool = new CopyOnWriteArrayList<>();
    TxProvider provider =
        (fromIndex, max) ->
            fromIndex >= mempool.size()
                ? List.of()
                : List.copyOf(
                    mempool.subList(fromIndex, Math.min(fromIndex + max, mempool.size())));

    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch pulled = new CountDownLatch(1);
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

    Thread.ofVirtual()
        .start(
            new TxSubmission2Server(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                ::run);

    // The transaction appears only after the consumer is already blocked waiting for our reply.
    Thread.sleep(500);
    assertTrue(received.isEmpty(), "nothing is announced while the mempool is empty");
    byte[] tx = "late-conway-tx".getBytes();
    byte[] txId = new byte[32];
    txId[31] = 7;
    mempool.add(new TxProvider.Entry(txId, tx.length, tx));

    assertTrue(
        pulled.await(10, TimeUnit.SECONDS), "the late transaction is pulled once it arrives");
    assertArrayEquals(tx, received.get(0));
  }
}
