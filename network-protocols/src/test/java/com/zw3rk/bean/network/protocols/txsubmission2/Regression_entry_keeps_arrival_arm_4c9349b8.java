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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A {@link TxProvider.Entry} that arrived under a known era arm is announced and served under that
 * arm, not the session era — a relay forwarding the Dijkstra tx 4c9349b8 must not re-tag it
 * Conway (2026-12-18). The three-argument constructor keeps {@code arm = -1} (session era).
 */
@Timeout(15)
final class Regression_entry_keeps_arrival_arm_4c9349b8 {

  private static final byte[] ID = new byte[32];
  private static final byte[] TX = {(byte) 0x80};

  @Test
  void threeArgEntryDefaultsArmUnknown() {
    assertEquals(-1, new TxProvider.Entry(ID, TX.length, TX).arm());
    assertEquals(
        TxSubmission2.DIJKSTRA_ERA,
        new TxProvider.Entry(ID, TX.length, TX, TxSubmission2.DIJKSTRA_ERA).arm());
  }

  @Test
  void dijkstraArmEntryAnnouncesAndServesAsDijkstraUnderConwaySession() throws Exception {
    var providerIn = new PipedInputStream(1 << 16);
    var consumerIn = new PipedInputStream(1 << 16);
    Mux providerMux = new Mux(new StreamBearer(providerIn, new PipedOutputStream(consumerIn)));
    Mux consumerMux = new Mux(new StreamBearer(consumerIn, new PipedOutputStream(providerIn)));
    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    AtomicInteger served = new AtomicInteger();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    TxProvider provider =
        new TxProvider() {
          @Override
          public List<Entry> entriesFrom(int from, int max) {
            return from == 0 && max > 0
                ? List.of(
                    new Entry(
                        ID,
                        TxSubmission2.advertisedTxSize(TX.length),
                        TX,
                        TxSubmission2.DIJKSTRA_ERA))
                : List.of();
          }

          @Override
          public void markServed(byte[] id) {
            served.incrementAndGet();
          }
        };
    providerMux.start();
    consumerMux.start();
    Thread worker =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(
                            providerMux.channel(MiniProtocolId.TX_SUBMISSION2),
                            provider,
                            () -> TxSubmission2.CONWAY_ERA)
                        .run();
                  } catch (Throwable e) {
                    failure.set(e);
                  }
                });
    try {
      assertInstanceOf(
          TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode, 5_000_000_000L));
      consumer.send(
          TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 1)));
      var announced =
          assertInstanceOf(
              TxSubmission2Message.ReplyTxIds.class,
              consumer.receive(TxSubmission2::decode, 5_000_000_000L));
      assertEquals(
          TxSubmission2.DIJKSTRA_ERA,
          announced.txIds().getFirst().era(),
          "announced under the arrival arm, not the Conway session era");
      consumer.send(
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxs(
                  List.of(ID), List.of(TxSubmission2.DIJKSTRA_ERA))));
      var reply =
          assertInstanceOf(
              TxSubmission2Message.ReplyTxs.class,
              consumer.receive(TxSubmission2::decode, 5_000_000_000L));
      assertEquals(List.of(TxSubmission2.DIJKSTRA_ERA), reply.eras());
      assertArrayEquals(TX, reply.txs().getFirst());
      assertEquals(1, served.get());
    } finally {
      consumerMux.close();
      providerMux.close();
      worker.join(5_000);
    }
  }
}
