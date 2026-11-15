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

  /**
   * Byte-backed Data in non-canonical encodings (review F3): non-minimal integer heads, tag-2/3
   * bignums for small values, chunked byte strings, an indefinite map, definite lists, the tag-102
   * form of a small Constr, and a definite Constr field array.
   */
  private static final String[] NON_CANONICAL = {
    "1805",
    "190005",
    "1a00000005",
    "3804",
    "c24105",
    "c34104",
    "5f42010241" + "03ff",
    "bf0102ff",
    "bf4101a0ff",
    "820102",
    "80",
    "9f01ff",
    "d8668200" + "80",
    "d86682019f01ff",
    "d87981" + "01",
    "d905008240" + "41ff",
    "a201020304",
    "5f41ff" + "ff"
  };

  private static Gen nonCanonicalLeaf(Random r) {
    byte[] b = java.util.HexFormat.of().parseHex(NON_CANONICAL[r.nextInt(NON_CANONICAL.length)]);
    var d = new UplcAst.Const.DataValue(b);
    return new Gen(d, d.cbor());
  }

  private static Gen leaf(Random r) {
    if (r.nextInt(4) == 0) {
      return nonCanonicalLeaf(r);
    }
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
    return gen(r, depth, pool, 5);
  }

  /** As above with at most {@code width - 1} children per level (deep chains use 2). */
  private static Gen gen(Random r, int depth, List<Gen> pool, int width) {
    if (!pool.isEmpty() && r.nextInt(4) == 0) {
      return pool.get(r.nextInt(pool.size()));
    }
    if (depth == 0 || r.nextInt(3) == 0) {
      return leaf(r);
    }
    int n = r.nextInt(width);
    List<Gen> kids = new ArrayList<>();
    for (int i = 0; i < n * (r.nextInt(3) == 0 ? 2 : 1); i++) {
      kids.add(gen(r, depth - 1, pool, width));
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
    if (nodes && CONS.get().nextBoolean()) {
      return consed(xs, BuiltinData.NIL_DATA); // review F3: mkCons-built children
    }
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, xs);
  }

  /** The element list built by {@code mkCons} onto {@code nil}, as a script builds it. */
  private static UplcAst.Const.ProtoList consed(List<UplcAst.Const> xs, UplcAst.Const nil) {
    UplcAst.Const list = nil;
    for (int i = xs.size() - 1; i >= 0; i--) {
      list = eval(UplcAst.BuiltinFunction.MK_CONS, xs.get(i), list);
    }
    return (UplcAst.Const.ProtoList) list;
  }

  /** The mkCons choice's own random source, so the shape stream stays reproducible. */
  private static final ThreadLocal<Random> CONS = ThreadLocal.withInitial(() -> new Random(7L));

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
    if (nodes && CONS.get().nextBoolean()) {
      return consed(xs, BuiltinData.NIL_PAIR_DATA);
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
      // Mostly shallow and bushy; one in eight a deep, narrow chain (review F3: depth > 5).
      Gen g =
          r.nextInt(8) == 0 ? gen(r, 8 + r.nextInt(8), pool, 3) : gen(r, 1 + r.nextInt(5), pool);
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
            .filter(
                g ->
                    g.node().isNode()
                        && BuiltinCbor.encodedLength(g.node())
                            > DataNodes.COMPARE_BY_ENCODING_MAX_BYTES)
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
      // A near miss: the copy with one deep leaf replaced, judged against the byte oracle.
      UplcAst.Const.DataValue miss = mutate(a.node(), r);
      assertEquals(
          BuiltinData.dataStructEquals(miss.cbor(), a.ref()),
          equalsData(miss, a.node()),
          "pair " + i + ": near miss");
      assertEquals(
          BuiltinData.dataStructEquals(miss.cbor(), a.ref()),
          equalsData(a.node(), miss),
          "pair " + i + ": near miss (flipped)");
    }
  }

  /** A copy of {@code d} with one leaf, chosen along a random path, replaced by another. */
  private static UplcAst.Const.DataValue mutate(UplcAst.Const.DataValue d, Random r) {
    List<UplcAst.Const> kids = d.isNode() ? DataNodes.spine(d.children().elements()) : List.of();
    if (kids.isEmpty()) {
      Gen other = leaf(r);
      return BuiltinData.dataStructEquals(other.ref(), d.cbor())
          ? (UplcAst.Const.DataValue)
              eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(-987_654_321L))
          : other.node();
    }
    int at = r.nextInt(kids.size());
    List<UplcAst.Const> copy = new ArrayList<>(kids);
    UplcAst.Const c = copy.get(at);
    copy.set(
        at,
        c instanceof UplcAst.Const.ProtoPair(var k, var v)
            ? (r.nextBoolean()
                ? new UplcAst.Const.ProtoPair(mutate((UplcAst.Const.DataValue) k, r), v)
                : new UplcAst.Const.ProtoPair(k, mutate((UplcAst.Const.DataValue) v, r)))
            : mutate((UplcAst.Const.DataValue) c, r));
    var list = new UplcAst.Const.ProtoList(d.children().elementType(), copy);
    return switch (d.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> UplcAst.Const.DataValue.constrNode(d.tag(), list);
      case UplcAst.Const.DataValue.MAP -> UplcAst.Const.DataValue.mapNode(list);
      default -> UplcAst.Const.DataValue.listNode(list);
    };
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
