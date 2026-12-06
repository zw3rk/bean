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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET4-2: the provider tracks announced-and-unrequested multiplicity per txid. Without the fix a
 * peer could request an unannounced txid (silently served as an empty lookup) or re-request an
 * already-served unacknowledged txid indefinitely, forcing the node to re-serialize and re-transmit
 * full transaction bodies without triggering a {@link ProtocolException}.
 */
final class Regression_net4_2_txsubmission2_request_accounting {

  private static final byte[] TX_ID = new byte[32];
  private static final byte[] TX_BODY = new byte[256];

  static {
    for (int i = 0; i < 32; i++) {
      TX_ID[i] = (byte) i;
    }
    for (int i = 0; i < TX_BODY.length; i++) {
      TX_BODY[i] = (byte) (0xA0 + i);
    }
  }

  private static final byte[] UNANNOUNCED_ID = new byte[32];

  static {
    UNANNOUNCED_ID[0] = (byte) 0xFF;
  }

  private Mux providerMux;
  private Mux consumerMux;
  private PipedOutputStream providerOut;
  private PipedOutputStream consumerOut;

  @AfterEach
  void tearDown() {
    if (providerMux != null) {
      providerMux.close();
    }
    if (consumerMux != null) {
      consumerMux.close();
    }
    closeQuietly(providerOut);
    providerOut = null;
    closeQuietly(consumerOut);
    consumerOut = null;
  }

  private static void closeQuietly(PipedOutputStream out) {
    if (out != null) {
      try {
        out.close();
      } catch (IOException ignored) {
        // Already closed by the mux: the unblock already happened.
      }
    }
  }

  /** A one-transaction mempool announcing {@link #TX_ID} at index 0. */
  private static TxProvider singleTxMempool() {
    TxProvider.Entry entry = new TxProvider.Entry(TX_ID, TX_BODY.length, TX_BODY);
    return (fromIndex, max) -> fromIndex == 0 && max > 0 ? List.of(entry) : List.of();
  }

  /** A mempool holding the same txid at indexes 0 and 1 (a re-admitted tx). */
  private static TxProvider twiceAnnouncedMempool() {
    TxProvider.Entry entry = new TxProvider.Entry(TX_ID, TX_BODY.length, TX_BODY);
    return (fromIndex, max) -> {
      List<TxProvider.Entry> out = new ArrayList<>();
      for (int i = fromIndex; i < 2 && out.size() < max; i++) {
        out.add(entry);
      }
      return out;
    };
  }

  /**
   * Starts the provider loop and hands back the scripted consumer end plus the provider outcome.
   */
  private Peer startProvider() throws IOException {
    return startProviderWith(singleTxMempool());
  }

