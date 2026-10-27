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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T142: the indefinite-length segment count is counted to the break and checked against the same
 * admitted arities as the definite table — arm 7 accepts 4 or 6, arm 8 accepts 1, 4 or 6 — instead
 * of assuming the 4-segment (resp. 1-segment) shape.
 */
final class Regression_t142_segwit_block_indefinite_extended_arities {

  private static byte[] resource(String name) throws Exception {
    try (java.io.InputStream in = SegwitBlockTest.class.getResourceAsStream("/block/" + name)) {
      return in.readAllBytes();
    }
  }

  private static byte[] alonzoHeader() throws Exception {
    return SegwitBlock.decode(resource("preview-alonzo-block.cbor")).header();
  }

  /**
   * The confirmed block with an indefinite-length era body: {@code [arm, 0x9f header items…
   * (break)]} — a definite outer pair whose second element is the indefinite header-plus-segments
   * array.
   */
  private static byte[] indefinite(int arm, byte[] header, List<byte[]> items, boolean withBreak) {
    CborWriter h = new CborWriter();
    h.writeArrayHeader(2).writeUInt(arm);
    h.beginIndefiniteArray();
    h.writeEncoded(header);
    for (byte[] item : items) {
      h.writeEncoded(item);
    }
    if (withBreak) {
      h.writeBreak();
    }
    return h.toByteArray();
  }

  private static List<byte[]> emptyItems(int n) {
    List<byte[]> items = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      items.add(new byte[] {(byte) 0x80});
    }
    return items;
  }

  @Test
  void conwayReadsSixSegmentsThenTheBreak() throws Exception {
    SegwitBlock definite = SegwitBlock.decode(resource("preview-conway-block.cbor"));
    List<byte[]> six = new ArrayList<>(definite.segments());
    six.add(definite.segments().get(3));
    six.add(definite.segments().get(3));
    SegwitBlock b = SegwitBlock.decode(indefinite(7, definite.header(), six, true));
    assertEquals(7, b.blockArm());
    assertEquals(6, b.segments().size());
    assertArrayEquals(definite.header(), b.header());
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(7, definite.header(), emptyItems(5), true)));
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(7, definite.header(), emptyItems(7), true)));
  }

  @Test
  void dijkstraReadsFourOrSixSegmentsThenTheBreak() throws Exception {
    byte[] header = alonzoHeader();
    assertEquals(
        4, SegwitBlock.decode(indefinite(8, header, emptyItems(4), true)).segments().size());
    assertEquals(
        6, SegwitBlock.decode(indefinite(8, header, emptyItems(6), true)).segments().size());
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(8, header, emptyItems(3), true)));
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(indefinite(8, header, emptyItems(5), true)));
  }
}
