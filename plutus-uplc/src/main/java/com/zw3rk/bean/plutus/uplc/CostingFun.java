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

import java.util.Map;

/**
 * A Plutus builtin cost function: maps the sizes of a builtin's arguments (x = arg0, y = arg1, z =
 * arg2, u = arg3 — see {@link ExMemory}) to a CPU or memory cost. One {@code CostingFun} models the
 * {@code cpu} (or {@code memory}) shape of a single builtin.
 *
 * <p>The shapes and their exact arithmetic are the {@code ModelXxx} constructors from upstream
 * {@code PlutusCore.Evaluation.Machine.CostingFun.Core} (commit pinned in {@code
 * resources/cost-model/README.md}); the {@code type} strings are the JSON tags. All arithmetic is
 * performed in {@link Sat saturating Int64} to match Plutus's {@code CostingInteger = SatInt}.
 */
@FunctionalInterface
interface CostingFun {

  /** Compute the cost for argument sizes {@code sizes[i] = size(arg_i)}. */
  long cost(long[] sizes);

  /**
   * Saturating {@code Int64} addition — Plutus's {@code CostingInteger = SatInt}: positive overflow
   * saturates at {@code +Long.MAX_VALUE} (see {@link Sat}) and negative overflow at {@code
   * -Long.MAX_VALUE}.
   */
  static long satAdd(long a, long b) {
    return Sat.add(a, b);
  }

  /** Build a costing function from a parsed JSON {@code {"type":…, "arguments":…}} model. */
  static CostingFun fromJson(Object modelObj) {
    return parse(modelObj).fn();
  }

  /**
   * A parsed cost model: the function, plus the set of argument indices whose size it reads.
   *
   * <p>{@code argMask} bit {@code i} is set iff the function can read {@code sizes[i]}. It is
   * produced by the very same switch that builds the function, so the two cannot drift apart. Its
   * purpose is P-DATACOST: upstream's {@code memoryUsage} is a lazy {@code CostRose} that a model
   * never forces for an argument it does not use ({@code runOneArgumentModel
   * (ModelOneArgumentConstantCost c) = lazy $ \_ -> CostLast c}), so a {@code constant_cost}
   * builtin does no size work at all. Measuring a {@code Data} argument is an O(bytes × depth)
   * re-decoding walk, so computing it for a size nobody reads is unbudgeted work on
   * attacker-controlled input. The mask lets {@link BuiltinCostModel} skip exactly those measures —
   * a size no cost function reads cannot change a charge.
   */
  record Model(CostingFun fn, int argMask) {}

  /** {@code argMask} bits: the size of argument 0 (x), 1 (y), 2 (z), 3 (u). */
  int A0 = 1 << 0;

  int A1 = 1 << 1;
  int A2 = 1 << 2;
  int A3 = 1 << 3;

