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
import java.util.Arrays;

/**
 * The grammar of one Plutus {@code Data} value, as the ledger decodes it from a transaction (a
 * witness-set datum, a redeemer's data, the content of an inline datum).
 *
 * <p>Upstream: {@code DecCBOR (PlutusData era) = fromPlainDecoder Cborg.decode} (cardano-ledger
 * {@code a8202cd7f3}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:99-103};
 * the same file at the Leios pin {@code d93c6546} apart from JSON instances), which is
 * plutus-core's {@code decodeData} ({@code plutus-core/plutus-core/src/PlutusCore/Data.hs:208-307},
 * one blob from release 1.65.0.0 to 1.71.0.0) on cborg 0.2.10.0's token types ({@code
 * Codec/CBOR/Read.hs: 1461-1503}). {@code fromPlainDecoder} drops the decoder version, so the rule
 * is the same in every era and at every decoder version.
 *
 * <p>The rules:
 *
 * <ul>
 *   <li>an integer (major 0 or 1, any head width);
 *   <li>a bignum: the one-byte head {@code 0xC2} or {@code 0xC3}, then a byte string under the
 *       byte-string rule. Tag 2 or 3 in a wider head is a {@code TypeTag} and fails "Unrecognized
 *       tag" ({@code Read.hs:1486-1489});
 *   <li>a byte string: definite of at most 64 bytes, or indefinite with definite chunks of at most
 *       64 bytes each ({@code decodeBoundedBytes}, {@code decodeBoundedBytesIndef}, {@code
 *       Data.hs:248-266});
 *   <li>a list, definite or indefinite, of {@code Data};
 *   <li>a map of {@code Data} pairs, definite or indefinite; duplicate keys are kept;
 *   <li>a constructor: tag 121 to 127 or 1280 to 1400 over a list of {@code Data}; tag 102 over a
 *       list of exactly two elements, an unsigned integer then a list of {@code Data} ({@code
 *       decodeConstr}, {@code Data.hs:286-307});
 *   <li>everything else (any other tag, text, a float, a simple value, a break) is refused ({@code
 *       Data.hs:228-230}).
 * </ul>
 *
 * <p>There is no depth limit and no canonical-form rule upstream, so there is none here. The walk
 * is iterative and keeps its work stack on the heap; a frame is pushed only for a container whose
 * elements the input still has bytes for, so the stack is bounded by the input length. It reads the
 * bytes where they are and copies nothing.
 *
 * <p>This class is the grammar of the transaction paths only. The script-constant check of {@code
 * plutus-uplc} ({@code PlutusDataValidator}) is a separate implementation.
 *
 * <p>Public for {@link #checkWhole}: an era decoder outside this package that holds one {@code
 * Data} value as bytes judges it by this grammar and no other (the datums of a Dijkstra body's
 * {@code required_top_level_guards}).
 */
public final class PlutusDataGrammar {

  private PlutusDataGrammar() {}

  private static final int MAX_LEAF_BYTES = 64;

  // Frame kinds. A definite frame counts the elements still to read.
  private static final byte DEFINITE = 0;
  private static final byte INDEFINITE_LIST = 1;
  private static final byte INDEFINITE_MAP_AT_KEY = 2;
  private static final byte INDEFINITE_MAP_AT_VALUE = 3;
  private static final byte EXPECT_BREAK = 4;

  /**
   * The offset just past the one {@code Data} value that starts at {@code from}; throws {@link
   * CborException} when the bytes are not one, {@link CborUnderflowException} when they end early.
   */
  static long end(MemorySegment src, long from, long limit) {
    return new Cursor(src, from, limit).walk();
  }

  /** Refuse {@code bytes} unless they are exactly one {@code Data} value ({@code decodeFull'}). */
  public static void checkWhole(MemorySegment bytes) {
    long limit = bytes.byteSize();
    long end = end(bytes, 0, limit);
    if (end != limit) {
      throw new CborException("plutus data: " + (limit - end) + " byte(s) after the Data value");
    }
  }

  private static final class Cursor {
    private final MemorySegment src;
    private final long limit;
    private long at;

    // Work stack: elements left (definite) and the frame kind.
    private long[] remaining = new long[16];
    private byte[] kind = new byte[16];
    private int sp;

    Cursor(MemorySegment src, long from, long limit) {
      this.src = src;
      this.at = from;
      this.limit = limit;
    }

    long walk() {
      remaining[sp] = 1;
      kind[sp++] = DEFINITE;
      while (sp > 0) {
        int top = sp - 1;
        switch (kind[top]) {
          case EXPECT_BREAK -> {
            if (u8() != 0xFF) {
              throw new CborException("plutus data: expected exactly two elements");
            }
            sp--;
            continue;
          }
          case DEFINITE -> {
            if (remaining[top] == 0) {
              sp--;
              continue;
            }
            remaining[top]--;
          }
          case INDEFINITE_LIST -> {
            if (peek() == 0xFF) {
              at++;
              sp--;
              continue;
            }
          }
          case INDEFINITE_MAP_AT_KEY -> {
            if (peek() == 0xFF) {
              at++;
              sp--;
              continue;
            }
            kind[top] = INDEFINITE_MAP_AT_VALUE;
          }
          default -> kind[top] = INDEFINITE_MAP_AT_KEY;
        }
        value();
      }
      return at;
    }

