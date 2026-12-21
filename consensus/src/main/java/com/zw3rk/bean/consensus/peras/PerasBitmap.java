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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * A compact bitmap over committee seat indices, verified against ouroboros-consensus {@code
 * Ouroboros.Consensus.Util.Bitmap} ({@code Bitmap Word16}): the CBOR form is the 2-element array
 * {@code [maxIx::uint16, bytes((maxIx/8)+1)]}. Bit {@code i} is bit {@code i % 8} (LSB-first) of
 * byte {@code i / 8}; {@code maxIx} is the inclusive logical upper bound, stored explicitly so the
 * encoding round-trips exactly. Indices iterate in strictly ascending order.
 *
 * <p>Decode is <b>strictly canonical</b> (Wave P0 contract, kept deliberately): upstream {@code
 * rawDeserialise} silently ignores non-zero padding bits, and honest upstream nodes always
 * zero-fill them ([Util/Bitmap.hs]), so this strictness only ever refuses non-canonical encodings
 * a conforming producer never emits — the byte-string length must be exactly {@code (maxIx/8)+1},
 * {@code maxIx} must fit a {@code Word16}, and every bit above {@code maxIx} in the final byte
 * must be zero. Revisit explicitly before any Wave P1 block-level certificate validation accepts
 * third-party blocks, since a peer embedding non-zero padding bits would be accepted upstream
 * and refused here.
 *
 * @param maxIx the inclusive logical upper bound (0..65535)
 * @param bytes the packed bits, exactly {@code (maxIx/8)+1} bytes
 */
public record PerasBitmap(int maxIx, byte[] bytes) {

  public PerasBitmap {
    Objects.requireNonNull(bytes, "bytes");
    if (maxIx < 0 || maxIx > 0xFFFF) {
      throw new IllegalArgumentException("bitmap maxIx out of Word16 range: " + maxIx);
    }
    int expected = (maxIx >>> 3) + 1;
    if (bytes.length != expected) {
      throw new IllegalArgumentException(
          "bitmap byte length for maxIx=" + maxIx + " must be " + expected + ", got " + bytes.length);
    }
    int excessBits = expected * 8 - (maxIx + 1);
    if (excessBits > 0) {
      int last = bytes[bytes.length - 1] & 0xFF;
      int allowedMask = (1 << (8 - excessBits)) - 1;
      if ((last & ~allowedMask) != 0) {
        throw new IllegalArgumentException(
            "bitmap has non-zero trailing padding bits above maxIx=" + maxIx);
      }
    }
    bytes = bytes.clone();
  }

  /** A fresh copy; callers must not mutate the returned array. */
  @Override
  public byte[] bytes() {
    return bytes.clone();
  }

  /**
   * Build a bitmap over {@code [0, maxIx]} with exactly {@code indices} set. Every index must lie
   * in range (upstream's {@code fromIndices} silently drops out-of-range indices; here an
   * out-of-range index is a programming error and refused).
   */
  public static PerasBitmap fromIndices(int maxIx, Collection<Integer> indices) {
    if (maxIx < 0 || maxIx > 0xFFFF) {
      throw new IllegalArgumentException("bitmap maxIx out of Word16 range: " + maxIx);
    }
    byte[] packed = new byte[(maxIx >>> 3) + 1];
    for (int index : indices) {
      if (index < 0 || index > maxIx) {
        throw new IllegalArgumentException(
            "bitmap index " + index + " outside [0, " + maxIx + "]");
      }
      packed[index >>> 3] |= (byte) (1 << (index & 7));
    }
    return new PerasBitmap(maxIx, packed);
  }

  /** Whether seat {@code index} is set (false for any index above {@code maxIx}). */
  public boolean contains(int index) {
    if (index < 0 || index > maxIx) {
      return false;
    }
    return (bytes[index >>> 3] & (1 << (index & 7))) != 0;
  }

  /** The number of set bits (the voter count when this bitmap rides in a certificate). */
  public int cardinality() {
    int count = 0;
    for (byte b : bytes) {
      count += Integer.bitCount(b & 0xFF);
    }
    return count;
  }

  /** All set indices, in strictly ascending order (upstream {@code toIndices}). */
  public List<Integer> toIndices() {
    List<Integer> indices = new ArrayList<>(cardinality());
    for (int i = 0; i <= maxIx; i++) {
      if (contains(i)) {
        indices.add(i);
      }
    }
    return indices;
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeUInt(maxIx);
    w.writeBytes(bytes);
    return w;
  }

  public static PerasBitmap readFrom(CborReader r) {
    PerasCbor.requireArray(r, 2, "PerasBitmap");
    int maxIx = PerasCbor.readWord16(r, "PerasBitmap maxIx");
    byte[] packed = CborSegments.bytes(r.readByteString());
    try {
      return new PerasBitmap(maxIx, packed);
    } catch (IllegalArgumentException invalid) {
      throw new CborException("PerasBitmap: " + invalid.getMessage(), invalid);
    }
  }

  public byte[] encode() {
    return writeTo(new CborWriter(32)).toByteArray();
  }

  public static PerasBitmap decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasBitmap bitmap = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasBitmap");
    return bitmap;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasBitmap that
        && maxIx == that.maxIx
        && Arrays.equals(bytes, that.bytes);
  }

  @Override
  public int hashCode() {
    return 31 * maxIx + Arrays.hashCode(bytes);
  }
}
