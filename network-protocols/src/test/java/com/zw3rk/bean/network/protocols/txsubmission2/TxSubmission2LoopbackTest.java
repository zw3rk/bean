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
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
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

  /** {@link #tx}'s body with a small metadata item: the same txid, different bytes (RV4). */
  private static byte[] taggedTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeText("v")
        .toByteArray();
  }

  private static byte[] txIdOf(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    return Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxProvider.Entry entry(byte[] tx) {
    return new TxProvider.Entry(txIdOf(tx), TxSubmission2.txWireSize(tx.length), tx);
  }

  private static TxSubmission2Message.TxIdAndSize idAndSize(byte[] tx) {
    TxProvider.Entry entry = entry(tx);
    return new TxSubmission2Message.TxIdAndSize(entry.txId(), entry.size());
  }

  private record ManualSession(MuxChannel provider, Thread serverThread, List<byte[]> received) {}

  private ManualSession startManualSession() throws IOException {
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
        };

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread serverThread =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);
    return new ManualSession(
        clientMux.channel(MiniProtocolId.TX_SUBMISSION2), serverThread, received);
  }

  private static TxSubmission2Message.RequestTxs advertiseAndAwaitTxRequest(
      MuxChannel provider, List<TxSubmission2Message.TxIdAndSize> advertised) {
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, provider.receive(TxSubmission2::decode));
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(advertised)));
    return assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, provider.receive(TxSubmission2::decode));
  }

  @Test
  @Timeout(20)
  void consumerPullsEveryProviderTransactionInOrder() throws IOException, InterruptedException {
    int n = 5;
    List<TxProvider.Entry> mempool = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      mempool.add(entry(tx(i)));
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
      assertArrayEquals(tx(i), received.get(i), "transaction " + i + " pulled in order");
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
    byte[] tx = tx(99);
    mempool.add(entry(tx));

    assertTrue(
        pulled.await(10, TimeUnit.SECONDS), "the late transaction is pulled once it arrives");
    assertArrayEquals(tx, received.get(0));
  }

  @Test
  @Timeout(20)
  void returnedTxBodyMustMatchTheRequestedTxIdAndAdvertisedSize() throws Exception {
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
        };

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread serverThread =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                    ::run);

    MuxChannel provider = clientMux.channel(MiniProtocolId.TX_SUBMISSION2);
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));

    TxSubmission2Message requestIds = provider.receive(TxSubmission2::decode);
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, requestIds);

    byte[] advertisedBody = tx(1);
    byte[] advertisedId = txIdOf(advertisedBody);
    provider.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(
                    new TxSubmission2Message.TxIdAndSize(
                        advertisedId, TxSubmission2.txWireSize(advertisedBody.length))))));

    TxSubmission2Message requestTxs = provider.receive(TxSubmission2::decode);
    TxSubmission2Message.RequestTxs typed =
        assertInstanceOf(TxSubmission2Message.RequestTxs.class, requestTxs);
    assertEquals(1, typed.txIds().size());
    assertArrayEquals(advertisedId, typed.txIds().get(0));

    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(2)))));

    serverThread.join(2_000);
    assertFalse(serverThread.isAlive(), "the protocol violation ends the consumer responder");
    assertTrue(received.isEmpty(), "a mismatched tx body is never admitted");
  }

  @Test
  @Timeout(20)
  void aShortReturnedTxCountIsToleratedAndTheSessionSurvives() throws Exception {
    // D1 (2026-08-29): this used to assert that a short MsgReplyTxs ends the responder. It does
    // not, and must not: a provider may legitimately omit a requested tx (it can be committed or
    // evicted between announcing the id and the body being asked for), and bean's OWN provider
    // does exactly that — TxSubmission2Client.serve skips an entry it no longer holds and stops
    // early on its byte budget. Under the old rule two bean nodes tore each other down under load;
    // 46 such teardowns and a "pulled 532 then stopped" ingest stall were measured on magic-164.
    // The reply must now be a SUBSEQUENCE of the request: omission tolerated, unsolicited
    // bodies are still faults; order is free (CN40, returnedTxsMayComeInAnyOrder).
    ManualSession s = startManualSession();
    byte[] tx1 = tx(11);
    byte[] tx2 = tx(12);
    TxSubmission2Message.RequestTxs request =
        advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(tx1), idAndSize(tx2)));
    assertEquals(2, request.txIds().size(), "both advertised txs are requested");

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx1))));

    // The delivered body arrives, and the consumer asks for the next window instead of dying.
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        s.provider().receive(TxSubmission2::decode),
        "after a short reply the consumer continues the protocol");
    assertTrue(s.serverThread().isAlive(), "a legal omission must not end the responder");
    assertEquals(1, s.received().size(), "the tx the peer did send is admitted");
    assertArrayEquals(tx1, s.received().get(0));
  }

  /**
   * CN40 (OWNER 2026-12-06): a MsgReplyTxs is any subset of the request in any order (upstream V1
   * {@code Set.isSubsetOf}; Type.hs "requested in any order"). The old forward-only cursor ended
   * the responder on a re-ordered reply.
   */
  @Test
  @Timeout(20)
  void returnedTxsMayComeInAnyOrder() throws Exception {
    ManualSession s = startManualSession();
    byte[] tx1 = tx(21);
    byte[] tx2 = tx(22);
    TxSubmission2Message.RequestTxs request =
        advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(tx1), idAndSize(tx2)));
    assertArrayEquals(txIdOf(tx1), request.txIds().get(0));
    assertArrayEquals(txIdOf(tx2), request.txIds().get(1));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx2, tx1))));

    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertTrue(s.serverThread().isAlive(), "a re-ordered reply is legal");
    assertEquals(2, s.received().size());
    assertArrayEquals(tx2, s.received().get(0));
    assertArrayEquals(tx1, s.received().get(1));
  }

  /** CN40 (+): a re-ordered strict subset is accepted too (omission and order both free). */
  @Test
  @Timeout(20)
  void aReorderedSubsetIsAccepted() throws Exception {
    ManualSession s = startManualSession();
    byte[] a = tx(23);
    byte[] b = tx(24);
    byte[] c = tx(25);
    advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(a), idAndSize(b), idAndSize(c)));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(c, a))));

    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(2, s.received().size());
    assertArrayEquals(c, s.received().get(0));
    assertArrayEquals(a, s.received().get(1));
  }

  /** CN40 (-): a re-ordered reply carrying a body that was never requested admits nothing. */
  @Test
  @Timeout(20)
  void aReorderedReplyWithAnUnrequestedBodyAdmitsNothing() throws Exception {
    ManualSession s = startManualSession();
    byte[] a = tx(26);
    byte[] b = tx(27);
    advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(a), idAndSize(b)));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(b, tx(28)))));

    s.serverThread().join(2_000);
    assertFalse(s.serverThread().isAlive(), "an unrequested body ends the responder");
    assertTrue(s.received().isEmpty(), "a faulty reply admits nothing, not even the good body");
  }

  /**
   * RV4: upstream V1 builds {@code txsMap = Map.fromList [(txId tx, tx) | tx <- txs]} and checks
   * only that its keys are a subset of the requested ids (ouroboros-network {@code 34831d6} {@code
   * Inbound/V1.hs:325-339}), so a repeated txid is one entry, the last body. A provider that sends
   * one body twice keeps its session.
   */
  @Test
  @Timeout(20)
  void aRepeatedTxBodyIsDeduplicatedAndTheSessionSurvives() throws Exception {
    ManualSession s = startManualSession();
    byte[] tx1 = tx(41);
    byte[] tx2 = tx(42);
    advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(tx1), idAndSize(tx2)));

    s.provider()
        .send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx1, tx1, tx2))));

    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        s.provider().receive(TxSubmission2::decode),
        "after a repeated body the consumer continues the protocol");
    assertTrue(s.serverThread().isAlive(), "a repeated body must not end the responder");
    assertEquals(2, s.received().size(), "each txid delivered once");
    assertArrayEquals(tx1, s.received().get(0));
    assertArrayEquals(tx2, s.received().get(1));
  }

  /** RV4: of two bodies with one txid, the last is delivered ({@code Map.fromList}). */
  @Test
  @Timeout(20)
  void ofTwoBodiesWithOneTxIdTheLastIsDelivered() throws Exception {
    ManualSession s = startManualSession();
    byte[] tx1 = tx(43);
    byte[] variant = taggedTx(43);
    assertArrayEquals(txIdOf(tx1), txIdOf(variant), "the same body, so the same txid");
    advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(tx1)));

    s.provider()
        .send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx1, variant))));

    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(1, s.received().size());
    assertArrayEquals(variant, s.received().get(0), "the last body wins");
  }

  /** RV4: a repeat does not relax the subset rule; an unrequested body still ends the responder. */
  @Test
  @Timeout(20)
  void aRepeatedBodyBesideAnUnrequestedOneEndsTheResponder() throws Exception {
    ManualSession s = startManualSession();
    byte[] tx1 = tx(44);
    advertiseAndAwaitTxRequest(s.provider(), List.of(idAndSize(tx1)));

    s.provider()
        .send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx1, tx1, tx(45)))));

    s.serverThread().join(2_000);
    assertFalse(s.serverThread().isAlive(), "an unrequested body ends the responder");
    assertTrue(s.received().isEmpty(), "a faulty reply admits nothing");
  }

  @Test
  @Timeout(20)
  void advertisedSizeIsNotCheckedOnV1() throws Exception {
    // CN39 (OWNER 2026-12-06): this pinned HC20's V2 band on the V1 loop (advertised + 33 ended the
    // responder). Upstream V1 (Inbound/V1.hs) checks no size, so the body is admitted; the band is
    // enforced by the V2 inbound only (TxSubmission2InboundV2Test).
    ManualSession s = startManualSession();
    byte[] tx1 = tx(31);
    TxSubmission2Message.TxIdAndSize wrongSize =
        new TxSubmission2Message.TxIdAndSize(
            txIdOf(tx1), TxSubmission2.advertisedTxSize(tx1.length) + 33);
    TxSubmission2Message.RequestTxs request =
        advertiseAndAwaitTxRequest(s.provider(), List.of(wrongSize));
    assertArrayEquals(txIdOf(tx1), request.txIds().get(0));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx1))));

    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertTrue(s.serverThread().isAlive(), "a size discrepancy is not a V1 violation");
    assertEquals(1, s.received().size());
    assertArrayEquals(tx1, s.received().get(0));
  }

  @Test
  @Timeout(20)
  void ownerHasTransactionFailureIsNotRecordedAsAPeerViolation() throws Exception {
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    TxConsumer failingOwner =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            throw new IllegalStateException("owner failed");
          }

          @Override
          public void receive(byte[] tx) {}
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread responder =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                        failingOwner,
                        "peer",
                        violations)
                    ::run);
    MuxChannel provider = clientMux.channel(MiniProtocolId.TX_SUBMISSION2);
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, provider.receive(TxSubmission2::decode));
    provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(99))))));

    responder.join(2_000);

    assertFalse(responder.isAlive());
    assertEquals(0, violations.total());
  }
}
