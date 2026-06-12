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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/**
 * A streaming, zero-copy CBOR decoder over a {@link MemorySegment}. The segment may be heap- or
 * off-heap-backed (network/mmap), so the same reader serves wire decoding and on-disk reads. Byte
 * strings are returned as slices (no copy).
 *
 * <p>Decoding is <em>lenient</em> about minimal-length form: integer/length arguments encoded in a
 * wider-than-necessary form (non-canonical, e.g. {@code 1a 00 00 04 d2} for 1234) are accepted and
 * decoded to their value, matching Cardano's wire decoder (Haskell {@code cborg}; such encodings
 * appear on-chain — see {@code lode/research/cbor/non-canonical-integer-leniency.md}). {@link
 * CborWriter} still <em>encodes</em> canonically, and block/header hashes are taken over the
 * preserved original bytes (CBOR-in-CBOR tag 24), never a re-encoding — so decode leniency never
 * affects a computed hash. Genuinely ill-formed shapes are still rejected (reserved additional-info
 * 28–30; indefinite-length strings). Indefinite-length arrays and maps are accepted (Cardano uses
 * them for {@code seq} of 24+ elements).
 */
public final class CborReader {

  private final MemorySegment src;
  private final long limit;
  private long pos;

  public CborReader(MemorySegment src) {
    this(src, 0, src.byteSize());
  }

  public CborReader(MemorySegment src, long offset, long limit) {
    this.src = src;
    this.pos = offset;
    this.limit = limit;
  }

  /** Current read offset within the segment. */
  public long position() {
    return pos;
  }

  /** Whether any bytes remain to be read. */
  public boolean hasRemaining() {
    return pos < limit;
  }

