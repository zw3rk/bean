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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Header;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 batch 5): the header codec per Leios generation. Under {@code rc-2026w41} each era has
 * its own header type (ouroboros-consensus {@code 5cc95f4c} {@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/HFEras.hs:81-85}: Conway runs
 * {@code Praos}, Dijkstra runs {@code Praos2}):
 *
 * <ul>
 *   <li>Conway is the ledger's {@code Praos.Header}: {@code decodeRecordNamed "HeaderBody" (const
 *       10)} (cardano-ledger {@code a8202cd7f3} and {@code 505fa722} {@code
 *       libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:204-226}); the 12-field
 *       form bean read for the w35/w36 Leios node is no longer read;
 *   <li>Dijkstra is the ledger's {@code Leios.Header} ({@code 505fa722} {@code
 *       libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:308-344}): the header and
 *       its body are {@code decodeRecordNamed} records of exactly 2 and 12, definite or indefinite;
 *       field 10 is {@code BlockHeaderVersionInfo} ({@code Word32}, {@code Word32}, "neither field
 *       is validated upon decoding", {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 *       Block.hs:147-166}); field 12 is {@code EbReferencesAnnouncement}, a record of a {@code
 *       SafeHash} and a {@code Word32} ({@code Block.hs:168-189}), the hash read by {@code
 *       PackedBytes 32} over the versioned {@code decodeBytes} ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:555-561}, {@code
 *       Decoding/Decoder.hs:358-363}); the KES signature covers the original body bytes ({@code
 *       Leios/BlockHeader.hs:164-165}).
 * </ul>
 *
 * <p>The two upstream goldens are the w41 consensus golden headers ({@code
 * ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Conway} and {@code
 * Header_Dijkstra} at {@code 5cc95f4c}, Apache-2.0, vendored under {@code
 * src/test/resources/golden/ouroboros-consensus-5cc95f4c}). Every other input is built here from
 * the rule's shape. {@link Rules#UP_TO_W36} stays as it was: the existing header tests are its
 * oracle.
 */
final class Regression_lf4_w41_header_codec {

