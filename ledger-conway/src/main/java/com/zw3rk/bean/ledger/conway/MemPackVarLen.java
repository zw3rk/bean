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
package com.zw3rk.bean.ledger.conway;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The MemPack {@code VarLen} decoder for the bootstrap snapshot path, with the bounds the reference
 * decoder enforces (mempack {@code Data.MemPack}: {@code unpack7BitVarLen} / {@code
 * unpack7BitVarLenLast}).
 *
 * <p>A {@code VarLen} is base-128, big-endian, with the high bit of each byte meaning "more
 * follows". For a {@code w}-bit type the reference reads at most {@code ceil(w / 7)} bytes, and in
 * a form of exactly that length the first byte may carry only the {@code w mod 7} bits that fit.
 * Anything longer or wider fails. It does <em>not</em> require the shortest form: leading {@code
 * 0x80} bytes are accepted, as upstream accepts them.
 *
 * <p>A malformed byte string throws {@link IllegalStateException}; it never wraps.
 */
final class MemPackVarLen {

  private MemPackVarLen() {}

  /**
   * A {@code VarLen Word64} held in a signed {@code long}: the lovelace coin ({@code CompactForm
   * Coin}) and every {@code Length} prefix (address, rep and binary-data lengths). A value with bit
   * 63 set is rejected. For a {@code Length} that is exactly the reference ({@code unpackM @Length}
   * fails on it). For a coin it is a legal {@code Word64}, but it exceeds any lovelace amount (the
   * maximum supply is 4.5e16) and a signed {@code long} would read it as negative, so the snapshot
   * is refused rather than decoded wrongly.
   */
  static long word63(MemorySegment seg, long[] pos, String label) {
    long value = read(seg, pos, 64, label);
    if (value < 0) {
      throw new IllegalStateException(
          label + " VarLen " + Long.toUnsignedString(value) + " >= 2^63");
    }
    return value;
  }

  /** A {@code VarLen Word32} — the multi-asset entry count of a {@code CompactValue}. */
  static long word32(MemorySegment seg, long[] pos, String label) {
    return read(seg, pos, 32, label);
  }

  /**
   * A {@code Length}-prefixed size as an {@code int} slice length, bounded by the bytes left in the
   * segment.
   */
  static int length(MemorySegment seg, long[] pos, String label) {
    long length = word63(seg, pos, label + " length");
    if (length > seg.byteSize() - pos[0]) {
      throw new IllegalStateException(
          label
              + " length "
              + length
              + " exceeds the "
              + (seg.byteSize() - pos[0])
              + " bytes left");
    }
    return (int) length; // a MemorySegment slice of a TxOut value is far below 2^31
  }

  private static long read(MemorySegment seg, long[] pos, int bits, String label) {
    int maxBytes = (bits + 6) / 7;
    int firstByteDataBits = bits - 7 * (maxBytes - 1);
    long value = 0;
    int first = -1;
    for (int n = 1; ; n++) {
      if (n > maxBytes) {
        throw new IllegalStateException(label + " VarLen exceeds " + maxBytes + " bytes");
      }
      int b = seg.get(ValueLayout.JAVA_BYTE, pos[0]++) & 0xFF;
      if (first < 0) {
        first = b;
      }
      value = (value << 7) | (b & 0x7F);
      if ((b & 0x80) == 0) {
        if (n == maxBytes && ((first & 0x7F) >>> firstByteDataBits) != 0) {
          throw new IllegalStateException(
              label
                  + " VarLen has more than "
                  + bits
                  + " bits (first byte 0x"
                  + Integer.toHexString(first)
                  + ")");
        }
        return value;
      }
    }
  }
}
