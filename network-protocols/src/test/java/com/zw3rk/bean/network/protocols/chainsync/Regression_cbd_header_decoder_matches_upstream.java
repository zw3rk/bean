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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields): the network header decoder
 * read byte strings with the lenient shared reader, five fields with {@code skipValue()}, and no
 * size, type or range check, so it accepted header bytes the Haskell header decoder refuses.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code libs/cardano-protocol/.../Praos/
 * BlockHeader.hs:204-226}; decoder primitives {@code Decoding/Decoder.hs:358-366}, {@code
 * DecCBOR.hs:619-644}; {@code Version.hs:63}): a Conway header is read at decoder version 9, where
 * a byte string is definite only and {@code vrf_result} is a definite array; every key, hash and
 * signature has an exact size; the body size and protocol minor are {@code Word32}; the protocol
 * major is at most {@code MaxVersion} (13). A Dijkstra header is read at version 12, where chunked
 * strings and a record {@code vrf_result} are accepted, the VRF output is exactly 64 bytes, and the
 * outer and body forms are those of the Leios consensus decoder ({@code 7db3f7c0}, {@code
 * Protocol/Praos/Header.hs:249-298}).
 *
 * <p>Every input is built here from the rule's shape. A test names the dataset sample it mirrors by
 * id only.
 */
final class Regression_cbd_header_decoder_matches_upstream {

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

  /** A chunked (indefinite-length) byte string of n bytes, in two chunks. */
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

