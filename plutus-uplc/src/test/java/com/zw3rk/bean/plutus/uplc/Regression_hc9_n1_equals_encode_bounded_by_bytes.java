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

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC9 review N1: {@code equalsData}'s encode-and-compare shortcut was gated by memory
 * usage, which does not bound a node's encoding (a byte leaf of many empty chunks is 5 units and 16
 * KB), and a nested node was re-encoded at every visit once the encoding memo was gone: two doubled
 * trees over such leaves allocated ~394 MB (k = 10) for a 19% charge. Now only the top node is ever
 * encoded, and only when its encoding is at most 4 KB; the result and the charge are unchanged.
 *
 * <p>The heavy leaf is adopted without the seam's chunk rewrite (P1) so this pins the gate alone.
 *
 * <p>(-) fail before the fix (hundreds of MB); (+) the result and the measured size are unchanged.
 */
final class Regression_hc9_n1_equals_encode_bounded_by_bytes {

  private static long allocated() {
    return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean())
        .getCurrentThreadAllocatedBytes();
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  /** An indefinite byte string of {@code e} empty chunks, adopted as is. */
  static UplcAst.Const.DataValue heavyEmpty(int e) {
    byte[] b = new byte[e + 2];
    b[0] = 0x5f;
    for (int i = 1; i <= e; i++) {
      b[i] = 0x40;
    }
    b[e + 1] = (byte) 0xff;
    return UplcAst.Const.DataValue.fromOwnedBytes(b);
  }

  private static UplcAst.Const list(List<UplcAst.Const> xs) {
    return eval(
        UplcAst.BuiltinFunction.LIST_DATA, new UplcAst.Const.ProtoList(UplcAst.Type.DATA, xs));
  }

  /** {@code k} doublings of a list of 12 references to {@code leaf}. */
  private static UplcAst.Const.DataValue doubled(UplcAst.Const.DataValue leaf, int k) {
    List<UplcAst.Const> twelve = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      twelve.add(leaf);
    }
    UplcAst.Const d = list(twelve);
    for (int i = 0; i < k; i++) {
      d = list(List.of(d, d));
    }
    return (UplcAst.Const.DataValue) d;
  }

  private static void check(boolean distinctLeaves) {
    var leaf = heavyEmpty(16_000);
    var other = distinctLeaves ? heavyEmpty(16_000) : leaf;
    var a = doubled(leaf, 10);
    var b = doubled(other, 10);
    // D_0 = 4 + 12 * 5 = 64; D_k = 4 + 2 D_(k-1): the charge reads this, unchanged.
    assertEquals(64L * 1024 + 4L * 1023, DataNodes.size(a));
    long before = allocated();
    long t0 = System.nanoTime();
    var r = (UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    long used = allocated() - before;
    System.out.println(
        "N1 equalsData doubled(10) heavy leaves distinct="
            + distinctLeaves
            + ": "
            + used
            + " bytes, "
            + ms
            + " ms");
    assertTrue(r.value());
    assertTrue(used < (2 << 20), () -> "equalsData allocated " + used + " bytes");
  }

  /** (-) Shared leaf: bounded allocation, equal. */
  @Test
  void sharedHeavyLeafCompareIsBounded() {
    check(false);
  }

  /** (-) Distinct but equal leaves: bounded allocation, equal. */
  @Test
  void distinctHeavyLeafCompareIsBounded() {
    check(true);
  }

  /** (+) A small node is still compared through its encoding and is decided both ways. */
  @Test
  void smallNodesAreStillDecided() {
    UplcAst.Const one = eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(1L));
    UplcAst.Const two = eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(2L));
    var x = (UplcAst.Const.DataValue) list(List.of(one, two));
    var y = new UplcAst.Const.DataValue(x.cbor());
    var z = (UplcAst.Const.DataValue) list(List.of(two, one));
    assertTrue(((UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, x, y)).value());
    assertTrue(
        !((UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, x, z)).value());
  }
}
