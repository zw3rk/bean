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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The headline (S2) test: a peer provides transactions over loopback and our {@link
 * CapturingTxConsumer} captures every one — emitting {@code tx_id_seen} per announcement and {@code
 * tx_body_seen} per body — including a deliberately malformed "adversarial" tx, which is captured
 * (raw bytes spooled, id left empty) rather than dropped or thrown on.
 */
final class CapturingTxConsumerLoopbackTest {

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
  void capturesEveryOfferedTxIncludingMalformed() throws IOException, InterruptedException {
    // Four well-formed tx-shaped CBOR items ([body,wits,isvalid,aux]) + one garbage item.
    List<TxProvider.Entry> mempool = new ArrayList<>();
    int wellFormed = 4;
    for (int i = 0; i < wellFormed; i++) {
      byte[] txId = new byte[32];
      txId[31] = (byte) i;
      byte[] tx = txCbor(i);
      mempool.add(new TxProvider.Entry(txId, tx.length, tx));
    }
    byte[] garbageId = new byte[32];
    garbageId[0] = (byte) 0xFF;
    byte[] garbage = {0x00, 0x01, 0x02}; // not valid tx CBOR
    mempool.add(new TxProvider.Entry(garbageId, garbage.length, garbage));
    int total = wellFormed + 1;

    TxProvider provider =
        (fromIndex, max) ->
            fromIndex >= mempool.size()
                ? List.of()
                : List.copyOf(mempool.subList(fromIndex, Math.min(fromIndex + max, mempool.size())));

    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    CapturingTxConsumer consumer =
        new CapturingTxConsumer(
            sink,
            PeerContext.NONE,
            CapturePolicy.bodiesNewLocal(),
            new SeenCache(1000),
            /* computeTxId= */ true);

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

    long bodies = 0;
    for (int i = 0; i < 200 && bodies < total; i++) {
      bodies = count(sink, "tx_body_seen");
      Thread.sleep(50);
    }

    assertEquals(total, count(sink, "tx_id_seen"), "tx_id_seen emitted for every announcement");
    assertEquals(total, count(sink, "tx_body_seen"), "every body captured, incl. the malformed one");
    assertEquals(total, sink.rawObjects.size(), "every body's raw bytes spooled");

    // The malformed body is captured with an empty (undecodable) id, not dropped.
    boolean undecodableCaptured =
        sink.payloads.stream()
            .anyMatch(
                p ->
                    p instanceof SentryPayload.TxBodySeen b
                        && b.txId().length == 0
                        && b.decodeStatus().equals("undecodable"));
    assertTrue(undecodableCaptured, "the adversarial tx is captured, not thrown on");
  }

  private static long count(CollectingSentryEventSink sink, String kind) {
    return sink.payloads.stream().filter(p -> p.eventKind().equals(kind)).count();
  }

  /** A minimal Conway-tx-shaped CBOR item: a 4-element array [body, wits, isValid, aux]. */
  private static byte[] txCbor(int i) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(0) // empty body map
        .writeMapHeader(0) // empty witness set
        .writeBool(true) // isValid
        .writeNull() // auxiliary data
        .toByteArray();
  }
}
