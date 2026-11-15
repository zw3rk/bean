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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC9 review F1: a structure-sharing node that shares one large leaf many times is cheap
 * to build and is charged by {@code unValueData} per node, not per leaf byte. The first node
 * representation encoded its whole expansion there (and memoized every intermediate level): a 128
 * KiB leaf doubled 13 times allocated 2 GB for 18.5% of a transaction's CPU budget. Upstream reads
 * the tree and fails at once on a non-map top node ({@code Value.hs@252301cbb7:469-499}). Now
 * {@code unValueData} reads a node structurally, {@code serialiseData} writes a node's canonical
 * encoding in one pass, and {@code cbor()} encodes in one pass without per-level memos.
 *
 * <p>(-) fail before the fix (hundreds of MB allocated); (+) hold on both.
 */
final class Regression_hc9_f1_node_consumers_bounded_allocation {

  private static final int LEAF = 128 * 1024;

  private static long allocated() {
    return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean())
        .getCurrentThreadAllocatedBytes();
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  private static UplcAst.Const.ProtoList dataList(UplcAst.Const... xs) {
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(xs));
  }

  private static UplcAst.Const bigLeaf() {
    return eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[LEAF]));
  }

  /** {@code k} doublings {@code d' = listData [d, d]} of a 128 KiB {@code B} leaf. */
  private static UplcAst.Const doubledLeaf(int k) {
    UplcAst.Const d = bigLeaf();
    for (int i = 0; i < k; i++) {
      d = eval(UplcAst.BuiltinFunction.LIST_DATA, dataList(d, d));
    }
    return d;
  }

  /** (-) The reviewer's shape: unValueData fails on the non-map top node without encoding it. */
  @Test
  void unValueDataOfADoubledSharedLeafFailsAtOnce() {
    UplcAst.Const d = doubledLeaf(13); // 2^13 occurrences of the leaf: 1 GiB expanded
    long before = allocated();
    CekMachine.CekException e =
        assertThrows(
            CekMachine.CekException.class, () -> eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, d));
    long used = allocated() - before;
    System.out.println("F1 unValueData(doubled shared leaf) allocated " + used + " bytes");
    assertTrue(e.getMessage().contains("expected a map"), e.getMessage());
    assertTrue(used < (1 << 20), () -> "unValueData allocated " + used + " bytes");
  }

  /** (-) A map whose key is the shared large leaf fails on the key without copying it. */
  @Test
  void unValueDataOfAMapWithALargeSharedKeyFailsOnTheKey() {
    UplcAst.Const leaf = bigLeaf();
    UplcAst.Const pairs =
        new UplcAst.Const.ProtoList(
            BuiltinData.PAIR_OF_DATA, List.of(new UplcAst.Const.ProtoPair(leaf, leaf)));
    UplcAst.Const map = eval(UplcAst.BuiltinFunction.MAP_DATA, pairs);
    long before = allocated();
    CekMachine.CekException e =
        assertThrows(
            CekMachine.CekException.class, () -> eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, map));
    long used = allocated() - before;
    System.out.println("F1 unValueData(map with large shared key) allocated " + used + " bytes");
    assertTrue(e.getMessage().contains("currency symbol exceeds 32 bytes"), e.getMessage());
    assertTrue(used < LEAF, () -> "unValueData allocated " + used + " bytes");
  }

  /** (+) A valid Value built through mapData round-trips as the byte path decodes it. */
  @Test
  void aValidNodeValueRoundTripsAsItsEncodingDoes() {
    UplcAst.Const cs =
        eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[28]));
    UplcAst.Const tn1 =
        eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[] {1}));
    UplcAst.Const tn2 =
        eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(new byte[] {2}));
    UplcAst.Const q = eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(7L));
    UplcAst.Const inner =
        eval(
            UplcAst.BuiltinFunction.MAP_DATA,
            new UplcAst.Const.ProtoList(
                BuiltinData.PAIR_OF_DATA,
                List.of(new UplcAst.Const.ProtoPair(tn1, q), new UplcAst.Const.ProtoPair(tn2, q))));
    var node =
        (UplcAst.Const.DataValue)
            eval(
                UplcAst.BuiltinFunction.MAP_DATA,
                new UplcAst.Const.ProtoList(
                    BuiltinData.PAIR_OF_DATA, List.of(new UplcAst.Const.ProtoPair(cs, inner))));
    assertTrue(node.isNode());
    UplcAst.Const viaNode = eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, node);
    UplcAst.Const viaBytes =
        eval(UplcAst.BuiltinFunction.UN_VALUE_DATA, new UplcAst.Const.DataValue(node.cbor()));
    assertEquals(viaBytes, viaNode);
  }

  /** (-) serialiseData of a 1,000-deep chain over a 128 KiB leaf allocates O(output). */
  @Test
  void serialisingADeepChainAllocatesItsOutputOnly() {
    UplcAst.Const d = bigLeaf();
    for (int i = 0; i < 1000; i++) {
      d =
          eval(
              UplcAst.BuiltinFunction.CONSTR_DATA,
              UplcAst.Const.IntegerValue.of(BigInteger.ZERO),
              dataList(d));
    }
    var node = (UplcAst.Const.DataValue) d;
    long before = allocated();
    byte[] out =
        ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.SERIALISE_DATA, node))
            .bytes();
    long used = allocated() - before;
    System.out.println("F1 serialiseData(deep chain) allocated " + used + " bytes");
    assertTrue(
        used < 4L * out.length + (1 << 20), () -> "allocated " + used + " for " + out.length);
    // Byte-identical to canonicalizing the eager encoding.
    assertArrayEquals(BuiltinCbor.canonicalizeData(node.cbor()), out);
  }

  /** (-) cbor() of the deep chain is one buffer of the encoding, no per-level copies. */
  @Test
  void encodingADeepChainAllocatesItsOutputOnly() {
    UplcAst.Const d = bigLeaf();
    for (int i = 0; i < 1000; i++) {
      d = eval(UplcAst.BuiltinFunction.LIST_DATA, dataList(d));
    }
    var node = (UplcAst.Const.DataValue) d;
    long before = allocated();
    byte[] enc = node.cbor();
    long used = allocated() - before;
    System.out.println("F1 cbor(deep chain) allocated " + used + " bytes");
    assertTrue(
        used < 2L * enc.length + (1 << 20), () -> "allocated " + used + " for " + enc.length);
  }
}
