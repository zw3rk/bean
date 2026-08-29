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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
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
 * <b>The tx consumer never used the protocol's pipeline window: every batch of &le;10 transactions
 * paid two full round-trips, serially.</b>
 *
 * <p>{@code TxSubmission2Server.pull} was strictly process-then-acknowledge: RequestTxIds &rarr;
 * await ReplyTxIds &rarr; RequestTxs &rarr; await ReplyTxs &rarr; admit &rarr; only then the next
 * RequestTxIds. Measured on the live magic-164 flood (2026-08-29, 15 concurrently fed sessions):
 * ~107 ms per round of which &le;10 ms is bean-side work (admission itself streams at ~0.4 ms/tx),
 * so ~95% of each round is wire wait and the per-session ceiling is {@code MAX_UNACKED / (2*RTT)}
 * &asymp; 93 tx/s at the observed RTT — and a single-peer topology is capped there.
 *
 * <p>The fix (opt-in, {@code -Dcardano.bean.txsub2.ingest.pipeline}): send {@code RequestTxs} for
 * the last announce and the acknowledging {@code RequestTxIds} for the next window in ONE flight,
 * then collect both replies in order. The provider sees <em>exactly the message sequence the serial
 * loop produces</em> (fetch-before-ack, ack emptying the window so the request stays blocking) —
 * only the send time changes — so no provider can distinguish the two consumers; upstream's own
 * mini-protocol limits state the consumer "can pipeline both MsgRequestTxIds and MsgRequestTx"
 * (ouroboros-network {@code txSubmissionProtocolLimits}). One round then costs one RTT, not two.
 *
 * <p>(&minus;) with the flag on, the next-window request must be on the wire BEFORE the bodies are
 * answered. (+) the default stays byte-identical serial; and the D1 subsequence rule, the
 * anti-spoof binding, and MsgDone handling all survive in pipelined mode.
 */
final class Regression_txsub2_ingest_pipeline_window_unused {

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

  /** A consumer that holds nothing (requests every announced id) and records deliveries. */
  private Session start(boolean pipeline, CountDownLatch pulled, List<byte[]> received)
      throws IOException {
    return start(pipeline, pulled, received, txId -> false);
  }

  private interface Held {
    boolean hasTx(byte[] txId);
  }

