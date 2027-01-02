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

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The per-builtin CPU + memory cost functions, loaded from the vendored {@code
 * builtinCostModelE.json} (see {@code resources/cost-model/README.md}).
 *
 * <p>Each builtin maps to a {@code cpu} and a {@code memory} {@link CostingFun}. To cost a
 * saturated builtin application we compute the size of each argument (via {@link ExMemory}, with a
 * few per-builtin overrides where Plutus feeds an argument through a special size measure) and
 * evaluate both functions.
 */
public final class BuiltinCostModel {

  private static final System.Logger LOG = System.getLogger(BuiltinCostModel.class.getName());

  /** RCA-only diagnostic flag, read once: dumping per-call sizes must not cost a system lookup. */
  static final boolean RCA_BSDUMP = Boolean.getBoolean("cardano.bean.rca.bsdump");

  /**
   * A builtin's two cost functions plus {@code argMask} — the union of the argument indices the two
   * of them read. See {@link CostingFun.Model}: an argument whose size neither function reads must
   * not be measured at all (P-DATACOST), because measuring a {@code Data} argument is an O(bytes ×
   * depth) re-decoding walk that would otherwise be performed for free.
   *
   * <p>When both functions are {@code constant_cost}, {@code constant} carries their values and the
   * hot path charges them with two field loads and no virtual dispatch or size measurement.
   */
  private record Entry(
      CostingFun cpu,
      CostingFun mem,
      int argMask,
      boolean constant,
      long cpuConst,
      long memConst,
      boolean specialMeasure) {
    Entry(CostingFun cpu, CostingFun mem, int argMask, boolean specialMeasure) {
      this(
          cpu,
          mem,
          argMask,
          cpu instanceof CostingFun.ConstantCost && mem instanceof CostingFun.ConstantCost,
          constantOf(cpu),
          constantOf(mem),
          specialMeasure);
    }

    private static long constantOf(CostingFun fn) {
      return fn instanceof CostingFun.ConstantCost cc ? cc.value() : 0L;
    }
  }

  /**
   * The model entries on the hot lookup path, indexed by {@link UplcAst.BuiltinFunction#ordinal()}
   * — an O(1) array load instead of an {@code EnumMap} lookup per builtin step. A {@code null} slot
   * means the model has no entry for that builtin (same as a missing map key).
   */
  private final Entry[] entriesByOrdinal;

  private BuiltinCostModel(Map<UplcAst.BuiltinFunction, Entry> entries) {
    Entry[] table = new Entry[UplcAst.BuiltinFunction.values().length];
    for (var e : entries.entrySet()) {
      table[e.getKey().ordinal()] = e.getValue();
    }
    this.entriesByOrdinal = table;
  }

  /** The model entry for {@code fn}, or {@code null} when the model has no entry for it. */
  private Entry entry(UplcAst.BuiltinFunction fn) {
    int ord = fn.ordinal();
    return ord < entriesByOrdinal.length ? entriesByOrdinal[ord] : null;
  }

  /** The default model parsed from the vendored variant-E parameters. */
  static final BuiltinCostModel DEFAULT = load("/cost-model/builtinCostModelE.json");

  /** Parse a builtin cost model from a classpath JSON resource. */
  static BuiltinCostModel load(String resource) {
    return fromObject(MiniJson.parseObject(readResource(resource)));
  }