    /** One {@code Data} value: a leaf is consumed, a container pushes its frame. */
    private void value() {
      int initial = u8();
      int major = initial >>> 5;
      int ai = initial & 0x1F;
      switch (major) {
        case 0, 1 -> argument(ai);
        case 2 -> boundedBytes(ai);
        case 4 -> push(listLength(ai), false, false);
        case 5 -> {
          long pairs = listLength(ai);
          // Unsigned: pairs * 2 below must not wrap (a wrapped child budget would pass a
          // small count for a huge map). Unreachable while listLength bounds pairs by the
          // bytes left, but closed explicitly so the choke point never depends on that.
          if (pairs >= 0 && Long.compareUnsigned(pairs, Long.divideUnsigned(-1L, 2)) > 0) {
            throw new CborException("plutus data: map pair count overflows the child budget");
          }
          push(pairs < 0 ? -1 : pairs * 2, true, false);
        }
        case 6 -> tagged(initial, ai);
        default -> throw new CborException("plutus data: unrecognized value (major " + major + ")");
      }
    }

    private void tagged(int initial, int ai) {
      if (initial == 0xC2 || initial == 0xC3) {
        int inner = u8();
        if ((inner >>> 5) != 2) {
          throw new CborException("plutus data: bignum must contain a byte string");
        }
        boundedBytes(inner & 0x1F);
        return;
      }
      long tag = argument(ai);
      if (tag == 102) {
        int outer = u8();
        if ((outer >>> 5) != 4) {
          throw new CborException("plutus data: tag 102 is not over a list");
        }
        long n = listLength(outer & 0x1F);
        if (n >= 0 && n != 2) {
          throw new CborException("plutus data: expected exactly two elements");
        }
        int index = u8();
        if ((index >>> 5) != 0) {
          throw new CborException("plutus data: constructor index is not a Word64");
        }
        argument(index & 0x1F);
        constructorFields(n < 0);
      } else if ((tag >= 121 && tag < 128) || (tag >= 1280 && tag < 1401)) {
        constructorFields(false);
      } else {
        throw new CborException("plutus data: unrecognized tag " + Long.toUnsignedString(tag));
      }
    }

    private void constructorFields(boolean breakAfter) {
      int fields = u8();
      if ((fields >>> 5) != 4) {
        throw new CborException("plutus data: constructor fields are not a list");
      }
      push(listLength(fields & 0x1F), false, breakAfter);
    }

    /** Push the frame of a container; {@code count < 0} is the indefinite form. */
    private void push(long count, boolean map, boolean breakBelow) {
      // Every child takes at least one byte (its head), so a definite count larger than the
      // bytes left cannot complete: fail fast instead of walking to the end of input. Unsigned:
      // a wrapped count (such as pairs * 2 below) still exceeds any real remainder.
      if (count >= 0 && Long.compareUnsigned(count, limit - at) > 0) {
        throw new CborException(
            "plutus data: definite length "
                + Long.toUnsignedString(count)
                + " exceeds the "
                + (limit - at)
                + " byte(s) left");
      }
      if (sp + 2 > remaining.length) {
        // int-doubling arithmetic in long: the work stack grows with nesting depth, and a
        // capped growth keeps a hostile depth claim from wrapping the new length.
        long grown = (long) remaining.length * 2L;
        if (grown > (long) Integer.MAX_VALUE - 8) {
          throw new CborException("plutus data: nesting exceeds the work-stack cap");
        }
        remaining = Arrays.copyOf(remaining, (int) grown);
        kind = Arrays.copyOf(kind, (int) grown);
      }
      if (breakBelow) {
        kind[sp++] = EXPECT_BREAK;
      }
      remaining[sp] = count;
      kind[sp++] = count >= 0 ? DEFINITE : map ? INDEFINITE_MAP_AT_KEY : INDEFINITE_LIST;
    }

    /** {@code decodeBoundedBytes} / {@code decodeBoundedBytesIndef}; the head is consumed. */
    private void boundedBytes(int ai) {
      if (ai != 31) {
        chunk(ai);
        return;
      }
      while (true) {
        int next = u8();
        if (next == 0xFF) {
          return;
        }
        if ((next >>> 5) != 2 || (next & 0x1F) == 31) {
          throw new CborException("plutus data: chunk is not a definite byte string");
        }
        chunk(next & 0x1F);
      }
    }

    private void chunk(int ai) {
      long length = argument(ai);
      if (Long.compareUnsigned(length, MAX_LEAF_BYTES) > 0) {
        throw new CborException("plutus data: ByteString exceeds 64 bytes");
      }
      if (length > limit - at) {
        throw new CborUnderflowException("plutus data: unexpected end of input");
      }
      at += length;
    }

    /** {@code -1} for the indefinite form, else the element count. */
    private long listLength(int ai) {
      if (ai == 31) {
        return -1;
      }
      long n = argument(ai);
      // Every element takes at least one byte, so a larger count is an early end of input.
      if (n < 0 || n > limit - at) {
        throw new CborUnderflowException("plutus data: unexpected end of input");
      }
      return n;
    }

    private long argument(int ai) {
      if (ai < 24) {
        return ai;
      }
      int width =
          switch (ai) {
            case 24 -> 1;
            case 25 -> 2;
            case 26 -> 4;
            case 27 -> 8;
            default -> throw new CborException("plutus data: invalid additional information " + ai);
          };
      long v = 0;
      for (int i = 0; i < width; i++) {
        v = (v << 8) | u8();
      }
      return v;
    }

    private int peek() {
      if (at >= limit) {
        throw new CborUnderflowException("plutus data: unexpected end of input");
      }
      return src.get(ValueLayout.JAVA_BYTE, at) & 0xFF;
    }

    private int u8() {
      int v = peek();
      at++;
      return v;
    }
  }
}
