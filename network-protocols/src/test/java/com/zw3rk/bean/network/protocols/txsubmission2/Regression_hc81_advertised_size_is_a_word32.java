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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC81: the advertised tx size in {@code MsgReplyTxIds} was read as an unbounded uint64, so two
 * ~2^62 sizes wrapped the V2 in-flight byte sum (plain {@code long} math) and disabled the per-peer
 * byte budget. Upstream decodes it with {@code decodeWord32} ({@code SizeInBytes = Word32}, {@code
 * TxSubmission2/Codec.hs:413} at ouroboros-network 1.2.0.0), so anything wider is a decode error.
 */
final class Regression_hc81_advertised_size_is_a_word32 {

  private static final byte[] ID = new byte[32];

  private static TxSubmission2Message decode(long size) {
    byte[] wire =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(ID, size))),
            TxSubmission2.CONWAY_ERA);
    return TxSubmission2.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  /** (−) Sizes beyond Word32 — 2^62 and 2^32 — are refused at decode. */
  @Test
  void aSizeWiderThanWord32IsRefused() {
    assertThrows(ProtocolException.class, () -> decode(1L << 62));
    assertThrows(ProtocolException.class, () -> decode(1L << 32));
  }

  /** (+) The full Word32 range still decodes. */
  @Test
  void word32SizesDecode() {
    for (long size : new long[] {0L, 1_000L, 0xFFFF_FFFFL}) {
      TxSubmission2Message.ReplyTxIds ids =
          assertInstanceOf(TxSubmission2Message.ReplyTxIds.class, decode(size));
      assertEquals(size, ids.txIds().getFirst().size());
    }
  }
}