  /**
   * Build a builtin cost model from an already-parsed object — the same shape {@link #load} parses
   * from JSON. Shared so a model reconstructed from an on-chain flat vector ({@link
   * CostModelFromFlat}) is built through the identical {@link CostingFun#parse} path as the
   * vendored variant-E JSON.
   */
  static BuiltinCostModel fromObject(Map<String, Object> obj) {
    // Index our enum's builtins by their canonical textual (JSON) name.
    Map<String, UplcAst.BuiltinFunction> byName = new java.util.HashMap<>();
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      byName.put(BuiltinNames.of(b), b);
    }
    var map = new EnumMap<UplcAst.BuiltinFunction, Entry>(UplcAst.BuiltinFunction.class);
    for (var e : obj.entrySet()) {
      UplcAst.BuiltinFunction fn = byName.get(e.getKey());
      if (fn == null) {
        continue; // a builtin we don't model (none expected for variant E)
      }
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) e.getValue();
      CostingFun.Model cpu = CostingFun.parse(spec.get("cpu"));
      CostingFun.Model mem = CostingFun.parse(spec.get("memory"));
      map.put(
          fn, new Entry(cpu.fn(), mem.fn(), cpu.argMask() | mem.argMask(), hasSpecialMeasure(fn)));
    }
    return new BuiltinCostModel(map);
  }

  /**
   * The execution budget of one saturated builtin application, given its (already-forced) constant
   * arguments — measured under the post-vanRossem string measure ({@code VARIANT_D}).
   */
  ExBudget cost(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
    return cost(fn, args, true);
  }

  /**
   * As {@link #cost(UplcAst.BuiltinFunction, List)}, but measuring string arguments under {@code
   * variant}: upstream costs {@code appendString}, {@code equalsString} and {@code encodeUtf8} by
   * character count in {@code VARIANT_A..VARIANT_C} and by {@code TextCostedByByteLength} from
   * {@code VARIANT_D} on (see {@link ExMemory#stringWords}).
   */
  ExBudget cost(
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      CostModelFromFlat.CostModelTemplate variant) {
    return cost(fn, args, variant.textCostedByByteLength());
  }

  /**
   * As {@link #cost(UplcAst.BuiltinFunction, List)}, with the {@code Text} argument measure
   * selected: {@code textByBytes} sizes a string by its UTF-8 byte length {@code quot} 4 (the
   * semantics variants D-G, and the default variant-E model), {@code false} by its character count
   * (variants A-C). See {@link CostModelFromFlat.CostModelTemplate#textCostedByByteLength}.
   */
  ExBudget cost(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args, boolean textByBytes) {
    Entry e = entry(fn);
    if (e == null) {
      throw new CekMachine.CekException("missing cost model entry for builtin " + fn);
    }
    // Both functions constant: charge them with two field loads — no size measured, no virtual
    // cost dispatch. This is the whole hot path (every 1-arg accessor, pair op, Data
    // constructor/destructor and control builtin is constant_cost).
    if (e.constant()) {
      return new ExBudget(e.cpuConst(), e.memConst());
    }
    int n = args.size();
    // The 1-, 2- and 3-argument builtins are the whole hot path: measure into locals and
    // evaluate the primitive CostingFun overloads, so no size array is allocated. Any other
    // arity keeps the array path below.
    if (n >= 1 && n <= 3) {
      return costSized(e, fn, args, n, textByBytes);
    }
    long[] sizes = argSizes(fn, args, e.argMask(), textByBytes);
    return costFromSizes(fn, sizes);
  }

  /** Shared zero-length sizes array: the 0-argument path below allocates nothing. */
  private static final long[] EMPTY_SIZES = new long[0];

  /**
   * As {@link #cost(UplcAst.BuiltinFunction, List, boolean)}, writing the CPU and memory costs into
   * {@code out[0]} and {@code out[1]} instead of allocating an {@link ExBudget} — the hot-path
   * entry the evaluator charges through.
   */
  void costInto(
      UplcAst.BuiltinFunction fn, List<UplcAst.Const> args, boolean textByBytes, long[] out) {
    Entry e = entry(fn);
    if (e == null) {
      costIntoOther(e, fn, args, textByBytes, out);
      return;
    }
    // Both functions constant: charge them with two field loads — no size measured, no virtual
    // cost dispatch (see cost above).
    if (e.constant()) {
      out[0] = e.cpuConst();
      out[1] = e.memConst();
      return;
    }
    int n = args.size();
    if (n >= 1 && n <= 3) {
      costSizedInto(e, fn, args, n, textByBytes, out);
      return;
    }
    costIntoOther(e, fn, args, textByBytes, out);
  }

  /**
   * Direct 2-argument sized cost lookup into {@code out[0..1]} for builtins whose argument sizes
   * have already been computed by the caller (no list, no {@code ExMemory.memUsage} dispatch).
   */
  void costFromSizes2Into(UplcAst.BuiltinFunction fn, long s0, long s1, long[] out) {
    Entry e = entry(fn);
    if (e == null) {
      throw new CekMachine.CekException("missing cost model entry for builtin " + fn);
    }
    if (e.constant()) {
      out[0] = e.cpuConst();
      out[1] = e.memConst();
      return;
    }
    out[0] = e.cpu().cost(s0, s1);
    out[1] = e.mem().cost(s0, s1);
  }

  private void costIntoOther(
      Entry e,
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      boolean textByBytes,
      long[] out) {
    if (e == null) {
      throw new CekMachine.CekException("missing cost model entry for builtin " + fn);
    }
    int n = args.size();
    long[] sizes = n == 0 ? EMPTY_SIZES : argSizes(fn, args, e.argMask(), textByBytes);
    out[0] = e.cpu().cost(sizes);
    out[1] = e.mem().cost(sizes);
  }

  /**
   * The union of the argument indices this model's {@code cpu} and {@code memory} functions read
   * for {@code fn} (bit {@code i} = argument {@code i}), or {@code -1} when the model has no entry
   * for it. See {@link CostingFun.Model} (P-DATACOST).
   */
  int argMask(UplcAst.BuiltinFunction fn) {
    Entry e = entry(fn);
    return e == null ? -1 : e.argMask();
  }

  /**
   * The execution budget of a builtin from <em>already-computed</em> argument sizes, bypassing the
   * argument-to-size measure. Used by the A3 cross-check to compare two models' cost functions
   * point-wise on a sweep of sizes (so equal output proves identical shape + coefficients). Returns
   * {@link ExBudget#ZERO} for a builtin the model has no entry for.
   */
  ExBudget costFromSizes(UplcAst.BuiltinFunction fn, long[] sizes) {
    Entry e = entry(fn);
    if (e == null) {
      return ExBudget.ZERO;
    }
    return new ExBudget(e.cpu().cost(sizes), e.mem().cost(sizes));
  }

  /**
   * The execution budget of a 1-argument builtin from its already-computed size, bypassing the
   * argument-to-size measure — the sized sibling of {@link #costFromSizes(UplcAst.BuiltinFunction,
   * long[])}, evaluating the primitive {@link CostingFun} overloads so no size array is allocated.
   * Returns {@link ExBudget#ZERO} for a builtin the model has no entry for.
   */
  ExBudget costFromSizes(UplcAst.BuiltinFunction fn, long s0) {
    Entry e = entry(fn);
    if (e == null) {
      return ExBudget.ZERO;
    }
    return new ExBudget(e.cpu().cost(s0), e.mem().cost(s0));
  }

  /** As {@link #costFromSizes(UplcAst.BuiltinFunction, long)} for a 2-argument builtin. */
  ExBudget costFromSizes(UplcAst.BuiltinFunction fn, long s0, long s1) {
    Entry e = entry(fn);
    if (e == null) {
      return ExBudget.ZERO;
    }
    return new ExBudget(e.cpu().cost(s0, s1), e.mem().cost(s0, s1));
  }

  /** As {@link #costFromSizes(UplcAst.BuiltinFunction, long)} for a 3-argument builtin. */
  ExBudget costFromSizes(UplcAst.BuiltinFunction fn, long s0, long s1, long s2) {
    Entry e = entry(fn);
    if (e == null) {
      return ExBudget.ZERO;
    }
    return new ExBudget(e.cpu().cost(s0, s1, s2), e.mem().cost(s0, s1, s2));
  }

  /**
   * The sized hot path for 1- to 3-argument builtins behind {@link #cost(UplcAst.BuiltinFunction,
   * List, boolean)}: the sizes are measured into locals — exactly the per-index computation {@link
   * #argSizes} performs, including the read mask and the per-builtin overrides — and evaluated
   * through the primitive {@link CostingFun} overloads, so neither a size array nor a varargs array
   * is allocated. The RCA size dump reports the same values in the same format.
   */
  private static void dumpBsSizes(
      UplcAst.BuiltinFunction fn, List<UplcAst.Const> args, int n, long s0, long s1, long s2) {
    // RCA-only diagnostic (work/classA-rca): same condition and same values as argSizes below,
    // formatted exactly as Arrays.toString would render the measured sizes.
    if (RCA_BSDUMP
        && (fn == UplcAst.BuiltinFunction.EQUALS_BYTESTRING
            || fn == UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING)) {
      StringBuilder dbg = new StringBuilder("[bsdump] " + fn + " lens=");
      for (UplcAst.Const a : args) {
        if (a instanceof UplcAst.Const.ByteStringValue(var bs)) {
          dbg.append(bs.length).append(' ');
        }
      }
      dbg.append("sizes=").append(sizesString(n, s0, s1, s2));
      LOG.log(System.Logger.Level.WARNING, dbg);
    }
  }

  private static ExBudget costSized(
      Entry e, UplcAst.BuiltinFunction fn, List<UplcAst.Const> args, int n, boolean textByBytes) {
    int argMask = e.argMask();
    boolean specialMeasure = e.specialMeasure();
    long s0 = sizeOf(specialMeasure, fn, args, 0, argMask, textByBytes);
    long s1 = n > 1 ? sizeOf(specialMeasure, fn, args, 1, argMask, textByBytes) : 0;
    long s2 = n > 2 ? sizeOf(specialMeasure, fn, args, 2, argMask, textByBytes) : 0;
    if (RCA_BSDUMP) {
      dumpBsSizes(fn, args, n, s0, s1, s2);
    }
    return n == 1
        ? new ExBudget(e.cpu().cost(s0), e.mem().cost(s0))
        : n == 2
            ? new ExBudget(e.cpu().cost(s0, s1), e.mem().cost(s0, s1))
            : new ExBudget(e.cpu().cost(s0, s1, s2), e.mem().cost(s0, s1, s2));
  }

  /**
   * As {@link #costSized}, writing the CPU and memory costs into {@code out[0]} and {@code out[1]}
   * instead of allocating an {@link ExBudget}.
   */
  private static void costSizedInto(
      Entry e,
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      int n,
      boolean textByBytes,
      long[] out) {
    int argMask = e.argMask();
    boolean specialMeasure = e.specialMeasure();
    long s0 = sizeOf(specialMeasure, fn, args, 0, argMask, textByBytes);
    long s1 = n > 1 ? sizeOf(specialMeasure, fn, args, 1, argMask, textByBytes) : 0;
    long s2 = n > 2 ? sizeOf(specialMeasure, fn, args, 2, argMask, textByBytes) : 0;
    if (RCA_BSDUMP) {
      dumpBsSizes(fn, args, n, s0, s1, s2);
    }
    if (n == 1) {
      out[0] = e.cpu().cost(s0);
      out[1] = e.mem().cost(s0);
    } else if (n == 2) {
      out[0] = e.cpu().cost(s0, s1);
      out[1] = e.mem().cost(s0, s1);
    } else {
      out[0] = e.cpu().cost(s0, s1, s2);
      out[1] = e.mem().cost(s0, s1, s2);
    }
  }

  /** Renders {@code n} sizes exactly as {@code Arrays.toString} would (see {@link #costSized}). */
  private static String sizesString(int n, long s0, long s1, long s2) {
    return n == 1
        ? "[" + s0 + "]"
        : n == 2 ? "[" + s0 + ", " + s1 + "]" : "[" + s0 + ", " + s1 + ", " + s2 + "]";
  }

  /**
   * Whether {@code fn} has a per-builtin special size measure in {@link #sizeOf} (the only nine
   * builtins whose costing reads an argument through a non-default measure).
   */
  private static boolean hasSpecialMeasure(UplcAst.BuiltinFunction fn) {
    return switch (fn) {
      case INTEGER_TO_BYTE_STRING,
          REPLICATE_BYTE,
          LOOKUP_COIN,
          INSERT_COIN,
          UN_VALUE_DATA,
          DROP_LIST,
          POLICIES,
          KEEP_POLICIES,
          DROP_POLICIES ->
          true;
      default -> false;
    };
  }

  /**
   * The size {@link #argSizes} would record at index {@code i} for this call: 0 when neither cost
   * function reads it (P-DATACOST), otherwise the default measure with the per-builtin special
   * measure applied.
   */
  private static long sizeOf(
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      int i,
      int argMask,
      boolean textByBytes) {
    return sizeOf(hasSpecialMeasure(fn), fn, args, i, argMask, textByBytes);
  }

  /**
   * As {@link #sizeOf(UplcAst.BuiltinFunction, List, int, int, boolean)}, with the special-measure
   * lookup hoisted to the caller: the {@code switch (fn)} below only runs when {@code
   * specialMeasure} is true, so builtins without a special measure skip it entirely.
   */
  private static long sizeOf(
      boolean specialMeasure,
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      int i,
      int argMask,
      boolean textByBytes) {
    if ((argMask & (1 << i)) == 0) {
      return 0;
    }
    if (!specialMeasure) {
      if (textByBytes) {
        return ExMemory.memUsage(args.get(i));
      }
      UplcAst.Const a = args.get(i);
      return a instanceof UplcAst.Const.StringValue(var text)
          ? ExMemory.textCharacters(text)
          : ExMemory.memUsage(a);
    }
    UplcAst.Const a = args.get(i);
    // The per-builtin special measures first: when one matches, the default ExMemory.memUsage
    // walk (an O(bytes x depth) Data re-decode charged nothing by constant-cost functions) never
    // runs.
    switch (fn) {
      case INTEGER_TO_BYTE_STRING -> {
        if (i == 1 && a instanceof UplcAst.Const.IntegerValue(var w)) {
          return ExMemory.numBytesAsWords(w);
        }
      }
      case REPLICATE_BYTE -> {
        if (i == 0 && a instanceof UplcAst.Const.IntegerValue(var w)) {
          return ExMemory.numBytesAsWords(w);
        }
      }
      case LOOKUP_COIN -> {
        if (i == 2 && a instanceof UplcAst.Const.ValueValue(var v)) {
          return ExMemory.valueMaxDepth(v);
        }
      }
      case INSERT_COIN -> {
        if (i == 3 && a instanceof UplcAst.Const.ValueValue(var v)) {
          return ExMemory.valueMaxDepth(v);
        }
      }
      case UN_VALUE_DATA -> {
        if (i == 0 && a instanceof UplcAst.Const.DataValue dv) {
          return DataNodes.nodeCount(dv);
        }
      }
      case DROP_LIST -> {
        if (i == 0 && a instanceof UplcAst.Const.IntegerValue(var w)) {
          return ExMemory.integerLiterally(w);
        }
      }
      case POLICIES -> {
        // linear_in_x over ValueOuterSize: the number of policies, not the entry total.
        if (i == 0 && a instanceof UplcAst.Const.ValueValue(var v)) {
          return ExMemory.valueOuterSize(v);
        }
      }
      case KEEP_POLICIES, DROP_POLICIES -> {
        // multiplied_sizes over (id-list length, ValueOuterDepth): arg 0 keeps the default list
        // measure; arg 1 is the outer-map depth (1 for the empty value, never 0).
        if (i == 1 && a instanceof UplcAst.Const.ValueValue(var v)) {
          return ExMemory.valueOuterDepth(v);
        }
      }
      default -> {}
    }
    // NDC-1: a Text argument is measured per semantics variant (characters under A-C,
    // UTF-8 bytes quot 4 under D-G); every other constant has one measure.
    return !textByBytes && a instanceof UplcAst.Const.StringValue(var text)
        ? ExMemory.textCharacters(text)
        : ExMemory.memUsage(a);
  }

  /**
   * The sizes fed to the cost functions: the default {@link ExMemory#memUsage} for each argument (a
   * {@code Text} by {@code textByBytes}, see {@link #cost( UplcAst.BuiltinFunction, List,
   * boolean)}), with the per-builtin overrides where Plutus uses a special size measure (the width
   * as words for {@code integerToByteString}, a Value's max-depth for {@code lookupCoin}/{@code
   * insertCoin}, the Data node count for {@code unValueData}, …).
   *
   * <p><b>P-DATACOST.</b> A size is computed only for an index in {@code argMask} — the arguments
   * this builtin's cpu/memory functions actually read. Every other entry stays {@code 0} and is
   * never looked at, so the returned budget is byte-identical to measuring everything; what changes
   * is only that the measure does not <em>run</em>. That matters because {@link ExMemory#memUsage}
   * of a {@code Data} argument is an O(bytes × depth) re-decoding tree walk, and 565 of the ~1010
   * cost functions across the vendored variants are {@code constant_cost} — including every {@code
   * un*Data}/{@code *Data} builtin — so that walk was performed on attacker-controlled input and
   * charged nothing. Upstream never performs it either: {@code memoryUsage} is a lazy {@code
   * CostRose} and {@code runOneArgumentModel (ModelOneArgumentConstantCost c) = lazy $ \_ ->
   * CostLast c} discards the thunk unforced.
   */
  private static long[] argSizes(
      UplcAst.BuiltinFunction fn, List<UplcAst.Const> args, int argMask, boolean textByBytes) {
    long[] sizes = new long[args.size()];
    argSizesInto(fn, args, argMask, textByBytes, sizes, 0);
    // RCA-only diagnostic (work/classA-rca): dump byte lengths + computed word-sizes for the
    // bytestring-comparison builtins so a cost divergence can be reconciled to the exact call.
    if (RCA_BSDUMP
        && (fn == UplcAst.BuiltinFunction.EQUALS_BYTESTRING
            || fn == UplcAst.BuiltinFunction.LESS_THAN_EQUALS_BYTESTRING)) {
      StringBuilder dbg = new StringBuilder("[bsdump] " + fn + " lens=");
      for (UplcAst.Const a : args) {
        if (a instanceof UplcAst.Const.ByteStringValue(var bs)) {
          dbg.append(bs.length).append(' ');
        }
      }
      dbg.append("sizes=").append(java.util.Arrays.toString(sizes));
      LOG.log(System.Logger.Level.WARNING, dbg);
    }
    return sizes;
  }

  /**
   * As {@link #argSizes}, writing the measured sizes into {@code out} starting at {@code outOffset}
   * instead of allocating. {@code out} must hold at least {@code outOffset + args.size()} entries.
   * Measuring nothing when {@code argMask == 0} is preserved: the entries are left untouched, which
   * callers relying on the zero-filled array contract must account for.
   */
  static void argSizesInto(
      UplcAst.BuiltinFunction fn,
      List<UplcAst.Const> args,
      int argMask,
      boolean textByBytes,
      long[] out,
      int outOffset) {
    if (argMask == 0) {
      return; // no cost function reads any size: measure nothing at all
    }
    boolean specialMeasure = hasSpecialMeasure(fn);
    for (int i = 0; i < args.size(); i++) {
      out[outOffset + i] = sizeOf(specialMeasure, fn, args, i, argMask, textByBytes);
    }
  }

  private static String readResource(String resource) {
    return CostModelResources.read(resource);
  }
}
