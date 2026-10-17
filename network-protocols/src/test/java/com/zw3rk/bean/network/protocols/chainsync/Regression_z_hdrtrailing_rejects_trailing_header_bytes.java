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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-HDRTRAILING}: {@link BlockHeader#decode(byte[])} (as well as {@link
 * BlockHeader#decodeConway(byte[])} and {@link BlockHeader#decodeDijkstra(byte[])}) must reject
 * trailing bytes both inside the {@code #6.24} header byte string and after the outer {@code [era,
 * #6.24(bytes)]} N2N wrapper.
 */
final class Regression_z_hdrtrailing_rejects_trailing_header_bytes {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[] prefix, byte[] suffix) {
    byte[] out = Arrays.copyOf(prefix, prefix.length + suffix.length);
    System.arraycopy(suffix, 0, out, prefix.length, suffix.length);
    return out;
  }

  private static byte[] validHeader(long blockNo, long slot, int protocolMajor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(512)
        .writeBytes(filled(32, 0xEE))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] ns8Tag24(int era, byte[] innerHeaderBytes) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(innerHeaderBytes)
        .toByteArray();
  }

  private static byte[] ns8Bare(int era, byte[] innerHeaderBytes) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeEncoded(innerHeaderBytes)
        .toByteArray();
  }

  @Test
  void rejectsTrailingBytesInsideTag24AndAfterOuterWrapper() {
    byte[] rawConway = validHeader(100L, 200L, 10);
    byte[] rawDijkstra = validHeader(101L, 201L, 12);
    byte[] trailing = new byte[] {(byte) 0xf6, 0x01, 0x02, 0x03};

    // Baseline: exact headers decode cleanly.
    assertEquals(100L, BlockHeader.decode(ns8Tag24(BlockHeader.CONWAY_ERA, rawConway)).blockNo());
    assertEquals(100L, BlockHeader.decode(ns8Bare(BlockHeader.CONWAY_ERA, rawConway)).blockNo());
    assertEquals(
        101L, BlockHeader.decode(ns8Tag24(BlockHeader.DIJKSTRA_ERA, rawDijkstra)).blockNo());
    assertEquals(100L, BlockHeader.decodeConway(rawConway).blockNo());
    assertEquals(101L, BlockHeader.decodeDijkstra(rawDijkstra).blockNo());

    // 1. Trailing bytes inside the #6.24(headerBytes || trailing) payload.
    byte[] innerTrailingConway = ns8Tag24(BlockHeader.CONWAY_ERA, concat(rawConway, trailing));
    assertThrows(CborException.class, () -> BlockHeader.decode(innerTrailingConway));
    assertTrue(BlockHeader.tryDecode(innerTrailingConway).isEmpty());

    byte[] innerTrailingDijkstra =
        ns8Tag24(BlockHeader.DIJKSTRA_ERA, concat(rawDijkstra, trailing));
    assertThrows(CborException.class, () -> BlockHeader.decode(innerTrailingDijkstra));
    assertTrue(BlockHeader.tryDecode(innerTrailingDijkstra).isEmpty());

    // 2. Trailing bytes after the outer [era, #6.24(headerBytes)] array.
    byte[] outerTrailingTag24 = concat(ns8Tag24(BlockHeader.CONWAY_ERA, rawConway), trailing);
    assertThrows(CborException.class, () -> BlockHeader.decode(outerTrailingTag24));
    assertTrue(BlockHeader.tryDecode(outerTrailingTag24).isEmpty());

    // 3. Trailing bytes after the outer bare [era, header] array.
    byte[] outerTrailingBare = concat(ns8Bare(BlockHeader.CONWAY_ERA, rawConway), trailing);
    assertThrows(CborException.class, () -> BlockHeader.decode(outerTrailingBare));
    assertTrue(BlockHeader.tryDecode(outerTrailingBare).isEmpty());

    // 4. Trailing bytes after an outer #6.24([era, #6.24(headerBytes)]) wrapper.
    byte[] outerSerialised =
        new CborWriter().writeCborInCbor(ns8Tag24(BlockHeader.CONWAY_ERA, rawConway)).toByteArray();
    assertEquals(100L, BlockHeader.decode(outerSerialised).blockNo());
    assertThrows(CborException.class, () -> BlockHeader.decode(concat(outerSerialised, trailing)));

    // 5. Trailing bytes in decodeConway / decodeDijkstra.
    assertThrows(CborException.class, () -> BlockHeader.decodeConway(concat(rawConway, trailing)));
    assertThrows(
        CborException.class, () -> BlockHeader.decodeDijkstra(concat(rawDijkstra, trailing)));
  }
}
