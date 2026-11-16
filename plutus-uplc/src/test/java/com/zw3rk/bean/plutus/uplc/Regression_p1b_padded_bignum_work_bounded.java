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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression P1b: a tag-2/3 bignum may carry any number of leading zero bytes in full 64-byte
 * chunks (upstream {@code decodeBoundedBigInteger}, {@code Data.hs@d42f3e6897:243-266}): {@code c2
 * 5f (58 40 00x64)x230 41 01 ff} is 15,185 bytes for the integer 1, charged as a small integer. The
 * P1 chunk rewrite left it (its chunking is canonical) and every integer comparison or
 * serialisation decoded the whole payload. A value entering evaluation now has such a bignum
 * rewritten once to the canonical encoding of the same integer; value, measures, charges and {@code
 * serialiseData} output are unchanged.
 *
 * <p>(-) fail before the fix; (+) hold on both.
 */
final class Regression_p1b_padded_bignum_work_bounded {

  private static final HexFormat HEX = HexFormat.of();

  private static long allocated() {
    return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean())
        .getCurrentThreadAllocatedBytes();
  }

  /**
   * This thread's CPU time. The work bounds below are on it, not on wall time: on a loaded 2-vCPU
   * CI runner the wall clock also counts the time the thread was not scheduled at all (146 ms wall
   * for a 2 ms comparison), which says nothing about the work the comparison does.
   */
  private static long cpuNanos() {
    return ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  /** {@code tag 5f (58 40 00x64)xchunks <last> ff}: the integer of {@code last}'s payload. */
  static byte[] padded(int tagHead, int chunks, String last) {
    StringBuilder sb = new StringBuilder(String.format("%02x5f", tagHead));
    for (int i = 0; i < chunks; i++) {
      sb.append("5840").append("00".repeat(64));
    }
    sb.append(last).append("ff");
    return HEX.parseHex(sb.toString());
  }

  private static UplcAst.Const list(List<UplcAst.Const> xs) {
    return eval(
        UplcAst.BuiltinFunction.LIST_DATA, new UplcAst.Const.ProtoList(UplcAst.Type.DATA, xs));
  }

  private static double nanosPerCompare(UplcAst.Const a, UplcAst.Const b, int reps) {
    for (int i = 0; i < 200; i++) {
      eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    }
    long t0 = cpuNanos();
    for (int i = 0; i < reps; i++) {
      eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    }
    return (cpuNanos() - t0) / (double) reps;
  }

  /**
   * CPU ns per {@code equalsData} for the heavy pair and the canonical pair, best of 3 rounds each.
   * Both pairs are warmed before either is measured, so the heavy pair is not the one that pays
   * for a JIT that a 2-vCPU runner compiles late. Before P1b the heavy pair took 9-13 us a call in
   * every round, so the best round still fails the bound.
   */
  private static double[] perCompare(
      UplcAst.Const x, UplcAst.Const y, UplcAst.Const c1, UplcAst.Const c2) {
    nanosPerCompare(x, y, 2_000);
    nanosPerCompare(c1, c2, 2_000);
    double heavy = Double.MAX_VALUE;
    double canonical = Double.MAX_VALUE;
    for (int round = 0; round < 3; round++) {
      heavy = Math.min(heavy, nanosPerCompare(x, y, 20_000));
      canonical = Math.min(canonical, nanosPerCompare(c1, c2, 20_000));
    }
    return new double[] {heavy, canonical};
  }

  /** (-) The reviewer's doubling shape (k = 12, 12 distinct seam copies a side, 76% charge). */
  @Test
  void doublingOverDistinctPaddedBignumsIsBounded() {
    List<UplcAst.Const> left = new ArrayList<>();
    List<UplcAst.Const> right = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      left.add(new UplcAst.Const.DataValue(padded(0xc2, 230, "4101")));
      right.add(new UplcAst.Const.DataValue(padded(0xc2, 230, "4101")));
    }
    UplcAst.Const a = list(left);
    UplcAst.Const b = list(right);
    for (int i = 0; i < 12; i++) {
      a = list(List.of(a, a));
      b = list(List.of(b, b));
    }
    long before = allocated();
    long t0 = cpuNanos();
    var r = (UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    long ms = (cpuNanos() - t0) / 1_000_000;
    long used = allocated() - before;
    System.out.println(
        "P1b doubling(12) distinct padded bignums: " + used + " bytes, " + ms + " ms");
    assertTrue(r.value());
    assertTrue(ms < 50 && used < 10_000_000L, () -> ms + " ms, " + used + " bytes");
  }

  /** (-) Two seam copies compare as cheaply as the canonical integer. */
  @Test
  void aPaddedBignumComparesAsCheaplyAsACanonicalOne() {
    var x = new UplcAst.Const.DataValue(padded(0xc2, 230, "4101"));
    var y = new UplcAst.Const.DataValue(padded(0xc2, 230, "4101"));
    var c1 = new UplcAst.Const.DataValue(new byte[] {0x01});
    var c2 = new UplcAst.Const.DataValue(new byte[] {0x01});
    double[] ns = perCompare(x, y, c1, c2);
    double heavy = ns[0];
    double canonical = ns[1];
    System.out.printf(
        "P1b equalsData padded bignum: %.0f ns/call (canonical %.0f)%n", heavy, canonical);
    assertTrue(heavy < 5 * canonical + 2_000, () -> heavy + " ns vs " + canonical + " ns");
  }

  /**
   * (-) Nested inside compared lists (a per-leaf decode cache would not apply: the one-pass
   * comparison walks the lists' own arrays).
   */
  @Test
  void aNestedPaddedBignumComparesCheaply() {
    byte[] inner = padded(0xc2, 230, "4101");
    byte[] lst = new byte[inner.length + 2];
    lst[0] = (byte) 0x9f;
    System.arraycopy(inner, 0, lst, 1, inner.length);
    lst[lst.length - 1] = (byte) 0xff;
    var x = new UplcAst.Const.DataValue(lst);
    var y = new UplcAst.Const.DataValue(lst.clone());
    var c1 = new UplcAst.Const.DataValue(HEX.parseHex("9f01ff"));
    var c2 = new UplcAst.Const.DataValue(HEX.parseHex("9f01ff"));
    double[] ns = perCompare(x, y, c1, c2);
    double heavy = ns[0];
    double canonical = ns[1];
    System.out.printf(
        "P1b equalsData [padded bignum]: %.0f ns/call (canonical %.0f)%n", heavy, canonical);
    assertTrue(heavy < 5 * canonical + 2_000, () -> heavy + " ns vs " + canonical + " ns");
  }

  /** (+) The integer, every measure and serialiseData are those of the original encoding. */
  @Test
  void valueMeasuresAndSerialisationAreUnchanged() {
    String[][] cases = {
      {"c2", "4101"}, // 1
      {"c3", "4101"}, // -2
      {"c2", "4d" + "01" + "00".repeat(12)}, // 2^96
      {"c3", "4d" + "01" + "00".repeat(12)}, // -1 - 2^96
    };
    for (String[] c : cases) {
      byte[] orig = padded(Integer.parseInt(c[0], 16), 40, c[1]);
      var d = new UplcAst.Const.DataValue(orig);
      BigInteger expected = BuiltinCbor.decodeCborInteger(orig);
      assertEquals(
          expected,
          ((UplcAst.Const.IntegerValue) eval(UplcAst.BuiltinFunction.UN_I_DATA, d)).value(),
          c[0] + c[1]);
      assertEquals(BuiltinCbor.dataSizeOnePass(orig), DataNodes.size(d), c[0] + c[1]);
      assertArrayEquals(BuiltinCbor.canonicalizeData(orig), serialise(d), c[0] + c[1]);
      assertArrayEquals(BuiltinCbor.encodeCborInteger(expected), d.cbor(), c[0] + c[1]);
      var i = eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(expected));
      assertTrue(
          ((UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, d, i)).value());
    }
  }

  /** (+) Bignums not of the rewritable shape stay byte for byte. */
  @Test
  void otherBignumsAreUntouched() {
    String[] untouched = {
      "c2420001", // definite payload with a leading zero (bounded: at most 64 bytes)
      "c25f5841" + "00".repeat(65) + "ff", // a chunk longer than 64 bytes: left for validation
      "c2" + "01", // tag 2 over a non-byte-string: left as is
      "c25f5840" + "01" + "00".repeat(63) + "4100" + "ff", // already canonical 65-byte magnitude
    };
    for (String hex : untouched) {
      byte[] b = HEX.parseHex(hex);
      assertArrayEquals(b, new UplcAst.Const.DataValue(b).cbor(), hex);
    }
  }

  /** (-) A flat-decoded con data constant is rewritten at decode. */
  @Test
  void aFlatConstantIsRewritten() {
    var prog =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(
                UplcAst.Const.DataValue.fromOwnedBytes(padded(0xc2, 100, "4101"))));
    UplcAst.Program back = UplcFlatDecoder.decode(UplcFlatEncoder.encode(prog));
    var c = (UplcAst.Const.DataValue) ((UplcAst.Term.Constant) back.term()).value();
    assertArrayEquals(new byte[] {0x01}, c.cbor());
  }

  private static byte[] serialise(UplcAst.Const.DataValue d) {
    return ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.SERIALISE_DATA, d))
        .bytes();
  }
}