  private static final int CONWAY = BlockHeader.CONWAY_ERA;
  private static final int DIJKSTRA = BlockHeader.DIJKSTRA_ERA;

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(Rules.UP_TO_W36);
  }

  // ───────────────────────────────────────── builders ─────────────────────────────────────────

  private static byte[] bs(int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (i + 1);
    }
    return a;
  }

  private static byte[] enc(Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  private static byte[] bstr(int n) {
    return enc(w -> w.writeBytes(bs(n)));
  }

  private static byte[] chunked(int n) {
    byte[] a = bs(n);
    int cut = n / 2;
    CborWriter w = new CborWriter().writeEncoded(new byte[] {0x5f});
    w.writeBytes(java.util.Arrays.copyOfRange(a, 0, cut));
    w.writeBytes(java.util.Arrays.copyOfRange(a, cut, n));
    return w.writeBreak().toByteArray();
  }

  private static byte[] uint(long v) {
    return enc(w -> w.writeUInt(v));
  }

  private static byte[] bool(boolean b) {
    return enc(w -> w.writeBool(b));
  }

  private static final byte[] NIL = enc(CborWriter::writeNull);

  private static byte[] array(boolean indefinite, byte[]... items) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(items.length);
    }
    for (byte[] i : items) {
      w.writeEncoded(i);
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /** The ten Praos fields; the VRF output is 64 bytes so it is valid at version 9 and 12. */
  private static List<byte[]> ten(long major) {
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1)); // 0 block_number
    f.add(uint(5000)); // 1 slot
    f.add(bstr(32)); // 2 prev_hash
    f.add(bstr(32)); // 3 issuer_vkey
    f.add(bstr(32)); // 4 vrf_vkey
    f.add(array(false, bstr(64), bstr(80))); // 5 vrf_result
    f.add(uint(4)); // 6 block_body_size
    f.add(bstr(32)); // 7 block_body_hash
    f.add(array(false, bstr(32), uint(0), uint(0), bstr(64))); // 8 operational_cert
    f.add(array(false, uint(major), uint(0))); // 9 protocol_version / header_version_info
    return f;
  }

  /** The twelve Leios fields: {@link #ten} plus the certificate bit and the announcement. */
  private static List<byte[]> twelve(long major, byte[] announcement) {
    List<byte[]> f = ten(major);
    f.add(bool(false)); // 10 block_body_contains_leios_cert
    f.add(announcement); // 11 eb_references_announcement
    return f;
  }

  private static byte[] announcement(byte[] hash) {
    return array(false, hash, uint(123));
  }

  private static byte[] body(boolean indefinite, List<byte[]> fields) {
    return array(indefinite, fields.toArray(byte[][]::new));
  }

  private static byte[] header(byte[] body) {
    return array(false, body, bstr(448));
  }

  private static byte[] header(List<byte[]> fields) {
    return header(body(false, fields));
  }

  private static Header read(byte[] header, int era, Rules rules) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    Header h = PraosHeaderCodec.read(r, era, rules);
    assertEquals(header.length, r.position(), "the header is the whole input");
    return h;
  }

  private static void refused(byte[] header, int era, Rules rules, String why) {
    assertThrows(CborException.class, () -> read(header, era, rules), why);
  }

  // ─────────────────────────────── the upstream w41 goldens ──────────────────────────────────

  private static byte[] golden(String name) throws IOException {
    String path = "/golden/ouroboros-consensus-5cc95f4c/CardanoNodeToNodeVersion2/" + name;
    try (InputStream in = Regression_lf4_w41_header_codec.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("golden " + path + " not found");
      }
      return in.readAllBytes();
    }
  }

  /** {@code [era, #6.24(header)]}: the era index and the header bytes. */
  private record Ns8(int era, byte[] header) {}

  private static Ns8 unwrap(byte[] ns8) {
    CborReader r = new CborReader(MemorySegment.ofArray(ns8));
    assertEquals(2, r.readArrayHeader());
    int era = (int) r.readUInt();
    MemorySegment inner = r.readCborInCbor();
    return new Ns8(era, inner.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  @Test
  void theUpstreamW41DijkstraGoldenDecodesUnderW41() throws IOException {
    Ns8 ns8 = unwrap(golden("Header_Dijkstra"));
    assertEquals(DIJKSTRA, ns8.era());
    Header h = read(ns8.header(), DIJKSTRA, Rules.W41);
    assertTrue(h.twelveFields());
    assertEquals(3, h.blockNo());
    assertEquals(9, h.slot());
    assertEquals(2345, h.bodySize());
    assertEquals(2, h.protocolMajor(), "header_version_info [2, 0]");
    assertEquals(0, h.protocolMinor());
    assertFalse(h.leiosCertified());
    assertEquals(
        "1ba8a78ded0243004b711e07ac9c0b165c295abfa23de51563b79ac99ec0287c",
        HexFormat.of().formatHex(h.announcedHash()));
    assertEquals(123, h.announcedSize());
    assertTrue(h.signedOverReceivedBody(), "a w41 Dijkstra body is signed as received");
    assertArrayEquals(ns8.header(), h.headerBytes());
  }

  @Test
  void theUpstreamW41ConwayGoldenDecodesUnderW41() throws IOException {
    Ns8 ns8 = unwrap(golden("Header_Conway"));
    assertEquals(CONWAY, ns8.era());
    Header h = read(ns8.header(), CONWAY, Rules.W41);
    assertFalse(h.twelveFields());
    assertEquals(3, h.blockNo());
    assertEquals(9, h.slot());
    assertEquals(2, h.protocolMajor());
    assertFalse(h.signedOverReceivedBody(), "a Conway body is signed as its re-encoding");
  }

  @Test
  void theUpstreamGoldensDecodeThroughTheChainSyncPathOnceW41IsInUse() throws IOException {
    PraosHeaderCodec.useRules(Rules.W41);
    BlockHeader dijkstra = BlockHeader.decode(golden("Header_Dijkstra"));
    assertTrue(dijkstra.isDijkstra());
    assertEquals(9, dijkstra.slot());
    assertTrue(dijkstra.hasLeiosHeaderExtension());
    BlockHeader conway = BlockHeader.decode(golden("Header_Conway"));
    assertTrue(conway.isConway());
    assertEquals(2345, conway.bodySize());
  }

  /**
   * The vendored goldens are the upstream files, pinned by the sha256 recorded from them, so this
   * runs on every host and needs no checkout: IntersectMBO/ouroboros-consensus {@code
   * ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Conway} and {@code
   * Header_Dijkstra} at {@code 5cc95f4caf294751318f8637ab2fb60d5de6eb29} (the vendoring README
   * records the same values).
   */
  @Test
  void theVendoredGoldensAreTheUpstreamFiles() throws Exception {
    assertEquals(
        "557650ca8e7d2e3312d0e62199b99b5d1633550b3e29b6be529020f5cf7c4eac",
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(golden("Header_Conway"))),
        "Header_Conway @ 5cc95f4c");
    assertEquals(
        "127bbb537d226f77d72560a08294ed0ac1ef6ff50d83e7da317809f189fba963",
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(golden("Header_Dijkstra"))),
        "Header_Dijkstra @ 5cc95f4c");
  }

  // ─────────────────────────── Conway: exactly 10 fields under w41 ───────────────────────────

  @Test
  void aTwelveFieldConwayHeaderIsRefusedUnderW41() {
    byte[] h = header(twelve(10, NIL));
    refused(h, CONWAY, Rules.W41, "Praos.HeaderBody is decodeRecordNamed (const 10)");
    refused(
        header(body(true, twelve(10, NIL))), CONWAY, Rules.W41, "an indefinite 12-item body too");
  }

  @Test
  void aTwelveFieldConwayHeaderIsStillReadUnderW36() {
    // The magic-164 history guard of the w35/w36 line, unchanged.
    Header h = read(header(twelve(10, NIL)), CONWAY, Rules.UP_TO_W36);
    assertTrue(h.twelveFields());
  }

  @Test
  void aTenFieldConwayHeaderDefiniteOrIndefiniteIsReadUnderW41() {
    assertFalse(read(header(ten(10)), CONWAY, Rules.W41).twelveFields());
    assertFalse(read(header(body(true, ten(10))), CONWAY, Rules.W41).twelveFields());
    assertFalse(
        read(array(true, body(false, ten(10)), bstr(448)), CONWAY, Rules.W41).twelveFields(),
        "the outer header is a decodeRecordNamed record too");
  }

  @Test
  void aConwayHeaderKeepsTheMaxVersionBoundUnderW41() {
    // Conway's field 10 is still ProtVer, whose major is a Version (MaxVersion = 13 at a8202cd7f3,
    // 505fa722 and cardano-ledger-conway-1.22.1.0, Binary/Version.hs:63).
    refused(header(ten(14)), CONWAY, Rules.W41, "a Conway protocol major 14");
    assertEquals(13, read(header(ten(13)), CONWAY, Rules.W41).protocolMajor());
  }

  // ────────────────────────── Dijkstra: exactly 12 fields under w41 ──────────────────────────

  @Test
  void aTenFieldDijkstraHeaderIsRefusedUnderW41() {
    refused(header(ten(12)), DIJKSTRA, Rules.W41, "Leios.HeaderBody is decodeRecordNamed (12)");
  }

  @Test
  void aTenFieldDijkstraHeaderIsStillReadUnderW36() {
    assertFalse(read(header(ten(12)), DIJKSTRA, Rules.UP_TO_W36).twelveFields());
  }

  @Test
  void anIndefiniteTwelveItemDijkstraBodyDecodesUnderW41() {
    byte[] body = body(true, twelve(12, announcement(bstr(32))));
    Header h = read(header(body), DIJKSTRA, Rules.W41);
    assertTrue(h.twelveFields());
    assertArrayEquals(body, h.bodyBytes(), "the body bytes are the item as received");
    refused(header(body(true, ten(12))), DIJKSTRA, Rules.W41, "an indefinite body of 10 items");
    List<byte[]> thirteen = twelve(12, NIL);
    thirteen.add(uint(0));
    refused(header(body(true, thirteen)), DIJKSTRA, Rules.W41, "an indefinite body of 13 items");
  }

  @Test
  void anIndefiniteDijkstraBodyIsStillRefusedUnderW36() {
    refused(
        header(body(true, twelve(12, NIL))),
        DIJKSTRA,
        Rules.UP_TO_W36,
        "the w36 consensus decoder is definite-only");
  }

  @Test
  void theDijkstraOuterHeaderIsADecodeRecordNamedRecordUnderW41() {
    byte[] body = body(false, twelve(12, NIL));
    byte[] sig = bstr(448);
    assertTrue(read(array(true, body, sig), DIJKSTRA, Rules.W41).twelveFields(), "9f body sig ff");
    byte[] breakFirst =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff})
            .writeEncoded(body)
            .writeEncoded(sig)
            .toByteArray();
    refused(breakFirst, DIJKSTRA, Rules.W41, "9f ff body sig is not a decodeRecordNamed record");
  }

  @Test
  void theDijkstraOuterHeaderStaysTheRecDFormUnderW36() {
    byte[] body = body(false, twelve(12, NIL));
    byte[] sig = bstr(448);
    refused(array(true, body, sig), DIJKSTRA, Rules.UP_TO_W36, "9f body sig ff under w36");
    byte[] breakFirst =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff})
            .writeEncoded(body)
            .writeEncoded(sig)
            .toByteArray();
    assertTrue(read(breakFirst, DIJKSTRA, Rules.UP_TO_W36).twelveFields());
  }

  // ─────────────────── field 10: header_version_info, no MaxVersion bound ────────────────────

  @Test
  void aDijkstraHeaderWithMajor14DecodesUnderW41() {
    assertEquals(14, read(header(twelve(14, NIL)), DIJKSTRA, Rules.W41).protocolMajor());
    assertEquals(
        0xFFFF_FFFFL,
        read(header(twelve(0xFFFF_FFFFL, NIL)), DIJKSTRA, Rules.W41).protocolMajor(),
        "the highest Word32");
    refused(header(twelve(1L << 32, NIL)), DIJKSTRA, Rules.W41, "a major above Word32");
  }

  @Test
  void aDijkstraHeaderWithMajor14IsRefusedUnderW36() {
    refused(header(twelve(14, NIL)), DIJKSTRA, Rules.UP_TO_W36, "ProtVer major 14 > MaxVersion");
  }

  // ──────────────── field 12: eb_references_announcement, a hash of 32 bytes ─────────────────

  @Test
  void theAnnouncementHashIsExactly32BytesUnderW41() {
    Header h = read(header(twelve(12, announcement(bstr(32)))), DIJKSTRA, Rules.W41);
    assertEquals(32, h.announcedHash().length);
    assertEquals(123, h.announcedSize());
    refused(header(twelve(12, announcement(bstr(31)))), DIJKSTRA, Rules.W41, "a 31-byte SafeHash");
    refused(header(twelve(12, announcement(bstr(33)))), DIJKSTRA, Rules.W41, "a 33-byte SafeHash");
    // decodeBytes at decoder version 12 joins a chunked string; PackedBytes 32 then checks it.
    Header chunk = read(header(twelve(12, announcement(chunked(32)))), DIJKSTRA, Rules.W41);
    assertArrayEquals(bs(32), chunk.announcedHash());
    // EbReferencesAnnouncement is a decodeRecordNamed record: the indefinite form decodes.
    byte[] indefinite = array(true, bstr(32), uint(123));
    Header rec = read(header(twelve(12, indefinite)), DIJKSTRA, Rules.W41);
    assertArrayEquals(indefinite, rec.announcementRaw());
    refused(
        header(twelve(12, array(false, bstr(32), uint(1L << 32)))),
        DIJKSTRA,
        Rules.W41,
        "a size above Word32");
  }

  @Test
  void theAnnouncementStaysTheW36ShapeUnderW36() {
    // The w36 consensus EbAnnouncement: a definite pair, the hash any length but definite.
    assertEquals(
        31,
        read(header(twelve(12, announcement(bstr(31)))), DIJKSTRA, Rules.UP_TO_W36)
            .announcedHash()
            .length);
    refused(
        header(twelve(12, announcement(chunked(32)))),
        DIJKSTRA,
        Rules.UP_TO_W36,
        "a chunked hash under w36");
    refused(
        header(twelve(12, array(true, bstr(32), uint(123)))),
        DIJKSTRA,
        Rules.UP_TO_W36,
        "an indefinite announcement under w36");
  }

  // ──────────────────────── what the KES signature covers, per header ─────────────────────────

  @Test
  void onlyAW41DijkstraHeaderIsSignedOverItsReceivedBody() {
    assertTrue(read(header(twelve(12, NIL)), DIJKSTRA, Rules.W41).signedOverReceivedBody());
    assertFalse(read(header(ten(10)), CONWAY, Rules.W41).signedOverReceivedBody());
    assertFalse(read(header(twelve(12, NIL)), DIJKSTRA, Rules.UP_TO_W36).signedOverReceivedBody());
    assertFalse(read(header(ten(10)), CONWAY, Rules.UP_TO_W36).signedOverReceivedBody());
  }

  // ──────────────────────────── the process rules select the reader ──────────────────────────

  @Test
  void theProcessReadsUpToW36UntilTheBootSetsW41() {
    byte[] twelveFieldConway = header(twelve(10, NIL));
    assertSame(Rules.UP_TO_W36, PraosHeaderCodec.rules());
    assertEquals(10, BlockHeader.decodeConway(twelveFieldConway).protocolMajor());
    PraosHeaderCodec.useRules(Rules.W41);
    assertSame(Rules.W41, PraosHeaderCodec.rules());
    assertThrows(CborException.class, () -> BlockHeader.decodeConway(twelveFieldConway));
    assertThrows(IllegalArgumentException.class, () -> PraosHeaderCodec.useRules(null));
  }
}
