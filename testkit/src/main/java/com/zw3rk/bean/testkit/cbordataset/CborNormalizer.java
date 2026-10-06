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
package com.zw3rk.bean.testkit.cbordataset;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The shape normaliser of the CBOR dataset's README (<em>Normalization specification</em>), written
 * for this harness and deliberately independent of bean's own CBOR reader and writer: the
 * comparison "bean's re-encoding against the reference" must never run bean's bytes through bean's
 * own codec (CBD rule 12).
 *
 * <p>It parses exactly one CBOR item into a small tree and writes it back in the one form every
 * conforming implementation can agree on:
 *
 * <ul>
 *   <li>indefinite-length arrays and maps become definite, same elements, same order;
 *   <li>chunked byte and text strings become one definite string, chunks concatenated;
 *   <li>every integer, tag and length head is minimal;
 *   <li>a bignum ({@code #6.2} / {@code #6.3} over a byte string) whose value fits a native {@code
 *       uint} / {@code nint} head becomes that head; one that does not fit is kept, with its
 *       leading zero bytes dropped from the magnitude;
 *   <li>a rational ({@code #6.30 [num, den]}, both integers, {@code den > 0}) is reduced to lowest
 *       terms.
 * </ul>
 *
 * Nothing else changes: map key order and duplicate keys survive, tag numbers survive (only their
 * head is minimised), float widths are never shortened and simple values are kept.
 *
 * <p><b>Rational scope.</b> The README table says "a reduced rational with minimal numerator and
 * denominator" without defining the shape. This implementation reduces the {@code #6.30} pair, the
 * only rational encoding in the Cardano CDDL, by the greatest common divisor, and leaves a pair
 * whose denominator is not a positive integer alone (it is not a rational).
 */
public final class CborNormalizer {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final int MAX_DEPTH = 2000;
  private static final int TAG_BIGNUM_POSITIVE = 2;
  private static final int TAG_BIGNUM_NEGATIVE = 3;
  private static final int TAG_RATIONAL = 30;

  private CborNormalizer() {}

  /** Thrown when the bytes are not exactly one well-formed CBOR item. */
  public static final class NormalizeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public NormalizeException(String message) {
      super(message);
    }
  }

  /**
   * The normal form of {@code cbor}, which must be exactly one CBOR item with no trailing bytes.
   */
  public static byte[] normalize(byte[] cbor) {
    Parser p = new Parser(cbor);
    Node root;
    try {
      root = p.item(0);
    } catch (StackOverflowError deep) {
      throw new NormalizeException("nesting too deep to normalise");
    }
    if (p.pos != cbor.length) {
      throw new NormalizeException((cbor.length - p.pos) + " trailing byte(s) after the item");
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(cbor.length);
    write(root, out);
    return out.toByteArray();
  }

  // ---------------------------------------------------------------------------------------- tree

  private sealed interface Node permits Int, Bytes, Text, Arr, MapN, Tag, Simple, Raw {}

  /** An integer of any size: a native head or a bignum, the writer decides which. */
  private record Int(BigInteger value) implements Node {}

  private record Bytes(byte[] data) implements Node {}

  private record Text(byte[] utf8) implements Node {}

  private record Arr(List<Node> items) implements Node {}

  private record MapN(List<Node[]> entries) implements Node {}

  private record Tag(long number, Node content) implements Node {}

  private record Simple(int value) implements Node {}

  /** A float, kept byte for byte so its width never changes. */
  private record Raw(byte[] bytes) implements Node {}

  // -------------------------------------------------------------------------------------- parser

  private static final class Parser {
    private final byte[] in;
    int pos;

    Parser(byte[] in) {
      this.in = in;
    }

    private int next() {
      if (pos >= in.length) {
        throw new NormalizeException("truncated item");
      }
      return in[pos++] & 0xff;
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
            default -> throw new NormalizeException("invalid additional information " + ai);
          };
      long v = 0;
      for (int i = 0; i < width; i++) {
        v = (v << 8) | next();
      }
      return v;
    }

    private static BigInteger unsigned(long v) {
      BigInteger b = BigInteger.valueOf(v);
      return v < 0 ? b.add(TWO_64) : b;
    }

    private int length(long v) {
      if (v < 0 || v > in.length - pos) {
        throw new NormalizeException("length " + Long.toUnsignedString(v) + " exceeds the input");
      }
      return (int) v;
    }

    private byte[] take(int n) {
      byte[] b = Arrays.copyOfRange(in, pos, pos + n);
      pos += n;
      return b;
    }

    Node item(int depth) {
      if (depth > MAX_DEPTH) {
        throw new NormalizeException("nesting too deep to normalise");
      }
      int initial = next();
      int major = initial >> 5;
      int ai = initial & 0x1f;
      switch (major) {
        case 0:
          return new Int(unsigned(argument(ai)));
        case 1:
          return new Int(BigInteger.ONE.negate().subtract(unsigned(argument(ai))));
        case 2:
          return new Bytes(string(2, ai));
        case 3:
          return new Text(string(3, ai));
        case 4:
          return array(ai, depth);
        case 5:
          return map(ai, depth);
        case 6:
          return tag(argument(ai), depth);
        default:
          return simpleOrFloat(ai);
      }
    }

    /** A definite string, or the concatenation of the definite chunks of an indefinite one. */
    private byte[] string(int major, int ai) {
      if (ai != 31) {
        return take(length(argument(ai)));
      }
      ByteArrayOutputStream joined = new ByteArrayOutputStream();
      while (true) {
        int initial = next();
        if (initial == 0xff) {
          return joined.toByteArray();
        }
        int chunkAi = initial & 0x1f;
        if (initial >> 5 != major || chunkAi == 31) {
          throw new NormalizeException("a chunk of an indefinite string must be a definite string");
        }
        joined.writeBytes(take(length(argument(chunkAi))));
      }
    }

    private Node array(int ai, int depth) {
      List<Node> items = new ArrayList<>();
      if (ai == 31) {
        while (!breakNext()) {
          items.add(item(depth + 1));
        }
      } else {
        int n = length(argument(ai)); // every item takes at least one byte
        for (int i = 0; i < n; i++) {
          items.add(item(depth + 1));
        }
      }
      return new Arr(items);
    }

    private Node map(int ai, int depth) {
      List<Node[]> entries = new ArrayList<>();
      if (ai == 31) {
        while (!breakNext()) {
          Node key = item(depth + 1);
          entries.add(new Node[] {key, item(depth + 1)});
        }
      } else {
        int n = length(argument(ai)); // every entry takes at least two bytes
        for (int i = 0; i < n; i++) {
          Node key = item(depth + 1);
          entries.add(new Node[] {key, item(depth + 1)});
        }
      }
      return new MapN(entries);
    }

    private boolean breakNext() {
      if (pos >= in.length) {
        throw new NormalizeException("truncated item: indefinite container never closed");
      }
      if ((in[pos] & 0xff) == 0xff) {
        pos++;
        return true;
      }
      return false;
    }

    private Node tag(long number, int depth) {
      Node content = item(depth + 1);
      if (number == TAG_BIGNUM_POSITIVE || number == TAG_BIGNUM_NEGATIVE) {
        if (content instanceof Bytes b) {
          BigInteger magnitude = new BigInteger(1, b.data());
          return new Int(
              number == TAG_BIGNUM_POSITIVE
                  ? magnitude
                  : BigInteger.ONE.negate().subtract(magnitude));
        }
      }
      if (number == TAG_RATIONAL
          && content instanceof Arr a
          && a.items().size() == 2
          && a.items().get(0) instanceof Int num
          && a.items().get(1) instanceof Int den
          && den.value().signum() > 0) {
        BigInteger gcd = num.value().gcd(den.value());
        return new Tag(
            number,
            new Arr(List.of(new Int(num.value().divide(gcd)), new Int(den.value().divide(gcd)))));
      }
      return new Tag(number, content);
    }

    private Node simpleOrFloat(int ai) {
      if (ai < 24) {
        return new Simple(ai);
      }
      if (ai == 24) {
        int v = next();
        if (v < 32) {
          throw new NormalizeException("simple value " + v + " must use the one-byte head");
        }
        return new Simple(v);
      }
      if (ai >= 25 && ai <= 27) {
        int width = 2 << (ai - 25);
        byte[] raw = new byte[1 + width];
        raw[0] = (byte) (0xe0 | ai);
        System.arraycopy(take(width), 0, raw, 1, width);
        return new Raw(raw);
      }
      throw new NormalizeException(
          ai == 31 ? "unexpected break" : "invalid additional information " + ai);
    }
  }

  // -------------------------------------------------------------------------------------- writer

  private static void head(ByteArrayOutputStream out, int major, long v) {
    int m = major << 5;
    if (v >= 0 && v < 24) {
      out.write(m | (int) v);
    } else if (v >= 0 && v <= 0xff) {
      out.write(m | 24);
      out.write((int) v);
    } else if (v >= 0 && v <= 0xffff) {
      out.write(m | 25);
      out.write((int) (v >> 8));
      out.write((int) v);
    } else if (v >= 0 && v <= 0xffffffffL) {
      out.write(m | 26);
      for (int s = 24; s >= 0; s -= 8) {
        out.write((int) (v >> s));
      }
    } else {
      out.write(m | 27);
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (v >> s));
      }
    }
  }

  private static byte[] magnitudeBytes(BigInteger magnitude) {
    byte[] b = magnitude.toByteArray();
    int skip = 0;
    while (skip < b.length - 1 && b[skip] == 0) {
      skip++;
    }
    return Arrays.copyOfRange(b, skip, b.length);
  }

  private static void writeInt(BigInteger v, ByteArrayOutputStream out) {
    boolean negative = v.signum() < 0;
    BigInteger argument = negative ? BigInteger.ONE.negate().subtract(v) : v;
    if (argument.compareTo(TWO_64) < 0) {
      head(out, negative ? 1 : 0, argument.longValue());
      return;
    }
    head(out, 6, negative ? TAG_BIGNUM_NEGATIVE : TAG_BIGNUM_POSITIVE);
    byte[] magnitude = magnitudeBytes(argument);
    head(out, 2, magnitude.length);
    out.writeBytes(magnitude);
  }

  private static void write(Node node, ByteArrayOutputStream out) {
    switch (node) {
      case Int i -> writeInt(i.value(), out);
      case Bytes b -> {
        head(out, 2, b.data().length);
        out.writeBytes(b.data());
      }
      case Text t -> {
        head(out, 3, t.utf8().length);
        out.writeBytes(t.utf8());
      }
      case Arr a -> {
        head(out, 4, a.items().size());
        a.items().forEach(x -> write(x, out));
      }
      case MapN m -> {
        head(out, 5, m.entries().size());
        for (Node[] e : m.entries()) {
          write(e[0], out);
          write(e[1], out);
        }
      }
      case Tag t -> {
        head(out, 6, t.number());
        write(t.content(), out);
      }
      case Simple s -> {
        if (s.value() < 24) {
          out.write(0xe0 | s.value());
        } else {
          out.write(0xf8);
          out.write(s.value());
        }
      }
      case Raw r -> out.writeBytes(r.bytes());
    }
  }
}
