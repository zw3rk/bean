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
 * CBD cluster {@code block-indef-outer-array-crash}: the arm classes of {@link SegwitBlock#decode}
 * for an indefinite-length era block that {@code
 * Regression_cbd_segwit_block_indefinite_outer_array} (Alonzo) leaves open. The record arity is the
 * era's (cardano-ledger {@code a8202cd7f3}): Shelley {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Block.hs:42}, Allegra {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/BlockBody.hs:58} and Mary {@code
 * eras/mary/impl/src/Cardano/Ledger/Mary/BlockBody.hs:58} are {@code const 4} (header plus three
 * segments); Babbage {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/BlockBody.hs:52} and
 * Conway {@code eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:52} are {@code const 5}
 * (header plus four); Dijkstra at the Leios pin {@code d93c6546}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:39}, is {@code const 2} (header plus one
 * block body). Byron (arms 0 and 1) has no such record. Inputs are hand-built from the header of a
 * repository-owned fixture; no dataset bytes.
 */
final class Regression_cbd_segwit_block_indefinite_outer_array_arms {

  private static byte[] resource(String name) throws Exception {
    try (InputStream in = SegwitBlockTest.class.getResourceAsStream("/block/" + name)) {
      return in.readAllBytes();
    }
  }

  /** {@code [arm, 0x9f header items… (break)]}. */
  private static byte[] indefinite(int arm, byte[] header, List<byte[]> items, boolean withBreak) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x82);
    out.write(arm);
    out.write(0x9f);
    out.writeBytes(header);
    items.forEach(out::writeBytes);
    if (withBreak) {
      out.write(0xff);
    }
    return out.toByteArray();
  }

  private static final List<byte[]> THREE_SEGMENTS =
      List.of(new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}, new byte[] {(byte) 0xA0});

  private static byte[] alonzoHeader() throws Exception {
    return SegwitBlock.decode(resource("preview-alonzo-block.cbor")).header();
  }

  @Test
  void shelleyAllegraAndMaryReadThreeSegmentsThenTheBreak() throws Exception {
    byte[] header = alonzoHeader();
    for (int arm = 2; arm <= 4; arm++) {
      SegwitBlock b = SegwitBlock.decode(indefinite(arm, header, THREE_SEGMENTS, true));
      assertEquals(3, b.segments().size(), "arm " + arm);
      assertArrayEquals(header, b.header(), "arm " + arm);
    }
  }

  @Test
  void shelleyToMaryWithAFourthItemOrNoBreakIsRefused() throws Exception {
    byte[] header = alonzoHeader();
    List<byte[]> four = new java.util.ArrayList<>(THREE_SEGMENTS);
    four.add(new byte[] {(byte) 0x80});
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(2, header, four, true)));
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(3, header, THREE_SEGMENTS, false)));
  }

  @Test
  void babbageReadsFourSegmentsThenTheBreak() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(resource("preview-alonzo-block.cbor"));
    SegwitBlock b = SegwitBlock.decode(indefinite(6, definite.header(), definite.segments(), true));
    assertEquals(4, b.segments().size());
    assertArrayEquals(definite.computedBodyHash(), b.computedBodyHash());
  }

  @Test
  void conwayReadsFourSegmentsThenTheBreak() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(resource("preview-conway-block.cbor"));
    assertEquals(7, definite.blockArm());
    SegwitBlock b = SegwitBlock.decode(indefinite(7, definite.header(), definite.segments(), true));
    assertEquals(4, b.segments().size());
    assertArrayEquals(definite.computedBodyHash(), b.computedBodyHash());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SegwitBlock.decode(
                indefinite(7, definite.header(), definite.segments().subList(0, 3), true)));
  }

  @Test
  void dijkstraReadsTheSingleBlockBodyThenTheBreak() throws Exception {
    byte[] header = alonzoHeader();
    SegwitBlock b =
        SegwitBlock.decode(indefinite(8, header, List.of(new byte[] {(byte) 0x80}), true));
    assertEquals(1, b.segments().size());
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(8, header, List.of(new byte[] {(byte) 0x80}), false)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SegwitBlock.decode(
                indefinite(
                    8, header, List.of(new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}), true)));
  }

  @Test
  void byronArmsHaveNoRecordArityAndAreRefused() throws Exception {
    byte[] header = alonzoHeader();
    for (int arm = 0; arm <= 1; arm++) {
      int a = arm;
      assertThrows(
          IllegalArgumentException.class,
          () -> SegwitBlock.decode(indefinite(a, header, THREE_SEGMENTS, true)),
          "arm " + a);
    }
  }
}