  /** Major type (0..7) of the next item, without consuming it. */
  public int peekMajorType() {
    if (pos >= limit) {
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    return (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) >>> 5;
  }

  /**
   * Read an unsigned integer (major type 0). Note that values &ge; 2<sup>63</sup> appear as
   * negative {@code long}s because Java's {@code long} is signed; use {@link #readBigInteger()} if
   * the full unsigned 64-bit range is needed.
   */
  public long readUInt() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0) {
      throw new CborException(
          "expected unsigned integer (major type 0) but found major type " + major);
    }
    return readArgument(initial & 0x1F);
  }

  /**
   * Read a signed integer: major type 0 yields {@code n}, major type 1 yields {@code -1 - n}. The
   * value must fit in a {@code long} (bignums, tags 2/3, are not handled here).
   */
  public long readInt() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0 && major != 1) {
      throw new CborException("expected integer (major 0/1) but found major type " + major);
    }
    long arg = readArgument(initial & 0x1F);
    // An argument with the high bit set is ≥ 2^63: too large for major 0 to represent as a signed
    // long, and it would overflow major 1's -1 - arg. (Bignums — tags 2/3 — are out of scope.)
    if (arg < 0) {
      throw new CborException("integer out of signed 64-bit range");
    }
    return major == 0 ? arg : -1L - arg;
  }

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /**
   * Read an integer (major 0/1) as an exact {@link BigInteger}. A major-0 value is treated as an
   * <em>unsigned</em> 64-bit number, so {@code 2^63 .. 2^64-1} are positive (not wrapped to a
   * negative {@code long}); a major-1 value is the negative {@code -1 - n}. Asset quantities
   * ({@code positive_coin} on outputs, {@code nonZeroInt64} on mint) need the full unsigned range,
   * which a signed {@code long} cannot hold — using one silently corrupts value conservation.
   * Bignums (tags 2/3) are out of range for asset quantities and are not accepted here.
   */
  public BigInteger readBigInteger() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0 && major != 1) {
      throw new CborException("expected integer (major 0/1) but found major type " + major);
    }
    long arg = readArgument(initial & 0x1F);
    BigInteger n = arg >= 0 ? BigInteger.valueOf(arg) : BigInteger.valueOf(arg).add(TWO_POW_64);
    return major == 0 ? n : BigInteger.valueOf(-1).subtract(n); // major 1: -1 - n
  }

  /** Read a definite-length byte string as a zero-copy slice of the source. */
  public MemorySegment readByteString() {
    long len = readLength(2);
    long start = pos;
    advance(len);
    return src.asSlice(start, len);
  }

  /**
   * Read a definite-length UTF-8 text string.
   *
   * <p>Copies bytes into a {@code byte[]} for charset decoding — unlike {@link #readByteString()},
   * zero-copy via {@link MemorySegment#asSlice} is not used here because {@link String}
   * construction requires a {@code byte[]} (or equivalent) input.
   */
  public String readTextString() {
    long len = readLength(3);
    long start = pos;
    advance(len);
    byte[] bytes = src.asSlice(start, len).toArray(ValueLayout.JAVA_BYTE);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  /** Read an array header: element count, or {@code -1} for indefinite length. */
  public long readArrayHeader() {
    return readContainerHeader(4);
  }

  /** Read a map header: pair count, or {@code -1} for indefinite length. */
  public long readMapHeader() {
    return readContainerHeader(5);
  }

  /** Read a tag (major type 6) and return its value. */
  public long readTag() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 6) {
      throw new CborException("expected tag (major type 6) but found major type " + major);
    }
    return readArgument(initial & 0x1F);
  }

  /** Read a boolean (CBOR simple values false=0xF4 / true=0xF5). */
  public boolean readBool() {
    int b = readRawByte() & 0xFF;
    return switch (b) {
      case 0xF4 -> false;
      case 0xF5 -> true;
      default -> throw new CborException("expected boolean but found 0x" + Integer.toHexString(b));
    };
  }

  /** Read the null simple value (0xF6). */
  public void readNull() {
    int b = readRawByte() & 0xFF;
    if (b != 0xF6) {
      throw new CborException("expected null (0xF6) but found 0x" + Integer.toHexString(b));
    }
  }

  /**
   * If the next byte is the break marker (0xFF), consume it and return true; otherwise leave the
   * position unchanged and return false. Used to terminate indefinite-length arrays/maps.
   */
  public boolean tryReadBreak() {
    if (pos < limit && (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == 0xFF) {
      pos++;
      return true;
    }
    return false;
  }

  /**
   * Read a CBOR-in-CBOR item — tag 24 wrapping a byte string — and return the inner encoded bytes
   * as a zero-copy slice. The original bytes are preserved (never re-encoded), which is essential:
   * Cardano block/header hashes are computed over exactly these bytes.
   */
  public MemorySegment readCborInCbor() {
    long tag = readTag();
    if (tag != 24) {
      throw new CborException("expected CBOR-in-CBOR tag 24 but found tag " + tag);
    }
    return readByteString();
  }

  /**
   * Consume exactly one CBOR item of any type (recursively, for arrays/maps/ tags), advancing past
   * it. Used to skip header/transaction fields we do not need to interpret. Throws {@link
   * CborUnderflowException} on a truncated item.
   */
  public void skipValue() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    int ai = initial & 0x1F;
    switch (major) {
      case 0, 1 -> readArgument(ai); // integer: consume its argument bytes
      case 6 -> {
        readArgument(ai); // tag value
        skipValue(); // the tagged item
      }
      case 2, 3 -> { // byte / text string
        if (ai == 31) {
          while (!tryReadBreak()) {
            skipValue();
          }
        } else {
          advance(readArgument(ai));
        }
      }
      case 4 -> { // array
        if (ai == 31) {
          while (!tryReadBreak()) {
            skipValue();
          }
        } else {
          long n = readArgument(ai);
          for (long i = 0; i < n; i++) {
            skipValue();
          }
        }
      }
      case 5 -> { // map
        if (ai == 31) {
          while (!tryReadBreak()) {
            skipValue();
            skipValue();
          }
        } else {
          long n = readArgument(ai);
          for (long i = 0; i < n; i++) {
            skipValue();
            skipValue();
          }
        }
      }
      case 7 -> { // simple value / float
        switch (ai) {
          case 24 -> advance(1);
          case 25 -> advance(2);
          case 26 -> advance(4);
          case 27 -> advance(8);
          case 28, 29, 30 ->
              throw new CborException("reserved additional information " + ai + " in major type 7");
          case 31 ->
              throw new CborException("unexpected break (0xFF) outside an indefinite-length item");
          default -> {
            /* ai < 24: false/true/null/undefined/simple value — no further bytes */
          }
        }
      }
      default -> throw new CborException("invalid CBOR major type " + major);
    }
  }

  /**
   * Return the raw bytes of the next complete item as a zero-copy slice, leaving the cursor just
   * past it. Useful for capturing a sub-item (e.g. a header) verbatim without committing to its
   * internal shape.
   */
  public MemorySegment readRawItem() {
    long start = pos;
    skipValue();
    return src.asSlice(start, pos - start);
  }

  // ----- internals -----

  private long readContainerHeader(int expectedMajor) {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != expectedMajor) {
      throw new CborException(
          "expected major type " + expectedMajor + " but found major type " + major);
    }
    int ai = initial & 0x1F;
    if (ai == 31) {
      return -1L; // indefinite length
    }
    return readArgument(ai);
  }

  private long readLength(int expectedMajor) {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != expectedMajor) {
      throw new CborException(
          "expected major type " + expectedMajor + " but found major type " + major);
    }
    int ai = initial & 0x1F;
    if (ai == 31) {
      throw new CborException("indefinite-length strings are not supported");
    }
    return readArgument(ai);
  }

  /**
   * Decode the argument indicated by an initial byte's 5-bit additional info. Returned as a raw
   * 64-bit value (callers that need unsigned semantics use {@link Long#compareUnsigned}).
   *
   * <p><b>Decoding is lenient about minimal-length form.</b> A non-canonical integer — one carried
   * in a wider argument than necessary, e.g. the 16-bit value 1234 as the 4-byte {@code 1a 00 00 04
   * d2} instead of the 2-byte {@code 19 04 d2} — is accepted and decoded to its value, matching the
   * Cardano wire decoder (Haskell {@code cborg} does not reject non-minimal integers, and such
   * encodings appear on-chain — see PreProd slot 125238426). {@link CborWriter} still
   * <em>encodes</em> canonically; only decoding is lenient, and bean never hashes a re-encoding
   * (CBOR-in-CBOR tag 24 preserves the original bytes), so leniency here cannot affect any computed
   * hash. Rationale + the strict-mode trade-off: {@code
   * lode/research/cbor/non-canonical-integer-leniency.md}.
   *
   * <p>Genuinely ill-formed argument shapes are still rejected: reserved additional info {@code
   * 28..30} and the indefinite marker {@code 31} (handled by callers where a definite argument is
   * required) are not merely non-canonical.
   */
  private long readArgument(int additionalInfo) {
    if (additionalInfo < 24) {
      return additionalInfo;
    }
    return switch (additionalInfo) {
      case 24 -> readRawByte() & 0xFFL;
      case 25 -> readBytesBigEndian(2);
      case 26 -> readBytesBigEndian(4);
      case 27 -> readBytesBigEndian(8);
      default -> throw new CborException("reserved additional information " + additionalInfo);
    };
  }

  private byte readRawByte() {
    if (pos >= limit) {
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    return src.get(ValueLayout.JAVA_BYTE, pos++);
  }

  private long readBytesBigEndian(int n) {
    if (pos + n > limit) {
      throw new CborUnderflowException("unexpected end of CBOR input: need " + n + " more byte(s)");
    }
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | (src.get(ValueLayout.JAVA_BYTE, pos++) & 0xFFL);
    }
    return v;
  }

  private void advance(long n) {
    // `limit - pos` is non-negative (invariant), so this cannot overflow — unlike `pos + n` for a
    // hostile near-Long.MAX_VALUE declared length.
    if (n < 0 || n > limit - pos) {
      throw new CborUnderflowException(
          "unexpected end of CBOR input: declared length exceeds remaining bytes");
    }
    pos += n;
  }
}
