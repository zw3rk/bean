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

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code Data} operations over both representations of a {@link UplcAst.Const.DataValue}: its
 * CBOR bytes, or a structure-sharing node built by {@code constrData}/{@code mapData}/{@code
 * listData} (HC9). Upstream {@code Data} is a Haskell tree whose constructors share their arguments
 * ({@code Default/Builtins.hs}, plutus d42f3e6897:1506-1527), so a constant-cost container builtin
 * is O(1) in time and memory; a node is the same thing here. A node is read structurally —
 * classification, the {@code un*Data} destructors, {@code unValueData}, the memory-usage measures
 * and equality never encode it. {@code serialiseData} writes its canonical bytes straight from the
 * tree, after a charge by size that counts every occurrence of a shared sub-term as upstream's
 * does; only {@link UplcAst.Const.DataValue#cbor()} (diagnostics, small-node equality) encodes it.
 *
 * <p>Byte-backed values keep every existing byte path (and its caches) unchanged. Every result is
 * the one the bytes of the materialized node would give: classification, destructuring (the node
 * returns the very children it was built from, where the bytes would decode equal copies), the
 * measures (upstream {@code ExMemoryUsage Data}, plutus d42f3e6897 {@code
 * ExMemoryUsage.hs:237-257}: 4 per node plus each leaf's size) and structural equality.
 */
final class DataNodes {

  private DataNodes() {}

  /**
   * At the top of an {@code equalsData}, a node whose encoding is at most this many bytes is
   * compared by encoding it once and running the one-pass byte comparison; otherwise equality walks
   * the structure, bounded by the smaller side.
   */
  static final long COMPARE_BY_ENCODING_MAX_BYTES = 1L << 12;

  /** 1 = Constr, 2 = Map, 3 = List, 4 = Integer, 5 = ByteString (see {@link BuiltinCbor}). */
  static int classify(UplcAst.Const.DataValue d) {
    return switch (d.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> 1;
      case UplcAst.Const.DataValue.MAP -> 2;
      case UplcAst.Const.DataValue.LIST -> 3;
      default -> BuiltinCbor.classifyData(d.cbor());
    };
  }

  /** {@code unConstrData}: the constructor index and its fields. */
  static UplcAst.Const.ProtoPair unConstr(UplcAst.Const.DataValue d) {
    if (!d.isNode()) {
      return BuiltinCbor.decodeCborConstr(d.cbor());
    }
    if (d.kind() != UplcAst.Const.DataValue.CONSTR) {
      throw new IllegalArgumentException("unConstrData: not a constructor (" + kindName(d) + ")");
    }
    return d.constrPair();
  }

  /** {@code unMapData}: the key-value pairs. */
  static UplcAst.Const.ProtoList unMap(UplcAst.Const.DataValue d) {
    if (!d.isNode()) {
      return BuiltinCbor.decodeCborMap(d.cbor());
    }
    if (d.kind() != UplcAst.Const.DataValue.MAP) {
      throw new IllegalArgumentException("unMapData: not a map (" + kindName(d) + ")");
    }
    return d.children();
  }

  /** {@code unListData}: the elements. */
  static UplcAst.Const.ProtoList unList(UplcAst.Const.DataValue d) {
    if (!d.isNode()) {
      return BuiltinCbor.decodeCborList(d.cbor());
    }
    if (d.kind() != UplcAst.Const.DataValue.LIST) {
      throw new IllegalArgumentException("unListData: not a list (" + kindName(d) + ")");
    }
    return d.children();
  }

  /** {@code unIData}: a node is never an integer. */
  static UplcAst.Const.IntegerValue unI(UplcAst.Const.DataValue d) {
    if (d.isNode()) {
      throw new IllegalArgumentException("unIData: not an integer (" + kindName(d) + ")");
    }
    return BuiltinCbor.decodeCborIntegerConst(d.cbor());
  }

  /** {@code unBData}: a node is never a byte string. */
  static UplcAst.Const.ByteStringValue unB(UplcAst.Const.DataValue d) {
    if (d.isNode()) {
      throw new IllegalArgumentException("unBData: not a byte string (" + kindName(d) + ")");
    }
    return BuiltinCbor.decodeCborByteStringConst(d.cbor());
  }

  private static String kindName(UplcAst.Const.DataValue d) {
    return switch (d.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> "Constr";
      case UplcAst.Const.DataValue.MAP -> "Map";
      case UplcAst.Const.DataValue.LIST -> "List";
      default -> "bytes";
    };
  }

  // ── measures ──────────────────────────────────────────────────────────────

  /**
   * The {@code Data} memory usage (upstream {@code ExMemoryUsage Data}): 4 per node plus each
   * {@code I}/{@code B} leaf's size, summed in saturating {@code SatInt} arithmetic. Memoized per
   * node, so a shared subterm is measured once however often it occurs.
   */
  static long size(UplcAst.Const.DataValue d) {
    return d.isNode() ? nodeSize(d, 0) : BuiltinCbor.dataSizeOnePass(d.cbor());
  }

  private static long nodeSize(UplcAst.Const.DataValue d, int depth) {
    long memo = d.sizeMemo();
    if (memo >= 0) {
      return memo;
    }
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new CekMachine.CekException(
          "dataSize: Data nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> nodeSize(d, depth));
    }
    long total = 4;
    for (UplcAst.Const c : spine(d.children().elements())) {
      if (c instanceof UplcAst.Const.ProtoPair(var k, var v)) {
        total = CostingFun.Sat.add(total, childSize((UplcAst.Const.DataValue) k, depth));
        total = CostingFun.Sat.add(total, childSize((UplcAst.Const.DataValue) v, depth));
      } else {
        total = CostingFun.Sat.add(total, childSize((UplcAst.Const.DataValue) c, depth));
      }
    }
    d.setSizeMemo(total);
    return total;
  }

  private static long childSize(UplcAst.Const.DataValue c, int depth) {
    return c.isNode() ? nodeSize(c, depth + 1) : BuiltinCbor.dataSizeOnePass(c.cbor());
  }

  /** The {@code DataNodeCount} measure ({@code unValueData}): 1 per {@code Data} node. */
  static long nodeCount(UplcAst.Const.DataValue d) {
    return d.isNode() ? nodeCountOf(d, 0) : BuiltinCbor.dataNodeCountOnePass(d.cbor());
  }

  private static long nodeCountOf(UplcAst.Const.DataValue d, int depth) {
    long memo = d.nodeCountMemo();
    if (memo >= 0) {
      return memo;
    }
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new CekMachine.CekException(
          "dataNodeCount: Data nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> nodeCountOf(d, depth));
    }
    long total = 1;
    for (UplcAst.Const c : spine(d.children().elements())) {
      if (c instanceof UplcAst.Const.ProtoPair(var k, var v)) {
        total = CostingFun.Sat.add(total, childCount((UplcAst.Const.DataValue) k, depth));
        total = CostingFun.Sat.add(total, childCount((UplcAst.Const.DataValue) v, depth));
      } else {
        total = CostingFun.Sat.add(total, childCount((UplcAst.Const.DataValue) c, depth));
      }
    }
    d.setNodeCountMemo(total);
    return total;
  }

  private static long childCount(UplcAst.Const.DataValue c, int depth) {
    return c.isNode() ? nodeCountOf(c, depth + 1) : BuiltinCbor.dataNodeCountOnePass(c.cbor());
  }

  // ── equality ──────────────────────────────────────────────────────────────

  /** Structural {@code Data} equality (upstream's derived {@code Eq Data}). */
  static boolean equal(UplcAst.Const.DataValue a, UplcAst.Const.DataValue b) {
    return equalAt(a, b, 0);
  }

  private static boolean equalAt(UplcAst.Const.DataValue a, UplcAst.Const.DataValue b, int depth) {
    if (a == b) {
      return true; // reflexive: a shared subterm equals itself
    }
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new CekMachine.CekException(
          "equalsData: Data nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> equalAt(a, b, depth));
    }
    if (encodeOk(a, depth) && encodeOk(b, depth)) {
      return BuiltinCbor.dataEqualsOnePass(a.cbor(), b.cbor());
    }
    int ka = classify(a);
    if (ka != classify(b)) {
      return false;
    }
    return switch (ka) {
      case 1 -> {
        UplcAst.Const.ProtoPair pa = unConstr(a);
        UplcAst.Const.ProtoPair pb = unConstr(b);
        yield ((UplcAst.Const.IntegerValue) pa.fst())
                .value()
                .equals(((UplcAst.Const.IntegerValue) pb.fst()).value())
            && listsEqual(
                ((UplcAst.Const.ProtoList) pa.snd()).elements(),
                ((UplcAst.Const.ProtoList) pb.snd()).elements(),
                depth);
      }
      case 2 -> listsEqual(unMap(a).elements(), unMap(b).elements(), depth);
      case 3 -> listsEqual(unList(a).elements(), unList(b).elements(), depth);
      // A leaf is never a node, and only a node reaches here.
      default -> false;
    };
  }

  /**
   * {@link #equal} visiting at most {@code budget[0]} node pairs (decremented in place): {@code
   * null} when the budget runs out before an answer. For a comparison nothing charged for (the tier
   * shadow comparator, F2): equality of two independently built shared trees walks every path,
   * exponentially many in the depth.
   */
  static Boolean equalWithin(UplcAst.Const.DataValue a, UplcAst.Const.DataValue b, long[] budget) {
    try {
      return boundedAt(a, b, budget, 0);
    } catch (BudgetSpent e) {
      return null;
    }
  }

  private static final class BudgetSpent extends RuntimeException {
    BudgetSpent() {
      super(null, null, false, false);
    }
  }

  private static boolean boundedAt(
      UplcAst.Const.DataValue a, UplcAst.Const.DataValue b, long[] budget, int depth) {
    if (a == b) {
      return true;
    }
    // Hop before the budget decrement so the deep-side re-entry spends it exactly once.
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> boundedAt(a, b, budget, depth));
    }
    if (--budget[0] < 0 || depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new BudgetSpent();
    }
    if (!a.isNode() && !b.isNode()) {
      return BuiltinCbor.dataEqualsOnePass(a.cbor(), b.cbor());
    }
    int ka = classify(a);
    if (ka != classify(b)) {
      return false;
    }
    List<UplcAst.Const> xs;
    List<UplcAst.Const> ys;
    switch (ka) {
      case 1 -> {
        UplcAst.Const.ProtoPair pa = unConstr(a);
        UplcAst.Const.ProtoPair pb = unConstr(b);
        if (!((UplcAst.Const.IntegerValue) pa.fst())
            .value()
            .equals(((UplcAst.Const.IntegerValue) pb.fst()).value())) {
          return false;
        }
        xs = ((UplcAst.Const.ProtoList) pa.snd()).elements();
        ys = ((UplcAst.Const.ProtoList) pb.snd()).elements();
      }
      case 2 -> {
        xs = unMap(a).elements();
        ys = unMap(b).elements();
      }
      case 3 -> {
        xs = unList(a).elements();
        ys = unList(b).elements();
      }
      default -> {
        return false;
      }
    }
    if (xs.size() != ys.size()) {
      return false;
    }
    List<UplcAst.Const> as = spine(xs);
    List<UplcAst.Const> bs = spine(ys);
    for (int i = 0; i < as.size(); i++) {
      if (as.get(i) instanceof UplcAst.Const.ProtoPair(var xk, var xv)) {
        var yp = (UplcAst.Const.ProtoPair) bs.get(i);
        if (!boundedAt(
                (UplcAst.Const.DataValue) xk, (UplcAst.Const.DataValue) yp.fst(), budget, depth + 1)
            || !boundedAt(
                (UplcAst.Const.DataValue) xv,
                (UplcAst.Const.DataValue) yp.snd(),
                budget,
                depth + 1)) {
          return false;
        }
      } else if (!boundedAt(
          (UplcAst.Const.DataValue) as.get(i),
          (UplcAst.Const.DataValue) bs.get(i),
          budget,
          depth + 1)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether {@code d} may be encoded to compare it: bytes need no encoding; a node only at the top
   * of the comparison and only when its encoding is at most {@link #COMPARE_BY_ENCODING_MAX_BYTES}
   * long (N1: the bound is in encoded bytes — a node's memory usage does not bound its encoding —
   * and a nested node is never encoded, so no visit of a shared sub-term re-encodes it). The length
   * is measured without encoding (memoized per node).
   */
  private static boolean encodeOk(UplcAst.Const.DataValue d, int depth) {
    return !d.isNode()
        || (depth == 0 && BuiltinCbor.encodedLength(d) <= COMPARE_BY_ENCODING_MAX_BYTES);
  }

  private static boolean listsEqual(List<UplcAst.Const> xs, List<UplcAst.Const> ys, int depth) {
    if (xs.size() != ys.size()) {
      return false;
    }
    List<UplcAst.Const> as = spine(xs);
    List<UplcAst.Const> bs = spine(ys);
    for (int i = 0; i < as.size(); i++) {
      UplcAst.Const x = as.get(i);
      UplcAst.Const y = bs.get(i);
      if (x instanceof UplcAst.Const.ProtoPair(var xk, var xv)) {
        var yp = (UplcAst.Const.ProtoPair) y;
        if (!equalAt((UplcAst.Const.DataValue) xk, (UplcAst.Const.DataValue) yp.fst(), depth + 1)
            || !equalAt(
                (UplcAst.Const.DataValue) xv, (UplcAst.Const.DataValue) yp.snd(), depth + 1)) {
          return false;
        }
      } else if (!equalAt((UplcAst.Const.DataValue) x, (UplcAst.Const.DataValue) y, depth + 1)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The elements of {@code elements} in a list with O(1) indexing: a cons spine is walked once (its
   * positional access is O(n)), anything else is returned as it is.
   */
  static List<UplcAst.Const> spine(List<UplcAst.Const> elements) {
    if (!(elements instanceof Builtins.ConsList)) {
      return elements;
    }
    List<UplcAst.Const> out = new ArrayList<>(elements.size());
    List<UplcAst.Const> cur = elements;
    while (cur instanceof Builtins.ConsList cl) {
      out.add(cl.headVal());
      cur = cl.tailList();
    }
    for (int k = 0, m = cur.size(); k < m; k++) {
      out.add(cur.get(k));
    }
    return out;
  }
}
