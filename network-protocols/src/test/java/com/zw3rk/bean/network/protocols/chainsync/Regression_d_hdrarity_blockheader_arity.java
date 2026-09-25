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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-HDRARITY</b>), network half: {@link BlockHeader} read every
 * header field positionally and discarded each declared array count, so a header with a field
 * appended inside the KES-signed {@code header_body} decoded as if it were well-formed. The (−)
 * vectors below are built from a <b>real</b> magic-164 header, changed in exactly one arity, so
 * they differ from a canonical header only in the property under test. The (+) half decodes every
 * real header and block fixture in this module, in all three header generations bean sees on
 * magic-164: the 10-field Praos form, the 12-field Leios form, and the ns8 ChainSync wrapper.
 *
 * <p>The ns8 wrapper {@code [eraIndex, header]} is now a definite pair: upstream's {@code decodeNS}
 * is {@code enforceSize "decodeNS" 2} (ouroboros-consensus {@code
 * HardFork/Combinator/Serialisation/Common.hs:417-420}).
 */
final class Regression_d_hdrarity_blockheader_arity {

  private static byte[] resource(String path) throws IOException {
    try (InputStream in = Regression_d_hdrarity_blockheader_arity.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] raw(CborReader r) {
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /** The real 12-field header (nil announcement), unwrapped from its ns8 fixture. */
  private static byte[] realHeader() throws IOException {
    return BlockHeader.decode(resource("/leios/hdr-w32-rb51905-ns8-nil-announcement.cbor"))
        .rawHeader();
  }

  /** The real header's header_body fields, and its KES signature, as raw items. */
  private record Parts(List<byte[]> fields, byte[] signature) {}

  private static Parts split(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    CborReader body = new CborReader(r.readRawItem());
    long n = body.readArrayHeader();
    List<byte[]> fields = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      fields.add(raw(body));
    }
    return new Parts(fields, raw(r));
  }

  private static byte[] header(long bodyArity, List<byte[]> fields, byte[] signature) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeArrayHeader(bodyArity);
    fields.forEach(w::writeEncoded);
    return w.writeEncoded(signature).toByteArray();
  }

  private static void assertRefused(byte[] header, String why) {
    assertThrows(RuntimeException.class, () -> BlockHeader.decodeDijkstra(header), why);
    assertThrows(RuntimeException.class, () -> BlockHeader.decodeConway(header), why);
  }

  // ─────────────────────────────── (−) one arity changed ───────────────────────────────

  @Test
  void aRealHeaderWithAThirteenthFieldIsRefused() throws IOException {
    Parts p = split(realHeader());
    assertEquals(12, p.fields().size(), "the fixture is the 12-field generation");
    List<byte[]> thirteen = new ArrayList<>(p.fields());
    thirteen.add(new byte[] {0x07});
    assertRefused(header(13, thirteen, p.signature()), "a 13-field header_body");
  }

  @Test
  void aRealHeaderWithAnEleventhFieldIsRefused() throws IOException {
    Parts p = split(realHeader());
    List<byte[]> eleven = new ArrayList<>(p.fields().subList(0, 10));
    eleven.add(new byte[] {0x07});
    assertRefused(header(11, eleven, p.signature()), "an 11-field header_body");
  }

  @Test
  void aRealHeaderWithAThreeElementProtocolVersionIsRefused() throws IOException {
    Parts p = split(realHeader());
    CborReader pv = new CborReader(MemorySegment.ofArray(p.fields().get(9)));
    pv.readArrayHeader();
    byte[] major = raw(pv);
    byte[] minor = raw(pv);
    List<byte[]> fields = new ArrayList<>(p.fields());
    fields.set(
        9,
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(major)
            .writeEncoded(minor)
            .writeUInt(7)
            .toByteArray());
    assertRefused(header(12, fields, p.signature()), "a 3-element protocol_version");
  }

  @Test
  void aRealHeaderWithATrailingItemAfterTheSignatureIsRefused() throws IOException {
    Parts p = split(realHeader());
    CborWriter w = new CborWriter().writeArrayHeader(3).writeArrayHeader(12);
    p.fields().forEach(w::writeEncoded);
    byte[] three = w.writeEncoded(p.signature()).writeUInt(7).toByteArray();
    assertRefused(three, "[header_body, body_signature, extra]");
  }

  @Test
  void anNs8WrapperThatIsNotADefinitePairIsRefused() throws IOException {
    byte[] header = realHeader();
    byte[] triple =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(BlockHeader.DIJKSTRA_ERA)
            .writeCborInCbor(header)
            .writeUInt(7)
            .toByteArray();
    assertThrows(RuntimeException.class, () -> BlockHeader.decode(triple), "a 3-element ns8");
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(BlockHeader.DIJKSTRA_ERA)
            .writeCborInCbor(header)
            .writeBreak()
            .toByteArray();
    assertThrows(RuntimeException.class, () -> BlockHeader.decode(indefinite), "an indefinite ns8");
    assertFalse(BlockHeader.tryDecode(triple).isPresent(), "the follow loop sees it as malformed");
  }

  // ─────────────────────────── (+) every real header still decodes ───────────────────────────

  @Test
  void theRealNs8HeaderStillDecodesAndRoundTrips() throws IOException {
    byte[] ns8 = resource("/leios/hdr-w32-rb51905-ns8-nil-announcement.cbor");
    BlockHeader h = assertDoesNotThrow(() -> BlockHeader.decode(ns8));
    assertTrue(h.isDijkstra() && h.hasLeiosHeaderExtension());
    // Rebuilding the header from its parsed parts is byte-identical, so the (−) vectors above
    // differ from the canonical header only in the arity each one changes.
    Parts p = split(h.rawHeader());
    assertArrayEquals(h.rawHeader(), header(12, p.fields(), p.signature()));
    BlockHeader again = BlockHeader.decodeDijkstra(h.rawHeader());
    assertEquals(h.slot(), again.slot());
    assertArrayEquals(h.headerHash(), again.headerHash());
  }

  @Test
  void everyRealBlockFixtureStillParsesItsHeader() throws IOException {
    for (String block :
        List.of(
            "/leios/blk-17246-conway.cbor",
            "/leios/rb-17247-dijkstra-nonseg.cbor",
            "/leios/rb-67555-dijkstra-nonseg-330tx.cbor",
            "/leios/rb-81117-dijkstra.cbor")) {
      BlockView view = assertDoesNotThrow(() -> BlockView.decode(resource(block)), block);
      assertTrue(view.header() != null, block + " must parse its header");
      assertDoesNotThrow(() -> BlockHeader.decodeConway(view.headerCbor()), block);
    }
  }
}