  /** A mutable header_body field list; index = CDDL field number, a valid Conway header. */
  private static List<byte[]> fields(int vrfOutputSize) {
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1)); // 0 block_number
    f.add(uint(5000)); // 1 slot
    f.add(bstr(32)); // 2 prev_hash
    f.add(bstr(32)); // 3 issuer_vkey
    f.add(bstr(32)); // 4 vrf_vkey
    f.add(array(false, bstr(vrfOutputSize), bstr(80))); // 5 vrf_result
    f.add(uint(4)); // 6 block_body_size
    f.add(bstr(32)); // 7 block_body_hash
    f.add(array(false, bstr(32), uint(0), uint(0), bstr(64))); // 8 operational_cert
    f.add(array(false, uint(10), uint(0))); // 9 protocol_version
    return f;
  }

  private static byte[] header(List<byte[]> fields, byte[] signature, boolean indefiniteBody) {
    return array(false, array(indefiniteBody, fields.toArray(byte[][]::new)), signature);
  }

  private static byte[] conway(List<byte[]> fields) {
    return header(fields, bstr(448), false);
  }

  private static byte[] decodeFails(byte[] header, int era, String why) {
    assertThrows(
        RuntimeException.class, () -> decode(header, era), "the Haskell decoder refuses " + why);
    return header;
  }

  private static BlockHeader decode(byte[] header, int era) {
    return era == BlockHeader.CONWAY_ERA
        ? BlockHeader.decodeConway(header)
        : BlockHeader.decodeDijkstra(header);
  }

  private static void refusedConway(byte[] header, String why) {
    decodeFails(header, BlockHeader.CONWAY_ERA, why);
  }

  private static void acceptedConway(byte[] header, String what) {
    assertDoesNotThrow(() -> decode(header, BlockHeader.CONWAY_ERA), what);
  }

  private static void refusedDijkstra(byte[] header, String why) {
    decodeFails(header, BlockHeader.DIJKSTRA_ERA, why);
  }

  private static void acceptedDijkstra(byte[] header, String what) {
    assertDoesNotThrow(() -> decode(header, BlockHeader.DIJKSTRA_ERA), what);
  }

  private static byte[] with(List<byte[]> base, int index, byte[] replacement) {
    List<byte[]> f = new ArrayList<>(base);
    f.set(index, replacement);
    return conway(f);
  }

  // ───────────────────── (+) the control and the forms Haskell accepts (Conway) ─────────────────

  @Test
  void theCanonicalConwayHeaderIsAccepted() {
    BlockHeader h = decode(conway(fields(64)), BlockHeader.CONWAY_ERA);
    assertEquals(1, h.blockNo());
    assertEquals(5000, h.slot());
    assertEquals(4, h.bodySize());
    assertEquals(10, h.protocolMajor());
  }

  @Test
  void aSlotWithANineByteHeadIsAccepted() {
    // Word64 accepts any head width (cborg Read.hs, no canonical check): the same value, longer.
    byte[] nineByteHead =
        enc(w -> w.writeEncoded(new byte[] {0x1b, 0, 0, 0, 0, 0, 0, 0x13, (byte) 0x88}));
    BlockHeader h = decode(with(fields(64), 1, nineByteHead), BlockHeader.CONWAY_ERA);
    assertEquals(5000, h.slot());
  }

  @Test
  void headerBodyOperationalCertAndProtocolVersionMayBeIndefiniteRecords() {
    // decodeRecordNamed takes a definite array of exactly N or an indefinite one with N items.
    List<byte[]> f = fields(64);
    f.set(8, array(true, bstr(32), uint(0), uint(0), bstr(64)));
    f.set(9, array(true, uint(10), uint(0)));
    acceptedConway(header(f, bstr(448), true), "indefinite body, ocert and protocol_version");
    acceptedConway(
        array(true, array(false, f.toArray(byte[][]::new)), bstr(448)), "indefinite header");
  }

  @Test
  void aThreeByteVrfOutputIsAcceptedBelowVersion12() {
    // OutputVRF is any length below decoder version 12 (DecCBOR.hs:619-629).
    acceptedConway(conway(fields(3)), "a 3-byte VRF output at version 9");
  }

  // ─────────────────── (−) Conway: what the Haskell decoder refuses at version 9 ─────────────────

  @Test
  void aChunkedByteStringIsRefusedInEveryTypedPosition() {
    // Mirrors conway:header/invalid-zap-0/00001-56f2f2e4c1c116eb and
    // conway:header_body/invalid-zap-0/00001-e314a167598822df (chunked issuer_vkey): below decoder
    // version 12 decodeBytes is definite only (Decoder.hs:358-363).
    List<byte[]> f = fields(64);
    refusedConway(with(f, 2, chunked(32)), "a chunked prev_hash");
    refusedConway(with(f, 3, chunked(32)), "a chunked issuer_vkey");
    refusedConway(with(f, 4, chunked(32)), "a chunked vrf_vkey");
    refusedConway(with(f, 5, array(false, chunked(64), bstr(80))), "a chunked VRF output");
    refusedConway(with(f, 5, array(false, bstr(64), chunked(80))), "a chunked VRF proof");
    refusedConway(with(f, 7, chunked(32)), "a chunked block_body_hash");
    refusedConway(
        with(f, 8, array(false, chunked(32), uint(0), uint(0), bstr(64))), "a chunked hot_vkey");
    refusedConway(
        with(f, 8, array(false, bstr(32), uint(0), uint(0), chunked(64))), "a chunked ocert sigma");
    refusedConway(header(f, chunked(448), false), "a chunked body_signature");
  }

  @Test
  void anIndefiniteVrfResultIsRefusedBelowVersion12() {
    // enforceSize "CertifiedVRF" 2 below 12 (DecCBOR.hs:632-644): a definite array only.
    refusedConway(with(fields(64), 5, array(true, bstr(64), bstr(80))), "an indefinite vrf_result");
  }

  @Test
  void everyFixedSizeFieldOneByteShortIsRefused() {
    List<byte[]> f = fields(64);
    refusedConway(with(f, 2, bstr(31)), "a 31-byte prev_hash");
    refusedConway(with(f, 3, bstr(31)), "a 31-byte issuer_vkey");
    refusedConway(with(f, 4, bstr(31)), "a 31-byte vrf_vkey");
    refusedConway(with(f, 5, array(false, bstr(64), bstr(79))), "a 79-byte VRF proof");
    refusedConway(with(f, 7, bstr(31)), "a 31-byte block_body_hash");
    refusedConway(
        with(f, 8, array(false, bstr(31), uint(0), uint(0), bstr(64))), "a 31-byte hot_vkey");
    refusedConway(
        with(f, 8, array(false, bstr(32), uint(0), uint(0), bstr(63))), "a 63-byte ocert sigma");
    refusedConway(header(f, bstr(447), false), "a 447-byte body_signature");
    // And one byte too long.
    refusedConway(with(f, 3, bstr(33)), "a 33-byte issuer_vkey");
    refusedConway(header(f, bstr(449), false), "a 449-byte body_signature");
  }

  @Test
  void aWrongTypeForATypedFieldIsRefused() {
    List<byte[]> f = fields(64);
    refusedConway(with(f, 4, uint(7)), "a uint where vrf_vkey belongs");
    refusedConway(
        with(f, 8, array(false, bstr(32), uint(0), enc(CborWriter::writeNull), bstr(64))),
        "a null kes_period");
    refusedConway(with(f, 8, array(false, uint(5), uint(0), uint(0), bstr(64))), "a uint hot_vkey");
  }

  @Test
  void blockBodySizeAndProtocolVersionAreRangeChecked() {
    List<byte[]> f = fields(64);
    refusedConway(with(f, 6, uint(1L << 32)), "block_body_size 2^32 (Word32)");
    acceptedConway(with(f, 6, uint((1L << 32) - 1)), "block_body_size 2^32-1");
    refusedConway(
        with(f, 9, array(false, uint(14), uint(0))), "protocol major 14 (MaxVersion is 13)");
    acceptedConway(with(f, 9, array(false, uint(13), uint(0))), "protocol major 13");
    refusedConway(
        with(f, 9, array(false, uint(10), uint(1L << 32))), "protocol minor 2^32 (Word32)");
    acceptedConway(
        with(f, 9, array(false, uint(10), uint((1L << 32) - 1))), "protocol minor 2^32-1");
  }

  // ─────────────────────────── Dijkstra: read at decoder version 12 ───────────────────────────

  private static byte[] dijkstra(List<byte[]> fields, byte[] signature) {
    return array(false, array(false, fields.toArray(byte[][]::new)), signature);
  }

  private static List<byte[]> leios(List<byte[]> base, byte[] certified, byte[] announcement) {
    List<byte[]> f = new ArrayList<>(base);
    f.add(certified);
    f.add(announcement);
    return f;
  }

  private static byte[] bool(boolean b) {
    return enc(w -> w.writeBool(b));
  }

  private static final byte[] NIL = enc(CborWriter::writeNull);

  @Test
  void aDijkstraHeaderAcceptsChunkedStringsAndARecordVrfResult() {
    // Mirrors dijkstra:header/invalid-zap-0/00001-20608d069f590575: from decoder version 12 a byte
    // string may be chunked and vrf_result is a record (the ledger and the Leios consensus type
    // both read it so).
    List<byte[]> f = fields(64);
    f.set(3, chunked(32));
    f.set(5, array(true, bstr(64), bstr(80)));
    acceptedDijkstra(dijkstra(f, chunked(448)), "chunked strings and an indefinite vrf_result");
  }

  @Test
  void aDijkstraVrfOutputMustBeExactly64Bytes() {
    // OutputVRF is exactly 64 bytes from decoder version 12 (DecCBOR.hs:619-629).
    refusedDijkstra(dijkstra(fields(63), bstr(448)), "a 63-byte VRF output at version 12");
    acceptedDijkstra(dijkstra(fields(64), bstr(448)), "a 64-byte VRF output at version 12");
  }

  @Test
  void aDijkstraHeaderBodyIsDefiniteOnly() {
    // The Leios consensus decoder reads header_body with decodeListLen ("TODO: support indef
    // length lists", Protocol/Praos/Header.hs:250-266). Mirrors
    // dijkstra:header_body/invalid-zap-0/00001-866343f86ee655a0.
    refusedDijkstra(
        header(fields(64), bstr(448), true), "an indefinite-length 10-field header_body");
    refusedDijkstra(
        header(leios(fields(64), bool(false), NIL), bstr(448), true),
        "an indefinite-length 12-field header_body");
  }

  @Test
  void aDijkstraOuterHeaderIsTheRecDForm() {
    // RecD checks the count (or the break) before the fields (Coders.hs:482 at d93c6546): `82 body
    // sig` and `9f ff body sig` decode; `9f body sig ff` does not.
    byte[] body = array(false, fields(64).toArray(byte[][]::new));
    byte[] sig = bstr(448);
    acceptedDijkstra(array(false, body, sig), "82 body sig");
    CborWriter quirk = new CborWriter().writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff});
    byte[] breakFirst = quirk.writeEncoded(body).writeEncoded(sig).toByteArray();
    BlockHeader h = decode(breakFirst, BlockHeader.DIJKSTRA_ERA);
    assertArrayEquals(breakFirst, h.rawHeader(), "the header bytes are all of 9f ff body sig");
    refusedDijkstra(array(true, body, sig), "9f body sig ff");
  }

  @Test
  void theLeiosAnnouncementIsADefinitePairWithADefiniteHash() {
    List<byte[]> base = fields(64);
    byte[] pair = array(false, bstr(32), uint(7));
    acceptedDijkstra(dijkstra(leios(base, bool(true), pair), bstr(448)), "a 32-byte announcement");
    acceptedDijkstra(dijkstra(leios(base, bool(false), NIL), bstr(448)), "a nil announcement");
    // Plain cborg decodeBytes for the hash: any length, but never chunked (LeiosDemoTypes.hs:159).
    acceptedDijkstra(
        dijkstra(leios(base, bool(false), array(false, bstr(31), uint(7))), bstr(448)),
        "a 31-byte announced hash");
    refusedDijkstra(
        dijkstra(leios(base, bool(false), array(false, chunked(32), uint(7))), bstr(448)),
        "a chunked announced hash");
    refusedDijkstra(
        dijkstra(leios(base, bool(false), array(true, bstr(32), uint(7))), bstr(448)),
        "an indefinite announcement");
    refusedDijkstra(
        dijkstra(leios(base, bool(false), array(false, bstr(32), uint(1L << 32))), bstr(448)),
        "an announced size 2^32 (Word32)");
  }

  @Test
  void aDefiniteTwelveFieldBodyDecodesAtTheConwayVersion() {
    // Magic-164 history guard, not a mainnet rule: the Conway-era blocks of the Leios testnet carry
    // a 12-field header_body (the Leios node decodes them with its consensus header type), so the
    // Conway reader keeps admitting a definite 12-field body. The mainnet Praos.Header
    // (Praos/BlockHeader.hs:204-217 at a8202cd7) refuses it; a per-network header profile is the
    // owner decision recorded in the T2-D report (8.2).
    byte[] twelve = conway(leios(fields(64), bool(false), NIL));
    acceptedConway(twelve, "a definite 12-field body at the Conway version");
  }

  @Test
  void aProtocolMinorUpToWord32MaxIsAcceptedInADijkstraHeader() {
    List<byte[]> f = leios(fields(64), bool(false), NIL);
    f.set(9, array(false, uint(12), uint(1L << 31)));
    BlockHeader h = decode(dijkstra(f, bstr(448)), BlockHeader.DIJKSTRA_ERA);
    assertEquals(1L << 31, h.protocolMinor());
  }

  @Test
  void theStrictSizesAlsoHoldInDijkstra() {
    List<byte[]> f = fields(64);
    f.set(3, bstr(31));
    refusedDijkstra(dijkstra(f, bstr(448)), "a 31-byte issuer_vkey");
    f = fields(64);
    f.set(9, array(false, uint(14), uint(0)));
    refusedDijkstra(dijkstra(f, bstr(448)), "protocol major 14");
    f = fields(64);
    f.set(6, uint(1L << 32));
    refusedDijkstra(dijkstra(f, bstr(448)), "block_body_size 2^32");
  }

  @Test
  void decodeOfTheChainSyncFormUsesTheSameReader() {
    // [era, #6.24(header)] — the wire form; a chunked issuer_vkey is refused in a Conway header
    // and taken in a Dijkstra one, exactly as through decodeConway / decodeDijkstra.
    List<byte[]> f = fields(64);
    byte[] viaChunked = with(f, 3, chunked(32));
    byte[] conwayWire = wire(BlockHeader.CONWAY_ERA, viaChunked);
    assertThrows(CborException.class, () -> BlockHeader.decode(conwayWire));
    byte[] dijkstraWire = wire(BlockHeader.DIJKSTRA_ERA, viaChunked);
    assertDoesNotThrow(() -> BlockHeader.decode(dijkstraWire));
  }

  private static byte[] wire(int era, byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(header)
        .toByteArray();
  }
}
