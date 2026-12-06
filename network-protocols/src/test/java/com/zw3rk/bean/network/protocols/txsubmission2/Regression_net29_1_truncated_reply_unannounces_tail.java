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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET29-1: when a {@code MsgRequestTxs} batch cumulatively exceeds {@code MAX_REPLY_BYTES}, the
 * provider must withdraw ({@link TxProvider#unannounce}) every omitted trailing id and rewind its
 * cursor, so the tail is re-announced and re-served on the next round instead of being silently
 * dropped (the consumer acks the whole batch, and an announced-but-never-resent id would never come
 * back).
 */
final class Regression_net29_1_truncated_reply_unannounces_tail {

  /** Two bodies whose cumulative size (600 KiB) exceeds the 512 KiB reply cap. */
  private static final int BODY_BYTES = 300 * 1024;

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

  /** A positional provider: serves entries from the consumer's cursor, recording every round. */
  private static final class PositionalProvider implements TxProvider {
    final List<Entry> entries;
    final List<Integer> fromIndexes = new ArrayList<>();
    final List<byte[]> unannounced = new ArrayList<>();

    PositionalProvider(List<Entry> entries) {
      this.entries = entries;
    }

    @Override
    public List<Entry> entriesFrom(int fromIndex, int max) {
      fromIndexes.add(fromIndex);
      List<Entry> out = new ArrayList<>();
      for (int i = Math.max(0, fromIndex); i < entries.size() && out.size() < max; i++) {
        out.add(entries.get(i));
      }
      return out;
    }

    @Override
    public void unannounce(byte[] txId) {
      unannounced.add(txId.clone());
    }
  }

  private static byte[] body(int fill) {
    byte[] body = new byte[BODY_BYTES];
    Arrays.fill(body, (byte) fill);
    return body;
  }

  private static byte[] txId(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  @Test
  @Timeout(30)
  void truncatedTailIsUnannouncedAndReServed() throws Exception {
    byte[] id1 = txId(0x11);
    byte[] id2 = txId(0x22);
    byte[] body1 = body(0x11);
    byte[] body2 = body(0x22);
    PositionalProvider provider =
        new PositionalProvider(
            List.of(
                new TxProvider.Entry(id1, body1.length, body1),
                new TxProvider.Entry(id2, body2.length, body2)));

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
                            providerMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                        .run();
                  } catch (Throwable t) {
                    end.set(t);
                  }
                });

    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode));

    // Round 1: request both ids (blocking: nothing is outstanding yet, as on a fresh
    // connection).
    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 2)));
    TxSubmission2Message announced = consumer.receive(TxSubmission2::decode);
    assertInstanceOf(TxSubmission2Message.ReplyTxIds.class, announced);
    assertEquals(2, ((TxSubmission2Message.ReplyTxIds) announced).txIds().size());

    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(id1, id2))));
    TxSubmission2Message reply = consumer.receive(TxSubmission2::decode);
    assertInstanceOf(TxSubmission2Message.ReplyTxs.class, reply);
    List<byte[]> served = ((TxSubmission2Message.ReplyTxs) reply).txs();
    assertEquals(1, served.size(), "the reply is capped: only the first body fits");
    assertArrayEquals(body1, served.get(0));

    assertEquals(1, provider.unannounced.size(), "exactly the omitted tail is withdrawn");
    assertArrayEquals(id2, provider.unannounced.get(0));

    // Round 2: ack the batch (as the consumer does) and pull again — the tail comes back.
    // Blocking again: the ack empties the outstanding window.
    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 2, 1)));
    TxSubmission2Message reannounced = consumer.receive(TxSubmission2::decode);
    assertInstanceOf(TxSubmission2Message.ReplyTxIds.class, reannounced);
    List<TxSubmission2Message.TxIdAndSize> ids =
        ((TxSubmission2Message.ReplyTxIds) reannounced).txIds();
    assertEquals(1, ids.size(), "the withdrawn id is re-announced");
    assertArrayEquals(id2, ids.get(0).txId());

    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(id2))));
    TxSubmission2Message reserved = consumer.receive(TxSubmission2::decode);
    assertInstanceOf(TxSubmission2Message.ReplyTxs.class, reserved);
    List<byte[]> reservedish = ((TxSubmission2Message.ReplyTxs) reserved).txs();
    assertEquals(1, reservedish.size());
    assertArrayEquals(body2, reservedish.get(0), "the omitted tail is re-served on the next round");

    assertTrue(
        provider.fromIndexes.size() >= 2 && provider.fromIndexes.get(1) == 1,
        "the cursor rewinds so a positional provider re-serves the tail, got: "
            + provider.fromIndexes);

    consumer.send(TxSubmission2.encode(new TxSubmission2Message.Done()));
    providerThread.join(5_000);
    // CN13: a consumer Done in StIdle is a protocol violation (reference codec: "unexpected key"),
    // so the scripted end of the conversation fails the loop with exactly that exception.
    if (!(end.get() instanceof ProtocolException violation)
        || !violation.getMessage().contains("MsgDone in StIdle")) {
      throw new AssertionError("provider loop must end on the StIdle Done violation", end.get());
    }
  }
}
