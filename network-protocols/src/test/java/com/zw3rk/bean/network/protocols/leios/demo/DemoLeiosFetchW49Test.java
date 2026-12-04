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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W49 LeiosFetch (ouroboros-consensus {@code b7e5a9447}, leiosfetch.cddl + consensus #2541):
 * {@code MsgLeiosBlock} is {@code [2, #6.24(eb)]}, the request bitmap maps chunk index to 8-byte
 * bitstring and must name a transaction, {@code MsgLeiosBlockTxs} is the non-empty {@code [4, [*
 * #6.24(bytes)]]} tag pin only. No upstream golden CBOR exists; the goldens below are hand-built
 * from the cited CDDL and encoder lines — including the CDDL's own bitmap examples — and checked
 * by round-trip.
 */
final class DemoLeiosFetchW49Test {

  private static final HexFormat HEX = HexFormat.of();
  private static final WireGeneration W49 = WireGeneration.W49;

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 4; i++) {
      h[i] = (byte) (seed >>> (8 * i));
    }
    return h;
  }

  private static final DemoPoint POINT = new DemoPoint(9, filled(32, 0xAB));

  private static final String POINT_HEX = "8209" + "5820" + "ab".repeat(32);

  /** {@code { h'01…01' => 5 }}: one reference. */
  private static final String EB_HEX = "a1" + "5820" + "01".repeat(32) + "05";

  /** TxBitmaps {@code {_ 0 => h'E000000000000000' }}: indices 0, 1, 2 (the CDDL's example). */
  private static final String BITMAPS_3_HEX = "bf" + "00" + "48e000000000000000" + "ff";

  private static final List<DemoLeiosFetch.ChunkBitmap> BITMAPS_3 =
      List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xE000_0000_0000_0000L));

  private static DemoLeiosFetch.Block block() {
    return new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(filled(32, 0x01), 5)));
  }

  /** Field-by-field equality: Block and BlockTxs carry byte arrays records compare by identity. */
  private static void assertSameMessage(DemoLeiosFetch expected, DemoLeiosFetch actual) {
    assertEquals(expected.getClass(), actual.getClass());
    switch (expected) {
      case DemoLeiosFetch.Block e -> {
        DemoLeiosFetch.Block a = (DemoLeiosFetch.Block) actual;
        assertEquals(e.references(), a.references());
        assertArrayEquals(e.ebBytes(), a.ebBytes());
      }
      case DemoLeiosFetch.BlockTxs e -> {
        DemoLeiosFetch.BlockTxs a = (DemoLeiosFetch.BlockTxs) actual;
        // The tag pin carries no point: like the W42 tag pin, it decodes with a null point.
        assertNull(a.point());
        assertEquals(e.bitmaps(), a.bitmaps());
        assertEquals(e.txs().size(), a.txs().size());
        for (int i = 0; i < e.txs().size(); i++) {
          assertArrayEquals(e.txs().get(i), a.txs().get(i));
        }
      }
      default -> assertEquals(expected, actual);
    }
  }

  @Test
  void everyMessageMatchesItsFrozenGoldenAndDecodesBack() {
    // [2, #6.24(eb)]: the 36-byte EB map as tag-24 CBOR-in-CBOR.
    // (36 = 1 map head + 2 bstr head + 32 hash + 1 size.)
    String blockGolden = "8202" + "d818" + "5824" + EB_HEX;
    // [3, point, bitmap]: the bitmap value is an 8-byte bitstring (consensus #2541).
    String requestGolden = "8303" + POINT_HEX + BITMAPS_3_HEX;
    // [4, [#6.24(tx)]]: the tag pin.
    String txsGolden = "8204" + "81" + "d818" + "420102";

    record Golden(DemoLeiosFetch message, String golden) {}
    List<Golden> goldens =
        List.of(
            new Golden(new DemoLeiosFetch.Done(), "8100"),
            new Golden(new DemoLeiosFetch.BlockRequest(POINT), "8201" + POINT_HEX),
            new Golden(block(), blockGolden),
            new Golden(new DemoLeiosFetch.BlockTxsRequest(POINT, BITMAPS_3), requestGolden),
            // The tag pin carries neither point nor bitmaps: the decoded form has both empty.
            new Golden(
                new DemoLeiosFetch.BlockTxs(
                    null,
                    List.of(),
                    List.of(new byte[] {1, 2}),
                    DemoLeiosFetch.BlockTxsShape.TAG_PIN),
                txsGolden));
    for (Golden g : goldens) {
      assertEquals(g.golden(), HEX.formatHex(g.message().encode(W49)), g.message().getClass().getSimpleName());
      assertSameMessage(g.message(), DemoLeiosFetch.decode(HEX.parseHex(g.golden()), W49));
    }
  }

  @Test
  void cddlBitmapExamplesDecodeToTheRightIndices() {
    // leiosFetch.cddl:46: first chunk naming the first 3 txs [0, 2] = 0xe0_00_...: MSB-first.
    // (0xe0 = 0b1110_0000.)
    DemoLeiosFetch.BlockTxsRequest req =
        (DemoLeiosFetch.BlockTxsRequest)
            DemoLeiosFetch.decode(HEX.parseHex("8303" + POINT_HEX + BITMAPS_3_HEX), W49);
    assertEquals(List.of(0, 1, 2), DemoLeiosFetch.selectedIndices(req.bitmaps()));
    // leiosFetch.cddl:46-47: last chunk 267 naming all 54 valid txs [17088, 17141] =
    // 0xff_ff_ff_ff_ff_ff_fc_00.
    String last = "bf" + "19010b" + "48fffffffffffffc00" + "ff";
    DemoLeiosFetch.BlockTxsRequest lastReq =
        (DemoLeiosFetch.BlockTxsRequest)
            DemoLeiosFetch.decode(HEX.parseHex("8303" + POINT_HEX + last), W49);
    List<Integer> indices = DemoLeiosFetch.selectedIndices(lastReq.bitmaps());
    assertEquals(54, indices.size());
    assertEquals(17088, indices.get(0));
    assertEquals(17141, indices.get(53));
  }

  @Test
  void definiteMapFramingDecodesToo() {
    // Upstream encodes the bitmap indefinite, but decodes definite or indefinite.
    String definite = "8303" + POINT_HEX + "a1" + "00" + "48e000000000000000";
    DemoLeiosFetch.BlockTxsRequest req =
        (DemoLeiosFetch.BlockTxsRequest) DemoLeiosFetch.decode(HEX.parseHex(definite), W49);
    assertEquals(List.of(0, 1, 2), DemoLeiosFetch.selectedIndices(req.bitmaps()));
  }

  @Test
  void legacyShapesAreRefusedOnW49() {
    // [2, eb-map] without the #6.24 tag (the pre-freeze Block).
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosFetch.decode(HEX.parseHex("8202" + EB_HEX), W49));
    // [4, point, bitmaps, txs] (the published-binary echo shape).
    String published =
        "8404" + POINT_HEX + BITMAPS_3_HEX + "81" + "d818" + "420102";
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosFetch.decode(HEX.parseHex(published), W49));
    // [4, []]: the empty tag pin (txs = [+tx]).
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosFetch.decode(HEX.parseHex("820480"), W49));
    // An empty bitmap map names no transaction.
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosFetch.decode(HEX.parseHex("8303" + POINT_HEX + "bfff"), W49));
    // A 7-byte bitmap chunk is not the frozen 8 bytes.
    String shortChunk = "8303" + POINT_HEX + "bf" + "00" + "47e0000000000000" + "ff";
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosFetch.decode(HEX.parseHex(shortChunk), W49));
  }

  @Test
  void paddedFinalChunkBitsAreRefusedOnW49() {
    // Upstream SparseBitmap.decodeCbor checks the final chunk at its remaining width: chunk 267
    // has 54 valid txs, so its low 10 bits must be clear. All 64 set names [17088, 17151].
    String allSet = "8303" + POINT_HEX + "bf" + "19010b" + "48ffffffffffffffff" + "ff";
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosFetch.decode(HEX.parseHex(allSet), W49));
    // The low 6 bits alone (0xff…ffc0) are still padding.
    String lowSix = "8303" + POINT_HEX + "bf" + "19010b" + "48ffffffffffffffc0" + "ff";
    assertThrows(
        IllegalStateException.class, () -> DemoLeiosFetch.decode(HEX.parseHex(lowSix), W49));
    // The CDDL's own 0xff_ff_ff_ff_ff_ff_fc_00 (low 10 clear) decodes to the 54 valid indices.
    String clean = "8303" + POINT_HEX + "bf" + "19010b" + "48fffffffffffffc00" + "ff";
    assertEquals(
        54,
        DemoLeiosFetch.selectedIndices(
                ((DemoLeiosFetch.BlockTxsRequest) DemoLeiosFetch.decode(HEX.parseHex(clean), W49))
                    .bitmaps())
            .size());
  }

  @Test
  void legacyEncodingsAreRefusedOnW49() {
    // The published-binary echo shape has no W49 encoding.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DemoLeiosFetch.encodeBlockTxs(
                POINT,
                BITMAPS_3,
                List.of(new byte[] {1, 2}),
                DemoLeiosFetch.BlockTxsShape.PUBLISHED,
                W49));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DemoLeiosFetch.BlockTxs(POINT, BITMAPS_3, List.of()).encode(W49));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DemoLeiosFetch.BlockTxsRequest(POINT, List.of()).encode(W49));
  }

  @Test
  void duplicateTransactionReferencesAreRefusedOnW49() {
    List<DemoLeiosFetch.TxRef> refs =
        List.of(
            new DemoLeiosFetch.TxRef(filled(32, 0x01), 5),
            new DemoLeiosFetch.TxRef(filled(32, 0x01), 6));
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2);
    CborWriter inner = new CborWriter();
    inner.writeMapHeader(2);
    for (DemoLeiosFetch.TxRef ref : refs) {
      inner.writeBytes(ref.txHash()).writeUInt(ref.txSize());
    }
    w.writeCborInCbor(inner.toByteArray());
    assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray(), W49));
    // The pre-freeze wire carries the bare map and leaves duplicates to the ledger rule.
    byte[] legacy = new DemoLeiosFetch.Block(refs).encode(WireGeneration.W42);
    assertEquals(
        2,
        ((DemoLeiosFetch.Block) DemoLeiosFetch.decode(legacy, WireGeneration.W42))
            .references()
            .size());
  }

  @Test
  void oversizedEndorserBlockBytesAreRefusedOnW49() {
    // ~620_000 EB bytes: under the message cap (660_000) but over maxEndorserBlockBytesSize.
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>();
    for (int i = 0; i < 15_500; i++) {
      refs.add(new DemoLeiosFetch.TxRef(hash32(i), 0xFFFF_FFFFL));
    }
    CborWriter inner = new CborWriter();
    inner.writeMapHeader(refs.size());
    for (DemoLeiosFetch.TxRef ref : refs) {
      inner.writeBytes(ref.txHash()).writeUInt(ref.txSize());
    }
    assertTrue(inner.toByteArray().length > 600_000, "fixture must exceed the EB byte cap");
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2);
    w.writeCborInCbor(inner.toByteArray());
    assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray(), W49));
  }
}
