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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CBD cluster {@code block-indef-outer-array-crash}. {@link BlockView#decode} read the outer block
 * array with {@code readArrayHeader()}, took the indefinite marker as an element count of -1, and
 * built a view with ZERO body segments; the body decoder then indexed an empty list.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:690-699}, {@code
 * decodeListLikeT}): a definite array must have exactly the record's arity; an indefinite one reads
 * exactly the record's items and then REQUIRES the break. Conway {@code decodeRecordNamed "Block"
 * (const 5)} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:47-55}); Dijkstra
 * {@code (const 2)} (Leios pin {@code d93c6546}, {@code eras/dijkstra/impl/src/Cardano/Ledger/
 * Dijkstra/Block.hs:34-42}). No version gate.
 *
 * <p>Inputs are hand-built by re-framing two real, repository-owned block fixtures; they mirror the
 * shapes of dataset samples {@code conway:block/invalid-zap-0/00001-7827cd9ca87acb0a} and {@code
 * dijkstra:block/invalid-zap-0/00002-2bdaefccc729b764} without containing their bytes.
 */
final class Regression_cbd_block_outer_array_arity {

  private static final byte INDEF_ARRAY = (byte) 0x9f;
  private static final byte BREAK = (byte) 0xff;

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_cbd_block_outer_array_arity.class.getResourceAsStream("/leios/" + name)) {
      return in.readAllBytes();
    }
  }

  private static BlockView real(String name) throws Exception {
    return BlockView.decode(BlockView.unwrapFetchedBlock(resource(name)));
  }

  /** {@code [arm, <outer array>]} with the given outer framing; items are written verbatim. */
  private static byte[] block(
      BlockView v, boolean indefinite, boolean withBreak, List<byte[]> items) {
    ByteArrayOutputStream outer = new ByteArrayOutputStream();
    if (indefinite) {
      outer.write(INDEF_ARRAY);
    }
    byte[] head = new CborWriter().writeArrayHeader(items.size() + 1).toByteArray();
    if (!indefinite) {
      outer.writeBytes(head);
    }
    outer.writeBytes(v.headerCbor());
    for (byte[] item : items) {
      outer.writeBytes(item);
    }
    if (indefinite && withBreak) {
      outer.write(BREAK);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(v.eraIndex())
        .writeEncoded(outer.toByteArray())
        .toByteArray();
  }

  private static List<byte[]> plus(List<byte[]> base, byte[] extra) {
    return java.util.stream.Stream.concat(base.stream(), java.util.stream.Stream.of(extra))
        .toList();
  }

  private static final byte[] NULL_ITEM = {(byte) 0xf6};

  // ---- Conway: exactly 5 elements, definite or indefinite-with-break ----

  @Test
  @DisplayName("- Conway: indefinite outer array yields the four real segments, not zero")
  void conwayIndefiniteOuterYieldsFourSegments() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    assertEquals(4, def.bodySegments().size());
    BlockView indef = BlockView.decode(block(def, true, true, def.bodySegments()));
    assertEquals(4, indef.bodySegments().size());
    for (int i = 0; i < 4; i++) {
      assertArrayEquals(def.bodySegments().get(i), indef.bodySegments().get(i));
    }
    assertArrayEquals(def.computedBodyHash(), indef.computedBodyHash());
  }

  @Test
  @DisplayName("- Conway: indefinite outer array with an extra item is refused (excess terms)")
  void conwayIndefiniteWithExtraItemIsRefused() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    byte[] bytes = block(def, true, true, plus(def.bodySegments(), NULL_ITEM));
    assertThrows(CborException.class, () -> BlockView.decode(bytes));
  }

  @Test
  @DisplayName("- Conway: indefinite outer array without its break is refused")
  void conwayIndefiniteWithoutBreakIsRefused() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    byte[] bytes = block(def, true, false, def.bodySegments());
    assertThrows(RuntimeException.class, () -> BlockView.decode(bytes));
  }

  @Test
  @DisplayName("- Conway: a definite record of the wrong arity can never become a view")
  void conwayDefiniteWrongArityIsRefused() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    List<byte[]> segs = def.bodySegments();
    assertThrows(CborException.class, () -> BlockView.decode(block(def, false, false, List.of())));
    assertThrows(
        CborException.class, () -> BlockView.decode(block(def, false, false, segs.subList(0, 1))));
    assertThrows(
        CborException.class, () -> BlockView.decode(block(def, false, false, segs.subList(0, 3))));
    assertThrows(
        CborException.class,
        () -> BlockView.decode(block(def, false, false, plus(segs, NULL_ITEM))));
  }

  @Test
  @DisplayName("+ Conway: the canonical definite five-element block decodes unchanged")
  void conwayCanonicalIsUnchanged() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    BlockView again = BlockView.decode(block(def, false, false, def.bodySegments()));
    assertEquals(4, again.bodySegments().size());
    assertArrayEquals(def.computedBodyHash(), again.computedBodyHash());
    assertArrayEquals(def.header().bodyHash(), again.computedBodyHash());
  }

  // ---- Dijkstra: [header, block_body] (const 2), indefinite or definite ----

  @Test
  @DisplayName("- Dijkstra: [_ header block_body] is one non-segregated segment, same as definite")
  void dijkstraIndefiniteOuterIsNonSegregated() throws Exception {
    BlockView def = real("rb-67555-dijkstra-nonseg-330tx.cbor");
    assertTrue(def.isNonSegregatedDijkstra());
    BlockView indef = BlockView.decode(block(def, true, true, def.bodySegments()));
    assertTrue(indef.isNonSegregatedDijkstra());
    assertArrayEquals(def.bodySegments().get(0), indef.bodySegments().get(0));
    assertArrayEquals(def.computedBodyHash(), indef.computedBodyHash());
  }

  @Test
  @DisplayName("- Dijkstra: [_ header body extra] and [_ header] are refused")
  void dijkstraIndefiniteWrongItemCountIsRefused() throws Exception {
    BlockView def = real("rb-67555-dijkstra-nonseg-330tx.cbor");
    assertThrows(
        CborException.class,
        () -> BlockView.decode(block(def, true, true, plus(def.bodySegments(), NULL_ITEM))));
    assertThrows(RuntimeException.class, () -> BlockView.decode(block(def, true, true, List.of())));
  }

  @Test
  @DisplayName("- Dijkstra: a definite record of an arity the era does not know is refused")
  void dijkstraDefiniteUnknownArityIsRefused() throws Exception {
    BlockView def = real("rb-67555-dijkstra-nonseg-330tx.cbor");
    assertThrows(CborException.class, () -> BlockView.decode(block(def, false, false, List.of())));
    List<byte[]> three = List.of(NULL_ITEM, NULL_ITEM, NULL_ITEM);
    assertThrows(CborException.class, () -> BlockView.decode(block(def, false, false, three)));
  }

  /** Conway-shaped empty segments: bodies, witness sets, auxiliary data, invalid transactions. */
  private static final List<byte[]> EMPTY_CONWAY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xa0},
          new byte[] {(byte) 0x80});

  @Test
  @DisplayName("- Dijkstra: a definite five-element record (header and four segments) is refused")
  void dijkstraDefiniteFiveElementRecordIsRefused() throws Exception {
    BlockView def = real("rb-67555-dijkstra-nonseg-330tx.cbor");
    // The Leios pin takes exactly two elements (Dijkstra/Block.hs:39); five is not a form it knows.
    assertThrows(
        CborException.class,
        () -> BlockView.decode(block(def, false, false, EMPTY_CONWAY_SEGMENTS)));
  }

  @Test
  @DisplayName(
      "+ Dijkstra: bean's legacy definite seven-element record still decodes, six segments")
  void dijkstraLegacySevenElementRecordDecodes() throws Exception {
    BlockView def = real("rb-67555-dijkstra-nonseg-330tx.cbor");
    List<byte[]> six = plus(plus(EMPTY_CONWAY_SEGMENTS, NULL_ITEM), NULL_ITEM);
    BlockView legacy = BlockView.decode(block(def, false, false, six));
    assertEquals(6, legacy.bodySegments().size());
    assertEquals(false, legacy.isNonSegregatedDijkstra());
  }

  @Test
  @DisplayName("+ Dijkstra: the canonical definite non-segregated block decodes unchanged")
  void dijkstraCanonicalIsUnchanged() throws Exception {
    for (String name :
        new String[] {"rb-67555-dijkstra-nonseg-330tx.cbor", "rb-17247-dijkstra-nonseg.cbor"}) {
      BlockView v = real(name);
      assertTrue(v.isNonSegregatedDijkstra(), name);
      assertTrue(v.bodyHashMatches(v.header().bodyHash()), name);
    }
  }

  // ---- the fetch gate ----

  @Test
  @DisplayName("- fetch gate: a short block view is an undecodable block, rejected as one")
  void fetchVerifierRejectsAShortBlockAsUndecodable() throws Exception {
    BlockView def = real("blk-17246-conway.cbor");
    byte[] shortBlock = block(def, true, true, List.of()); // [_ header]
    Point point = new Point(def.header().slot(), def.header().headerHash());
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () -> FetchedBlockVerifier.verify(shortBlock, def.header(), point, 0L));
    assertTrue(ex.getMessage().contains("undecodable block"), ex.getMessage());
  }
}
