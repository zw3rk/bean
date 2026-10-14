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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Expected Plutus {@code Data} trees for the V4 context tests, written by hand from the
 * specification, and the two routes that compare a tree with an encoder's bytes: bean's own {@code
 * Data} primitives ({@link ScriptDataBuilder}), and plutus's {@code encodeData} ({@code
 * plutus-core/plutus-core/src/PlutusCore/Data.hs:146-197} at plutus {@code 261766ad}: a non-empty
 * list indefinite, an empty one {@code 0x80}, a map definite, {@code Constr} tags 121-127 and
 * 1280-1400) against bean's {@code serialiseData} of the encoder's bytes.
 */
final class DataTrees {

  private DataTrees() {}

  /** A {@code Data} tree. */
  sealed interface D permits C, L, M, I, B {}

  /** {@code Constr tag fields}. */
  record C(long tag, List<D> fields) implements D {}

  /** {@code List items}. */
  record L(List<D> items) implements D {}

  /** {@code Map pairs}, in the given order. */
  record M(List<List<D>> pairs) implements D {}

  /** {@code I value}. */
  record I(BigInteger value) implements D {}

  /** {@code B bytes}. */
  record B(byte[] bytes) implements D {}

  static D constr(long tag, D... fields) {
    return new C(tag, List.of(fields));
  }

  static D list(D... items) {
    return new L(List.of(items));
  }

  static D list(List<D> items) {
    return new L(items);
  }

  static List<D> pair(D key, D value) {
    return List.of(key, value);
  }

  @SafeVarargs
  static D map(List<D>... pairs) {
    return new M(List.of(pairs));
  }

  static D map(List<List<D>> pairs) {
    return new M(pairs);
  }

  static D i(long value) {
    return new I(BigInteger.valueOf(value));
  }

  static D b(byte[] bytes) {
    return new B(bytes);
  }

  static final D NOTHING = constr(1);

  static D just(D d) {
    return constr(0, d);
  }

  static D keyCred(byte[] hash) {
    return constr(0, b(hash));
  }

  static D scriptCred(byte[] hash) {
    return constr(1, b(hash));
  }

  /** A {@code Value} with its ada entry first, then the given policy maps. */
  @SafeVarargs
  static D value(long coin, List<D>... policies) {
    List<List<D>> pairs = new ArrayList<>();
    pairs.add(pair(b(new byte[0]), map(pair(b(new byte[0]), i(coin)))));
    pairs.addAll(List.of(policies));
    return new M(pairs);
  }

  /** Route one: the tree in bean's {@code Data} primitives. */
  static byte[] bean(D d) {
    return switch (d) {
      case C c ->
          ScriptDataBuilder.constr(c.tag(), c.fields().stream().map(DataTrees::bean).toList());
      case L l -> ScriptDataBuilder.list(l.items().stream().map(DataTrees::bean).toList());
      case M m ->
          ScriptDataBuilder.map(
              m.pairs().stream().map(p -> new byte[][] {bean(p.get(0)), bean(p.get(1))}).toList());
      case I n -> ScriptDataBuilder.iBig(n.value());
      case B bs -> ScriptDataBuilder.b(bs.bytes());
    };
  }

  /** Route two: the tree as plutus's {@code encodeData} writes it. */
  static byte[] plutus(D d) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    plutus(d, out);
    return out.toByteArray();
  }

  private static void plutus(D d, ByteArrayOutputStream out) {
    switch (d) {
      case C c -> {
        if (c.tag() >= 0 && c.tag() < 7) {
          head(out, 6, 121 + c.tag());
        } else if (c.tag() >= 7 && c.tag() < 128) {
          head(out, 6, 1280 + (c.tag() - 7));
        } else {
          throw new IllegalArgumentException("tag-102 Constr is not used here");
        }
        plutusList(c.fields(), out);
      }
      case L l -> plutusList(l.items(), out);
      case M m -> {
        head(out, 5, m.pairs().size());
        for (List<D> p : m.pairs()) {
          plutus(p.get(0), out);
          plutus(p.get(1), out);
        }
      }
      case I n -> {
        if (n.value().bitLength() >= 64) {
          throw new IllegalArgumentException("bignum is not used here");
        }
        long v = n.value().longValueExact();
        if (v >= 0) {
          head(out, 0, v);
        } else {
          head(out, 1, -1 - v);
        }
      }
      case B bs -> {
        if (bs.bytes().length > 64) {
          throw new IllegalArgumentException("chunked bytestring is not used here");
        }
        head(out, 2, bs.bytes().length);
        out.writeBytes(bs.bytes());
      }
    }
  }

  private static void plutusList(List<D> items, ByteArrayOutputStream out) {
    if (items.isEmpty()) {
      out.write(0x80);
      return;
    }
    out.write(0x9f);
    for (D item : items) {
      plutus(item, out);
    }
    out.write(0xff);
  }

  private static void head(ByteArrayOutputStream out, int major, long n) {
    int m = major << 5;
    if (n < 24) {
      out.write(m | (int) n);
    } else if (n < 0x100) {
      out.write(m | 24);
      out.write((int) n);
    } else if (n < 0x10000) {
      out.write(m | 25);
      out.write((int) (n >> 8));
      out.write((int) n);
    } else if (n < 0x1_0000_0000L) {
      out.write(m | 26);
      for (int s = 24; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    } else {
      out.write(m | 27);
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    }
  }

  private static byte[] serialiseData(byte[] data) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(data)));
    return ((UplcAst.Const.ByteStringValue) result).bytes();
  }

  /** {@code actual} is the {@code expected} tree, by both routes. */
  static void assertEncodes(D expected, byte[] actual) {
    java.util.HexFormat hex = java.util.HexFormat.of();
    assertArrayEquals(
        bean(expected), actual, () -> "route one (bean primitives): got " + hex.formatHex(actual));
    byte[] canonical = serialiseData(actual);
    assertArrayEquals(
        plutus(expected),
        canonical,
        () -> "route two (plutus encodeData): got " + hex.formatHex(canonical));
  }
}
