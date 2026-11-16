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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression P1: work on a byte-string leaf followed its encoded length while every charge follows
 * its decoded length. An indefinite byte string of 8,000 empty chunks (8 KB encoded, 0 bytes
 * decoded, 5 memory units) made each {@code equalsData} of it walk all chunks — about 70x the
 * nominal cost of the charge, and up to ~630x with the eager copies of the pre-node builder. A
 * value entering evaluation (the ledger seam, a flat constant) now has its redundantly chunked byte
 * strings rewritten once into canonical chunking ({@link DataChunkNormalizer}); the value, every
 * measure and every charge are unchanged, and nothing else in the encoding is touched.
 *
 * <p>(-) fail before the fix; (+) hold on both.
 */
final class Regression_p1_chunked_leaf_work_bounded {

  private static final HexFormat HEX = HexFormat.of();

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  /** The encoding of an indefinite byte string of {@code e} empty chunks. */
  private static byte[] emptyChunks(int e) {
    byte[] b = new byte[e + 2];
    b[0] = 0x5f;
    for (int i = 1; i <= e; i++) {
      b[i] = 0x40;
    }
    b[e + 1] = (byte) 0xff;
    return b;
  }

  /**
   * This thread's CPU time. The work bounds below are on it, not on wall time: on a loaded 2-vCPU
   * CI runner the wall clock also counts the time the thread was not scheduled at all, which says
   * nothing about the work the comparison does.
   */
  private static long cpuNanos() {
    return ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
  }

  /** Average CPU ns of {@code equalsData(a, b)} over {@code reps} calls (after warm-up). */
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
   * for a JIT that a 2-vCPU runner compiles late. Before P1 the heavy pair took about 55 us a call,
   * so the best round still fails the bound.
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

  /** (-) The reviewer's bytes-only shape: a heavy leaf compares as cheaply as a canonical one. */
  @Test
  void aHeavyLeafComparesAsCheaplyAsACanonicalOne() {
    var x = new UplcAst.Const.DataValue(emptyChunks(8_000));
    var y = new UplcAst.Const.DataValue(emptyChunks(8_000));
    var e1 = new UplcAst.Const.DataValue(new byte[] {0x40});
    var e2 = new UplcAst.Const.DataValue(new byte[] {0x40});
    double[] ns = perCompare(x, y, e1, e2);
    double heavy = ns[0];
    double canonical = ns[1];
    System.out.printf(
        "P1 equalsData 8000-empty-chunk leaves: %.0f ns/call (canonical %.0f ns/call)%n",
        heavy, canonical);
    assertTrue(heavy < 5 * canonical + 2_000, () -> heavy + " ns vs " + canonical + " ns");
  }

  /** (-) A nested heavy leaf is rewritten too: destructured, it is the canonical empty string. */
  @Test
  void aNestedHeavyLeafIsRewrittenOnce() {
    byte[] leaf = emptyChunks(16_000);
    byte[] list = new byte[leaf.length + 2];
    list[0] = (byte) 0x9f;
    System.arraycopy(leaf, 0, list, 1, leaf.length);
    list[list.length - 1] = (byte) 0xff;
    var d = new UplcAst.Const.DataValue(list);
    assertArrayEquals(HEX.parseHex("9f40ff"), d.cbor());
    var elems = (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_LIST_DATA, d);
    assertArrayEquals(
        new byte[] {0x40}, ((UplcAst.Const.DataValue) elems.elements().get(0)).cbor());
  }

