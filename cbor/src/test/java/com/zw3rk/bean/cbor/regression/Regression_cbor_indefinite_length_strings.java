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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: the CBOR reader must <b>accept</b> indefinite-length strings (RFC 8949 §3.2.3 — a
 * {@code 0x5F}/{@code 0x7F} marker, then definite-length chunks of the same major type, terminated
 * by a {@code 0xFF} break).
 *
 * <p>An earlier hardening (audit item CBOR-5) <em>rejected</em> indefinite-length strings on the
 * premise that "Cardano never emits them". That premise is false: a live Preview block at <b>slot
 * 114401367</b> carries an indefinite-length string, and rejecting it wedged the follower — it
 * threw {@code "indefinite-length strings are not supported"} during block-fetch decode,
 * reconnected, and re-followed the same blocks forever, never advancing past that slot. A
 * chain-following node must decode exactly what the network produces (the same leniency lesson as
 * non-canonical integers); cardano-node's {@code cborg} accepts indefinite-length strings, so bean
 * must too. The reject path is reversed; this pins the accept behaviour across the read, skip, and
 * raw-capture paths.
 */
final class Regression_cbor_indefinite_length_strings {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex)));
  }

  private static byte[] bytesOf(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }

  @Test
  void readByteStringConcatenatesIndefiniteChunks() {
    // 5F (indefinite bstr) | 41 01 (chunk [0x01]) | 42 0203 (chunk [0x02,0x03]) | FF (break)
    assertArrayEquals(
        new byte[] {0x01, 0x02, 0x03}, bytesOf(reader("5f4101420203ff").readByteString()));
  }

  @Test
  void readByteStringHandlesTheEmptyIndefiniteString() {
    // 5F FF — an indefinite byte string with no chunks is the empty string.
    assertArrayEquals(new byte[0], bytesOf(reader("5fff").readByteString()));
  }

  @Test
  void readTextStringConcatenatesIndefiniteChunks() {
    // 7F (indefinite tstr) | 62 6869 ("hi") | 61 21 ("!") | FF
    assertEquals("hi!", reader("7f6268696121ff").readTextString());
  }

  @Test
  void skipValueSkipsAnIndefiniteStringAndLandsAfterIt() {
    // 5F 41 01 FF (indefinite bstr) immediately followed by 01 (uint 1, a sentinel).
    CborReader r = reader("5f4101ff01");
    r.skipValue();
    assertEquals(1, r.readUInt(), "skipValue must consume exactly the indefinite string, no more");
  }

  @Test
  void readRawItemPreservesTheVerbatimIndefiniteBytes() {
    // The captured bytes must be byte-identical to the original encoding — block/header hashes are
    // taken over these raw bytes (CBOR-in-CBOR tag 24), so re-encoding to a definite form would
    // change a hash. readRawItem must return the original 0x5F..0xFF framing unchanged.
    byte[] original = HexFormat.of().parseHex("5f4101420203ff");
    byte[] captured = bytesOf(reader("5f4101420203ff").readRawItem());
    assertArrayEquals(original, captured);
  }

  @Test
  void rejectsAChunkOfTheWrongMajorType() {
    // 5F 01 FF — the chunk 0x01 is a uint, not a byte-string chunk; RFC 8949 forbids it.
    assertThrows(CborException.class, () -> reader("5f01ff").readByteString());
    assertThrows(CborException.class, () -> reader("5f01ff").skipValue());
  }

  @Test
  void rejectsANestedIndefiniteChunk() {
    // 5F 5F FF FF — a chunk may not itself be indefinite (no nesting).
    assertThrows(CborException.class, () -> reader("5f5fffff").readByteString());
  }

  @Test
  void rejectsATruncatedIndefiniteStringWithNoBreak() {
    // 5F 41 01 — a chunk but no terminating break: unexpected end of input.
    assertThrows(CborException.class, () -> reader("5f4101").readByteString());
    assertThrows(CborException.class, () -> reader("5f4101").skipValue());
  }
}
