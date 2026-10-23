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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CON17-1: {@link SegwitBlock#decode} enforces the era record arity on definite-length era blocks
 * (as upstream {@code decodeListLikeT} does), refuses Byron and unknown arms, and refuses trailing
 * bytes after the outer two-element array.
 */
final class Regression_con17_1_segwit_block_definite_arity_and_trailing_bytes {

  private static final List<byte[]> THREE_SEGMENTS =
      List.of(new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}, new byte[] {(byte) 0xA0});

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_con17_1_segwit_block_definite_arity_and_trailing_bytes.class.getResourceAsStream(
            "/block/" + name)) {
      return in.readAllBytes();
    }
  }

  /** Definite {@code [arm, [header, segments...]]}. */
  private static byte[] definite(int arm, byte[] header, List<byte[]> segments) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x82);
    out.write(arm);
    out.write(0x80 | (1 + segments.size()));
    out.writeBytes(header);
    segments.forEach(out::writeBytes);
    return out.toByteArray();
  }

  private static byte[] alonzoHeader() throws Exception {
    return SegwitBlock.decode(resource("preview-alonzo-block.cbor")).header();
  }

  @Test
  void shelleyFamilyDefiniteFourItemDecodes() throws Exception {
    byte[] header = alonzoHeader();
    for (int arm = 2; arm <= 4; arm++) {
      SegwitBlock b = SegwitBlock.decode(definite(arm, header, THREE_SEGMENTS));
      assertEquals(3, b.segments().size(), "arm " + arm);
    }
  }

  @Test
  void alonzoBabbageAndConwayDefiniteFiveItemDecode() throws Exception {
    SegwitBlock alonzo = SegwitBlock.decode(resource("preview-alonzo-block.cbor"));
    assertEquals(5, alonzo.blockArm());
    assertEquals(4, alonzo.segments().size());

    SegwitBlock babbage = SegwitBlock.decode(definite(6, alonzo.header(), alonzo.segments()));
    assertEquals(4, babbage.segments().size(), "Babbage 5-item");

    SegwitBlock conway = SegwitBlock.decode(resource("preview-conway-block.cbor"));
    assertEquals(7, conway.blockArm());
    assertEquals(4, conway.segments().size(), "Conway 5-item");
  }

  @Test
  void dijkstraDefiniteTwoItemAndSevenItemDecode() throws Exception {
    byte[] header = alonzoHeader();
    SegwitBlock bare = SegwitBlock.decode(definite(8, header, List.of(new byte[] {(byte) 0x80})));
    assertEquals(1, bare.segments().size(), "Dijkstra non-segregated 2-item");

    List<byte[]> six =
        List.of(
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xA0},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80});
    SegwitBlock ranking = SegwitBlock.decode(definite(8, header, six));
    assertEquals(6, ranking.segments().size(), "Dijkstra segregated 7-item");
  }

  @Test
  void byronArmsAreRefused() throws Exception {
    byte[] header = alonzoHeader();
    for (int arm = 0; arm <= 1; arm++) {
      int a = arm;
      assertThrows(
          IllegalArgumentException.class,
          () -> SegwitBlock.decode(definite(a, header, List.of(new byte[] {(byte) 0x80}))),
          "Byron arm " + a);
    }
  }

  @Test
  void unknownArmIsRefused() throws Exception {
    byte[] header = alonzoHeader();
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(definite(9, header, List.of(new byte[] {(byte) 0x80}))));
  }

  @Test
  void headerOnlyEraBlockIsRefused() throws Exception {
    byte[] header = alonzoHeader();
    assertThrows(
        IllegalArgumentException.class, () -> SegwitBlock.decode(definite(5, header, List.of())));
  }

  @Test
  void wrongSegmentCountForTheEraIsRefused() throws Exception {
    SegwitBlock alonzo = SegwitBlock.decode(resource("preview-alonzo-block.cbor"));
    // Alonzo needs 4 segments, not 3.
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(definite(5, alonzo.header(), alonzo.segments().subList(0, 3))));
    // Shelley needs 3 segments, not 4.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SegwitBlock.decode(
                definite(
                    2,
                    alonzo.header(),
                    List.of(
                        new byte[] {(byte) 0x80},
                        new byte[] {(byte) 0x80},
                        new byte[] {(byte) 0xA0},
                        new byte[] {(byte) 0x80}))));
    // Dijkstra takes 1, 4 or 6 segments, not 2.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SegwitBlock.decode(
                definite(
                    8,
                    alonzoHeader(),
                    List.of(new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}))));
    // Conway takes 4 or 6 segments, not 3.
    assertThrows(
        IllegalArgumentException.class,
        () -> SegwitBlock.decode(definite(7, alonzo.header(), THREE_SEGMENTS)));
  }

  @Test
  void trailingBytesAfterTheOuterArrayAreRefused() throws Exception {
    byte[] valid = resource("preview-alonzo-block.cbor");
    byte[] withTrailing = new byte[valid.length + 1];
    System.arraycopy(valid, 0, withTrailing, 0, valid.length);
    withTrailing[valid.length] = 0x00;
    assertThrows(IllegalArgumentException.class, () -> SegwitBlock.decode(withTrailing));
  }
}
