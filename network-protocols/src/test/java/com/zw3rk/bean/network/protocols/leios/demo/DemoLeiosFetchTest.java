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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Round-trip tests for the testnet LeiosFetch demo codec (EB-body fetch path). */
final class DemoLeiosFetchTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void blockRequestRoundTrips() {
    var req = new DemoLeiosFetch.BlockRequest(new DemoPoint(123, h(1)));
    var back =
        assertInstanceOf(DemoLeiosFetch.BlockRequest.class, DemoLeiosFetch.decode(req.encode()));
    assertEquals(123, back.point().slot());
    assertArrayEquals(h(1), back.point().ebHash());
  }

  @Test
  void blockEbBodyRoundTrips() {
    var block =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(2), 256), new DemoLeiosFetch.TxRef(h(3), 16_777_216L)));
    var back = assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(block.encode()));
    assertEquals(2, back.references().size());
    assertEquals(256 + 16_777_216L, back.totalTxBytes());
    assertArrayEquals(h(2), back.references().get(0).txHash());
  }

  @Test
  void blockRejectsDeclaredReferenceCountAboveThePinnedEbBudget() {
    assertEquals(13_888, DemoLeiosFetch.MAX_BLOCK_REFERENCES);
    com.zw3rk.bean.cbor.CborWriter w =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeMapHeader(13_889);

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray()));
    assertTrue(ex.getMessage().contains("reference limit"), ex.getMessage());
  }

  @Test
  void blockTransactionIdsMustBeExactly32Bytes() {
    for (int length : new int[] {31, 33}) {
      com.zw3rk.bean.cbor.CborWriter w =
          new com.zw3rk.bean.cbor.CborWriter()
              .writeArrayHeader(2)
              .writeUInt(1)
              .writeMapHeader(1)
              .writeBytes(new byte[length])
              .writeUInt(1);
      IllegalStateException ex =
          assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray()));
      assertTrue(ex.getMessage().contains("32 bytes"), ex.getMessage());
    }

    DemoLeiosFetch.Block exact =
        assertInstanceOf(
            DemoLeiosFetch.Block.class,
            DemoLeiosFetch.decode(
                new com.zw3rk.bean.cbor.CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeMapHeader(1)
                    .writeBytes(new byte[32])
                    .writeUInt(1)
                    .toByteArray()));
    assertEquals(32, exact.references().getFirst().txHash().length);
  }

  @Test
  void blockTxsRejectsDeclaredCountAboveThePinnedEbBudget() {
    assertEquals(13_888, DemoLeiosFetch.MAX_BLOCK_TRANSACTIONS);
    com.zw3rk.bean.cbor.CborWriter w =
        new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(4).writeUInt(3);
    new DemoPoint(1, h(1)).encode(w);
    w.beginIndefiniteMap().writeBreak().writeArrayHeader(13_889);

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray()));
    assertTrue(ex.getMessage().contains("transaction limit"), ex.getMessage());
  }

  @Test
  void blockTxsAcceptsTheExactPinnedEbBudget() {
    com.zw3rk.bean.cbor.CborWriter w =
        new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(4).writeUInt(3);
    new DemoPoint(1, h(1)).encode(w);
    w.beginIndefiniteMap().writeBreak().writeArrayHeader(13_888);
    for (int i = 0; i < 13_888; i++) {
      w.writeBytes(new byte[0]);
    }

    DemoLeiosFetch.BlockTxs decoded =
        assertInstanceOf(DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(w.toByteArray()));
    assertEquals(13_888, decoded.txs().size());
  }

  @Test
  void bitmapDecoderEnforcesPinnedChunkDomainAndOrdering() {
    for (java.util.function.Consumer<com.zw3rk.bean.cbor.CborWriter> malformed :
        List.<java.util.function.Consumer<com.zw3rk.bean.cbor.CborWriter>>of(
            w -> w.writeUInt(0).writeUInt(0),
            w -> w.writeUInt(1).writeUInt(1).writeUInt(1).writeUInt(2),
            w -> w.writeUInt(1).writeUInt(1).writeUInt(0).writeUInt(2),
            w -> w.writeUInt(218).writeUInt(1))) {
      com.zw3rk.bean.cbor.CborWriter w =
          new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(3).writeUInt(2);
      new DemoPoint(1, h(1)).encode(w);
      w.beginIndefiniteMap();
      malformed.accept(w);
      w.writeBreak();
      IllegalStateException ex =
          assertThrows(IllegalStateException.class, () -> DemoLeiosFetch.decode(w.toByteArray()));
      assertTrue(ex.getMessage().contains("bitmap"), ex.getMessage());
    }

    com.zw3rk.bean.cbor.CborWriter exact =
        new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(3).writeUInt(2);
    new DemoPoint(1, h(1)).encode(exact);
    exact.beginIndefiniteMap().writeUInt(217).writeUInt(1).writeBreak();
    DemoLeiosFetch.BlockTxsRequest decoded =
        assertInstanceOf(
            DemoLeiosFetch.BlockTxsRequest.class,
            DemoLeiosFetch.decode(exact.toByteArray()));
    assertEquals(217, decoded.bitmaps().getFirst().chunk());
  }

  @Test
  void doneRoundTrips() {
    assertInstanceOf(
        DemoLeiosFetch.Done.class, DemoLeiosFetch.decode(new DemoLeiosFetch.Done().encode()));
  }

  @Test
  void selectFirstCoversIndicesMsbFirst() {
    // 70 txs → chunk 0 (all 64 bits) + chunk 1 (the TOP 6 bits — tx index chunk*64+j is bit 63-j,
    // the upstream LeiosDemoLogic.hs `Bits.bit (63 - r)` / popLeftmostOffset convention).
    List<DemoLeiosFetch.ChunkBitmap> sel = DemoLeiosFetch.selectFirst(70);
    assertEquals(2, sel.size());
    assertEquals(0, sel.get(0).chunk());
    assertEquals(-1L, sel.get(0).bitmap()); // all 64 bits set
    assertEquals(1, sel.get(1).chunk());
    assertEquals(0xFC00_0000_0000_0000L, sel.get(1).bitmap()); // indices 64..69 = bits 63..58
    // And the smallest case: index 0 alone is the MSB, not the LSB.
    assertEquals(
        0x8000_0000_0000_0000L,
        DemoLeiosFetch.selectFirst(1).get(0).bitmap(),
        "tx index 0 is bit 63 (MSB-first)");
  }

  @Test
  void selectIndicesAndSelectedIndicesRoundTripMsbFirst() {
    // An arbitrary subset across two chunks: {1, 2, 65}.
    List<DemoLeiosFetch.ChunkBitmap> sel = DemoLeiosFetch.selectIndices(List.of(65, 2, 1));
    assertEquals(2, sel.size());
    assertEquals(0, sel.get(0).chunk());
    assertEquals((1L << 62) | (1L << 61), sel.get(0).bitmap(), "indices 1,2 = bits 62,61");
    assertEquals(1, sel.get(1).chunk());
    assertEquals(1L << 62, sel.get(1).bitmap(), "index 65 = chunk 1 bit 62");
    // The decode side inverts it, ascending.
    assertEquals(List.of(1, 2, 65), DemoLeiosFetch.selectedIndices(sel));
    // And a full 64-tx chunk round-trips through the all-bits bitmap.
    assertEquals(64, DemoLeiosFetch.selectedIndices(DemoLeiosFetch.selectFirst(64)).size());
    assertEquals(0, (int) DemoLeiosFetch.selectedIndices(DemoLeiosFetch.selectFirst(64)).get(0));
  }

  @Test
  void blockTxsRequestRoundTripsViaIndefiniteBitmapMap() {
    var req =
        new DemoLeiosFetch.BlockTxsRequest(new DemoPoint(9, h(4)), DemoLeiosFetch.selectFirst(70));
    var back =
        assertInstanceOf(DemoLeiosFetch.BlockTxsRequest.class, DemoLeiosFetch.decode(req.encode()));
    assertEquals(9, back.point().slot());
    assertEquals(2, back.bitmaps().size());
    assertEquals(-1L, back.bitmaps().get(0).bitmap());
  }

  @Test
  void blockTxsRequestGoldenBytesFullBitmap() {
    // MsgLeiosBlockTxsRequest = [2, point, bitmaps] (LeiosDemoOnlyTestFetch.hs:271-275); bitmaps
    // is an INDEFINITE map { chunk => bitmap } (encodeMapLenIndef … encodeBreak, :398-404). The
    // full bitmap of a 3-tx EB selects indices {0,1,2} = bits 63,62,61 = 0xE000000000000000.
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0xAB);
    byte[] encoded =
        new DemoLeiosFetch.BlockTxsRequest(new DemoPoint(9, hash), DemoLeiosFetch.selectFirst(3))
            .encode();
    byte[] expected = new byte[2 + 2 + 2 + 32 + 1 + 1 + 9 + 1];
    int i = 0;
    expected[i++] = (byte) 0x83; // array(3)
    expected[i++] = 0x02; // key 2 = MsgLeiosBlockTxsRequest
    expected[i++] = (byte) 0x82; // point = [slot, ebHash]
    expected[i++] = 0x09; // slot 9
    expected[i++] = 0x58; // bytes(32)
    expected[i++] = 0x20;
    java.util.Arrays.fill(expected, i, i + 32, (byte) 0xAB);
    i += 32;
    expected[i++] = (byte) 0xBF; // map, indefinite length
    expected[i++] = 0x00; // chunk 0
    expected[i++] = 0x1B; // uint64 bitmap
    expected[i++] = (byte) 0xE0; // bits 63,62,61 = indices 0,1,2
    i += 7; // 00×7
    expected[i] = (byte) 0xFF; // break
    assertArrayEquals(expected, encoded);
  }

  @Test
  void blockTxsRequestGoldenBytesPartialBitmapAcrossChunks() {
    // A partial selection {1, 64}: chunk 0 bit 62 (0x4000…) + chunk 1 bit 63 (0x8000…).
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0xCD);
    byte[] encoded =
        new DemoLeiosFetch.BlockTxsRequest(
                new DemoPoint(0, hash), DemoLeiosFetch.selectIndices(List.of(1, 64)))
            .encode();
    byte[] expected = new byte[2 + 2 + 2 + 32 + 1 + (1 + 9) + (1 + 9) + 1];
    int i = 0;
    expected[i++] = (byte) 0x83; // array(3)
    expected[i++] = 0x02; // key 2
    expected[i++] = (byte) 0x82; // point
    expected[i++] = 0x00; // slot 0
    expected[i++] = 0x58;
    expected[i++] = 0x20;
    java.util.Arrays.fill(expected, i, i + 32, (byte) 0xCD);
    i += 32;
    expected[i++] = (byte) 0xBF; // indefinite map
    expected[i++] = 0x00; // chunk 0
    expected[i++] = 0x1B; // uint64
    expected[i++] = 0x40; // bit 62 = index 1
    i += 7;
    expected[i++] = 0x01; // chunk 1
    expected[i++] = 0x1B; // uint64
    expected[i++] = (byte) 0x80; // bit 63 = index 64
    i += 7;
    expected[i] = (byte) 0xFF; // break
    assertArrayEquals(expected, encoded);
  }

  @Test
  void blockTxsRequestDecodesTheUpstreamFixedWidthInts() {
    // cborg encodes the chunk as a fixed word16 (0x19) and the bitmap as word64 (0x1b) even for
    // small values; the lenient DemoCbor must accept that non-canonical form.
    com.zw3rk.bean.cbor.CborWriter w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(3).writeUInt(2);
    new DemoPoint(1, h(6)).encode(w);
    w.beginIndefiniteMap();
    w.writeEncoded(new byte[] {0x19, 0x00, 0x00}); // word16 chunk 0
    w.writeEncoded(new byte[] {0x1B, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0}); // word64 bitmap: index 0
    w.writeBreak();
    var back =
        assertInstanceOf(
            DemoLeiosFetch.BlockTxsRequest.class, DemoLeiosFetch.decode(w.toByteArray()));
    assertEquals(List.of(0), DemoLeiosFetch.selectedIndices(back.bitmaps()));
  }

  @Test
  void blockTxsRoundTrips() {
    var msg =
        new DemoLeiosFetch.BlockTxs(
            new DemoPoint(5, h(1)),
            List.of(new DemoLeiosFetch.ChunkBitmap(0, 0b101L)),
            List.of(new byte[] {1, 2, 3}, new byte[] {4, 5}));
    var back = assertInstanceOf(DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(msg.encode()));
    assertEquals(2, back.txs().size());
    assertArrayEquals(new byte[] {1, 2, 3}, back.txs().get(0));
    assertEquals(0b101L, back.bitmaps().get(0).bitmap());
  }

  @Test
  void encodesEbBodyTheTestnetWayWithMinimalWidthSizes() {
    // One entry { (0x01 * 32) => 5 } → encodeMapLen(1)=0xa1, encodeBytes(32)=0x5820 + 32×0x01,
    // encodeWord32(5)=0x05 — MINIMAL, one byte. cborg's encodeWord32 is `Encoding . TkWord`, which
    // wordMP renders at 1/2/3/5 bytes by magnitude; there is no TkWord32 and no fixed-width form.
    // This test previously asserted 0x1a 00 00 00 05 and was wrong: see the (-) regression below.
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0x01);
    var block = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(hash, 5)));
    byte[] body = block.ebBytes();
    byte[] expected = new byte[1 + 2 + 32 + 1];
    expected[0] = (byte) 0xa1; // map(1)
    expected[1] = 0x58; // bytes, 1-byte length follows
    expected[2] = 0x20; // length 32
    java.util.Arrays.fill(expected, 3, 35, (byte) 0x01);
    expected[35] = 0x05; // minimal uint: the value itself, no header
    assertArrayEquals(expected, body, "EB body must match the testnet encodeLeiosEb byte-for-byte");
    assertEquals(32, block.computeEbHash().length);
  }

  @Test
  @DisplayName("(-) a fixed 4-byte word32 size must never come back — it forks the EB hash")
  void ebBodyMustNotUseFixedWidthSizes() {
    // The regression this pins cost us every forged EB: writing 0x1a + 4 bytes for a size that
    // cborg renders in one produced an EB hash no Haskell node could reproduce, and upstream's
    // client calls `error` on a hash mismatch, tearing down the connection. It was invisible in
    // our own fleet because bean hashed verbatim bytes on BOTH ends and so agreed with itself.
    var refs = List.of(new DemoLeiosFetch.TxRef(h(1), 5));
    byte[] body = new DemoLeiosFetch.Block(refs).ebBytes();
    assertEquals(36, body.length, "minimal encoding is 36 bytes; the fixed-width bug made it 40");
    assertNotEquals(
        0x1a, body[35] & 0xff, "byte 35 must be the size itself, never the uint32 header 0x1a");
    // The exact wrong hash the fixed-width encoder produced for this input, pinned so that a
    // reintroduction fails loudly here rather than silently on the network.
    assertNotEquals(
        "e6480c787fa1",
        HexFormat.of().formatHex(new DemoLeiosFetch.Block(refs).computeEbHash()).substring(0, 12));
  }

  @Test
  @DisplayName("(+) the EB hash follows upstream's rule: a re-encode, independent of wire bytes")
  void ebHashIsAReEncodeNotTheBytesReceived() {
    // hashLeiosEb = hashWith id . serialize' . encodeLeiosEb, over a LeiosEb that is a bare
    // Vector (TxHash, BytesSize) with NO byte provenance — no Annotator, no byte span. So the
    // hash is a function of the decoded pairs alone and the received bytes are discarded.
    // Bean must inherit that, which means a body that arrives NON-minimally encoded still hashes
    // to the announced value. Hashing verbatim bytes agreed with upstream only by coincidence,
    // for as long as every sender happened to be minimal.
    var refs = List.of(new DemoLeiosFetch.TxRef(h(7), 5));
    var canonical = new DemoLeiosFetch.Block(refs);
    // The same EB, carried with the OLD fixed-width bytes a legacy sender would emit.
    byte[] legacy = new byte[40];
    legacy[0] = (byte) 0xa1;
    legacy[1] = 0x58;
    legacy[2] = 0x20;
    System.arraycopy(h(7), 0, legacy, 3, 32);
    legacy[35] = 0x1a;
    legacy[39] = 0x05;
    var asReceived = new DemoLeiosFetch.Block(refs, legacy);
    assertFalse(
        java.util.Arrays.equals(canonical.ebBytes(), asReceived.ebBytes()), "bytes differ...");
    assertArrayEquals(
        canonical.computeEbHash(),
        asReceived.computeEbHash(),
        "...but the hash must not: it is taken over the re-encode, not the bytes received");
  }

  @Test
  @DisplayName("(+) the encoded body length equals the announced size at every width boundary")
  void bodyLengthAgreesWithAnnouncedSize() {
    // announcedEbSize (upstream leiosEbBytesSize) and the wire body must agree by construction,
    // since a peer checks the announced size BEFORE the hash. Under the fixed-width bug they
    // disagreed for every size below 65536 — the two were computed off different width tables.
    for (long size : new long[] {0, 23, 24, 255, 256, 65_535, 65_536, 1_000_000}) {
      var refs = List.of(new DemoLeiosFetch.TxRef(h(2), size));
      assertEquals(
          DemoLeiosFetch.announcedEbSize(refs),
          new DemoLeiosFetch.Block(refs).ebBytes().length,
          "announced size and body length must agree for txSize=" + size);
    }
  }

  @Test
  void announcedEbSizeMatchesTheUpstreamStructuredFormula() {
    // leiosEbBytesSize = cborIntBytesSize(n) + Σ(34 + cborIntBytesSize(size)) — MINIMAL int widths
    // (1/2/3/5), NOT the fixed-word32 wire-body length. Goldens across the width boundaries:
    // one ref of size 23 (1-byte int): 1 + (34 + 1) = 36.
    assertEquals(36, DemoLeiosFetch.announcedEbSize(List.of(new DemoLeiosFetch.TxRef(h(1), 23))));
    // one ref of size 255 (2-byte int): 1 + (34 + 2) = 37.
    assertEquals(37, DemoLeiosFetch.announcedEbSize(List.of(new DemoLeiosFetch.TxRef(h(1), 255))));
    // one ref of size 65_535 (3-byte int): 1 + (34 + 3) = 38.
    assertEquals(
        38, DemoLeiosFetch.announcedEbSize(List.of(new DemoLeiosFetch.TxRef(h(1), 65_535))));
    // one ref of size 65_536 (5-byte int): 1 + (34 + 5) = 40.
    assertEquals(
        40, DemoLeiosFetch.announcedEbSize(List.of(new DemoLeiosFetch.TxRef(h(1), 65_536))));
    // 30 refs of size 100 each (map len 30 → 2-byte head): 2 + 30·(34 + 2) = 1082 — and it
    // DIFFERS from the fixed-width wire body (2-byte map head + 30·(34 + 5) = 1172), pinning
    // the distinction.
    java.util.List<DemoLeiosFetch.TxRef> refs = new java.util.ArrayList<>();
    for (int i = 0; i < 30; i++) {
      refs.add(new DemoLeiosFetch.TxRef(h(i), 100));
    }
    assertEquals(1082, DemoLeiosFetch.announcedEbSize(refs));
    // ...and the wire body now AGREES, where the fixed-width encoder made it 1172. The old value
    // was pinned here as a deliberate "distinction"; it was in fact the bug.
    assertEquals(1082, new DemoLeiosFetch.Block(refs).ebBytes().length);
  }
}