  private Session start(boolean pipeline, CountDownLatch pulled, List<byte[]> received, Held held)
      throws IOException {
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return held.hasTx(txId);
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
    TxSubmission2Server server =
        new TxSubmission2Server(
            serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            consumer,
            "test-peer",
            ProtocolViolationLog.shared(),
            new TxIngestActivity(System::nanoTime),
            TxSubmission2Server.IdlePolicy.defaults(),
            () -> {},
            pipeline);
    Thread t = Thread.ofVirtual().start(server::run);
    return new Session(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), t, received);
  }

  /** Init the session and answer the opening blocking RequestTxIds with {@code advertised}. */
  private static void openWith(
      MuxChannel provider, List<TxSubmission2Message.TxIdAndSize> advertised) {
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    TxSubmission2Message first = provider.receive(TxSubmission2::decode);
    TxSubmission2Message.RequestTxIds opening =
        assertInstanceOf(TxSubmission2Message.RequestTxIds.class, first);
    assertEquals(0, opening.ackNo(), "nothing is outstanding before the first announce");
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(advertised)));
  }

  @Test
  @Timeout(30)
  @DisplayName(
      "(-) pipelined: the acknowledging next-window request is on the wire BEFORE the bodies are"
          + " answered")
  void pipelinedConsumerRequestsNextWindowBeforeBodiesArrive()
      throws IOException, InterruptedException {
    byte[] a = tx(1);
    byte[] b = tx(2);
    byte[] c = tx(3);
    byte[] d = tx(4);
    CountDownLatch pulled = new CountDownLatch(4);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(true, pulled, received);

    openWith(s.provider(), List.of(idAndSize(a), idAndSize(b), idAndSize(c)));

    TxSubmission2Message.RequestTxs fetch =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(3, fetch.txIds().size(), "all three announced ids are unknown, all requested");

    // THE REGRESSION: the consumer must NOT wait for ReplyTxs before asking for the next window.
    // We have deliberately not answered the body request; the acknowledging RequestTxIds must
    // already be on the wire. The serial loop parks here and this receive times out.
    TxSubmission2Message pipelined;
    try {
      pipelined = s.provider().receive(TxSubmission2::decode, TimeUnit.SECONDS.toNanos(5));
    } catch (MuxException notPipelined) {
      fail(
          "the consumer did not pipeline: no RequestTxIds arrived while the body request was"
              + " unanswered — every batch pays two round-trips");
      return;
    }
    TxSubmission2Message.RequestTxIds next =
        assertInstanceOf(TxSubmission2Message.RequestTxIds.class, pipelined);
    assertTrue(next.blocking(), "the ack empties the window, so the request stays blocking");
    assertEquals(3, next.ackNo(), "the whole previous announce is acknowledged");
    assertEquals(TxSubmission2Server.MAX_UNACKED, next.reqNo(), "a full fresh window is requested");

    // Bodies answered late still arrive; the pipelined window answer keeps the loop turning.
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, b, c))));
    s.provider()
        .send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(d)))));

    TxSubmission2Message.RequestTxs fetchNext =
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(1, fetchNext.txIds().size());
    TxSubmission2Message.RequestTxIds ackNext =
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(1, ackNext.ackNo(), "the second announce (one txid) is acknowledged in turn");

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(d))));
    assertTrue(pulled.await(15, TimeUnit.SECONDS), "all four bodies must reach the consumer");
    assertEquals(4, received.size());
    assertTrue(s.thread().isAlive(), "the session keeps running");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) default: the serial consumer still acks only after the bodies are processed")
  void defaultStaysSerial() throws IOException, InterruptedException {
    byte[] a = tx(11);
    byte[] b = tx(12);
    CountDownLatch pulled = new CountDownLatch(2);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(false, pulled, received);

    openWith(s.provider(), List.of(idAndSize(a), idAndSize(b)));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));

    // Today's behaviour, pinned: with the body request unanswered, NOTHING else may arrive.
    assertThrows(
        MuxException.class,
        () -> s.provider().receive(TxSubmission2::decode, TimeUnit.MILLISECONDS.toNanos(300)),
        "the serial consumer must not send the next RequestTxIds before the bodies are processed");

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, b))));
    TxSubmission2Message.RequestTxIds next =
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
    assertEquals(2, next.ackNo(), "the processed batch is acknowledged on the next request");
    assertTrue(pulled.await(15, TimeUnit.SECONDS));
    assertEquals(2, received.size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) pipelined: a spec-legal short ReplyTxs (D1) is still tolerated")
  void pipelinedShortReplyTolerated() throws IOException, InterruptedException {
    byte[] a = tx(21);
    byte[] b = tx(22);
    byte[] c = tx(23);
    CountDownLatch pulled = new CountDownLatch(2);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(true, pulled, received);

    openWith(s.provider(), List.of(idAndSize(a), idAndSize(b), idAndSize(c)));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        s.provider().receive(TxSubmission2::decode, TimeUnit.SECONDS.toNanos(5)));

    // The MIDDLE body is omitted — legal (committed/evicted between announce and fetch).
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a, c))));
    assertTrue(pulled.await(15, TimeUnit.SECONDS), "the delivered subsequence still arrives");
    assertEquals(2, received.size());
    assertTrue(s.thread().isAlive(), "a legal omission must not end a pipelined session");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) pipelined: an unrequested body still ends the session — spoofing stays blocked")
  void pipelinedSpoofStillRefused() throws IOException, InterruptedException {
    byte[] a = tx(31);
    byte[] never = tx(99);
    CountDownLatch pulled = new CountDownLatch(1);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(true, pulled, received);

    openWith(s.provider(), List.of(idAndSize(a)));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        s.provider().receive(TxSubmission2::decode, TimeUnit.SECONDS.toNanos(5)));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(never))));
    s.thread().join(15_000);
    assertFalse(s.thread().isAlive(), "an unrequested body is a peer fault in pipelined mode too");
    assertTrue(received.isEmpty(), "an unrequested body must never reach the consumer");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) pipelined: ids already held are not fetched — the ack still goes out alone")
  void pipelinedAllKnownAcksWithoutFetching() throws IOException, InterruptedException {
    byte[] a = tx(41);
    CountDownLatch pulled = new CountDownLatch(1);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(true, pulled, received, txId -> true); // consumer already holds everything

    openWith(s.provider(), List.of(idAndSize(a)));
    // No RequestTxs may arrive — the only next message is the acknowledging window request.
    TxSubmission2Message next = s.provider().receive(TxSubmission2::decode);
    TxSubmission2Message.RequestTxIds ack =
        assertInstanceOf(TxSubmission2Message.RequestTxIds.class, next);
    assertEquals(1, ack.ackNo(), "a known id is acknowledged without being fetched");
    assertTrue(received.isEmpty());

    // And MsgDone still ends the responder cleanly.
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.Done()));
    s.thread().join(15_000);
    assertFalse(s.thread().isAlive(), "MsgDone ends a pipelined session cleanly");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) pipelined: MsgDone answering the pipelined window request ends cleanly")
  void pipelinedDoneAfterBodiesEndsCleanly() throws IOException, InterruptedException {
    byte[] a = tx(51);
    CountDownLatch pulled = new CountDownLatch(1);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    Session s = start(true, pulled, received);

    openWith(s.provider(), List.of(idAndSize(a)));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        s.provider().receive(TxSubmission2::decode, TimeUnit.SECONDS.toNanos(5)));

    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(a))));
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.Done()));

    assertTrue(pulled.await(15, TimeUnit.SECONDS), "the body delivered before Done still arrives");
    s.thread().join(15_000);
    assertFalse(s.thread().isAlive(), "Done ends the pipelined session cleanly");
    assertEquals(1, received.size());
  }
}
