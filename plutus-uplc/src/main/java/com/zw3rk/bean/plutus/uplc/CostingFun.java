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
   * Compute the cost for a single-argument builtin from its one size, without allocating a {@code
   * long[]} (the hot path for 1-argument builtins). The default delegates to {@link #cost(long[])},
   * so an implementation that does not override it behaves exactly as before; overrides must
   * compute exactly what the array version computes.
   */
  default long cost(long s0) {
    return cost(new long[] {s0});
  }

  /**
   * Compute the cost for a two-argument builtin from its two sizes, without allocating a {@code
   * long[]}. See {@link #cost(long)}.
   */
  default long cost(long s0, long s1) {
    return cost(new long[] {s0, s1});
  }

  /**
   * Compute the cost for a three-argument builtin from its three sizes, without allocating a {@code
   * long[]}. See {@link #cost(long)}.
   */
  default long cost(long s0, long s1, long s2) {
    return cost(new long[] {s0, s1, s2});
  }

  /**
   * Saturating {@code Int64} addition — Plutus's {@code CostingInteger = SatInt}: positive overflow
   * saturates at {@code Long.MAX_VALUE} (see {@link Sat}) and negative overflow at {@code
   * Long.MIN_VALUE}.
   */
  static long satAdd(long a, long b) {
    return Sat.add(a, b);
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
        yield new Model(new ConstantCost(c), 0);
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
        yield new Model(new AddedSizes(i, s), A0 | A1);
      }
      case "subtracted_sizes" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        long min = field(args, "minimum");
        yield new Model(new SubtractedSizes(i, s, min), A0 | A1);
      }
      case "multiplied_sizes" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(new MultipliedSizes(i, s), A0 | A1);
      }
      case "min_size" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(new MinSize(i, s), A0 | A1);
      }
      case "max_size" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(new MaxSize(i, s), A0 | A1);
      }
      case "linear_in_x_and_y" -> {
        long i = field(args, "intercept");
        long s1 = field(args, "slope1");
        long s2 = field(args, "slope2");
        yield new Model(new LinearInXAndY(i, s1, s2), A0 | A1);
      }
      case "linear_in_y_and_z" -> {
        long i = field(args, "intercept");
        long s1 = field(args, "slope1"); // applies to y (arg1)
        long s2 = field(args, "slope2"); // applies to z (arg2)
        yield new Model(new LinearInYAndZ(i, s1, s2), A1 | A2);
      }
      case "linear_in_max_yz" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(new LinearInMaxYZ(i, s), A1 | A2);
      }
      case "linear_on_diagonal" -> {
        long c = field(args, "constant");
        long i = field(args, "intercept");
        long s = field(args, "slope");
        yield new Model(new LinearOnDiagonal(c, i, s), A0 | A1);
      }
      case "literal_in_y_or_linear_in_z" -> {
        long i = field(args, "intercept");
        long s = field(args, "slope");
        // y == 0 -> intercept + slope*z ; else -> y (the arg1 size verbatim)
        yield new Model(new LiteralInYOrLinearInZ(i, s), A1 | A2);
      }
      case "quadratic_in_x_and_y" -> quadraticXY(args);
      case "quadratic_in_y_and_z" -> quadraticYZ(args);
      case "const_off_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // Upstream `ConstantOrOneArgument` (Core.hs:688-695): off the diagonal the
        // constant holds; on it the one-argument sub-model runs on (x).
        yield new Model(new ConstOffDiagonal(c, subFn), A0 | A1);
      }
      case "with_interaction_in_x_and_y" -> {
        long c00 = field(args, "c00");
        long c10 = field(args, "c10");
        long c01 = field(args, "c01");
        long c11 = field(args, "c11");
        // Upstream `evaluateTwoVariableWithInteractionFunction` (Core.hs:550):
        // c10 * x + c01 * y + c11 * (x * y) + c00, left-associative.
        yield new Model(new WithInteractionInXAndY(c00, c10, c01, c11), A0 | A1);
      }
      case "exp_mod_cost" -> {
        long c00 = field(args, "coefficient00");
        long c11 = field(args, "coefficient11");
        long c12 = field(args, "coefficient12");
        yield new Model(new ExpModCost(c00, c11, c12), A0 | A1 | A2);
      }
      case "const_above_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // x < y -> constant ; else run the sub-model on (x, y)
        yield new Model(new ConstAboveDiagonal(c, subFn), A0 | A1 | sub.argMask());
      }
      case "const_below_diagonal" -> {
        long c = field(args, "constant");
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        yield new Model(new ConstBelowDiagonal(c, subFn), A0 | A1 | sub.argMask());
      }
      case "above_and_below_diagonal" -> {
        // The stored constant is ignored; run the sub-model on (max, min).
        Model sub = parse(((Map<?, ?>) args).get("model"));
        CostingFun subFn = sub.fn();
        // The sub-model is handed the two sizes built from x and y, so whatever
        // it reads it reads from those two: the observable dependency is exactly {x, y}.
        yield new Model(new AboveAndBelowDiagonal(subFn), A0 | A1);
      }
      default -> throw new IllegalArgumentException("unknown cost-model shape: " + type);
    };
  }

  // ── shape helpers ─────────────────────────────────────────────────────────

  private static Model linear(Object args, int idx, int mask) {
    long i = field(args, "intercept");
    long s = field(args, "slope");
    CostingFun fn =
        switch (idx) {
          case 0 -> new LinearInX(i, s);
          case 1 -> new LinearInY(i, s);
          case 2 -> new LinearInZ(i, s);
          case 3 -> new LinearInU(i, s);
          default -> throw new IllegalArgumentException("bad linear size index: " + idx);
        };
    return new Model(fn, mask);
  }

  private static Model quadratic(Object args, int idx, int mask) {
    long c0 = field(args, "c0");
    long c1 = field(args, "c1");
    long c2 = field(args, "c2");
    // Upstream `scaleQuadratically` (Core.hs:336-346): c0 + (c2 * x * x + c1 * x).
    CostingFun fn =
        switch (idx) {
          case 0 -> new QuadraticInX(c0, c1, c2);
          case 1 -> new QuadraticInY(c0, c1, c2);
          case 2 -> new QuadraticInZ(c0, c1, c2);
          default -> throw new IllegalArgumentException("bad quadratic size index: " + idx);
        };
    return new Model(fn, mask);
  }

  private static Model quadraticXY(Object args) {
    long min = field(args, "minimum");
    long c00 = field(args, "c00");
    long c10 = field(args, "c10");
    long c01 = field(args, "c01");
    long c20 = field(args, "c20");
    long c11 = field(args, "c11");
    long c02 = field(args, "c02");
    // Upstream `evaluateTwoVariableQuadraticFunction` (Core.hs:440):
    // c00 + c10 * x + c01 * y + c20 * x * x + c11 * x * y + c02 * y * y, left-associative.
    return new Model(new QuadraticInXY(min, c00, c10, c01, c20, c11, c02), A0 | A1);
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
    return new Model(new QuadraticInYZ(c00, c10, c01, c20, c11, c02, minimum), A1 | A2);
  }

  // ── Cost shapes ─────────────────────────────────────────────────────────────
  //
  // One class per cost shape. Each overrides the primitive {@code cost} overloads covering the
  // argument indices it reads, computing exactly what the {@code long[]} version computes but
  // without allocating the array; narrower overloads (and shapes reading higher indices, like
  // {@link LinearInU}) inherit the array-delegating default, so a malformed model reads exactly
  // as before. The arithmetic in every overload is the upstream shape verbatim (Core.hs), only
  // with the indexed {@code sizes[i]} reads replaced by the corresponding scalar parameters.

  final class ConstantCost implements CostingFun {
    private final long constant;

    ConstantCost(long constant) {
      this.constant = constant;
    }

    /** The constant value, for callers that handle constants without a virtual dispatch. */
    long value() {
      return constant;
    }

    @Override
    public long cost(long[] sizes) {
      return constant;
    }

    @Override
    public long cost(long s0) {
      return constant;
    }

    @Override
    public long cost(long s0, long s1) {
      return constant;
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return constant;
    }
  }

  final class LinearInX implements CostingFun {
    private final long intercept;
    private final long slope;

    LinearInX(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x) {
      return Sat.add(intercept, Sat.mul(slope, x));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0]);
    }

    @Override
    public long cost(long s0) {
      return core(s0);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0);
    }
  }

  final class LinearInY implements CostingFun {
    private final long intercept;
    private final long slope;

    LinearInY(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long y) {
      return Sat.add(intercept, Sat.mul(slope, y));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1);
    }
  }

  final class LinearInZ implements CostingFun {
    private final long intercept;
    private final long slope;

    LinearInZ(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long z) {
      return Sat.add(intercept, Sat.mul(slope, z));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s2);
    }
  }

  final class LinearInU implements CostingFun {
    private final long intercept;
    private final long slope;

    LinearInU(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    @Override
    public long cost(long[] sizes) {
      return Sat.add(intercept, Sat.mul(slope, sizes[3]));
    }
  }

  final class QuadraticInX implements CostingFun {
    private final long c0;
    private final long c1;
    private final long c2;

    QuadraticInX(long c0, long c1, long c2) {
      this.c0 = c0;
      this.c1 = c1;
      this.c2 = c2;
    }

    private long core(long x) {
      return Sat.add(c0, Sat.add(Sat.mul(Sat.mul(c2, x), x), Sat.mul(c1, x)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0]);
    }

    @Override
    public long cost(long s0) {
      return core(s0);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0);
    }
  }

  final class QuadraticInY implements CostingFun {
    private final long c0;
    private final long c1;
    private final long c2;

    QuadraticInY(long c0, long c1, long c2) {
      this.c0 = c0;
      this.c1 = c1;
      this.c2 = c2;
    }

    private long core(long y) {
      return Sat.add(c0, Sat.add(Sat.mul(Sat.mul(c2, y), y), Sat.mul(c1, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1);
    }
  }

  final class QuadraticInZ implements CostingFun {
    private final long c0;
    private final long c1;
    private final long c2;

    QuadraticInZ(long c0, long c1, long c2) {
      this.c0 = c0;
      this.c1 = c1;
      this.c2 = c2;
    }

    private long core(long z) {
      return Sat.add(c0, Sat.add(Sat.mul(Sat.mul(c2, z), z), Sat.mul(c1, z)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s2);
    }
  }

  final class AddedSizes implements CostingFun {
    private final long intercept;
    private final long slope;

    AddedSizes(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.mul(slope, Sat.add(x, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class SubtractedSizes implements CostingFun {
    private final long intercept;
    private final long slope;
    private final long minimum;

    SubtractedSizes(long intercept, long slope, long minimum) {
      this.intercept = intercept;
      this.slope = slope;
      this.minimum = minimum;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.mul(slope, Math.max(minimum, Sat.sub(x, y))));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class MultipliedSizes implements CostingFun {
    private final long intercept;
    private final long slope;

    MultipliedSizes(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.mul(slope, Sat.mul(x, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class MinSize implements CostingFun {
    private final long intercept;
    private final long slope;

    MinSize(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.mul(slope, Math.min(x, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class MaxSize implements CostingFun {
    private final long intercept;
    private final long slope;

    MaxSize(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.mul(slope, Math.max(x, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class LinearInXAndY implements CostingFun {
    private final long intercept;
    private final long slope1;
    private final long slope2;

    LinearInXAndY(long intercept, long slope1, long slope2) {
      this.intercept = intercept;
      this.slope1 = slope1;
      this.slope2 = slope2;
    }

    private long core(long x, long y) {
      return Sat.add(intercept, Sat.add(Sat.mul(slope1, x), Sat.mul(slope2, y)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class LinearInYAndZ implements CostingFun {
    private final long intercept;
    private final long slope1;
    private final long slope2;

    LinearInYAndZ(long intercept, long slope1, long slope2) {
      this.intercept = intercept;
      this.slope1 = slope1;
      this.slope2 = slope2;
    }

    private long core(long y, long z) {
      return Sat.add(intercept, Sat.add(Sat.mul(slope1, y), Sat.mul(slope2, z)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1], sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1, s2);
    }
  }

  final class LinearInMaxYZ implements CostingFun {
    private final long intercept;
    private final long slope;

    LinearInMaxYZ(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long y, long z) {
      return Sat.add(intercept, Sat.mul(slope, Math.max(y, z)));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1], sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1, s2);
    }
  }

  final class LinearOnDiagonal implements CostingFun {
    private final long constant;
    private final long intercept;
    private final long slope;

    LinearOnDiagonal(long constant, long intercept, long slope) {
      this.constant = constant;
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long x, long y) {
      return x == y ? Sat.add(intercept, Sat.mul(slope, x)) : constant;
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class LiteralInYOrLinearInZ implements CostingFun {
    private final long intercept;
    private final long slope;

    LiteralInYOrLinearInZ(long intercept, long slope) {
      this.intercept = intercept;
      this.slope = slope;
    }

    private long core(long y, long z) {
      return y == 0 ? Sat.add(intercept, Sat.mul(slope, z)) : y;
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1], sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1, s2);
    }
  }

  final class QuadraticInXY implements CostingFun {
    private final long minimum;
    private final long c00;
    private final long c10;
    private final long c01;
    private final long c20;
    private final long c11;
    private final long c02;

    QuadraticInXY(long minimum, long c00, long c10, long c01, long c20, long c11, long c02) {
      this.minimum = minimum;
      this.c00 = c00;
      this.c10 = c10;
      this.c01 = c01;
      this.c20 = c20;
      this.c11 = c11;
      this.c02 = c02;
    }

    private long core(long x, long y) {
      long v =
          Sat.add(
              Sat.add(
                  Sat.add(
                      Sat.add(Sat.add(c00, Sat.mul(c10, x)), Sat.mul(c01, y)),
                      Sat.mul(Sat.mul(c20, x), x)),
                  Sat.mul(Sat.mul(c11, x), y)),
              Sat.mul(Sat.mul(c02, y), y));
      return Math.max(minimum, v);
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class QuadraticInYZ implements CostingFun {
    private final long c00;
    private final long c10;
    private final long c01;
    private final long c20;
    private final long c11;
    private final long c02;
    private final long minimum;

    QuadraticInYZ(long c00, long c10, long c01, long c20, long c11, long c02, long minimum) {
      this.c00 = c00;
      this.c10 = c10;
      this.c01 = c01;
      this.c20 = c20;
      this.c11 = c11;
      this.c02 = c02;
      this.minimum = minimum;
    }

    private long core(long y, long z) {
      long v =
          Sat.add(
              Sat.add(
                  Sat.add(
                      Sat.add(Sat.add(c00, Sat.mul(c10, y)), Sat.mul(c01, z)),
                      Sat.mul(Sat.mul(c20, y), y)),
                  Sat.mul(Sat.mul(c11, y), z)),
              Sat.mul(Sat.mul(c02, z), z));
      return Math.max(minimum, v);
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[1], sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s1, s2);
    }
  }

  final class WithInteractionInXAndY implements CostingFun {
    private final long c00;
    private final long c10;
    private final long c01;
    private final long c11;

    WithInteractionInXAndY(long c00, long c10, long c01, long c11) {
      this.c00 = c00;
      this.c10 = c10;
      this.c01 = c01;
      this.c11 = c11;
    }

    private long core(long x, long y) {
      return Sat.add(
          Sat.add(Sat.add(Sat.mul(c10, x), Sat.mul(c01, y)), Sat.mul(c11, Sat.mul(x, y))), c00);
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1]);
    }

    @Override
    public long cost(long s0, long s1) {
      return core(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1);
    }
  }

  final class ExpModCost implements CostingFun {
    private final long c00;
    private final long c11;
    private final long c12;

    ExpModCost(long c00, long c11, long c12) {
      this.c00 = c00;
      this.c11 = c11;
      this.c12 = c12;
    }

    private long core(long aa, long ee, long mm) {
      long cost0 =
          Sat.add(
              Sat.add(c00, Sat.mul(Sat.mul(c11, ee), mm)),
              Sat.mul(Sat.mul(Sat.mul(c12, ee), mm), mm));
      return aa <= mm ? cost0 : Sat.add(cost0, Math.floorDiv(cost0, 2));
    }

    @Override
    public long cost(long[] sizes) {
      return core(sizes[0], sizes[1], sizes[2]);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return core(s0, s1, s2);
    }
  }

  final class ConstOffDiagonal implements CostingFun {
    private final long constant;
    private final CostingFun subFn;

    ConstOffDiagonal(long constant, CostingFun subFn) {
      this.constant = constant;
      this.subFn = subFn;
    }

    @Override
    public long cost(long[] sizes) {
      return sizes[0] != sizes[1] ? constant : subFn.cost(sizes[0]);
    }

    @Override
    public long cost(long s0, long s1) {
      return s0 != s1 ? constant : subFn.cost(s0);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return s0 != s1 ? constant : subFn.cost(s0);
    }
  }

  final class ConstAboveDiagonal implements CostingFun {
    private final long constant;
    private final CostingFun subFn;

    ConstAboveDiagonal(long constant, CostingFun subFn) {
      this.constant = constant;
      this.subFn = subFn;
    }

    @Override
    public long cost(long[] sizes) {
      return sizes[0] < sizes[1] ? constant : subFn.cost(sizes);
    }

    @Override
    public long cost(long s0, long s1) {
      return s0 < s1 ? constant : subFn.cost(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return s0 < s1 ? constant : subFn.cost(s0, s1, s2);
    }
  }

  final class ConstBelowDiagonal implements CostingFun {
    private final long constant;
    private final CostingFun subFn;

    ConstBelowDiagonal(long constant, CostingFun subFn) {
      this.constant = constant;
      this.subFn = subFn;
    }

    @Override
    public long cost(long[] sizes) {
      return sizes[0] > sizes[1] ? constant : subFn.cost(sizes);
    }

    @Override
    public long cost(long s0, long s1) {
      return s0 > s1 ? constant : subFn.cost(s0, s1);
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return s0 > s1 ? constant : subFn.cost(s0, s1, s2);
    }
  }

  final class AboveAndBelowDiagonal implements CostingFun {
    private final CostingFun subFn;

    AboveAndBelowDiagonal(CostingFun subFn) {
      this.subFn = subFn;
    }

    @Override
    public long cost(long[] sizes) {
      return subFn.cost(Math.max(sizes[0], sizes[1]), Math.min(sizes[0], sizes[1]));
    }

    @Override
    public long cost(long s0, long s1) {
      return subFn.cost(Math.max(s0, s1), Math.min(s0, s1));
    }

    @Override
    public long cost(long s0, long s1, long s2) {
      return subFn.cost(Math.max(s0, s1), Math.min(s0, s1));
    }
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

    /**
     * {@code -2^63} = {@link Long#MIN_VALUE} — the SatInt lower bound. Upstream {@code SatInt}
     * derives {@code Bounded} from {@code Int64} ({@code Data/SatInt.hs}, plutus d42f3e6897:31-32,
     * 252301cbb7:51-52), so its negative saturations return {@code minBound = -2^63} (HC33).
     */
    static final long MIN = Long.MIN_VALUE;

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

    /**
     * The identity since {@code [MIN, MAX]} is the whole {@code long} range: an exact result is
     * never clamped (upstream returns an in-range {@code addIntC#}/{@code subIntC#}/{@code
     * timesInt2#} result unchanged, including {@code -2^63}). Kept as the single seam the three
     * operations share.
     */
    private static long clamp(long r) {
      return r;
    }
  }
}
