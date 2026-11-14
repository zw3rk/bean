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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * HC9 differential: a structure-sharing {@code Data} node (built by {@code constrData}/{@code
 * mapData}/{@code listData}) against the eager encoding the same builder used to produce (its
 * reference, built here through the same legacy encoder over byte-backed children). Over random
 * {@code Data} with shared sub-terms, every observable must agree: the encoding {@code cbor()},
 * {@code serialiseData}, the memory-usage measures, classification, the destructors and structural
 * equality (also against byte-backed values and near-miss mutations).
 */
final class DataNodesDifferentialTest {

  private static final int SAMPLES = 3000;

  /** One generated value: the node-built value and its eagerly encoded reference bytes. */
  private record Gen(UplcAst.Const.DataValue node, byte[] ref) {}

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  private static Gen leaf(Random r) {
    if (r.nextBoolean()) {
      BigInteger n =
          switch (r.nextInt(4)) {
            case 0 -> BigInteger.valueOf(r.nextInt(48) - 24);
            case 1 -> BigInteger.valueOf(r.nextLong());
            case 2 -> new BigInteger(70 + r.nextInt(600), r).negate();
            default -> new BigInteger(70 + r.nextInt(600), r);
          };
      var d =
          (UplcAst.Const.DataValue)
              eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(n));
      return new Gen(d, d.cbor());
    }
    byte[] bs = new byte[r.nextInt(5) == 0 ? 64 + r.nextInt(200) : r.nextInt(40)];
    r.nextBytes(bs);
    var d =
        (UplcAst.Const.DataValue)
            eval(UplcAst.BuiltinFunction.B_DATA, new UplcAst.Const.ByteStringValue(bs));
    return new Gen(d, d.cbor());
  }

  /** A random Data value; {@code pool} supplies earlier values to share. */
  private static Gen gen(Random r, int depth, List<Gen> pool) {
    if (!pool.isEmpty() && r.nextInt(4) == 0) {
      return pool.get(r.nextInt(pool.size()));
    }
    if (depth == 0 || r.nextInt(3) == 0) {
      return leaf(r);
    }
    int n = r.nextInt(5);
    List<Gen> kids = new ArrayList<>();
    for (int i = 0; i < n * (r.nextInt(3) == 0 ? 2 : 1); i++) {
      kids.add(gen(r, depth - 1, pool));
    }
    Gen g;
    switch (r.nextInt(3)) {
      case 0 -> {
        BigInteger tag =
            switch (r.nextInt(3)) {
              case 0 -> BigInteger.valueOf(r.nextInt(7));
              case 1 -> BigInteger.valueOf(7 + r.nextInt(121));
              default -> BigInteger.valueOf(128 + (r.nextLong() & Long.MAX_VALUE) % 100_000L);
            };
        var node =
            (UplcAst.Const.DataValue)
                eval(
                    UplcAst.BuiltinFunction.CONSTR_DATA,
                    UplcAst.Const.IntegerValue.of(tag),
                    dataList(kids, true));
        byte[] ref = BuiltinCbor.encodeCborConstr(tag, dataList(kids, false));
        g = new Gen(node, ref);
      }
      case 1 -> {
        if (kids.size() % 2 == 1) {
          kids.add(leaf(r));
        }
        var node =
            (UplcAst.Const.DataValue) eval(UplcAst.BuiltinFunction.MAP_DATA, pairList(kids, true));
        byte[] ref = BuiltinCbor.encodeCborMap(pairList(kids, false));
        g = new Gen(node, ref);
      }
      default -> {
        var node =
            (UplcAst.Const.DataValue) eval(UplcAst.BuiltinFunction.LIST_DATA, dataList(kids, true));
        byte[] ref = BuiltinCbor.encodeCborList(dataList(kids, false));
        g = new Gen(node, ref);
      }
    }
    pool.add(g);
    return g;
  }

  private static UplcAst.Const.ProtoList dataList(List<Gen> kids, boolean nodes) {
    List<UplcAst.Const> xs = new ArrayList<>();
    for (Gen k : kids) {
      xs.add(nodes ? k.node() : new UplcAst.Const.DataValue(k.ref()));
    }
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, xs);
  }

  private static UplcAst.Const.ProtoList pairList(List<Gen> kids, boolean nodes) {
    List<UplcAst.Const> xs = new ArrayList<>();
    for (int i = 0; i + 1 < kids.size(); i += 2) {
      Gen k = kids.get(i);
      Gen v = kids.get(i + 1);
      xs.add(
          new UplcAst.Const.ProtoPair(
              nodes ? k.node() : new UplcAst.Const.DataValue(k.ref()),
              nodes ? v.node() : new UplcAst.Const.DataValue(v.ref())));
    }
    return new UplcAst.Const.ProtoList(BuiltinData.PAIR_OF_DATA, xs);
  }

  private static byte[] serialise(UplcAst.Const.DataValue d) {
    return ((UplcAst.Const.ByteStringValue) eval(UplcAst.BuiltinFunction.SERIALISE_DATA, d))
        .bytes();
  }

  private static boolean equalsData(UplcAst.Const.DataValue a, UplcAst.Const.DataValue b) {
    return ((UplcAst.Const.BoolValue) eval(UplcAst.BuiltinFunction.EQUALS_DATA, a, b)).value();
  }

  @Test
  void nodeAgreesWithItsEagerEncodingOnEveryObservable() {
    Random r = new Random(0x4c39_0001L);
    List<Gen> pool = new ArrayList<>();
    List<Gen> all = new ArrayList<>();
    for (int i = 0; i < SAMPLES; i++) {
      Gen g = gen(r, 1 + r.nextInt(5), pool);
      all.add(g);
      var node = g.node();
      var bytes = new UplcAst.Const.DataValue(g.ref());
      String what = "sample " + i;
      assertArrayEquals(g.ref(), node.cbor(), what + ": encoding");
      assertArrayEquals(serialise(bytes), serialise(node), what + ": serialiseData");
      assertEquals(BuiltinCbor.dataSizeOnePass(g.ref()), DataNodes.size(node), what + ": size");
      assertEquals(
          BuiltinCbor.dataNodeCountOnePass(g.ref()), DataNodes.nodeCount(node), what + ": count");
      assertEquals(
          ExMemory.memUsage(bytes, CostModelFromFlat.CostModelTemplate.VARIANT_E),
          ExMemory.memUsage(node, CostModelFromFlat.CostModelTemplate.VARIANT_E),
          what + ": memUsage");
      assertEquals(BuiltinCbor.classifyData(g.ref()), DataNodes.classify(node), what + ": kind");
      assertTrue(equalsData(node, bytes), what + ": node == bytes");
      assertTrue(equalsData(bytes, node), what + ": bytes == node");
      assertTrue(equalsData(node, node), what + ": reflexive");
      assertDestructorsAgree(node, bytes, what);
    }
    // The structural (non-encoding) equality path must have been exercised, not just the
    // small-value encode-and-compare one.
    long large =
        all.stream()
            .filter(g -> DataNodes.size(g.node()) > DataNodes.COMPARE_BY_ENCODING_MAX_SIZE)
            .count();
    assertTrue(large >= 20, "only " + large + " samples above the encode-and-compare bound");
    // Cross pairs, including structurally equal values built independently and near misses.
    for (int i = 0; i < SAMPLES; i++) {
      Gen a = all.get(r.nextInt(all.size()));
      Gen b = r.nextInt(3) == 0 ? a : all.get(r.nextInt(all.size()));
      boolean expected = BuiltinData.dataStructEquals(a.ref(), b.ref());
      assertEquals(expected, equalsData(a.node(), b.node()), "pair " + i + ": node/node");
      assertEquals(
          expected,
          equalsData(a.node(), new UplcAst.Const.DataValue(b.ref())),
          "pair " + i + ": node/bytes");
      // A rebuilt copy is equal without sharing any instance.
      assertTrue(equalsData(rebuild(a.node()), a.node()), "pair " + i + ": rebuilt copy");
    }
  }

  /** Destructuring a node gives what decoding its encoding gives. */
  private static void assertDestructorsAgree(
      UplcAst.Const.DataValue node, UplcAst.Const.DataValue bytes, String what) {
    switch (DataNodes.classify(bytes)) {
      case 1 -> {
        var pn = (UplcAst.Const.ProtoPair) eval(UplcAst.BuiltinFunction.UN_CONSTR_DATA, node);
        var pb = (UplcAst.Const.ProtoPair) eval(UplcAst.BuiltinFunction.UN_CONSTR_DATA, bytes);
        assertEquals(
            ((UplcAst.Const.IntegerValue) pb.fst()).value(),
            ((UplcAst.Const.IntegerValue) pn.fst()).value(),
            what + ": tag");
        assertElementsEqual(
            (UplcAst.Const.ProtoList) pb.snd(), (UplcAst.Const.ProtoList) pn.snd(), what);
        assertSame(pn, eval(UplcAst.BuiltinFunction.UN_CONSTR_DATA, node), what + ": memo");
      }
      case 2 ->
          assertElementsEqual(
              (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_MAP_DATA, bytes),
              (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_MAP_DATA, node),
              what);
      case 3 ->
          assertElementsEqual(
              (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_LIST_DATA, bytes),
              (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_LIST_DATA, node),
              what);
      default -> {}
    }
  }

  private static void assertElementsEqual(
      UplcAst.Const.ProtoList expected, UplcAst.Const.ProtoList actual, String what) {
    assertEquals(expected.elementType(), actual.elementType(), what + ": element type");
    List<UplcAst.Const> xs = DataNodes.spine(expected.elements());
    List<UplcAst.Const> ys = DataNodes.spine(actual.elements());
    assertEquals(xs.size(), ys.size(), what + ": arity");
    for (int i = 0; i < xs.size(); i++) {
      if (xs.get(i) instanceof UplcAst.Const.ProtoPair(var k, var v)) {
        var p = (UplcAst.Const.ProtoPair) ys.get(i);
        assertTrue(DataNodes.equal((UplcAst.Const.DataValue) k, (UplcAst.Const.DataValue) p.fst()));
        assertTrue(DataNodes.equal((UplcAst.Const.DataValue) v, (UplcAst.Const.DataValue) p.snd()));
      } else {
        assertTrue(
            DataNodes.equal(
                (UplcAst.Const.DataValue) xs.get(i), (UplcAst.Const.DataValue) ys.get(i)),
            what + ": element " + i);
      }
    }
  }

  /** A structurally equal copy built from fresh nodes over decoded byte-backed children. */
  private static UplcAst.Const.DataValue rebuild(UplcAst.Const.DataValue d) {
    if (!d.isNode()) {
      return new UplcAst.Const.DataValue(d.cbor());
    }
    List<UplcAst.Const> kids = new ArrayList<>();
    for (UplcAst.Const c : DataNodes.spine(d.children().elements())) {
      kids.add(
          c instanceof UplcAst.Const.ProtoPair(var k, var v)
              ? new UplcAst.Const.ProtoPair(
                  rebuild((UplcAst.Const.DataValue) k), rebuild((UplcAst.Const.DataValue) v))
              : rebuild((UplcAst.Const.DataValue) c));
    }
    var list = new UplcAst.Const.ProtoList(d.children().elementType(), kids);
    return switch (d.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> UplcAst.Const.DataValue.constrNode(d.tag(), list);
      case UplcAst.Const.DataValue.MAP -> UplcAst.Const.DataValue.mapNode(list);
      default -> UplcAst.Const.DataValue.listNode(list);
    };
  }
}