  /** (+) The value, its measure and its serialisation are those of the original encoding. */
  @Test
  void theValueAndEveryMeasureAreUnchanged() {
    byte[] heavy = emptyChunks(16_000);
    var d = new UplcAst.Const.DataValue(heavy);
    assertEquals(BuiltinCbor.dataSizeOnePass(heavy), DataNodes.size(d));
    assertEquals(BuiltinCbor.dataNodeCountOnePass(heavy), DataNodes.nodeCount(d));
    assertArrayEquals(BuiltinCbor.canonicalizeData(heavy), serialise(d));
    var empty =
        eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[0]));
    assertTrue(
        ((UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, d, empty)).value());
    // 100 one-byte chunks: rewritten to upstream's canonical 64 + 36 chunking.
    byte[] ones = new byte[2 + 200];
    ones[0] = 0x5f;
    for (int i = 0; i < 100; i++) {
      ones[1 + 2 * i] = 0x41;
      ones[2 + 2 * i] = (byte) i;
    }
    ones[ones.length - 1] = (byte) 0xff;
    var o = new UplcAst.Const.DataValue(ones);
    assertArrayEquals(BuiltinCbor.canonicalizeData(ones), o.cbor());
    assertArrayEquals(BuiltinCbor.canonicalizeData(ones), serialise(o));
    assertArrayEquals(
        BuiltinCbor.decodeCborByteString(ones),
        ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.UN_B_DATA, o)).bytes());
  }

  /** (+) Everything that is not a redundantly chunked string stays byte for byte. */
  @Test
  void otherEncodingsAreUntouched() {
    String[] untouched = {
      "1805", // non-minimal integer head
      "c24105", // tag-2 bignum
      "bf0102ff", // indefinite map
      "820102", // definite list
      "d8668200" + "80", // tag-102 small constructor
      "5f5841" + "00".repeat(65) + "ff", // a chunk longer than 64 bytes: left for validation
      "5f5840" + "00".repeat(64) + "4101" + "ff", // canonical 64 + 1 chunking
      "40" + "ffff", // trailing bytes after the item
      "5f4040", // truncated (no break): left to fail later
    };
    for (String hex : untouched) {
      byte[] b = HEX.parseHex(hex);
      assertArrayEquals(b, new UplcAst.Const.DataValue(b).cbor(), hex);
    }
    // A rewritten item keeps its trailing bytes.
    assertArrayEquals(
        HEX.parseHex("40" + "0102"),
        new UplcAst.Const.DataValue(HEX.parseHex("5f4040ff0102")).cbor());
  }

  /** (-) A flat-decoded con data constant is rewritten at decode. */
  @Test
  void aFlatConstantIsRewritten() {
    var prog =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(UplcAst.Const.DataValue.fromOwnedBytes(emptyChunks(1_000))));
    UplcAst.Program back = UplcFlatDecoder.decode(UplcFlatEncoder.encode(prog));
    var c = (UplcAst.Const.DataValue) ((UplcAst.Term.Constant) back.term()).value();
    assertArrayEquals(new byte[] {0x40}, c.cbor());
  }

  /** (+) A canonical encoding is adopted as given (the rewrite allocates nothing new). */
  @Test
  void aCanonicalEncodingIsNotRewritten() {
    byte[] canonical = HEX.parseHex("9f4101d87980ff");
    byte[] copy = canonical.clone();
    assertArrayEquals(copy, new UplcAst.Const.DataValue(canonical).cbor());
    byte[] own = canonical.clone();
    assertSame(own, DataChunkNormalizer.normalize(own));
  }

  private static byte[] serialise(UplcAst.Const.DataValue d) {
    return ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.SERIALISE_DATA, d))
        .bytes();
  }

  /** The reviewer's node shape over seam-built heavy leaves: distinct leaves, k = 10. */
  @Test
  void doubledTreesOverSeamHeavyLeavesCompareQuickly() {
    var l1 = new UplcAst.Const.DataValue(emptyChunks(16_000));
    var l2 = new UplcAst.Const.DataValue(emptyChunks(16_000));
    UplcAst.Const a = list12(l1);
    UplcAst.Const b = list12(l2);
    for (int i = 0; i < 10; i++) {
      a =
          eval(
              UplcAst.BuiltinFunction.LIST_DATA,
              new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(a, a)));
      b =
          eval(
              UplcAst.BuiltinFunction.LIST_DATA,
              new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(b, b)));
    }
    eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    long t0 = cpuNanos();
    var r = (UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    long ms = (cpuNanos() - t0) / 1_000_000;
    System.out.println("P1 equalsData doubled(10) over distinct seam heavy leaves: " + ms + " ms");
    assertTrue(r.value());
    assertTrue(ms < 200, () -> ms + " ms");
  }

  private static UplcAst.Const list12(UplcAst.Const leaf) {
    List<UplcAst.Const> xs = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      xs.add(leaf);
    }
    return eval(
        UplcAst.BuiltinFunction.LIST_DATA, new UplcAst.Const.ProtoList(UplcAst.Type.DATA, xs));
  }
}
