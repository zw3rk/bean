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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET-8: the three inner CBOR arrays of TxSubmission2 enforce exact arity 2. Without the fix {@code
 * readArrayHeader()} was discarded, so an inner item of arity 1 or 3 misparsed the rest of the
 * bounded frame instead of failing at its header.
 */
final class Regression_net8_txsubmission2_inner_arity {

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static byte[] txId() {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0xAB);
    return id;
  }

  @Test
  void replyTxIdsEntryRejectsArityOtherThanTwo() {
    // [1, 9f [0] ff]: ReplyTxIds whose single entry is the 1-array [0].
    byte[] arity1 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .beginIndefiniteArray()
            .writeArrayHeader(1)
            .writeUInt(0)
            .writeBreak()
            .toByteArray();
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(arity1)));
    // [1, 9f [6, h'ab..', 1, 2] ff]: a 4-array entry.
    byte[] arity3 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .beginIndefiniteArray()
            .writeArrayHeader(4)
            .writeUInt(6)
            .writeBytes(txId())
            .writeUInt(1)
            .writeUInt(2)
            .writeBreak()
            .toByteArray();
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(arity3)));
  }

  @Test
  void replyTxsEntryRejectsArityOtherThanTwo() {
    // [3, 9f [6] ff]: ReplyTxs whose single entry is the 1-array [6] (a valid Conway era, so
    // only the missing arity check lets decoding proceed into the absent payload).
    byte[] arity1 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(3)
            .beginIndefiniteArray()
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeBreak()
            .toByteArray();
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(arity1)));
  }

  @Test
  void eraTaggedTxIdRejectsArityOtherThanTwo() {
    // [2, 9f [6] ff]: RequestTxs whose txid arm is the 1-array [6].
    byte[] arity1 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .beginIndefiniteArray()
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeBreak()
            .toByteArray();
    assertThrows(ProtocolException.class, () -> TxSubmission2.decode(reader(arity1)));
  }

  @Test
  void wellFormedInnerArraysStillDecode() {
    byte[] id = txId();
    TxSubmission2Message decoded =
        TxSubmission2.decode(
            reader(
                TxSubmission2.encode(
                    new TxSubmission2Message.ReplyTxIds(
                        List.of(new TxSubmission2Message.TxIdAndSize(id, 99))))));
    TxSubmission2Message.ReplyTxIds reply = (TxSubmission2Message.ReplyTxIds) decoded;
    assertEquals(1, reply.txIds().size());
  }
}
