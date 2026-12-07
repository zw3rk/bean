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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CBOR39-2: {@code readTxInSet} accepts the 258-tagged set and the untagged {@code NonEmpty} list
 * (while the writer keeps emitting tag 258).
 */
final class Cbor39_2UntaggedTxInSetTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] contextError(boolean tagged) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(15);
    if (tagged) {
      w.writeTag(258);
    }
    w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(filled(32, 0xAB)).writeUInt(3);
    return w.toByteArray();
  }

  @Test
  void readsTaggedTxInSet() {
    Optional<ScriptContextBuilder.ContextError> err =
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(contextError(true))));
    assertTrue(err.isPresent());
    assertEquals(
        List.of(new Transaction.Input(filled(32, 0xAB), 3)), err.get().nonDisjointRefInputs());
  }

  @Test
  void readsUntaggedTxInSet() {
    // Upstream's untagged NonEmpty list form (Conway/TxInfo.hs:197, 268-287).
    Optional<ScriptContextBuilder.ContextError> err =
        HardForkApplyTxErrCodec.readConwayContextError(
            new CborReader(MemorySegment.ofArray(contextError(false))));
    assertTrue(err.isPresent());
    assertEquals(
        List.of(new Transaction.Input(filled(32, 0xAB), 3)), err.get().nonDisjointRefInputs());
  }

  @Test
  void rejectsOtherContextErrorTagsAndEmptySets() {
    byte[] otherTag =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(14)
            .writeTag(258)
            .writeArrayHeader(0)
            .toByteArray();
    assertTrue(
        HardForkApplyTxErrCodec.readConwayContextError(
                new CborReader(MemorySegment.ofArray(otherTag)))
            .isEmpty());
    byte[] emptySet =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(15)
            .writeTag(258)
            .writeArrayHeader(0)
            .toByteArray();
    assertTrue(
        HardForkApplyTxErrCodec.readConwayContextError(
                new CborReader(MemorySegment.ofArray(emptySet)))
            .isEmpty());
  }

  // AD79 / CN162 (tag part): a non-258 tag before the TxIn list is malformed, not skipped.
  @Test
  void ad79_wrongSetTagRejected() {
    byte[] tag259 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(15)
            .writeTag(259)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(3)
            .toByteArray();
    assertThrows(
        CborException.class,
        () ->
            HardForkApplyTxErrCodec.readConwayContextError(
                new CborReader(MemorySegment.ofArray(tag259))));
  }
}
