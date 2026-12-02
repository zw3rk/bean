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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * bean's provider ({@link TxSubmission2Client}) driven the way a {@code TxSubmissionLogicV2}
 * cardano-node's inbound drives it (ouroboros-network {@code 2f1c154f} {@code Inbound/V2.hs},
 * {@code V2/State.hs:560-624}): 10 txids per request, bodies requested as a {@code Map} (txid
 * order, any subset, some never), pipelined non-blocking txid requests that keep one txid
 * unacknowledged, acknowledgement without a body request. The checks the provider must pass are
 * upstream's outbound ones ({@code TxSubmission/Outbound.hs:106-220}).
 */
final class TxSubmission2ClientServesV2PeerTest {

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] id(int n) {
    byte[] b = new byte[32];
    // deliberately not in announcement order when sorted
    b[0] = (byte) (n * 37);
    b[31] = (byte) n;
    return b;
  }

  private record Peer(MuxChannel consumer, Thread provider, AtomicReference<Throwable> end) {}

  private Peer start(List<TxProvider.Entry> mempool) throws Exception {
    PipedInputStream providerIn = new PipedInputStream(1 << 16);
    PipedInputStream consumerIn = new PipedInputStream(1 << 16);
    Mux providerMux = new Mux(new StreamBearer(providerIn, new PipedOutputStream(consumerIn)));
    Mux consumerMux = new Mux(new StreamBearer(consumerIn, new PipedOutputStream(providerIn)));
    muxes.add(providerMux);
    muxes.add(consumerMux);
    providerMux.start();
    consumerMux.start();
    TxProvider provider =
        (from, max) ->
            mempool.subList(Math.min(from, mempool.size()), Math.min(from + max, mempool.size()));
    AtomicReference<Throwable> end = new AtomicReference<>();
    Thread t =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(
                            providerMux.channel(MiniProtocolId.TX_SUBMISSION2),
                            provider,
                            () -> TxSubmission2.DIJKSTRA_ERA)
                        .run();
                  } catch (Throwable e) {
                    end.set(e);
                  }
                });
    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode));
    return new Peer(consumer, t, end);
  }

  private static TxSubmission2Message ask(MuxChannel consumer, TxSubmission2Message request) {
    consumer.send(TxSubmission2.encode(request, TxSubmission2.DIJKSTRA_ERA));
    return consumer.receive(TxSubmission2::decode, 10_000_000_000L);
  }

  private static List<TxProvider.Entry> mempool(int n) {
    List<TxProvider.Entry> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] tx = tx(i);
      out.add(new TxProvider.Entry(id(i), TxSubmission2.advertisedTxSize(tx.length), tx));
    }
    return out;
  }

  @Test
  @Timeout(30)
  void aV2PeersConversationIsServedAsUpstreamsOutboundWould() throws Exception {
    List<TxProvider.Entry> pool = mempool(12);
    Peer p = start(pool);

    // a blocking request for maxNumTxIdsToRequest = 10 with nothing unacknowledged
    var first =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxIds.class,
            ask(p.consumer(), new TxSubmission2Message.RequestTxIds(true, 0, 10)));
    assertEquals(10, first.txIds().size());
    for (int i = 0; i < 10; i++) {
      assertArrayEquals(id(i), first.txIds().get(i).txId());
      assertEquals(pool.get(i).size(), first.txIds().get(i).size(), "advertised as given");
    }

    // a body request as a Map: txid order, a subset (two other peers have the rest)
    List<byte[]> wanted = new ArrayList<>(List.of(id(7), id(2), id(5)));
    wanted.sort(Comparator.comparing(b -> b, Arrays::compareUnsigned));
    var bodies =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxs.class,
            ask(p.consumer(), new TxSubmission2Message.RequestTxs(wanted)));
    assertEquals(3, bodies.txs().size());
    for (int i = 0; i < wanted.size(); i++) {
      int n = wanted.get(i)[31];
      assertArrayEquals(tx(n), bodies.txs().get(i), "served in the order requested");
    }

    // a pipelined non-blocking request that acks 9 and keeps one unacknowledged
    // (keepOneUnackedForPipelinedRequest, State.hs:598-608), requesting the window's room
    var more =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxIds.class,
            ask(p.consumer(), new TxSubmission2Message.RequestTxIds(false, 9, 9)));
    assertEquals(2, more.txIds().size(), "the two left in the mempool");

    // an ack-only non-blocking request (ack > 0, req = 0) is legal while txids stay unacked
    var none =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxIds.class,
            ask(p.consumer(), new TxSubmission2Message.RequestTxIds(false, 1, 0)));
    assertEquals(0, none.txIds().size());

    // a still-unacknowledged, never-requested txid is servable
    var late =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxs.class,
            ask(p.consumer(), new TxSubmission2Message.RequestTxs(List.of(id(11)))));
    assertArrayEquals(tx(11), late.txs().get(0));
    assertTrue(p.provider().isAlive(), "no violation so far");
    assertEquals(null, p.end().get());
  }

  @Test
  @Timeout(30)
  void aBodyRequestForAnAcknowledgedTxIdIsRefusedAsUpstreamRefusesAnUnavailableTx()
      throws Exception {
    Peer p = start(mempool(3));
    ask(p.consumer(), new TxSubmission2Message.RequestTxIds(true, 0, 3));
    ask(p.consumer(), new TxSubmission2Message.RequestTxIds(false, 2, 0));
    p.consumer()
        .send(
            TxSubmission2.encode(
                new TxSubmission2Message.RequestTxs(List.of(id(0))), TxSubmission2.DIJKSTRA_ERA));
    p.provider().join(10_000);
    assertFalse(p.provider().isAlive());
    assertInstanceOf(
        ProtocolException.class,
        p.end().get(),
        "ProtocolErrorRequestedUnavailableTx (Outbound.hs:197-198)");
  }

  @Test
  @Timeout(30)
  void aBlockingRequestWithTxIdsUnacknowledgedIsRefusedAsUpstreamDoes() throws Exception {
    Peer p = start(mempool(3));
    ask(p.consumer(), new TxSubmission2Message.RequestTxIds(true, 0, 2));
    p.consumer().send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 1, 1)));
    p.provider().join(10_000);
    assertInstanceOf(
        ProtocolException.class,
        p.end().get(),
        "ProtocolErrorRequestBlocking (Outbound.hs:142-143)");
  }
}