  /**
   * Starts the provider loop over {@code mempool} and hands back the scripted consumer end plus the
   * provider outcome.
   */
  private Peer startProviderWith(TxProvider mempool) throws IOException {
    PipedInputStream providerIn = new PipedInputStream(1 << 16);
    PipedInputStream consumerIn = new PipedInputStream(1 << 16);
    providerOut = new PipedOutputStream(consumerIn);
    consumerOut = new PipedOutputStream(providerIn);
    providerMux = new Mux(new StreamBearer(providerIn, providerOut));
    consumerMux = new Mux(new StreamBearer(consumerIn, consumerOut));
    providerMux.start();
    consumerMux.start();

    AtomicReference<Throwable> end = new AtomicReference<>();
    Thread providerThread =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(
                            providerMux.channel(MiniProtocolId.TX_SUBMISSION2), mempool)
                        .run();
                  } catch (Throwable t) {
                    end.set(t);
                  }
                });

    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode));
    return new Peer(consumer, providerThread, end);
  }

  private record Peer(MuxChannel consumer, Thread providerThread, AtomicReference<Throwable> end) {
    /** Announce the single mempool tx and return its id. */
    byte[] announceOne() {
      return announce(1).get(0);
    }

    /** Announce {@code n} mempool txs and return their ids in order. */
    List<byte[]> announce(int n) {
      consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, n)));
      TxSubmission2Message reply = consumer.receive(TxSubmission2::decode);
      TxSubmission2Message.ReplyTxIds announced =
          assertInstanceOf(TxSubmission2Message.ReplyTxIds.class, reply);
      assertEquals(n, announced.txIds().size());
      return announced.txIds().stream().map(TxSubmission2Message.TxIdAndSize::txId).toList();
    }

    Throwable awaitProviderEnd() throws InterruptedException {
      providerThread.join(5_000);
      return end.get();
    }
  }

  @Test
  @Timeout(20)
  void unannouncedTxIdIsAProtocolViolation() throws Exception {
    Peer peer = startProvider();
    peer.announceOne();

    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(UNANNOUNCED_ID))));
    Throwable end = peer.awaitProviderEnd();
    assertNotNull(end, "requesting an unannounced txid must fail the provider loop");
    assertInstanceOf(ProtocolException.class, end, "an unannounced RequestTxs is a violation");
    assertTrue(providerMux.isClosed(), "a protocol violation must close the mux");
  }

  @Test
  @Timeout(20)
  void repeatRequestWithoutAckIsAProtocolViolation() throws Exception {
    Peer peer = startProvider();
    byte[] announced = peer.announceOne();

    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(announced))));
    TxSubmission2Message.ReplyTxs first =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxs.class, peer.consumer.receive(TxSubmission2::decode));
    assertEquals(1, first.txs().size(), "the first request for an announced txid is served");

    // The txid is still unacknowledged and was already served: a second request must fail.
    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(announced))));
    Throwable end = peer.awaitProviderEnd();
    assertNotNull(end, "re-requesting an already-served unacknowledged txid must fail");
    assertInstanceOf(ProtocolException.class, end, "a duplicate RequestTxs is a violation");
    assertTrue(providerMux.isClosed(), "a protocol violation must close the mux");
  }

  @Test
  @Timeout(20)
  void duplicateIdsBeyondAnnouncedCountAreAProtocolViolation() throws Exception {
    Peer peer = startProvider();
    byte[] announced = peer.announceOne();

    // Announced once but requested twice in one message: the duplicate exceeds the count.
    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(announced, announced))));
    Throwable end = peer.awaitProviderEnd();
    assertNotNull(end, "requesting one announcement twice must fail the provider loop");
    assertInstanceOf(ProtocolException.class, end, "an over-count duplicate is a violation");
  }

  @Test
  @Timeout(20)
  void duplicateRequestForTwiceAnnouncedTxIdIsAProtocolViolation() throws Exception {
    // #5458 (ouroboros-network 7732e7ec5, Outbound.hs recvMsgRequestTxs): a txid twice in one
    // RequestTxs is a protocol violation even when two announcement slots exist for it (the old
    // multiplicity rule served both). Answering it would put a duplicate body in our own
    // MsgReplyTxs, for which a #5458 peer bans us (ProtocolErrorTxNotRequested).
    Peer peer = startProviderWith(twiceAnnouncedMempool());
    List<byte[]> announced = peer.announce(2);
    assertArrayEquals(TX_ID, announced.get(0));
    assertArrayEquals(TX_ID, announced.get(1), "both slots announce the same txid");

    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(TX_ID, TX_ID))));
    Throwable end = peer.awaitProviderEnd();
    assertNotNull(end, "requesting one txid twice in one message must fail the provider loop");
    assertInstanceOf(ProtocolException.class, end, "an in-message duplicate is a violation");
    assertTrue(providerMux.isClosed(), "a protocol violation must close the mux");
  }

  @Test
  @Timeout(20)
  void announcedRequestIsServedOnceAndConsumerDoneIsAViolation() throws Exception {
    Peer peer = startProvider();
    byte[] announced = peer.announceOne();

    peer.consumer.send(
        TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(announced))));
    TxSubmission2Message reply = peer.consumer.receive(TxSubmission2::decode);
    TxSubmission2Message.ReplyTxs served =
        assertInstanceOf(TxSubmission2Message.ReplyTxs.class, reply);
    assertEquals(1, served.txs().size());
    assertArrayEquals(TX_BODY, served.txs().get(0));

    // CN13: the consumer has no Done in StIdle (reference codec: "unexpected key"), so the request
    // above was served once and the Done then ends the loop with the protocol violation.
    peer.consumer.send(TxSubmission2.encode(new TxSubmission2Message.Done()));
    Throwable end = peer.awaitProviderEnd();
    ProtocolException violation = assertInstanceOf(ProtocolException.class, end);
    assertTrue(violation.getMessage().contains("MsgDone in StIdle"), violation.getMessage());
  }
}
