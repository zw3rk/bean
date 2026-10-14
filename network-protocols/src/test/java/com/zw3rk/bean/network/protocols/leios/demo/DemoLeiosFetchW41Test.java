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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 batch 2): the LeiosFetch tag table and limits per wire generation.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41), {@code
 * ouroboros-consensus/src/ouroboros-consensus/}:
 *
 * <ul>
 *   <li>{@code LeiosDemoOnlyTestFetch.hs:299-328} encoder: {@code MsgDone [0]}, {@code BlockRequest
 *       [1, p]}, {@code Block [2, eb]}, {@code BlockTxsRequest [3, p, bitmaps]}, {@code BlockTxs
 *       [4, p, bitmaps, [* tx]]}; decoder {@code :346-395} keys on {@code (state, list length,
 *       tag)} and fails on any other pair.
 *   <li>{@code LeiosDemoTypes.hs:1272-1279}: an EB's reference count must lie in {@code [1,
 *       maxTxsPerEb]}; {@code :2640-2650}: {@code maxTxsPerEb = (600,000 - 5) div 35} = 17,142.
 *   <li>{@code LeiosDemoOnlyTestFetch.hs:455-456, 466-494}: at most {@code (maxTxs + 63) div 64} =
 *       268 bitmap entries, each index below 268; {@code :234-246}: {@code MsgLeiosBlock} at most
 *       {@code addSafetyMargin 600,000} = 660,000 bytes, {@code MsgLeiosBlockTxs} at most {@code
 *       addSafetyMargin 500,000} = 550,000 bytes; ouroboros-network {@code 96ee6e0e} {@code
 *       Driver/Limits.hs:328-331} refuses a message whose consumed bytes exceed the limit.
 * </ul>
 *
 * <p>The W36 table is the one bean speaks today: ouroboros-consensus {@code 7db3f7c0} (tags kept at
 * {@code cbd10033}), same file, encoder {@code :256-285} ({@code BlockRequest [0]}, {@code Block
 * [1]}, {@code BlockTxsRequest [2]}, {@code BlockTxs [3]}, {@code Done [9]}); its EB decoder
 * ({@code LeiosDemoTypes.hs:1108-1116}) has no lower bound, and bean's W36 limits stay as they are.
 * The ledger trees the remediation pins (cardano-ledger {@code a8202cd7f3} and {@code
 * cardano-ledger-conway-1.22.1.0}) carry no Leios mini-protocol.
 *
 * <p>No upstream golden exists for these messages: each golden is written by hand from the cited
 * encoder lines and checked by a second route, the decoder of the same generation.
 */
final class DemoLeiosFetchW41Test {

  private static final HexFormat HEX = HexFormat.of();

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

  /** {@code { h'01…01' => 5 }}: one reference, encodeLeiosEb's definite map. */
  private static final String EB_HEX = "a1" + "5820" + "01".repeat(32) + "05";

  /** TxBitmaps {@code {_ 0 => 0xE000000000000000 }}: indices 0, 1, 2 (encodeBitmaps). */
  private static final String BITMAPS_3_HEX = "bf" + "00" + "1be000000000000000" + "ff";

  /** TxBitmaps {@code {_ 0 => 0xC000000000000000 }}: indices 0, 1. */
  private static final String BITMAPS_2_HEX = "bf" + "00" + "1bc000000000000000" + "ff";

