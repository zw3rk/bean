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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * Byte/text strings, arrays (definite + indefinite), maps, tags (incl. CBOR-in-CBOR), simple
 * values, and signed integers — the full primitive set the Ouroboros mini-protocol codecs need.
 * Vectors are RFC 8949 Appendix A.
 */
final class CborCodecTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static byte[] bytesOf(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }

  // ── byte / text strings ───────────────────────────────────────────────────

  @Test
  void byteStringsRoundTrip() {
    assertArrayEquals(hex("40"), new CborWriter().writeBytes(new byte[0]).toByteArray());
    assertArrayEquals(
        hex("4401020304"), new CborWriter().writeBytes(hex("01020304")).toByteArray());
    assertArrayEquals(hex("01020304"), bytesOf(reader(hex("4401020304")).readByteString()));
  }

  @Test
  void textStringsRoundTrip() {
    assertArrayEquals(hex("60"), new CborWriter().writeText("").toByteArray());
    assertArrayEquals(hex("6449455446"), new CborWriter().writeText("IETF").toByteArray());
    assertEquals("IETF", reader(hex("6449455446")).readTextString());
  }

  // ── arrays & maps ─────────────────────────────────────────────────────────

  @Test
  void definiteArray() {
    byte[] enc =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeUInt(2).writeUInt(3).toByteArray();
    assertArrayEquals(hex("83010203"), enc);
    CborReader r = reader(enc);
    assertEquals(3, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(2, r.readUInt());
    assertEquals(3, r.readUInt());
  }

  @Test
  void indefiniteArray() {
    byte[] enc =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeBreak()
            .toByteArray();
    assertArrayEquals(hex("9f010203ff"), enc);
    CborReader r = reader(enc);
    assertEquals(-1, r.readArrayHeader());
    int count = 0;
    while (!r.tryReadBreak()) {
      r.readUInt();
      count++;
    }
    assertEquals(3, count);
  }

  @Test
  void mapHeader() {
    assertArrayEquals(
        hex("a10102"), new CborWriter().writeMapHeader(1).writeUInt(1).writeUInt(2).toByteArray());
    assertEquals(1, reader(hex("a10102")).readMapHeader());
  }

  // ── simple values ─────────────────────────────────────────────────────────

  @Test
  void simpleValues() {
    assertArrayEquals(hex("f4"), new CborWriter().writeBool(false).toByteArray());
    assertArrayEquals(hex("f5"), new CborWriter().writeBool(true).toByteArray());
    assertArrayEquals(hex("f6"), new CborWriter().writeNull().toByteArray());
    assertTrue(reader(hex("f5")).readBool());
    assertFalse(reader(hex("f4")).readBool());
    reader(hex("f6")).readNull(); // must not throw
  }

  // ── signed integers (major type 1) ────────────────────────────────────────

  @Test
  void signedIntegers() {
    assertArrayEquals(hex("20"), new CborWriter().writeInt(-1).toByteArray());
    assertArrayEquals(hex("29"), new CborWriter().writeInt(-10).toByteArray());
    assertArrayEquals(hex("3903e7"), new CborWriter().writeInt(-1000).toByteArray());
    assertEquals(-1, reader(hex("20")).readInt());
    assertEquals(-1000, reader(hex("3903e7")).readInt());
    assertEquals(1000, reader(hex("1903e8")).readInt()); // positive through readInt
  }

  // ── arbitrary-precision integers (cborg/cardano-binary encodeInteger) ──────

  @Test
  void bigIntegersCanonical() {
    // RFC 8949 Appendix A vectors that fit the fixed-width forms.
    assertArrayEquals(hex("00"), new CborWriter().writeInteger(bi("0")).toByteArray());
    assertArrayEquals(hex("17"), new CborWriter().writeInteger(bi("23")).toByteArray());
    assertArrayEquals(hex("1818"), new CborWriter().writeInteger(bi("24")).toByteArray());
    assertArrayEquals(hex("1903e8"), new CborWriter().writeInteger(bi("1000")).toByteArray());
    assertArrayEquals(hex("20"), new CborWriter().writeInteger(bi("-1")).toByteArray());
    assertArrayEquals(hex("3903e7"), new CborWriter().writeInteger(bi("-1000")).toByteArray());

    // Boundaries of the major-0/1 64-bit window.
    // 2^64-1 = 18446744073709551615 -> 1b ffffffffffffffff (still a uint, not a bignum).
    assertArrayEquals(
        hex("1bffffffffffffffff"),
        new CborWriter().writeInteger(bi("18446744073709551615")).toByteArray());
    // -2^64 = -18446744073709551616 -> 3b ffffffffffffffff (still an nint).
    assertArrayEquals(
        hex("3bffffffffffffffff"),
        new CborWriter().writeInteger(bi("-18446744073709551616")).toByteArray());
  }

  @Test
  void bigIntegersBignum() {
    // 2^64 = 18446744073709551616 -> tag 2 + 9-byte magnitude 01 00*8.
    assertArrayEquals(
        hex("c249010000000000000000"),
        new CborWriter().writeInteger(bi("18446744073709551616")).toByteArray());
    // -2^64 - 1 = -18446744073709551617 -> tag 3 + magnitude of (|n|-1)=2^64 -> 01 00*8.
    assertArrayEquals(
        hex("c349010000000000000000"),
        new CborWriter().writeInteger(bi("-18446744073709551617")).toByteArray());
    // A magnitude whose top bit is set must not carry BigInteger's sign byte:
    // 2^71 = 0x80 << 64 -> tag 2 + 9-byte magnitude 80 00*8 (no leading 0x00).
    assertArrayEquals(
        hex("c249800000000000000000"),
        new CborWriter().writeInteger(bi("2361183241434822606848")).toByteArray());
  }

  private static java.math.BigInteger bi(String s) {
    return new java.math.BigInteger(s);
  }

  // ── CBOR-in-CBOR (tag 24), byte-preserving ────────────────────────────────

  @Test
  void cborInCborPreservesInnerBytes() {
    byte[] inner = new CborWriter().writeUInt(1).toByteArray(); // 0x01
    byte[] enc = new CborWriter().writeCborInCbor(inner).toByteArray();
    assertArrayEquals(hex("d8184101"), enc);
    CborReader r = reader(enc);
    MemorySegment innerSeg = r.readCborInCbor();
    assertArrayEquals(inner, bytesOf(innerSeg));
    assertEquals(1, new CborReader(innerSeg).readUInt());
  }

  /** CN1 (+): the definite-only twin accepts a definite tag-24 byte string. */
  @Test
  void cborInCborDefiniteAcceptsADefiniteWrapper() {
    CborReader r = reader(hex("d8184101"));
    assertArrayEquals(hex("01"), bytesOf(r.readCborInCborDefinite()));
  }

  /**
   * CN1 (-, regression): tag 24 over an indefinite byte string ({@code D8 18 5F 41 00 FF}) is
   * refused by the definite-only twin; the lenient {@code readCborInCbor} still concatenates it
   * (kept for callers whose decoder version admits it).
   */
  @Test
  void cborInCborDefiniteRefusesAnIndefiniteWrapper() {
    assertThrows(
        CborException.class, () -> reader(hex("d8185f4100ff")).readCborInCborDefinite());
    assertArrayEquals(hex("00"), bytesOf(reader(hex("d8185f4100ff")).readCborInCbor()));
  }

  @Test
  void peekMajorType() {
    assertEquals(0, reader(hex("01")).peekMajorType());
    assertEquals(2, reader(hex("40")).peekMajorType());
    assertEquals(4, reader(hex("80")).peekMajorType());
  }

  // ── negatives ─────────────────────────────────────────────────────────────

  @Test
  void rejectsWrongTypes() {
    assertThrows(CborException.class, () -> reader(hex("01")).readByteString());
    assertThrows(CborException.class, () -> reader(hex("01")).readBool());
    assertThrows(CborException.class, () -> reader(hex("40")).readUInt());
    assertThrows(CborException.class, () -> reader(hex("01")).readTag());
  }

  @Test
  void rejectsTruncatedString() {
    // Declares 4 bytes but only 1 follows.
    assertThrows(CborException.class, () -> reader(hex("4401")).readByteString());
  }

  @Test
  void decodesIndefiniteString() {
    // CBOR-5 reversed: indefinite-length strings DO appear on-chain (Preview slot 114401367), so
    // the reader must decode them (concatenating the definite-length chunks), not reject them — a
    // chain-following node must decode what cardano-node's cborg accepts. See
    // Regression_cbor_indefinite_length_strings. 5f (indefinite bstr) | 41 01 | 42 0203 | ff.
    assertArrayEquals(hex("010203"), bytesOf(reader(hex("5f4101420203ff")).readByteString()));
    // A bare marker with no terminating break is still an error (unexpected end of input).
    assertThrows(CborException.class, () -> reader(hex("5f")).readByteString());
  }

  @Test
  void readRawItemRoundtrip() {
    // Write a complex nested structure, capture it with readRawItem, decode the captured
    // bytes, and verify the decoded values match.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3)
        .writeUInt(42)
        .writeText("hello")
        .writeMapHeader(1)
        .writeUInt(99)
        .writeArrayHeader(2)
        .writeInt(-5)
        .writeBool(true);
    byte[] encoded = w.toByteArray();

    CborReader r = reader(encoded);
    MemorySegment raw = r.readRawItem();
    assertFalse(r.hasRemaining(), "readRawItem consumed the entire input");

    // Decode the captured bytes and verify they roundtrip.
    CborReader r2 = new CborReader(raw);
    assertEquals(3, r2.readArrayHeader());
    assertEquals(42, r2.readUInt());
    assertEquals("hello", r2.readTextString());
    assertEquals(1, r2.readMapHeader());
    assertEquals(99, r2.readUInt());
    assertEquals(2, r2.readArrayHeader());
    assertEquals(-5, r2.readInt());
    assertTrue(r2.readBool());
    assertFalse(r2.hasRemaining(), "all items decoded from captured bytes");
  }

  // ── reader window & raw-byte copies ───────────────────────────────────────

  @Test
  void readsWithinAWindowOfTheSegment() {
    // [offset, limit) selects one item out of a larger buffer — the mux receive path's shape.
    MemorySegment seg = MemorySegment.ofArray(hex("ff01ff"));
    CborReader r = new CborReader(seg, 1, 2);
    assertEquals(1, r.readUInt());
    assertFalse(r.hasRemaining(), "the window ends at the limit, not at the segment end");
  }

  @Test
  void rejectsAnOutOfBoundsWindow() {
    // The window used to be taken on trust, so a bad one surfaced as an IndexOutOfBoundsException
    // from the first read — outside this module's exception taxonomy, and outside the
    // catch (CborException) guards that wrap decoding.
    MemorySegment seg = MemorySegment.ofArray(hex("010203"));
    assertThrows(CborException.class, () -> new CborReader(seg, -1, 3), "negative offset");
    assertThrows(CborException.class, () -> new CborReader(seg, 2, 1), "limit below offset");
    assertThrows(CborException.class, () -> new CborReader(seg, 0, 4), "limit past the segment");
    assertThrows(CborException.class, () -> new StrictCborReader(seg, 0, 4), "strict reader too");
  }

  @Test
  void copyBytesRejectsAnInvalidRangeAsACborException() {
    CborReader r = reader(hex("010203"));
    assertArrayEquals(hex("0203"), r.copyBytes(1, 3));
    assertThrows(CborException.class, () -> r.copyBytes(-1, 2));
    assertThrows(CborException.class, () -> r.copyBytes(2, 1));
    assertThrows(CborException.class, () -> r.copyBytes(0, 4));
  }

  @Test
  void writeHexBytesRejectsNonAsciiDecimalDigits() {
    assertArrayEquals(hex("4312abab"), new CborWriter().writeHexBytes("12abAB").toByteArray());
    CborWriter w = new CborWriter();
    assertThrows(IllegalArgumentException.class, () -> w.writeHexBytes("\uFF11\uFF12"));
    assertThrows(IllegalArgumentException.class, () -> w.writeHexBytes("\u0661\u0662"));
    assertEquals(0, w.toByteArray().length, "rejected hex leaves no partial header in buffer");
  }
}