  /** Parse a cost model into its function and the argument sizes that function reads. */
  static Model parse(Object modelObj) {
    if (!(modelObj instanceof Map<?, ?> model)) {
      throw new IllegalArgumentException("cost model must be a JSON object: " + modelObj);
    }
    String type = (String) model.get("type");
    Object args = model.get("arguments");
    return switch (type) {
      case "constant_cost" -> {
        long c = asLong(args);
        yield new Model(sizes -> c, 0);
      }
      case "linear_in_x" -> linear(args, 0, A0);
      case "linear_in_y" -> linear(args, 1, A1);
      // linear_in_y2: linear in arg index 1 (y), identical arithmetic to linear_in_y. The JSON
      // carries an extra `minimum` field (the legacy subtracted_sizes leaf the PlutusV1/V2
      // ParamName order keeps) which upstream PARSES BUT IGNORES — `ModelTwoArgumentsLinearInY2
      // (ModelSubtractedSizes intercept slope _)` runs `scaleLinearly intercept slope costs2`
      // (Core.hs @252301c; metatheory `convertRawModel (LinearInY2 (mkLF intercept slope) _) =
      // linearCostIn 1 intercept slope`). The vanRossem-era (PV11/variant-D) V1/V2 cost shape
      // for modInteger/remainderInteger memory.
      case "linear_in_y2" -> linear(args, 1, A1);
      case "linear_in_z" -> linear(args, 2, A2);
      case "linear_in_u" -> linear(args, 3, A3);
      case "quadratic_in_x" -> quadratic(args, 0, A0);
      case "quadratic_in_y" -> quadratic(args, 1, A1);
      case "quadratic_in_z" -> quadratic(args, 2, A2);
      case "added_sizes" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(sizes -> Sat.add(i, Sat.mul(s, Sat.add(sizes[0], sizes[1]))), A0 | A1);
      }
      case "subtracted_sizes" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        long min = field(args, "minimum");
        yield new Model(
            sizes -> Sat.add(i, Sat.mul(s, Math.max(min, Sat.sub(sizes[0], sizes[1])))), A0 | A1);
      }
      case "multiplied_sizes" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(sizes -> Sat.add(i, Sat.mul(s, Sat.mul(sizes[0], sizes[1]))), A0 | A1);
      }
      case "min_size" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(sizes -> Sat.add(i, Sat.mul(s, Math.min(sizes[0], sizes[1]))), A0 | A1);
      }
      case "max_size" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(sizes -> Sat.add(i, Sat.mul(s, Math.max(sizes[0], sizes[1]))), A0 | A1);
      }
      case "linear_in_x_and_y" -> {
        long i = field(args, "intercept");
        long s1 = field(args, "slope1");
        long s2 = field(args, "slope2");
        yield new Model(
            sizes -> Sat.add(i, Sat.add(Sat.mul(s1, sizes[0]), Sat.mul(s2, sizes[1]))), A0 | A1);
      }
      case "linear_in_y_and_z" -> {
        long i = field(args, "intercept");
        long s1 = field(args, "slope1"); // applies to y (arg1)
        long s2 = field(args, "slope2"); // applies to z (arg2)
        yield new Model(
            sizes -> Sat.add(i, Sat.add(Sat.mul(s1, sizes[1]), Sat.mul(s2, sizes[2]))), A1 | A2);
      }
      case "linear_in_max_yz" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(sizes -> Sat.add(i, Sat.mul(s, Math.max(sizes[1], sizes[2]))), A1 | A2);
      }
      case "linear_on_diagonal" -> {
        long c = field(args, "constant");
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(
            sizes -> sizes[0] == sizes[1] ? Sat.add(i, Sat.mul(s, sizes[0])) : c, A0 | A1);
      }
      case "literal_in_y_or_linear_in_z" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        // y == 0 -> intercept + slope*z ; else -> y (the arg1 size verbatim)
        yield new Model(
            sizes -> sizes[1] == 0 ? Sat.add(i, Sat.mul(s, sizes[2])) : sizes[1], A1 | A2);
      }
      case "quadratic_in_x_and_y" -> quadraticXY(args);
      case "quadratic_in_y_and_z" -> quadraticYZ(args);
      case "const_off_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // Upstream `ConstantOrOneArgument` (Core.hs:688-695): off the diagonal the
        // constant holds; on it the one-argument sub-model runs on (x).
        yield new Model(
            sizes -> sizes[0] != sizes[1] ? c : subFn.cost(new long[] {sizes[0]}), A0 | A1);
      }
      case "with_interaction_in_x_and_y" -> {
        long c00 = field(args, "c00");
        long c10 = field(args, "c10");
        long c01 = field(args, "c01");
        long c11 = field(args, "c11");
        // Upstream `evaluateTwoVariableWithInteractionFunction` (Core.hs:550):
        // c10 * x + c01 * y + c11 * (x * y) + c00, left-associative.
        yield new Model(
            sizes ->
                Sat.add(
                    Sat.add(
                        Sat.add(Sat.mul(c10, sizes[0]), Sat.mul(c01, sizes[1])),
                        Sat.mul(c11, Sat.mul(sizes[0], sizes[1]))),
                    c00),
            A0 | A1);
      }
      case "exp_mod_cost" -> {
        long c00 = field(args, "coefficient00");
        long c11 = field(args, "coefficient11");
        long c12 = field(args, "coefficient12");
        yield new Model(
            sizes -> {
              long aa = sizes[0], ee = sizes[1], mm = sizes[2];
              // Upstream `evaluateExpModCostingFunction` (Core.hs:479):
              // c00 + c11 * ee * mm + c12 * ee * mm * mm, left-associative.
              long cost0 =
                  Sat.add(
                      Sat.add(c00, Sat.mul(Sat.mul(c11, ee), mm)),
                      Sat.mul(Sat.mul(Sat.mul(c12, ee), mm), mm));
              return aa <= mm ? cost0 : Sat.add(cost0, cost0 / 2);
            },
            A0 | A1 | A2);
      }
      case "const_above_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // x < y -> constant ; else run the sub-model on (x, y)
        yield new Model(
            sizes -> sizes[0] < sizes[1] ? c : subFn.cost(sizes), A0 | A1 | sub.argMask());
      }
      case "const_below_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        yield new Model(
            sizes -> sizes[0] > sizes[1] ? c : subFn.cost(sizes), A0 | A1 | sub.argMask());
      }
      case "above_and_below_diagonal" -> {
        // The stored constant is ignored; run the sub-model on (max, min).
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // The sub-model is handed a fresh 2-element vector built from x and y, so whatever
        // it reads it reads from those two: the observable dependency is exactly {x, y}.
        yield new Model(
            sizes ->
                subFn.cost(new long[] {Math.max(sizes[0], sizes[1]), Math.min(sizes[0], sizes[1])}),
            A0 | A1);
      }
      default -> throw new IllegalArgumentException("unknown cost-model shape: " + type);
    };
  }

  // ── shape helpers ─────────────────────────────────────────────────────────

  private static Model linear(Object args, int idx, int mask) {
    long i = field(args, "intercept");
    long s = field(args, "slope");
    return new Model(sizes -> Sat.add(i, Sat.mul(s, sizes[idx])), mask);
  }

  private static Model quadratic(Object args, int idx, int mask) {
    long c0 = field(args, "c0");
    long c1 = field(args, "c1");
    long c2 = field(args, "c2");
    // Upstream `scaleQuadratically` (Core.hs:336-346): c0 + (c2 * x * x + c1 * x).
    return new Model(
        sizes -> {
          long x = sizes[idx];
          return Sat.add(c0, Sat.add(Sat.mul(Sat.mul(c2, x), x), Sat.mul(c1, x)));
        },
        mask);
  }

  private static Model quadraticXY(Object args) {
    long min = field(args, "minimum");
    long c00 = field(args, "c00");
    long c10 = field(args, "c10");
    long c01 = field(args, "c01");
    long c20 = field(args, "c20");
    long c11 = field(args, "c11");
    long c02 = field(args, "c02");
    return new Model(
        sizes -> {
          long x = sizes[0], y = sizes[1];
          // Upstream `evaluateTwoVariableQuadraticFunction` (Core.hs:440):
          // c00 + c10 * x + c01 * y + c20 * x * x + c11 * x * y + c02 * y * y,
          // left-associative.
          long v =
              Sat.add(
                  Sat.add(
                      Sat.add(
                          Sat.add(Sat.add(c00, Sat.mul(c10, x)), Sat.mul(c01, y)),
                          Sat.mul(Sat.mul(c20, x), x)),
                      Sat.mul(Sat.mul(c11, x), y)),
                  Sat.mul(Sat.mul(c02, y), y));
          return Math.max(min, v);
        },
        A0 | A1);
  }

  private static Model quadraticYZ(Object args) {
    long c00 = field(args, "c00");
    long c10 = field(args, "c10");
    long c01 = field(args, "c01");
    long c20 = field(args, "c20");
    long c11 = field(args, "c11");
    long c02 = field(args, "c02");
    long minimum = optField(args, "minimum", 0L);
    // Upstream `quadraticYZ` (Core.hs:810-814): the two-variable quadratic over
    // (y, z), left-associative, floored at `minimum` (default 0).
    return new Model(
        sizes -> {
          long y = sizes[1], z = sizes[2];
          long v =
              Sat.add(
                  Sat.add(
                      Sat.add(
                          Sat.add(Sat.add(c00, Sat.mul(c10, y)), Sat.mul(c01, z)),
                          Sat.mul(Sat.mul(c20, y), y)),
                      Sat.mul(Sat.mul(c11, y), z)),
                  Sat.mul(Sat.mul(c02, z), z));
          return Math.max(minimum, v);
        },
        A1 | A2);
  }

  // ── JSON field access ─────────────────────────────────────────────────────

  private static long asLong(Object o) {
    if (o instanceof Long l) return l;
    if (o instanceof Number n) return n.longValue();
    throw new IllegalArgumentException("expected a number, got: " + o);
  }

  private static long field(Object args, String name) {
    if (!(args instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("expected an arguments object, got: " + args);
    }
    Object v = m.get(name);
    if (v == null) {
      throw new IllegalArgumentException("missing cost-model field '" + name + "' in " + m);
    }
    return asLong(v);
  }

  private static long optField(Object args, String name, long fallback) {
    if (!(args instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("expected an arguments object, got: " + args);
    }
    Object v = m.get(name);
    if (v == null) {
      return fallback;
    }
    return asLong(v);
  }

  /** Saturating Int64 arithmetic — Plutus's {@code CostingInteger = SatInt}. */
  final class Sat {
    private Sat() {}

    /** {@code +(2^63-1)} — the SatInt upper bound. */
    static final long MAX = Long.MAX_VALUE;

    /** {@code -(2^63-1)} — the SatInt lower bound (NOT {@code Long.MIN_VALUE}). */
    static final long MIN = -Long.MAX_VALUE;

    static long add(long a, long b) {
      long r = a + b;
      if (((a ^ r) & (b ^ r)) < 0) { // signed overflow
        return a < 0 ? MIN : MAX;
      }
      return clamp(r);
    }

    static long sub(long a, long b) {
      long r = a - b;
      if (((a ^ b) & (a ^ r)) < 0) { // signed overflow
        return a < 0 ? MIN : MAX;
      }
      return clamp(r);
    }

    static long mul(long a, long b) {
      try {
        return clamp(Math.multiplyExact(a, b));
      } catch (ArithmeticException e) {
        return (a > 0) == (b > 0) ? MAX : MIN;
      }
    }

    private static long clamp(long r) {
      if (r < MIN) return MIN;
      if (r > MAX) return MAX;
      return r;
    }
  }
}