  private static final List<DemoLeiosFetch.ChunkBitmap> BITMAPS_3 =
      List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xE000_0000_0000_0000L));

  private static final List<DemoLeiosFetch.ChunkBitmap> BITMAPS_2 =
      List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xC000_0000_0000_0000L));

  private record Golden(DemoLeiosFetch message, String w36, String w41) {}

  private static List<Golden> goldens() {
    return List.of(
        new Golden(new DemoLeiosFetch.BlockRequest(POINT), "8200" + POINT_HEX, "8201" + POINT_HEX),
        new Golden(
            new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(filled(32, 0x01), 5))),
            "8201" + EB_HEX,
            "8202" + EB_HEX),
        new Golden(
            new DemoLeiosFetch.BlockTxsRequest(POINT, BITMAPS_3),
            "8302" + POINT_HEX + BITMAPS_3_HEX,
            "8303" + POINT_HEX + BITMAPS_3_HEX),
        new Golden(
            new DemoLeiosFetch.BlockTxs(
                POINT, BITMAPS_2, List.of(new byte[] {1, 2}, new byte[] {3})),
            "8403" + POINT_HEX + BITMAPS_2_HEX + "82" + "420102" + "4103",
            "8404" + POINT_HEX + BITMAPS_2_HEX + "82" + "420102" + "4103"),
        new Golden(new DemoLeiosFetch.Done(), "8109", "8100"));
  }

  /**
   * Field-by-field equality: Block and BlockTxs carry byte arrays the records compare by identity.
   */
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
        assertEquals(e.point(), a.point());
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
  @DisplayName("(+) W36: every message encodes to its golden, today's bytes, and decodes back")
  void everyMessageMatchesItsW36GoldenAndTodaysBytes() {
    for (Golden g : goldens()) {
      assertEquals(g.w36(), HEX.formatHex(g.message().encode(WireGeneration.W36)));
      assertEquals(g.w36(), HEX.formatHex(g.message().encode()), "today's encoder");
      assertSameMessage(
          g.message(), DemoLeiosFetch.decode(HEX.parseHex(g.w36()), WireGeneration.W36));
      assertSameMessage(g.message(), DemoLeiosFetch.decode(HEX.parseHex(g.w36())));
    }
  }

  @Test
  @DisplayName("(-) W41: every message encodes to the rc-2026w41 golden and decodes back")
  void everyMessageMatchesItsW41Golden() {
    for (Golden g : goldens()) {
      assertEquals(g.w41(), HEX.formatHex(g.message().encode(WireGeneration.W41)));
      assertSameMessage(
          g.message(), DemoLeiosFetch.decode(HEX.parseHex(g.w41()), WireGeneration.W41));
    }
  }

  @Test
  @DisplayName("(-) W41: the decoder refuses a (tag, length) pair the table does not have")
  void w41DecoderRefusesAWrongTagLengthPair() {
    for (String bad :
        List.of(
            "820000", // Done with a second element
            "8101", // BlockRequest without its point
            "8302" + EB_HEX + "00", // Block with a third element
            "8203" + POINT_HEX, // BlockTxsRequest without its bitmaps
            "8304" + POINT_HEX + BITMAPS_2_HEX, // BlockTxs without its tx list
            "8109", // the W36 Done tag read on a W41 link
            "8105", // no tag 5
            "9f00ff")) { // an indefinite-length message list
      assertThrows(
          IllegalStateException.class,
          () -> DemoLeiosFetch.decode(HEX.parseHex(bad), WireGeneration.W41),
          bad);
    }
  }

  @Test
  @DisplayName("(-) W41: an EB with no reference is refused; W36 still reads it")
  void anEmptyEbIsRefusedUnderW41Only() {
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(HEX.parseHex("8202a0"), WireGeneration.W41));
    assertTrue(ex.getMessage().contains("reference"), ex.getMessage());
    DemoLeiosFetch.Block empty = new DemoLeiosFetch.Block(List.of());
    assertThrows(IllegalArgumentException.class, () -> empty.encode(WireGeneration.W41));

    DemoLeiosFetch.Block w36 =
        assertInstanceOf(
            DemoLeiosFetch.Block.class,
            DemoLeiosFetch.decode(HEX.parseHex("8201a0"), WireGeneration.W36));
    assertEquals(0, w36.references().size());
    assertEquals("8201a0", HEX.formatHex(empty.encode(WireGeneration.W36)));
  }

  /** {@code [tag, {hash_i => size_i}]} with {@code sizes.length} references. */
  private static byte[] blockMessage(int tag, long[] sizes) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(tag).writeMapHeader(sizes.length);
    for (int i = 0; i < sizes.length; i++) {
      w.writeBytes(hash32(i)).writeUInt(sizes[i]);
    }
    return w.toByteArray();
  }

  @Test
  @DisplayName("(-) W41: 17,142 references are accepted and 17,143 refused")
  void w41ReferenceCeilingIs17142() {
    assertEquals(17_142, WireGeneration.W41.maxTxsPerEb());
    DemoLeiosFetch.Block atCap =
        assertInstanceOf(
            DemoLeiosFetch.Block.class,
            DemoLeiosFetch.decode(blockMessage(2, new long[17_142]), WireGeneration.W41));
    assertEquals(17_142, atCap.references().size());
    assertEquals(
        17_142,
        ((DemoLeiosFetch.Block)
                DemoLeiosFetch.decode(atCap.encode(WireGeneration.W41), WireGeneration.W41))
            .references()
            .size());

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(blockMessage(2, new long[17_143]), WireGeneration.W41));
    assertTrue(ex.getMessage().contains("reference limit"), ex.getMessage());

    // W36 keeps its own ceiling: 13,888.
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosFetch.decode(blockMessage(1, new long[17_142]), WireGeneration.W36));
    assertThrows(IllegalArgumentException.class, () -> atCap.encode(WireGeneration.W36));
  }

  @Test
  @DisplayName("(-) W41: a MsgLeiosBlockTxs carries at most 17,142 transactions")
  void w41TransactionCeilingIs17142() {
    for (int n : new int[] {17_142, 17_143}) {
      CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(4);
      POINT.encode(w);
      // Bitmaps that select exactly n indices (chunks 0..266 full, chunk 267 the top n - 17,088
      // bits), so the count is the only thing wrong with the 17,143 message.
      w.beginIndefiniteMap();
      for (int chunk = 0; chunk < 267; chunk++) {
        w.writeUInt(chunk).writeUInt(-1L);
      }
      w.writeUInt(267).writeUInt(-1L << (64 - (n - 267 * 64)));
      w.writeBreak().writeArrayHeader(n);
      for (int i = 0; i < n; i++) {
        w.writeBytes(new byte[0]);
      }
      byte[] bytes = w.toByteArray();
      if (n == 17_142) {
        DemoLeiosFetch.BlockTxs txs =
            assertInstanceOf(
                DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(bytes, WireGeneration.W41));
        assertEquals(n, txs.txs().size());
      } else {
        IllegalStateException ex =
            assertThrows(
                IllegalStateException.class,
                () -> DemoLeiosFetch.decode(bytes, WireGeneration.W41));
        assertTrue(ex.getMessage().contains("transaction limit"), ex.getMessage());
      }
    }
  }

  private static byte[] bitmapRequest(int tag, int chunk) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(tag);
    POINT.encode(w);
    w.beginIndefiniteMap().writeUInt(chunk).writeUInt(1).writeBreak();
    return w.toByteArray();
  }

  @Test
  @DisplayName("(-) W41: a bitmap index must be below 268")
  void w41BitmapIndexIsBelow268() {
    assertEquals(268, WireGeneration.W41.maxBitmapEntries());
    DemoLeiosFetch.BlockTxsRequest at267 =
        assertInstanceOf(
            DemoLeiosFetch.BlockTxsRequest.class,
            DemoLeiosFetch.decode(bitmapRequest(3, 267), WireGeneration.W41));
    assertEquals(267, at267.bitmaps().getFirst().chunk());
    assertArrayEquals(bitmapRequest(3, 267), at267.encode(WireGeneration.W41));

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(bitmapRequest(3, 268), WireGeneration.W41));
    assertTrue(ex.getMessage().contains("bitmap"), ex.getMessage());

    // W36 keeps its own domain: chunk 217 at most.
    assertThrows(
        IllegalStateException.class,
        () -> DemoLeiosFetch.decode(bitmapRequest(2, 267), WireGeneration.W36));
    assertThrows(IllegalStateException.class, () -> at267.encode(WireGeneration.W36));

    // A definite map of 268 entries is the most W41 takes.
    for (int entries : new int[] {268, 269}) {
      CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(3);
      POINT.encode(w);
      w.writeMapHeader(entries);
      for (int i = 0; i < entries; i++) {
        w.writeUInt(i).writeUInt(1);
      }
      byte[] bytes = w.toByteArray();
      if (entries == 268) {
        assertEquals(
            268,
            ((DemoLeiosFetch.BlockTxsRequest) DemoLeiosFetch.decode(bytes, WireGeneration.W41))
                .bitmaps()
                .size());
      } else {
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(bytes, WireGeneration.W41));
      }
    }
  }

  /**
   * A W41 {@code MsgLeiosBlock} of 17,142 references and exactly {@code 660,000 + extra} bytes:
   * 15,006 five-byte sizes, {@code 1 + extra} two-byte sizes, the rest one-byte sizes.
   */
  private static byte[] blockOfSize(int extra) {
    long[] sizes = new long[17_142];
    int i = 0;
    for (; i < 15_006; i++) {
      sizes[i] = 65_536; // 1a 00 01 00 00
    }
    for (int j = 0; j <= extra; j++) {
      sizes[i++] = 24; // 18 18
    }
    return blockMessage(2, sizes);
  }

  @Test
  @DisplayName("(-) W41: a MsgLeiosBlock of 660,000 bytes is accepted and 660,001 refused")
  void w41BlockMessageCapIs660000() {
    assertEquals(660_000, WireGeneration.W41.maxBlockMessageBytes());
    byte[] atCap = blockOfSize(0);
    assertEquals(660_000, atCap.length);
    assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(atCap, WireGeneration.W41));

    byte[] over = blockOfSize(1);
    assertEquals(660_001, over.length);
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(over, WireGeneration.W41));
    assertTrue(ex.getMessage().contains("660000"), ex.getMessage());
  }

  /** A {@code MsgLeiosBlockTxs} with two transactions and exactly {@code total} bytes. */
  private static byte[] blockTxsOfSize(int tag, int total) {
    // 84 tag | point (36) | bitmaps (12) | 82 | 5a len32 tx1 | 5a len32 tx2
    int fixed = 2 + 36 + 12 + 1 + 5 + 5;
    int first = 300_000;
    int second = total - fixed - first;
    CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(tag);
    POINT.encode(w);
    w.beginIndefiniteMap().writeUInt(0).writeUInt(0xC000_0000_0000_0000L).writeBreak();
    w.writeArrayHeader(2).writeBytes(new byte[first]).writeBytes(new byte[second]);
    byte[] bytes = w.toByteArray();
    assertEquals(total, bytes.length);
    return bytes;
  }

  @Test
  @DisplayName("(-) W41: a MsgLeiosBlockTxs of 550,000 bytes is accepted and 550,001 refused")
  void w41BlockTxsMessageCapIs550000() {
    assertEquals(550_000, WireGeneration.W41.maxBlockTxsMessageBytes());
    assertInstanceOf(
        DemoLeiosFetch.BlockTxs.class,
        DemoLeiosFetch.decode(blockTxsOfSize(4, 550_000), WireGeneration.W41));

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> DemoLeiosFetch.decode(blockTxsOfSize(4, 550_001), WireGeneration.W41));
    assertTrue(ex.getMessage().contains("550000"), ex.getMessage());
  }

  @Test
  @DisplayName("(+) W36: no per-message byte cap in the codec, as today")
  void w36HasNoMessageByteCap() {
    List<DemoLeiosFetch> decoded = new ArrayList<>();
    decoded.add(DemoLeiosFetch.decode(blockTxsOfSize(3, 550_001), WireGeneration.W36));
    decoded.add(DemoLeiosFetch.decode(blockTxsOfSize(3, 550_001)));
    for (DemoLeiosFetch m : decoded) {
      assertEquals(2, assertInstanceOf(DemoLeiosFetch.BlockTxs.class, m).txs().size());
    }
  }
}
