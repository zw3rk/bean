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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-REFTYPE</b>, network half): the era discriminant of every block
 * and header was read with {@code (int) readUInt()}, so {@code 0x1_0000_0006} dispatched as Conway.
 * Upstream's {@code decodeNS} reads it with {@code decodeWord8} and fails above 255
 * (ouroboros-consensus {@code HardFork/Combinator/Serialisation/Common.hs:417-422}), and the Byron
 * nested-context tag is {@code decodeWord8} with only 0 (EBB) and 1 (main) accepted ({@code
 * Byron/Node/Serialisation.hs:245-253}). The era is now bounded by 255 — an unknown small era still
 * decodes to bean's skip sentinel, exactly as before — and the Byron tag by 1. The (−) vectors are
 * real headers and blocks re-wrapped with only the discriminant changed.
 */
final class Regression_d_reftype_era_discriminant_narrowing {

  private static final long ALIAS = 0x1_0000_0000L; // low 32 bits = 0

  private static byte[] resource(String path) throws IOException {
    try (InputStream in =
        Regression_d_reftype_era_discriminant_narrowing.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  /** The real 12-field header, as bare [header_body, body_signature] bytes. */
  private static byte[] realHeader() throws IOException {
    return BlockHeader.decode(resource("/leios/hdr-w32-rb51905-ns8-nil-announcement.cbor"))
        .rawHeader();
  }

  private static byte[] ns8(long era, byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(header)
        .toByteArray();
  }

  @Test
  void anAliasedHeaderEraIsRefusedNotParsedAsDijkstra() throws IOException {
    byte[] aliased = ns8(ALIAS + BlockHeader.DIJKSTRA_ERA, realHeader());
    assertThrows(RuntimeException.class, () -> BlockHeader.decode(aliased));
    assertFalse(BlockHeader.tryDecode(aliased).isPresent());
    assertThrows(RuntimeException.class, () -> EraHeaderPoint.fromNs8Header(aliased, 21_600));
  }

  @Test
  void anAliasedBlockEraIsRefusedNotParsedAsConway() throws IOException {
    // The real Conway block, unwrapped from its tag-24 and re-wrapped with an aliased era.
    CborReader r =
        new CborReader(
            new CborReader(MemorySegment.ofArray(resource("/leios/blk-17246-conway.cbor")))
                .readCborInCbor());
    r.readArrayHeader();
    assertEquals(BlockView.CONWAY_BLOCK, r.readUInt());
    byte[] block = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] aliased =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(ALIAS + BlockView.CONWAY_BLOCK)
            .writeEncoded(block)
            .toByteArray();
    assertThrows(RuntimeException.class, () -> BlockView.decode(aliased));
    byte[] real =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeEncoded(block)
            .toByteArray();
    assertTrue(BlockView.decode(real).header() != null, "the real era still parses");
  }

  @Test
  void anUnknownSmallEraStillDecodesToTheSkipSentinel() throws IOException {
    BlockHeader h = assertDoesNotThrow(() -> BlockHeader.decode(ns8(200, realHeader())));
    assertEquals(200, h.eraIndex());
    assertFalse(h.isParsed());
    assertEquals(
        255, BlockHeader.decode(ns8(255, realHeader())).eraIndex(), "the whole Word8 range");
  }

  @Test
  void theRealHeaderEraStillParses() throws IOException {
    BlockHeader h = BlockHeader.decode(ns8(BlockHeader.DIJKSTRA_ERA, realHeader()));
    assertTrue(h.isDijkstra());
    EraHeaderPoint p =
        EraHeaderPoint.fromNs8Header(ns8(BlockHeader.DIJKSTRA_ERA, realHeader()), 21_600);
    assertEquals(h.slot(), p.slot());
  }

  /**
   * A synthetic Byron main header {@code [magic, prev, proof, [[epoch, slot], pk, [n], sig], x]}.
   */
  private static byte[] byronMainHeader() {
    return new CborWriter()
        .writeArrayHeader(5)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeArrayHeader(2)
        .writeUInt(3)
        .writeUInt(9)
        .writeBytes(new byte[64])
        .writeArrayHeader(1)
        .writeUInt(77)
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] byronNs8(long tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeUInt(0)
        .writeCborInCbor(byronMainHeader())
        .toByteArray();
  }

  @Test
  void anAliasedByronTagIsRefused() {
    assertThrows(
        RuntimeException.class, () -> EraHeaderPoint.fromNs8Header(byronNs8(ALIAS + 1), 21_600));
    assertThrows(RuntimeException.class, () -> EraHeaderPoint.fromNs8Header(byronNs8(2), 21_600));
  }

  @Test
  void aByronMainHeaderStillDecodes() {
    EraHeaderPoint p = EraHeaderPoint.fromNs8Header(byronNs8(1), 21_600);
    assertEquals(3L * 21_600 + 9, p.slot());
    assertEquals(77, p.blockNo());
  }
}
