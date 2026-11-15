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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Full N2N mempool diffusion: a transaction in one node's {@link Mempool} reaches another node's
 * mempool over TxSubmission2 — provider ({@link MempoolTxProvider}) on the initiator, consumer
 * ({@link MempoolTxConsumer}) on the responder. So a transaction submitted to this node (over N2C or
 * N2N) propagates to peers.
 */
final class MempoolDiffusionTest {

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

  private static byte[] standaloneTx(int marker) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(marker)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @Timeout(20)
  void aTransactionInOneMempoolReachesAnotherOverTxSubmission2() throws IOException {
    Mempool source = fullValidationMempoolForMarkers(0, 1);
    Mempool destination = fullValidationMempoolForMarkers(0, 1);
    assertInstanceOf(Mempool.Accepted.class, source.admit(standaloneTx(0)));
    assertInstanceOf(Mempool.Accepted.class, source.admit(standaloneTx(1)));

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // Consumer (responder) pulls into the destination mempool; provider (initiator) offers ours.
    Thread.ofVirtual()
        .start(
            new TxSubmission2Server(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    new MempoolTxConsumer(destination))
                ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(
                    clientMux.channel(MiniProtocolId.TX_SUBMISSION2),
                    new MempoolTxProvider(source))
                ::run);

    long deadline = System.nanoTime() + 10_000_000_000L;
    while (destination.size() < 2 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(2, destination.size(), "both transactions diffused into the peer's mempool");
    assertTrue(destination.hasTx(source.txIds().get(0)));
    assertTrue(destination.hasTx(source.txIds().get(1)));
  }

  private static Mempool fullValidationMempoolForMarkers(int... markers) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int marker : markers) {
      tip.put(new Transaction.Input(new byte[32], marker), UtxoEntry.ofCoin(1_170_000));
    }
    return new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
  }
}
