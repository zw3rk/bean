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
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RV4 review B4-1: a V1 CAPTURE consumer (no returned-tx binding, the sentry's) keeps its session
 * when a provider sends one body twice.
 *
 * <p>Upstream keys the reply by txid, {@code txsMap = Map.fromList [(txId tx, tx) | tx <- txs]},
 * and checks only that its keys are a subset of the request (ouroboros-network {@code 34831d6}
 * {@code Inbound/V1.hs:325-339}); a repeated txid is one entry. c5e37ec18 folded the reply under
 * the binding, but the capture path still counted every raw body against the request, so a capture
 * session that asked for A and got {@code [A, A]} ended. The count is now of the folded reply in
 * both modes, and capture still records every body as sent. Found by the independent review's probe
 * {@code RvReviewProbeCaptureDupTest}.
 */
final class Regression_rv4_capture_consumer_tolerates_a_repeated_body {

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

  private static TxSubmission2Message.TxIdAndSize ad(byte[] tx) {
    return new TxSubmission2Message.TxIdAndSize(txIdOf(tx), TxSubmission2.txWireSize(tx.length));
  }

  private record Capture(MuxChannel provider, Thread server, List<byte[]> received) {}

  /** A V1 responder over a capture consumer: never holds a tx, records every body, no binding. */
  private Capture startCapture() throws IOException {
    List<byte[]> received = new CopyOnWriteArrayList<>();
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

          @Override
          public boolean enforceReturnedTxBinding() {
            return false;
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread server =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    return new Capture(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), server, received);
  }

  private static void advertise(MuxChannel p, TxSubmission2Message.TxIdAndSize... ids) {
    p.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, p.receive(TxSubmission2::decode));
    p.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(ids))));
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, p.receive(TxSubmission2::decode));
  }

  /** (+) The review probe: asked for A, got {@code [A, A]}; the responder lives on. */
  @Test
  @Timeout(20)
  void captureConsumerSurvivesARepeatedBody() throws Exception {
    Capture c = startCapture();
    byte[] a = tx(51);
    advertise(c.provider(), ad(a));
    c.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, a))));
    c.server().join(2_000);
    assertTrue(
        c.server().isAlive(),
        "capture consumer: a repeated body ended the responder; received=" + c.received().size());
  }

  /** (+) Capture still records every raw body as sent, and the protocol continues. */
  @Test
  @Timeout(20)
  void captureRecordsEveryRawBodyAndContinues() throws Exception {
    Capture c = startCapture();
    byte[] a = tx(52);
    advertise(c.provider(), ad(a));
    c.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, a))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        c.provider().receive(TxSubmission2::decode),
        "the consumer asks for the next window");
    assertEquals(2, c.received().size(), "both copies are recorded");
    assertArrayEquals(a, c.received().get(0));
    assertArrayEquals(a, c.received().get(1));
  }

  /** (-) More DISTINCT bodies than requested is still a superset, and still ends the responder. */
  @Test
  @Timeout(20)
  void moreDistinctBodiesThanRequestedStillEndTheResponder() throws Exception {
    Capture c = startCapture();
    byte[] a = tx(53);
    advertise(c.provider(), ad(a));
    c.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, tx(54)))));
    c.server().join(2_000);
    assertFalse(c.server().isAlive(), "a superset of the request ends the responder");
    assertTrue(c.received().isEmpty(), "a faulty reply records nothing");
  }
}
