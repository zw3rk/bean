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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Unsigned-integer encoding/decoding (CBOR major type 0). Encoding is canonical shortest-form (RFC
 * 8949 §3.1, §4.2.1) against the Appendix A test vectors; decoding is lenient and accepts
 * non-minimal encodings, matching the Cardano wire decoder (see {@code
 * lode/research/cbor/non-canonical-integer-leniency.md}). This is the foundation every other codec
 * builds on.
 */
final class CborIntegerTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static long readUInt(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes)).readUInt();
  }

  // ── Positive: canonical encoding matches RFC 8949 Appendix A exactly ──────

  @Test
  void encodesRfc8949UnsignedVectors() {
    assertArrayEquals(hex("00"), new CborWriter().writeUInt(0).toByteArray());
    assertArrayEquals(hex("0a"), new CborWriter().writeUInt(10).toByteArray());
    assertArrayEquals(hex("17"), new CborWriter().writeUInt(23).toByteArray());
    assertArrayEquals(hex("1818"), new CborWriter().writeUInt(24).toByteArray());
    assertArrayEquals(hex("1864"), new CborWriter().writeUInt(100).toByteArray());
    assertArrayEquals(hex("1903e8"), new CborWriter().writeUInt(1000).toByteArray());
    assertArrayEquals(hex("1a000f4240"), new CborWriter().writeUInt(1_000_000).toByteArray());
    assertArrayEquals(
        hex("1b000000e8d4a51000"), new CborWriter().writeUInt(1_000_000_000_000L).toByteArray());
    // 2^64 - 1, i.e. all-ones; -1L reinterpreted as unsigned.
    assertArrayEquals(hex("1bffffffffffffffff"), new CborWriter().writeUInt(-1L).toByteArray());
  }

  @Test
  void decodesRfc8949UnsignedVectors() {
    assertEquals(0L, readUInt(hex("00")));
    assertEquals(23L, readUInt(hex("17")));
    assertEquals(24L, readUInt(hex("1818")));
    assertEquals(1000L, readUInt(hex("1903e8")));
    assertEquals(1_000_000L, readUInt(hex("1a000f4240")));
    assertEquals(1_000_000_000_000L, readUInt(hex("1b000000e8d4a51000")));
    assertEquals(-1L, readUInt(hex("1bffffffffffffffff"))); // 2^64-1 as unsigned bits
  }

  @Test
  void roundTripsBoundaryValues() {
    long[] values = {0, 23, 24, 255, 256, 65535, 65536, 4294967295L, 4294967296L, -1L};
    for (long v : values) {
      byte[] enc = new CborWriter().writeUInt(v).toByteArray();
      assertEquals(
          v, readUInt(enc), () -> "round-trip failed for unsigned " + Long.toUnsignedString(v));
    }
  }

  private static BigInteger readBig(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes)).readBigInteger();
  }

  private static BigInteger readInt(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes)).readInteger();
  }

  @Test
  void readsBigIntegerAcrossTheFullSignedAndUnsignedRange() {
    // major 0: unsigned, so the 2^63..2^64-1 range stays positive (the H-1 fix).
    assertEquals(BigInteger.valueOf(23), readBig(hex("17")));
    assertEquals(BigInteger.valueOf(1_000_000), readBig(hex("1a000f4240")));
    assertEquals(
        new BigInteger("18446744073709551615"), readBig(hex("1bffffffffffffffff"))); // 2^64-1
    // major 1: negative, -1 - n.
    assertEquals(BigInteger.valueOf(-1), readBig(hex("20")));
    assertEquals(BigInteger.valueOf(-10), readBig(hex("29")));
    assertEquals(
        new BigInteger("-18446744073709551616"), readBig(hex("3bffffffffffffffff"))); // -2^64
  }

  @Test
  void readsTag2AndTag3BignumsExactly() {
    // RFC 8949 Appendix A: 18446744073709551616 = 0xC2 0x49 0x010000000000000000 (tag 2, 2^64),
    // -18446744073709551617 = 0xC3 0x49 0x010000000000000000 (tag 3).
    assertEquals(
        new BigInteger("18446744073709551616"),
        readInt(hex("c249010000000000000000")));
    assertEquals(
        new BigInteger("-18446744073709551617"),
        readInt(hex("c349010000000000000000")));
    // readBigInteger (Word64/asset domain) still refuses bignum tags.
    assertThrows(CborException.class, () -> readBig(hex("c249010000000000000000")));
    assertThrows(CborException.class, () -> readBig(hex("c349010000000000000000")));
    // Writer round-trip beyond +/-2^64 (HardFork RelativeTime picoseconds, Rational parts).
    for (String v : new String[] {"219000000000000000000", "-18446744073709551617", "70500000000000000000"}) {
      BigInteger parsed = new BigInteger(v);
      byte[] enc = new CborWriter().writeInteger(parsed).toByteArray();
      assertEquals(parsed, readInt(enc), "bignum round-trip " + v);
    }
    // Other tags are still refused as integers.
    assertThrows(CborException.class, () -> readInt(hex("c100"))); // tag 1 wrapping uint
  }

  @Test
  void readBigIntegerRejectsNonIntegerMajorTypes() {
    assertThrows(CborException.class, () -> readBig(hex("40"))); // byte string (major 2)
  }

  // ── Negative: malformed / wrong-type input is rejected ────────────────────

  @Test
  void rejectsWrongMajorType() {
    // 0x40 = empty byte string (major type 2), not an unsigned int.
    assertThrows(CborException.class, () -> readUInt(hex("40")));
  }

  @Test
  void rejectsTruncatedInput() {
    // 0x19 announces a 2-byte argument but only one byte follows.
    assertThrows(CborException.class, () -> readUInt(hex("1903")));
    // Empty input.
    assertThrows(CborException.class, () -> readUInt(hex("")));
  }

  @Test
  void acceptsNonCanonicalEncoding() {
    // bean DECODES non-minimal integers (the Cardano wire / cborg accept them; encoding stays
    // canonical). See lode/research/cbor/non-canonical-integer-leniency.md + the PreProd
    // slot-125238426 regression. (Was rejectsNonCanonicalEncoding — bean was over-strict.)
    assertEquals(10, readUInt(hex("180a"))); //   10 in a 1-byte arg (canonical 0x0a)
    assertEquals(24, readUInt(hex("190018"))); // 24 in a 2-byte arg (canonical 0x18 0x18)
    assertEquals(1234, readUInt(hex("1a000004d2"))); // 1234 in a 4-byte arg (canonical 19 04 d2)
  }
}
