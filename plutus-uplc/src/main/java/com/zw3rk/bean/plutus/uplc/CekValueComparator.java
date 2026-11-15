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

import com.zw3rk.bean.plutus.uplc.CekMachine.CekEnvironment;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekValue;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Value comparison of CEK results for the tier shadow report.
 *
 * <p>The record {@code equals} of {@link CekValue} is wrong for this purpose in two ways: a closure
 * compares its environment structurally with no memo, which is exponential when environments share
 * tails; and byte-array components (bytestring, Data, BLS points) compare by identity. This
 * comparator compares by value, keeps a visited set of identity pairs of environments (a pair met
 * again is assumed equal: coinductive), and bounds recursion depth and total work. A bound that is
 * exceeded yields {@link Outcome#UNDECIDED}, never {@code DIFFERENT} and never {@code EQUAL}. It is
 * report-only: no verdict reads it.
 */
public final class CekValueComparator {

  /** The result of a comparison. */
  public enum Outcome {
    EQUAL,
    DIFFERENT,
    UNDECIDED
  }

  /** Default depth bound for value nesting. */
  public static final int DEFAULT_MAX_DEPTH = 512;

  /** Default bound on the number of (left, right) pairs examined. */
  public static final int DEFAULT_MAX_PAIRS = 1_000_000;

  private final int maxDepth;
  private final int maxPairs;
  private int pairs;
  private boolean undecided;
  private final IdentityHashMap<Object, Set<Object>> seen = new IdentityHashMap<>();

  private CekValueComparator(int maxDepth, int maxPairs) {
    this.maxDepth = maxDepth;
    this.maxPairs = maxPairs;
  }

  /** Compare with the default bounds. */
  public static Outcome compare(CekValue a, CekValue b) {
    return compare(a, b, DEFAULT_MAX_DEPTH, DEFAULT_MAX_PAIRS);
  }

  /** Compare with explicit bounds. */
  public static Outcome compare(CekValue a, CekValue b, int maxDepth, int maxPairs) {
    CekValueComparator c = new CekValueComparator(maxDepth, maxPairs);
    boolean eq = c.value(a, b, 0);
    if (!eq) {
      return Outcome.DIFFERENT;
    }
    return c.undecided ? Outcome.UNDECIDED : Outcome.EQUAL;
  }

  /** True when this ordered pair was already examined; records it otherwise. */
  private boolean visited(Object a, Object b) {
    Set<Object> set =
        seen.computeIfAbsent(a, k -> Collections.newSetFromMap(new IdentityHashMap<>()));
    return !set.add(b);
  }

  /**
   * Returns false only for a definite difference. An exceeded bound sets {@code undecided} and
   * returns true so that a later definite difference is still found.
   */
  private boolean value(CekValue a, CekValue b, int depth) {
    if (a == b) {
      return true;
    }
    if (a == null || b == null || !a.getClass().equals(b.getClass())) {
      return false;
    }
    if (depth > maxDepth || ++pairs > maxPairs) {
      undecided = true;
      return true;
    }
    if (a instanceof CekValue.Con x) {
      return constant(x.value(), ((CekValue.Con) b).value(), depth + 1);
    }
    if (a instanceof CekValue.Delayed x) {
      CekValue.Delayed y = (CekValue.Delayed) b;
      if (x.fromDelay() != y.fromDelay() || !java.util.Objects.equals(x.body(), y.body())) {
        return false;
      }
      return env(x.env(), y.env(), depth + 1);
    }
    if (a instanceof CekValue.NodeClosure x) {
      CekValue.NodeClosure y = (CekValue.NodeClosure) b;
      if (x.fromDelay() != y.fromDelay() || !java.util.Objects.equals(x.body(), y.body())) {
        return false;
      }
      return env(x.env(), y.env(), depth + 1);
    }
    if (a instanceof CekValue.BuiltinApp x) {
      CekValue.BuiltinApp y = (CekValue.BuiltinApp) b;
      return x.builtin() == y.builtin()
          && x.forces() == y.forces()
          && values(x.args(), y.args(), depth + 1);
    }
    CekValue.ConstrApp x = (CekValue.ConstrApp) a;
    CekValue.ConstrApp y = (CekValue.ConstrApp) b;
    return x.tag().equals(y.tag()) && values(x.args(), y.args(), depth + 1);
  }

  private boolean values(List<CekValue> xs, List<CekValue> ys, int depth) {
    if (xs.size() != ys.size()) {
      return false;
    }
    for (int i = 0; i < xs.size(); i++) {
      if (!value(xs.get(i), ys.get(i), depth)) {
        return false;
      }
    }
    return true;
  }

  /** Walks both chains in step (iterative on the tail), skipping pairs already examined. */
  private boolean env(CekEnvironment a, CekEnvironment b, int depth) {
    while (a != b) {
      if (a == null || b == null) {
        return false;
      }
      if (visited(a, b)) {
        return true;
      }
      if (!value(a.head(), b.head(), depth)) {
        return false;
      }
      a = a.tail();
      b = b.tail();
    }
    return true;
  }

  private boolean constant(UplcAst.Const a, UplcAst.Const b, int depth) {
    if (a == b) {
      return true;
    }
    if (a == null || b == null || !a.getClass().equals(b.getClass())) {
      return false;
    }
    if (depth > maxDepth || ++pairs > maxPairs) {
      undecided = true;
      return true;
    }
    return switch (a) {
      case UplcAst.Const.ByteStringValue x ->
          Arrays.equals(x.bytes(), ((UplcAst.Const.ByteStringValue) b).bytes());
      // Bytes against bytes stay byte-exact (a tier must reproduce the very encoding); a node is
      // compared structurally, never encoded (HC9).
      case UplcAst.Const.DataValue x -> {
        var y = (UplcAst.Const.DataValue) b;
        if (!x.isNode() && !y.isNode()) {
          yield Arrays.equals(x.cbor(), y.cbor());
        }
        // F2: two independently built shared trees are equal by structure only, which can take
        // time exponential in their depth; walk at most the comparator's remaining pair budget.
        long[] budget = {Math.max(0L, (long) maxPairs - pairs)};
        Boolean eq = DataNodes.equalWithin(x, y, budget);
        pairs = (int) Math.min(maxPairs + 1L, maxPairs - budget[0]); // the walk's visits count
        if (eq == null) {
          undecided = true;
          yield true;
        }
        yield eq;
      }
      case UplcAst.Const.Bls12_381_G1_Element x ->
          Arrays.equals(x.compressed(), ((UplcAst.Const.Bls12_381_G1_Element) b).compressed());
      case UplcAst.Const.Bls12_381_G2_Element x ->
          Arrays.equals(x.compressed(), ((UplcAst.Const.Bls12_381_G2_Element) b).compressed());
      case UplcAst.Const.Bls12_381_MlResult x ->
          Arrays.equals(x.bytes(), ((UplcAst.Const.Bls12_381_MlResult) b).bytes());
      case UplcAst.Const.ProtoList x -> {
        UplcAst.Const.ProtoList y = (UplcAst.Const.ProtoList) b;
        yield java.util.Objects.equals(x.elementType(), y.elementType())
            && constants(x.elements(), y.elements(), depth + 1);
      }
      case UplcAst.Const.ProtoArray x -> {
        UplcAst.Const.ProtoArray y = (UplcAst.Const.ProtoArray) b;
        yield java.util.Objects.equals(x.elementType(), y.elementType())
            && constants(x.elements(), y.elements(), depth + 1);
      }
      case UplcAst.Const.ProtoPair x -> {
        UplcAst.Const.ProtoPair y = (UplcAst.Const.ProtoPair) b;
        yield constant(x.fst(), y.fst(), depth + 1) && constant(x.snd(), y.snd(), depth + 1);
      }
      default -> a.equals(b);
    };
  }

  private boolean constants(List<UplcAst.Const> xs, List<UplcAst.Const> ys, int depth) {
    if (xs.size() != ys.size()) {
      return false;
    }
    for (int i = 0; i < xs.size(); i++) {
      if (!constant(xs.get(i), ys.get(i), depth)) {
        return false;
      }
    }
    return true;
  }
}
