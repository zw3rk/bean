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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HexFormat;

/**
 * B1: value comparison and short rendering of parameter-array entries. Two entries are equal when
 * they hold the same value: a rational is compared reduced ({@code [2,10]} equals {@code [1,5]}), a
 * definite and an indefinite array are the same list. Anything else is compared byte for byte.
 */
final class ParamCbor {

  private ParamCbor() {}

  /** The entry with rationals reduced and lengths definite; a value this cannot walk is raw. */
  static byte[] canonical(byte[] item) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(item));
      CborWriter w = new CborWriter(item.length + 8);
      walk(r, w);
      return w.toByteArray();
    } catch (RuntimeException unwalkable) {
      return item;
    }
  }

  static boolean sameValue(byte[] a, byte[] b) {
    return java.util.Arrays.equals(canonical(a), canonical(b));
  }

  private static void walk(CborReader r, CborWriter w) {
    switch (r.peekMajorType()) {
      case 0, 1 -> w.writeInteger(r.readBigInteger());
      case 4 -> {
        long n = r.readArrayHeader();
        java.util.List<byte[]> items = new java.util.ArrayList<>();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          CborWriter inner = new CborWriter(16);
          walk(r, inner);
          items.add(inner.toByteArray());
        }
        w.writeArrayHeader(items.size());
        items.forEach(w::writeEncoded);
      }
      case 5 -> {
        long n = r.readMapHeader();
        java.util.List<byte[]> pairs = new java.util.ArrayList<>();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          CborWriter inner = new CborWriter(32);
          walk(r, inner);
          walk(r, inner);
          pairs.add(inner.toByteArray());
        }
        w.writeMapHeader(pairs.size());
        pairs.forEach(w::writeEncoded);
      }
      case 6 -> {
        long tag = r.readTag();
        if (tag == 30) {
          long len = r.readArrayHeader();
          if (len != 2) {
            throw new IllegalArgumentException("not a rational");
          }
          Ratio ratio = new Ratio(r.readBigInteger(), r.readBigInteger());
          w.writeTag(30)
              .writeArrayHeader(2)
              .writeInteger(ratio.numerator())
              .writeInteger(ratio.denominator());
        } else {
          w.writeTag(tag);
          walk(r, w);
        }
      }
      default -> {
        long start = r.position();
        r.skipValue();
        w.writeEncoded(r.copyBytes(start, r.position()));
      }
    }
  }

  /** A short human form: numbers, {@code n/d}, lists; long or odd items as a length and prefix. */
  static String show(byte[] item) {
    if (item == null) {
      return "absent";
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(item));
      StringBuilder out = new StringBuilder();
      render(r, out, 0);
      return out.length() > 160 ? out.substring(0, 157) + "..." : out.toString();
    } catch (RuntimeException unwalkable) {
      return rawHex(item);
    }
  }

  private static void render(CborReader r, StringBuilder out, int depth) {
    switch (r.peekMajorType()) {
      case 0, 1 -> out.append(r.readBigInteger());
      case 4 -> {
        long n = r.readArrayHeader();
        out.append('[');
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          if (i > 0) {
            out.append(',');
          }
          if (i >= 12) {
            out.append("...");
            while (n < 0 ? !r.tryReadBreak() : ++i < n) {
              r.skipValue();
            }
            break;
          }
          render(r, out, depth + 1);
        }
        out.append(']');
      }
      case 5 -> {
        long n = r.readMapHeader();
        out.append('{');
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          if (i > 0) {
            out.append(',');
          }
          render(r, out, depth + 1);
          out.append(':');
          if (r.peekMajorType() == 4) {
            long len = r.readArrayHeader();
            out.append(len).append(" values");
            for (long k = 0; len < 0 ? !r.tryReadBreak() : k < len; k++) {
              r.skipValue();
            }
          } else {
            render(r, out, depth + 1);
          }
        }
        out.append('}');
      }
      case 6 -> {
        long tag = r.readTag();
        if (tag == 30 && r.peekMajorType() == 4) {
          long n = r.readArrayHeader();
          if (n == 2) {
            Ratio ratio = new Ratio(r.readBigInteger(), r.readBigInteger());
            out.append(ratio.numerator()).append('/').append(ratio.denominator());
          } else {
            // AD23: a tag-30 array of another arity names the tag only; its items are skipped, not
            // rendered as phantom siblings of the enclosing array.
            out.append("tag30");
            for (long k = 0; n < 0 ? !r.tryReadBreak() : k < n; k++) {
              r.skipValue();
            }
          }
        } else {
          // AD23: name the tag and skip its payload (walk() walks it), so the payload is not
          // rendered as a phantom sibling inside an enclosing array or map.
          out.append("tag").append(tag);
          r.skipValue();
        }
      }
      default -> {
        long start = r.position();
        r.skipValue();
        byte[] raw = r.copyBytes(start, r.position());
        out.append(raw.length == 1 && raw[0] == (byte) 0xf6 ? "null" : rawHex(raw));
      }
    }
  }

  private static String rawHex(byte[] b) {
    String hex = HexFormat.of().formatHex(b);
    return hex.length() > 40 ? hex.substring(0, 40) + "..." : hex;
  }

  /** Value of a single unsigned integer entry, or -1. */
  static long uint(byte[] item) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(item));
      return r.peekMajorType() == 0 ? r.readUInt() : -1;
    } catch (RuntimeException e) {
      return -1;
    }
  }

  /** The rational held by a tag-30 entry. */
  static Ratio ratio(byte[] item) {
    CborReader r = new CborReader(MemorySegment.ofArray(item));
    r.readTag();
    r.readArrayHeader();
    BigInteger n = r.readBigInteger();
    return new Ratio(n, r.readBigInteger());
  }
}
