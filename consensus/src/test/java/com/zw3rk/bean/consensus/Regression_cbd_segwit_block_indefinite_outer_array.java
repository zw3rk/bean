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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD cluster {@code block-indef-outer-array-crash}, second reader. {@link SegwitBlock#decode} took
 * the indefinite-length marker of the era block array as an element count of -1 and returned a
 * block with no body segments. The upstream record decoder (cardano-ledger {@code a8202cd7f3},
 * {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:690-699}) reads
 * exactly the record's items and then REQUIRES the break; the record arity is the era's (Alonzo to
 * Conway: header plus four segments, {@code BlockBody.hs} const 5 for Conway).
 *
 * <p>Inputs re-frame the repository-owned real Alonzo fixture; no dataset bytes.
 */
final class Regression_cbd_segwit_block_indefinite_outer_array {

  private static final byte INDEF_ARRAY = (byte) 0x9f;
  private static final byte BREAK = (byte) 0xff;

  private static byte[] fixture() throws Exception {
    try (InputStream in =
        SegwitBlockTest.class.getResourceAsStream("/block/preview-alonzo-block.cbor")) {
      return in.readAllBytes();
    }
  }

  /** {@code [arm, 0x9f header items… (break)]}. */
  private static byte[] indefinite(SegwitBlock b, List<byte[]> items, boolean withBreak) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x82);
    out.write(b.blockArm()); // arm 5 fits one byte
    out.write(INDEF_ARRAY);
    out.writeBytes(b.header());
    items.forEach(out::writeBytes);
    if (withBreak) {
      out.write(BREAK);
    }
    return out.toByteArray();
  }

  @Test
  void indefiniteOuterArrayReadsTheEraSegmentsThenTheBreak() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(fixture());
    SegwitBlock indef = SegwitBlock.decode(indefinite(definite, definite.segments(), true));
    assertEquals(4, indef.segments().size());
    assertArrayEquals(definite.computedBodyHash(), indef.computedBodyHash());
  }

  @Test
  void indefiniteOuterArrayWithoutTheBreakIsRefused() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(fixture());
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(definite, definite.segments(), false)));
  }

  @Test
  void indefiniteOuterArrayWithAnExcessItemIsRefused() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(fixture());
    List<byte[]> items = new java.util.ArrayList<>(definite.segments());
    items.add(new byte[] {0x00});
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(definite, items, true)));
  }

  @Test
  void indefiniteOuterArrayWithTooFewSegmentsIsRefused() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(fixture());
    List<byte[]> items = definite.segments().subList(0, 3);
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(definite, items, true)));
  }
}
