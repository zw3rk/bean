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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * P-EQ: an {@code equalsData} application — its {@link ExMemory#dataSize} charge and the {@link
 * BuiltinData#equalsData} comparison — re-decoded every node, so its work grew with bytes × depth.
 * {@link EqualsDataScalingMeasurement} measured, before the fix, on nested one-element lists:
 *
 * <pre>
 *   depth   bytes   dataSize    equalsData
 *     500    1001     4.0 ms       4.1 ms
 *   1 000    2001    15.5 ms      15.4 ms
 *   2 000    4001    60.6 ms      60.8 ms
 *   4 000    8001   191.8 ms     196.6 ms
 *   8 000   16001   834.7 ms     816.6 ms   (x4 per doubling: quadratic)
 * </pre>
 *
 * The charge is linear in the {@code Data} size, so a 16 KB datum bought 1.6 s of CEK time per
 * call. The fix walks each encoding once. It must not change a single result: equality stays
 * derived {@code Eq Data} and the size stays the cost-model measure, so the old recursive code is
 * kept here as the oracle and compared on random valid {@code Data} and on corrupted bytes.
 */
final class Regression_p_eq_equals_data_is_linear {

  // ---- the pre-fix implementations, verbatim, as the oracle ------------------------------------

  private static long oldDataSize(byte[] cbor, int depth) {
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new CekMachine.CekException(
          "dataSize: Data nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    return switch (Builtins.classifyData(cbor)) {
      case 4 -> 4 + ExMemory.memInteger(Builtins.decodeCborInteger(cbor));
      case 5 -> 4 + ExMemory.byteStringWords(Builtins.decodeCborByteString(cbor).length);
      case 3 -> {
        long s = 4;
        for (var e : Builtins.decodeCborList(cbor).elements()) {
          s += oldDataSize(bytes(e), depth + 1);
        }
        yield s;
      }
      case 2 -> {
        long s = 4;
        for (var e : Builtins.decodeCborMap(cbor).elements()) {
          var p = (UplcAst.Const.ProtoPair) e;
          s += oldDataSize(bytes(p.fst()), depth + 1) + oldDataSize(bytes(p.snd()), depth + 1);
        }
        yield s;
      }
      case 1 -> {
        long s = 4;
        var fields = (UplcAst.Const.ProtoList) Builtins.decodeCborConstr(cbor).snd();
        for (var e : fields.elements()) {
          s += oldDataSize(bytes(e), depth + 1);
        }
        yield s;
      }
      default -> 4;
    };
  }

  private static boolean oldEquals(byte[] a, byte[] b, int depth) {
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new CekMachine.CekException(
          "equalsData: Data nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    int ca = BuiltinCbor.classifyData(a);
    int cb = BuiltinCbor.classifyData(b);
    if (ca != cb) {
      return false;
    }
    return switch (ca) {
      case 4 -> BuiltinCbor.decodeCborInteger(a).equals(BuiltinCbor.decodeCborInteger(b));
      case 5 ->
          Arrays.equals(BuiltinCbor.decodeCborByteString(a), BuiltinCbor.decodeCborByteString(b));
      case 3 -> oldListEquals(BuiltinCbor.decodeCborList(a), BuiltinCbor.decodeCborList(b), depth);
      case 1 -> {
        var pa = BuiltinCbor.decodeCborConstr(a);
        var pb = BuiltinCbor.decodeCborConstr(b);
        yield ((UplcAst.Const.IntegerValue) pa.fst())
                .value()
                .equals(((UplcAst.Const.IntegerValue) pb.fst()).value())
            && oldListEquals(
                (UplcAst.Const.ProtoList) pa.snd(), (UplcAst.Const.ProtoList) pb.snd(), depth);
      }
      case 2 -> {
        var ma = BuiltinCbor.decodeCborMap(a).elements();
        var mb = BuiltinCbor.decodeCborMap(b).elements();
        if (ma.size() != mb.size()) {
          yield false;
        }
        for (int i = 0; i < ma.size(); i++) {
          var pa = (UplcAst.Const.ProtoPair) ma.get(i);
          var pb = (UplcAst.Const.ProtoPair) mb.get(i);
          if (!oldEquals(bytes(pa.fst()), bytes(pb.fst()), depth + 1)
              || !oldEquals(bytes(pa.snd()), bytes(pb.snd()), depth + 1)) {
            yield false;
          }
        }
        yield true;
      }
      default -> Arrays.equals(a, b);
    };
  }

  private static boolean oldListEquals(
      UplcAst.Const.ProtoList la, UplcAst.Const.ProtoList lb, int depth) {
    if (la.elements().size() != lb.elements().size()) {
      return false;
    }
    for (int i = 0; i < la.elements().size(); i++) {
      if (!oldEquals(bytes(la.elements().get(i)), bytes(lb.elements().get(i)), depth + 1)) {
        return false;
      }
    }
    return true;
  }

  private static byte[] bytes(UplcAst.Const c) {
    return ((UplcAst.Const.DataValue) c).cbor();
  }

  // ---- random Data in every encoding the decoder accepts ---------------------------------------

  private static void head(ByteArrayOutputStream o, int major, long v, int width) {
    int m = major << 5;
    switch (width) {
      case 0 -> o.write(m | (int) v);
      case 1 -> {
        o.write(m | 24);
        o.write((int) v);
      }
      case 2 -> {
        o.write(m | 25);
        o.write((int) (v >> 8));
        o.write((int) v);
      }
      case 4 -> {
        o.write(m | 26);
        for (int s = 24; s >= 0; s -= 8) o.write((int) (v >> s));
      }
      default -> {
        o.write(m | 27);
        for (int s = 56; s >= 0; s -= 8) o.write((int) (v >> s));
      }
    }
  }

  /** A head for {@code v} at a random legal width (minimal or wider). */
  private static void anyHead(Random r, ByteArrayOutputStream o, int major, long v) {
    int min = v < 24 ? 0 : v < 256 ? 1 : v < 65536 ? 2 : v <= 0xFFFFFFFFL ? 4 : 8;
    int[] widths = {0, 1, 2, 4, 8};
    int w;
    do {
      w = widths[r.nextInt(widths.length)];
    } while (w < min || (w == 0 && v >= 24));
    head(o, major, v, w);
  }

  private static void gen(Random r, ByteArrayOutputStream o, int budget) {
    int kind = budget <= 0 ? r.nextInt(2) : r.nextInt(5);
    switch (kind) {
      case 0 -> { // I
        int form = r.nextInt(3);
        if (form == 0) {
          anyHead(r, o, r.nextBoolean() ? 0 : 1, r.nextInt(1000));
        } else if (form == 1) {
          anyHead(r, o, r.nextBoolean() ? 0 : 1, r.nextLong() & Long.MAX_VALUE);
        } else {
          byte[] mag = new byte[1 + r.nextInt(12)];
          r.nextBytes(mag);
          o.write(r.nextBoolean() ? 0xC2 : 0xC3);
          head(o, 2, mag.length, 0);
          o.writeBytes(mag);
        }
      }
      case 1 -> { // B
        byte[] b = new byte[r.nextInt(80)];
        r.nextBytes(b);
        if (r.nextBoolean()) {
          anyHead(r, o, 2, b.length);
          o.writeBytes(b);
        } else {
          o.write(0x5f);
          for (int off = 0; off < b.length; off += 17) {
            int n = Math.min(17, b.length - off);
            head(o, 2, n, 0);
            o.write(b, off, n);
          }
          o.write(0xff);
        }
      }
      case 2 -> seq(r, o, 4, budget, false); // List
      case 3 -> seq(r, o, 5, budget, true); // Map
      default -> { // Constr
        int form = r.nextInt(3);
        if (form == 0) {
          anyHead(r, o, 6, 121 + r.nextInt(7));
        } else if (form == 1) {
          anyHead(r, o, 6, 1280 + r.nextInt(121));
        } else {
          anyHead(r, o, 6, 102);
          o.write(0x82);
          anyHead(r, o, 0, r.nextInt(3) == 0 ? r.nextLong() & Long.MAX_VALUE : r.nextInt(300));
        }
        seq(r, o, 4, budget, false);
      }
    }
  }

  private static void seq(Random r, ByteArrayOutputStream o, int major, int budget, boolean pairs) {
    int n = r.nextInt(4);
    boolean indefinite = r.nextBoolean();
    if (indefinite) {
      o.write((major << 5) | 31);
    } else {
      anyHead(r, o, major, n);
    }
    for (int i = 0; i < n * (pairs ? 2 : 1); i++) {
      gen(r, o, budget - 1 - r.nextInt(2));
    }
    if (indefinite) {
      o.write(0xff);
    }
  }

  private static byte[] randomData(Random r) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    gen(r, o, 5);
    return o.toByteArray();
  }

  /** The outcome of a call: its value, or "throws". */
  private static String outcome(java.util.function.Supplier<Object> f) {
    try {
      return String.valueOf(f.get());
    } catch (RuntimeException e) {
      return "throws";
    }
  }

  // ---- equivalence ------------------------------------------------------------------------------

  @Test
  void theOnePassSizeEqualsTheOldMeasureOnRandomData() {
    Random r = new Random(0x9E0);
    for (int i = 0; i < 20_000; i++) {
      byte[] d = randomData(r);
      assertEquals(oldDataSize(d, 0), ExMemory.dataSize(d), () -> hex(d));
    }
  }

  @Test
  void theOnePassEqualityAgreesWithTheOldOneOnRandomData() {
    Random r = new Random(0x9E1);
    int equalPairs = 0;
    for (int i = 0; i < 20_000; i++) {
      byte[] a = randomData(r);
      // Half the time compare against a re-encoding of the same value (widths, definite vs
      // indefinite, bignum vs not), so the "equal" branch is exercised, not only the fast "differ".
      byte[] b = r.nextBoolean() ? randomData(r) : BuiltinCbor.canonicalizeData(a);
      boolean expected = oldEquals(a, b, 0);
      equalPairs += expected ? 1 : 0;
      assertEquals(expected, BuiltinData.dataStructEquals(a, b), () -> hex(a) + " vs " + hex(b));
    }
    assertTrue(equalPairs > 5_000, "the equal branch was exercised: " + equalPairs);
  }

  /**
   * Corrupted Data — byte flips and truncations of valid Data — that is still one complete CBOR
   * item: the old and new code must agree on the value or both refuse. That is the domain that can
   * reach these walks: a redeemer or datum is read off the wire as one complete item, and a builtin
   * only ever builds complete items. (On a truncated buffer the two differ, and neither is
   * upstream: the old skip ran past the end and zero-padded the copied child.)
   *
   * <p>Equality is checked as the builtin applies it — both arguments are measured for the charge
   * first, and only then compared — because that is the only way a comparison is reached. On its
   * own, the lockstep comparison can stop at the first difference where the old one had already
   * refused a non-Data later element; the measure has walked every element before that.
   */
  @Test
  void corruptedCompleteItemsGiveTheSameVerdictAsBefore() {
    Random r = new Random(0x9E2);
    int compared = 0;
    int refused = 0;
    for (int i = 0; i < 40_000; i++) {
      byte[] d = randomData(r);
      byte[] m = r.nextBoolean() ? Arrays.copyOf(d, r.nextInt(d.length) + 1) : d.clone();
      m[r.nextInt(m.length)] ^= (byte) (1 << r.nextInt(8));
      if (!oneCompleteItem(m)) {
        continue;
      }
      compared++;
      byte[] bad = m;
      refused += outcome(() -> ExMemory.dataSize(bad)).equals("throws") ? 1 : 0;
      assertEquals(
          outcome(() -> oldDataSize(bad, 0)),
          outcome(() -> ExMemory.dataSize(bad)),
          () -> hex(bad));
      assertEquals(
          outcome(() -> oldDataSize(bad, 0) + oldDataSize(d, 0) + (oldEquals(bad, d, 0) ? 1 : 0)),
          outcome(
              () ->
                  ExMemory.dataSize(bad)
                      + ExMemory.dataSize(d)
                      + (BuiltinData.dataStructEquals(bad, d) ? 1 : 0)),
          () -> hex(bad) + " vs " + hex(d));
    }
    assertTrue(compared > 5_000 && refused > 500, compared + " compared, " + refused + " refused");
  }

  private static boolean oneCompleteItem(byte[] m) {
    try {
      com.zw3rk.bean.cbor.CborReader reader =
          new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(m));
      reader.skipValue();
      return !reader.hasRemaining();
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- the scaling itself -----------------------------------------------------------------------

  /**
   * Node entries of one production {@code equalsData} application (both {@code dataSize} charges
   * and the comparison) at {@code depth}. The one-pass walks enter once per node. The pre-fix
   * oracle re-enters {@code skipCborValue} once per enclosing level; counted the same way its ratio
   * is ~64 (red: {@code logs/ws36-p-eq-red.log}, 63.94).
   */
  private static long applicationNodes(int depth) {
    byte[] a = EqualsDataScalingMeasurement.nestedList(depth);
    byte[] b = EqualsDataScalingMeasurement.nestedList(depth);
    long[] nodes = new long[1];
    long charge =
        DeepStack.run(
            "p-eq",
            () -> {
              BuiltinCbor.walkNodes = nodes;
              try {
                return ExMemory.dataSize(a)
                    + ExMemory.dataSize(b)
                    + (BuiltinData.dataStructEquals(a, b) ? 1 : 0);
              } finally {
                BuiltinCbor.walkNodes = null;
              }
            });
    // 4 words per list node, plus the integer leaf (the other test's 4*depth+5), twice, plus 1
    // for the equal comparison. Using the charge keeps the walk from being discarded.
    assertEquals(2 * (4L * depth + 5) + 1, charge, "depth " + depth);
    return nodes[0];
  }

  @Test
  void eightTimesTheDepthCostsFarLessThanSixtyFourTimesTheWork() {
    long small = applicationNodes(1_000);
    long large = applicationNodes(8_000);
    // One-pass work is one entry per node: 8x depth is a ratio near 8. The old walk re-enters
    // skipCborValue once per enclosing level, so the same ratio is near 64. Timer noise cannot
    // move a count. The bound sits between the two.
    double ratio = (double) large / small;
    assertTrue(
        small > 0 && ratio < 24,
        "equalsData application node-visits scaled by "
            + ratio
            + " for 8x the depth (small="
            + small
            + " large="
            + large
            + ")");
  }

  @Test
  void deepEqualDataIsEqualAndDifferentDataIsNot() {
    byte[] a = EqualsDataScalingMeasurement.nestedList(8_000);
    byte[] b = a.clone();
    assertTrue(DeepStack.run("p-eq", () -> BuiltinData.dataStructEquals(a, b)));
    b[8_000] = 0x01; // the innermost integer
    assertEquals(false, DeepStack.run("p-eq", () -> BuiltinData.dataStructEquals(a, b)));
    assertEquals(4L * 8_000 + 5, DeepStack.run("p-eq", () -> ExMemory.dataSize(a)));
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
