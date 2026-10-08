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

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields, review round): a fetched
 * block's header is read through the same typed reader as the ChainSync header, so the two paths
 * agree on the same bytes. The Leios consensus outer header form {@code 9f ff body sig} ({@code
 * RecD}, {@code Coders.hs:482} at {@code d93c6546}) decodes upstream; a structural skip ends it
 * after two bytes and misaligned the body segments.
 */
final class Regression_cbd_header_blockview_reads_the_typed_header {

  private static byte[] bstr(int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (i + 1);
    }
    return new CborWriter().writeBytes(a).toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    CborWriter w = new CborWriter();
    for (byte[] p : parts) {
      w.writeEncoded(p);
    }
    return w.toByteArray();
  }

  private static byte[] arrayOf(byte[]... items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.length);
    for (byte[] i : items) {
      w.writeEncoded(i);
    }
    return w.toByteArray();
  }

  private static byte[] headerBody() {
    return arrayOf(
        uint(1),
        uint(5000),
        bstr(32),
        bstr(32),
        bstr(32),
        arrayOf(bstr(64), bstr(80)),
        uint(4),
        bstr(32),
        arrayOf(bstr(32), uint(0), uint(0), bstr(64)),
        arrayOf(uint(12), uint(0)));
  }

  /** A segregated Dijkstra block: header, then six segments (bean's legacy record). */
  private static byte[] block(byte[] header) {
    byte[] segments =
        concat(new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}, new byte[] {(byte) 0xa0});
    // segments 4 to 6 below: two empty arrays and one more
    CborWriter inner = new CborWriter().writeArrayHeader(7).writeEncoded(header);
    inner.writeEncoded(segments);
    inner.writeEncoded(new byte[] {(byte) 0x80}).writeEncoded(new byte[] {(byte) 0x80});
    inner.writeEncoded(new byte[] {(byte) 0x80});
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeEncoded(inner.toByteArray())
        .toByteArray();
  }

  private static void assertAligned(byte[] header) {
    BlockView v = BlockView.decode(block(header));
    assertArrayEquals(header, v.headerCbor(), "headerCbor is the whole header");
    assertEquals(6, v.bodySegments().size(), "the six body segments follow the header");
    assertArrayEquals(new byte[] {(byte) 0xa0}, v.bodySegments().get(2));
    assertEquals(1, v.header().blockNo());
  }

  @Test
  void aDijkstraBlockWithTheDefiniteOuterHeaderDecodes() {
    assertAligned(arrayOf(headerBody(), bstr(448)));
  }

  @Test
  void aDijkstraBlockWithTheBreakFirstOuterHeaderDecodesAndStaysAligned() {
    byte[] breakFirst = concat(new byte[] {(byte) 0x9f, (byte) 0xff}, headerBody(), bstr(448));
    assertAligned(breakFirst);
  }

  @Test
  void theIssuerPoolIdReadsTheBreakFirstOuterHeaderToo() {
    byte[] breakFirst = concat(new byte[] {(byte) 0x9f, (byte) 0xff}, headerBody(), bstr(448));
    byte[] definite = arrayOf(headerBody(), bstr(448));
    byte[] expected = BlockView.decode(block(definite)).header().issuerVkeyHash();
    assertArrayEquals(
        expected,
        com.zw3rk.bean.network.protocols.chainsync.BlockHeader.issuerPoolId(breakFirst));
    assertArrayEquals(
        expected,
        com.zw3rk.bean.network.protocols.chainsync.BlockHeader.issuerPoolId(definite));
  }
}
