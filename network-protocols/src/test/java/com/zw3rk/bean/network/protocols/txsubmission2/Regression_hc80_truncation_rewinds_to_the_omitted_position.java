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
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC80: on a truncated {@code MsgReplyTxs}, the provider rewound its mempool cursor by the number
 * of omitted ids, which is right only when the omitted ids were the last ones announced and were
 * requested in that order. A consumer may request in any order; then a positional provider
 * re-served the wrong entries and the omitted transaction was never offered again. The cursor now
 * rewinds to the position of the earliest omitted announcement.
 */
final class Regression_hc80_truncation_rewinds_to_the_omitted_position {

  private static final int BODY_BYTES = 300 * 1024; // two exceed the 512 KiB reply cap

  private Mux providerMux;
  private Mux consumerMux;

  @AfterEach
  void tearDown() {
    if (providerMux != null) {
      providerMux.close();
    }
    if (consumerMux != null) {
      consumerMux.close();
    }
  }

  /** A positional provider that serves entries from the consumer's cursor. */
  private static final class PositionalProvider implements TxProvider {
    final List<Entry> entries;
    final List<Integer> fromIndexes = new ArrayList<>();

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
  }

  private static byte[] filled(int n, int fill) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  /**
   * (−) A at position 0 and B at position 1 are requested as [B, A]; B fills the reply and A is
   * omitted. The next round must re-offer A — the subtract-the-count rewind re-offered B.
   */
  @Test
  @Timeout(30)
  void anOmittedEarlierEntryIsReOfferedWhateverTheRequestOrder() throws Exception {
    byte[] idA = filled(32, 0x0A);
    byte[] idB = filled(32, 0x0B);
    PositionalProvider provider =
        new PositionalProvider(
            List.of(
                new TxProvider.Entry(idA, BODY_BYTES, filled(BODY_BYTES, 0x0A)),
                new TxProvider.Entry(idB, BODY_BYTES, filled(BODY_BYTES, 0x0B))));
    PipedInputStream providerIn = new PipedInputStream(1 << 16);
    PipedInputStream consumerIn = new PipedInputStream(1 << 16);
    providerMux = new Mux(new StreamBearer(providerIn, new PipedOutputStream(consumerIn)));
    consumerMux = new Mux(new StreamBearer(consumerIn, new PipedOutputStream(providerIn)));
    providerMux.start();
    consumerMux.start();
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(providerMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                ::run);
    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode));

    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 2)));
    assertEquals(
        2,
        ((TxSubmission2Message.ReplyTxIds) consumer.receive(TxSubmission2::decode)).txIds().size());
    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxs(List.of(idB, idA))));
    List<byte[]> served =
        ((TxSubmission2Message.ReplyTxs) consumer.receive(TxSubmission2::decode)).txs();
    assertEquals(1, served.size(), "the reply is capped: only B fits");

    consumer.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 2, 2)));
    List<TxSubmission2Message.TxIdAndSize> again =
        ((TxSubmission2Message.ReplyTxIds) consumer.receive(TxSubmission2::decode)).txIds();
    assertArrayEquals(idA, again.get(0).txId(), "the omitted A is re-offered first");
    assertEquals(0, provider.fromIndexes.get(1), "the cursor rewound to A's position");
    consumer.send(TxSubmission2.encode(new TxSubmission2Message.Done()));
  }
}
