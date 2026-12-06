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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
final class TxSubmission2EraAndMarkServedTest {
  private static final byte[] ID = new byte[32];
  private static final byte[] TX = {(byte) 0x80};

  @Test
  void retainsAnnouncementErasAcrossTipChangesAndMatchesSameHashInBothEras() throws Exception {
    try (Peer p = new Peer(2)) {
      var first = p.announce(true);
      assertEquals(TxSubmission2.CONWAY_ERA, first.txIds().getFirst().era());
      p.era.set(TxSubmission2.DIJKSTRA_ERA);
      var second = p.announce(false);
      assertEquals(TxSubmission2.DIJKSTRA_ERA, second.txIds().getFirst().era());
      p.checkUnmarked.set(true);
      var reply =
          assertInstanceOf(
              TxSubmission2Message.ReplyTxs.class,
              p.ask(
                  new TxSubmission2Message.RequestTxs(
                      List.of(ID, ID),
                      List.of(TxSubmission2.DIJKSTRA_ERA, TxSubmission2.CONWAY_ERA))));
      p.checkUnmarked.set(false);
      assertEquals(List.of(TxSubmission2.DIJKSTRA_ERA, TxSubmission2.CONWAY_ERA), reply.eras());
      assertArrayEquals(TX, reply.txs().get(0));
      assertArrayEquals(TX, reply.txs().get(1));
      p.finish();
      assertEquals(2, p.marks.get());
      // CN13: the scripted consumer's Done in StIdle now ends the provider with a ProtocolException,
      // the reference codec's "unexpected key"; nothing else may have failed it.
      assertInstanceOf(ProtocolException.class, p.failure.get());
      assertTrue(p.failure.get().getMessage().contains("MsgDone in StIdle"), p.failure.get().getMessage());
    }
  }

  @Test
  void rejectsUnannouncedEraEvenWhenHashWasAnnounced() throws Exception {
    try (Peer p = new Peer(1)) {
      p.announce(true);
      p.consumer.send(
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxs(
                  List.of(ID), List.of(TxSubmission2.DIJKSTRA_ERA))));
      p.worker.join(5_000);
      assertFalse(p.worker.isAlive());
      assertInstanceOf(ProtocolException.class, p.failure.get());
      assertEquals(0, p.marks.get());
    }
  }

  @Test
  void failedBodyTransmissionDoesNotMarkProviderServed() throws Exception {
    try (Peer p = new Peer(1)) {
      p.announce(true);
      p.failWrites.set(true);
      p.consumer.send(
          TxSubmission2.encode(
              new TxSubmission2Message.RequestTxs(List.of(ID), List.of(TxSubmission2.CONWAY_ERA))));
      p.worker.join(5_000);
      assertFalse(p.worker.isAlive());
      assertTrue(p.failedWrite.get(), "exercise a send failure, not a receive failure");
      assertEquals(0, p.marks.get());
      assertNull(p.failure.get(), "bearer failure ends only this peer's loop");
    }
  }

  @Test
  void codecHonorsExplicitReplyErasAndFallsBackForMissingOrNegativeEras() {
    var encoded =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(
                List.of(TX, TX, TX), List.of(TxSubmission2.CONWAY_ERA, -1)),
            TxSubmission2.DIJKSTRA_ERA);
    var reply =
        assertInstanceOf(
            TxSubmission2Message.ReplyTxs.class,
            TxSubmission2.decode(
                new com.zw3rk.bean.cbor.CborReader(
                    java.lang.foreign.MemorySegment.ofArray(encoded))));
    assertEquals(
        List.of(TxSubmission2.CONWAY_ERA, TxSubmission2.DIJKSTRA_ERA, TxSubmission2.DIJKSTRA_ERA),
        reply.eras());
  }

  private static final class Peer implements AutoCloseable {
    final AtomicInteger era = new AtomicInteger(TxSubmission2.CONWAY_ERA);
    final AtomicInteger marks = new AtomicInteger();
    final AtomicBoolean failWrites = new AtomicBoolean();
    final AtomicBoolean failedWrite = new AtomicBoolean();
    final AtomicBoolean checkUnmarked = new AtomicBoolean();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Mux providerMux;
    final Mux consumerMux;
    final MuxChannel consumer;
    final Thread worker;

    Peer(int entries) throws IOException {
      PipedInputStream providerIn = new PipedInputStream(1 << 16);
      PipedInputStream consumerIn = new PipedInputStream(1 << 16);
      var output =
          new FilterOutputStream(new PipedOutputStream(consumerIn)) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
              if (checkUnmarked.get()) {
                assertEquals(0, marks.get(), "diffusion marks must follow the complete send");
              }
              if (failWrites.get()) {
                failedWrite.set(true);
                throw new IOException("injected body write failure");
              }
              out.write(bytes, offset, length);
            }
          };
      providerMux = new Mux(new StreamBearer(providerIn, output));
      consumerMux = new Mux(new StreamBearer(consumerIn, new PipedOutputStream(providerIn)));
      consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
      TxProvider provider =
          new TxProvider() {
            @Override
            public List<Entry> entriesFrom(int from, int max) {
              return from < entries && max > 0
                  ? List.of(new Entry(ID, TxSubmission2.advertisedTxSize(TX.length), TX))
                  : List.of();
            }

            @Override
            public void markServed(byte[] id) {
              marks.incrementAndGet();
            }
          };
      providerMux.start();
      consumerMux.start();
      worker =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      new TxSubmission2Client(
                              providerMux.channel(MiniProtocolId.TX_SUBMISSION2),
                              provider,
                              era::get)
                          .run();
                    } catch (Throwable e) {
                      failure.set(e);
                    }
                  });
      assertInstanceOf(
          TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode, 5_000_000_000L));
    }

    TxSubmission2Message.ReplyTxIds announce(boolean blocking) {
      return assertInstanceOf(
          TxSubmission2Message.ReplyTxIds.class,
          ask(new TxSubmission2Message.RequestTxIds(blocking, 0, 1)));
    }

    TxSubmission2Message ask(TxSubmission2Message message) {
      consumer.send(TxSubmission2.encode(message));
      return consumer.receive(TxSubmission2::decode, 5_000_000_000L);
    }

    void finish() throws InterruptedException {
      consumer.send(TxSubmission2.encode(new TxSubmission2Message.Done()));
      worker.join(5_000);
      assertFalse(worker.isAlive());
    }

    @Override
    public void close() throws InterruptedException {
      providerMux.close();
      consumerMux.close();
      worker.interrupt();
      worker.join(5_000);
    }
  }
}
