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

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;

/**
 * The CEK (Control/Environment/Continuation) machine evaluator for UPLC.
 *
 * <p>Implements a small-step CEK machine that evaluates UPLC terms to CEK values. The machine uses
 * a linked-list environment for de Bruijn index lookup, a stack of frames for continuation, and a
 * state-driven evaluation loop.
 *
 * <p>CEK values, environments, and frames are immutable records; the continuation is a mutable
 * {@link java.util.ArrayList} stack used as a per-evaluation scratch buffer for performance. All
 * evaluation is driven by an exhaustive pattern-matching switch on the current state, in a single
 * stepper ({@link #step}) entered exactly once per evaluation ({@link #run}) — so there is exactly
 * one place that interprets terms, and the driver never recurses on the native stack.
 *
 * @see <a href="https://plutus.readthedocs.io/en/latest/">Plutus Core specification</a>
 */
public final class CekMachine {

  private static final System.Logger LOG = System.getLogger(CekMachine.class.getName());

  /**
   * The single shared force frame. Force frames carry no data, so every {@code Force} step reuses
   * this instance instead of allocating.
   */
  private CekMachine() {}

  // ── CEK Values ──────────────────────────────────────────────────────────

  /** A CEK value: the result of partial or full evaluation. */
  public sealed interface CekValue
      permits CekValue.Con, CekValue.Delayed, CekValue.BuiltinApp, CekValue.ConstrApp {

    /** A constant value (literal). */
    record Con(UplcAst.Const value) implements CekValue {
      static final Con UNIT = new Con(new UplcAst.Const.UnitValue());
      static final Con TRUE = new Con(new UplcAst.Const.BoolValue(true));
      static final Con FALSE = new Con(new UplcAst.Const.BoolValue(false));

      static Con of(UplcAst.Const value) {
        if (value instanceof UplcAst.Const.BoolValue(boolean b)) {
          return b ? TRUE : FALSE;
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          return UNIT;
        }
        return new Con(value);
      }
    }

    /**
     * A suspended computation — used for both lambda closures and delay thunks. The {@code env} is
     * the lexical environment at the point of suspension. {@code fromDelay} is true when the value
     * was created by a {@code (delay ...)} term (should be wrapped in {@code (delay ...)} in the
     * output), false when created by a {@code (lam ...)} term (output as just the lambda).
     */
    record Delayed(UplcAst.Term body, CekEnvironment env, boolean fromDelay) implements CekValue {
      public Delayed(UplcAst.Term body, CekEnvironment env) {
        this(body, env, false);
      }
    }

    /**
     * A partially-applied builtin function. Arguments are collected until the arity is reached, at
     * which point the builtin is evaluated.
     */
    record BuiltinApp(UplcAst.BuiltinFunction builtin, List<CekValue> args, int forces)
        implements CekValue {
      public BuiltinApp {
        args = BuiltinArgs.of(args);
      }

      public BuiltinApp(UplcAst.BuiltinFunction builtin, List<CekValue> args) {
        this(builtin, args, 0);
      }

      public BuiltinApp withArg(CekValue arg) {
        return new BuiltinApp(builtin, ((BuiltinArgs) args).append(arg), forces);
      }
    }

    /** A constructor value: a tag and its evaluated field values. */
    record ConstrApp(java.math.BigInteger tag, List<CekValue> args) implements CekValue {}
  }

  /**
   * Monomorphic immutable argument list for {@link CekValue.BuiltinApp} and saturated builtin
   * invocation. Keeping a single concrete {@link List} implementation across 0..6 arguments
   * prevents megamorphic {@code List.size()}/{@code List.get(int)} dispatch in the CEK loop and
   * {@link ConstArgsView}.
   */
  static final class BuiltinArgs extends AbstractList<CekValue> implements RandomAccess {
    static final BuiltinArgs EMPTY = new BuiltinArgs(0, null, null, null, null);

    private final int size;
    private final CekValue a0;
    private final CekValue a1;
    private final CekValue a2;
    private final CekValue[] more;

    private BuiltinArgs(int size, CekValue a0, CekValue a1, CekValue a2, CekValue[] more) {
      this.size = size;
      this.a0 = a0;
      this.a1 = a1;
      this.a2 = a2;
      this.more = more;
    }

    static BuiltinArgs of(List<CekValue> list) {
      if (list instanceof BuiltinArgs ba) {
        return ba;
      }
      int n = list.size();
      return switch (n) {
        case 0 -> EMPTY;
        case 1 -> new BuiltinArgs(1, list.get(0), null, null, null);
        case 2 -> new BuiltinArgs(2, list.get(0), list.get(1), null, null);
        case 3 -> new BuiltinArgs(3, list.get(0), list.get(1), list.get(2), null);
        default -> {
          CekValue[] arr = list.toArray(new CekValue[n]);
          yield new BuiltinArgs(n, arr[0], arr[1], arr[2], arr);
        }
      };
    }

    BuiltinArgs append(CekValue arg) {
      return switch (size) {
        case 0 -> new BuiltinArgs(1, arg, null, null, null);
        case 1 -> new BuiltinArgs(2, a0, arg, null, null);
        case 2 -> new BuiltinArgs(3, a0, a1, arg, null);
        case 3 -> new BuiltinArgs(4, a0, a1, a2, new CekValue[] {a0, a1, a2, arg});
        default -> {
          CekValue[] next = java.util.Arrays.copyOf(more, size + 1);
          next[size] = arg;
          yield new BuiltinArgs(size + 1, a0, a1, a2, next);
        }
      };
    }

    @Override
    public CekValue get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException(index);
      }
      return switch (index) {
        case 0 -> a0;
        case 1 -> a1;
        case 2 -> a2;
        default -> more[index];
      };
    }

    @Override
    public int size() {
      return size;
    }
  }

  // ── CEK Environment ─────────────────────────────────────────────────────

  /**
   * An immutable linked-list environment for de Bruijn index lookup with an 8-step skip pointer.
   * Plutus/Cardano use <b>1-based</b> de Bruijn indices (the same convention as the flat wire
   * format and the PluC reference): index 1 is the head (innermost binder), index n is n-1 cons
   * cells deep, and index 0 is a free variable (invalid). An empty environment is represented by
   * {@code null}.
   */
  public static final class CekEnvironment {
    private final CekValue head;
    private final CekEnvironment tail;
    private final CekEnvironment skip8;
    private final int depth;

    public CekEnvironment(CekValue head, CekEnvironment tail) {
      this.head = head;
      this.tail = tail;
      if (tail == null) {
        this.depth = 1;
        this.skip8 = null;
      } else {
        int d = tail.depth + 1;
        this.depth = d;
        this.skip8 = d > 8 ? tail.tail.tail.tail.tail.tail.tail.tail : null;
      }
    }

    public CekValue head() {
      return head;
    }

    public CekEnvironment tail() {
      return tail;
    }

    /** Extend the environment with a new value bound at de Bruijn index 1. */
    public CekEnvironment extend(CekValue value) {
      return new CekEnvironment(value, this);
    }

    /**
     * Look up a value by its 1-based de Bruijn index. Index 1 is the innermost (head of the
     * environment); index 0 denotes a free variable. Returns {@code null} if the index is out of
     * bounds.
     */
    public CekValue lookup(int deBruijnIndex) {
      if (deBruijnIndex <= 0) {
        return null;
      }
      int rem = deBruijnIndex - 1;
      if (rem >= this.depth) {
        return null;
      }
      CekEnvironment cur = this;
      while (rem >= 8) {
        cur = cur.skip8;
        rem -= 8;
      }
      while (rem > 0) {
        cur = cur.tail;
        rem--;
      }
      return cur.head;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof CekEnvironment that)) return false;
      return depth == that.depth
          && java.util.Objects.equals(head, that.head)
          && java.util.Objects.equals(tail, that.tail);
    }

    @Override
    public int hashCode() {
      return java.util.Objects.hash(head, tail);
    }

    @Override
    public String toString() {
      return "CekEnvironment[head=" + head + ", tail=" + tail + "]";
    }

    /** The empty environment. */
    public static final CekEnvironment EMPTY = null;
  }

  // ── CEK Frames ──────────────────────────────────────────────────────────

  /** A stack frame representing a continuation. */
  public sealed interface CekFrame
      permits CekFrame.ApplyFun,
          CekFrame.ApplyArg,
          CekFrame.Force,
          CekFrame.ConstrArg,
          CekFrame.Case,
          CekFrame.AppValue {

    /**
     * Evaluating the function part of an application. Once the function value returns, we evaluate
     * the {@code arg} in the saved environment.
     */
    record ApplyFun(CekEnvironment env, UplcAst.Term arg) implements CekFrame {}

    /**
     * Evaluating the argument part of an application. Once the argument value returns, we apply the
     * {@code fun} to it.
     */
    record ApplyArg(CekEnvironment env, CekValue fun) implements CekFrame {}

    /**
     * Forcing a delayed computation. When the value returns, force it. Carries no data, so every
     * {@code Force} step reuses {@link #INSTANCE} instead of allocating.
     */
    record Force() implements CekFrame {
      static final Force INSTANCE = new Force();
    }

    /**
     * Collecting constructor arguments left-to-right. {@code collected} are already-evaluated field
     * values, {@code remaining} are the unevaluated field terms, head first.
     *
     * <p>PLT-5: both lists are single-owner and mutated in place along the frame chain (each frame
     * is popped before its successor is pushed, so no frame is ever revisited). {@code collected}
     * must be a privately-owned growable list (production passes a fresh {@code ArrayList}); {@code
     * remaining} is always a {@code RemainingTerms} cursor with O(1) head removal.
     */
    record ConstrArg(
        CekEnvironment env,
        java.math.BigInteger tag,
        List<CekValue> collected,
        RemainingTerms remaining)
        implements CekFrame {}

    /**
     * Evaluating the scrutinee of a case expression. Once the scrutinee evaluates to a constructor,
     * we dispatch to the matching branch.
     */
    record Case(CekEnvironment env, List<UplcAst.Term.Branch> branches) implements CekFrame {}

    /**
     * Apply a pre-evaluated argument to a function. Used by case dispatch to apply constructor
     * fields to the selected branch without re-evaluating them.
     */
    record AppValue(CekValue arg) implements CekFrame {}
  }

  /**
   * The unevaluated tail of a {@code Constr}'s field list as an indexed head-cursor: O(1) head
   * removal with no per-node allocation, unlike a {@code LinkedList}. Single-owner along the {@link
   * CekFrame.ConstrArg} frame chain (each frame is popped before its successor is pushed, so no
   * frame is ever revisited).
   */
  static final class RemainingTerms {
    private final List<UplcAst.Term> items;
    private final int size;
    private int head;

    RemainingTerms(List<UplcAst.Term> fields, int start) {
      this.items = (fields instanceof java.util.RandomAccess) ? fields : new ArrayList<>(fields);
      this.size = this.items.size();
      this.head = start;
    }

    boolean isEmpty() {
      return head >= size;
    }

    UplcAst.Term poll() {
      return items.get(head++);
    }
  }

  // ── CEK State ───────────────────────────────────────────────────────────

  /** The state of the CEK machine. */
  public sealed interface CekState
      permits CekState.Computing, CekState.Returning, CekState.Error, CekState.Halted {

    /** The machine is evaluating a term in an environment. */
    record Computing(UplcAst.Term term, CekEnvironment env) implements CekState {}

    /** The machine has a computed value and is about to pop the stack. */
    record Returning(CekValue value) implements CekState {}

    /** Evaluation halted with an error. */
    record Error(String message) implements CekState {}

    /** Evaluation completed successfully with a result. */
    record Halted(CekValue result) implements CekState {}
  }

  // ── Result with budget ──────────────────────────────────────────────────

  /**
   * The result of evaluating a term with cost tracking. Bundles the computed CEK value together
   * with the accumulated execution budget.
   */
  public record EvalResult(CekValue value, ExBudget budget) {}

  /**
   * What an evaluation runs under besides its cost model: the plutus release whose rules apply, the
   * protocol version that release reads its tables at, and the Plutus Core version the program
   * declares. They are upstream's inputs to the machine parameters: plutus 1.71.0.0 ({@code
   * 261766ad}) builds those as {@code toMachineParameters pv plcVersion}, whose builtin caser is
   * {@code defaultCaserBuiltinFor pv plcVersion} ({@code PlutusLedgerApi/Common/Eval.hs:133-148});
   * plutus 1.68.0.0 ({@code 0768946c}) as {@code toMachineParameters pv} ({@code Eval.hs:127-134}).
   *
   * <p>They reach the machine's one protocol-dependent decision, {@code case} on a builtin constant
   * ({@link #handleReturn}). Whether it is available at all is still keyed on the cost model's
   * semantics variant, which agrees with the protocol version for every deployed cost model ({@link
   * #caseOnConstantsAvailable}). What they add is the {@code Data} arm that 1.71 installs at
   * protocol version 12 for a Plutus Core 1.2.0 program ({@link #caseOnDataAvailable}); under every
   * other combination they change no result.
   *
   * @param rules the plutus release whose rules apply
   * @param protocolMajor the protocol version {@code rules} reads its tables at, as {@link
   *     PlutusRules#protocolVersion} maps the ledger's; one the release has no row for is refused
   * @param programVersion the Plutus Core version the program declares
   */
  public record MachineParameters(
      PlutusRules rules, int protocolMajor, UplcAst.Version programVersion) {

    public MachineParameters {
      java.util.Objects.requireNonNull(rules, "rules");
      java.util.Objects.requireNonNull(programVersion, "programVersion");
      if (rules.protocolVersion(protocolMajor) != protocolMajor) {
        throw new IllegalArgumentException(
            rules
                + " has no rules at protocol version "
                + protocolMajor
                + "; it reads its tables at "
                + rules.protocolVersion(protocolMajor));
      }
    }
  }

  // ── Evaluation ──────────────────────────────────────────────────────────

  /**
   * Evaluate a UPLC term to a CEK value.
   *
   * <p>It runs the CEK machine loop until the evaluation halts (either successfully with a value,
   * or with an error).
   *
   * <p><b>No budget — trusted input only.</b> With no cost model there is no execution bound, so a
   * non-terminating term (UPLC is Turing-complete) loops forever. Never call this on an
   * attacker-controlled script; phase-2 validation MUST use {@link #evaluateWithinBudget} (which
   * bounds execution by the declared ExUnits and runs on a depth-safe stack). (U-8.)
   *
   * @param term the UPLC term to evaluate
   * @return the CEK value result
   * @throws CekException if the term cannot be evaluated (error, type mismatch, etc.)
   */
  public static CekValue evaluate(UplcAst.Term term) {
    return evaluate(term, CekEnvironment.EMPTY, null);
  }

  /**
   * Evaluate a UPLC term with an initial environment. The term is expected to be in de Bruijn form.
   */
  public static CekValue evaluate(UplcAst.Term term, CekEnvironment initialEnv) {
    return evaluate(term, initialEnv, null);
  }

  /**
   * Evaluate a UPLC term with cost tracking, returning both the result value and the accumulated
   * execution budget.
   *
   * <p><b>Counting mode — trusted input only.</b> This <em>measures</em> the spend with no ceiling,
   * so it does NOT bound execution: a non-terminating term loops forever. It is for conformance /
   * differential / diagnostics on trusted terms. Untrusted/phase-2 scripts MUST go through {@link
   * #evaluateWithinBudget} (a hard ExUnits ceiling + a depth-safe stack). (U-8.)
   *
   * @param term the UPLC term to evaluate
   * @return an {@link EvalResult} containing the value and budget
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithBudget(UplcAst.Term term) {
    return evaluateWithBudget(term, new CostModel());
  }

  /**
   * As {@link #evaluateWithBudget(UplcAst.Term)}, but with a caller-supplied {@link CostModel} so
   * the caller can inspect it afterwards — e.g. its per-category tally under {@code
   * -Dcardano.bean.cek.tally=true}, for diffing a budget drift against the canonical evaluator. The
   * model must be fresh (zero budget, counting mode).
   */
  public static EvalResult evaluateWithBudget(UplcAst.Term term, CostModel cost) {
    // PLT-6: counting mode still measures with no ceiling (that is its purpose), but it no
    // longer runs on the caller's stack: recursive Data builtins recurse over attacker-shaped
    // Data up to MAX_DATA_DEPTH, which overflows a default platform stack. The worker thread
    // below is the same depth-safe stack the budgeted path uses; the measured budget is
    // unchanged.
    return DeepStack.run(
        "uplc-eval",
        () -> {
          cost.chargeStartup(); // one-time CEK machine startup cost
          CekValue val = evaluate(term, CekEnvironment.EMPTY, cost);
          return new EvalResult(val, cost.total());
        });
  }

  /**
   * Evaluate a UPLC term in <em>restricting</em> mode: within a fixed execution budget (the
   * redeemer's declared {@code exUnits}). If the spend exceeds the limit on either dimension,
   * evaluation aborts with {@link CostModel.BudgetExhausted} — exactly as the node fails a phase-2
   * script that overruns its declared budget. On success the returned budget is the actual (≤
   * limit) spend.
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param limit the execution-budget ceiling (declared {@code exUnits})
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds {@code limit}
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(UplcAst.Term term, ExBudget limit) {
    // Default cost model: variant-E in restricting mode bounded by `limit`.
    return evaluateWithinBudget(term, new CostModel(limit));
  }

  /**
   * As {@link #evaluateWithinBudget(UplcAst.Term, ExBudget)}, but against a caller-supplied {@link
   * CostModel} — the A4 consensus-correct path, so phase-2 can charge against the chain's
   * <em>deployed</em>, per-protocol-version cost model rather than the static variant-E default.
   *
   * <p>{@code cost} MUST be a fresh restricting-mode model (zero budget, with the redeemer's
   * declared {@code exUnits} as its ceiling). The machine still runs on the depth-safe worker stack
   * and the ceiling still aborts with {@link CostModel.BudgetExhausted} on overrun — the only
   * difference from the two-arg form is <em>which</em> cost numbers are charged.
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param cost a fresh restricting-mode cost model carrying the declared {@code exUnits} ceiling
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds the model's ceiling
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(UplcAst.Term term, CostModel cost) {
    return runWithinBudget(term, cost, null);
  }

  /**
   * As {@link #evaluateWithinBudget(UplcAst.Term, CostModel)}, under explicit machine {@code
   * parameters}: the plutus release, the protocol version it reads its tables at and the program's
   * Plutus Core version — the phase-2 path, which knows all three. The results are those of the
   * two-argument form, except that {@code case} on a {@code Data} constant succeeds where plutus
   * 1.71 allows it (see {@link MachineParameters}).
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param cost a fresh restricting-mode cost model carrying the declared {@code exUnits} ceiling
   * @param parameters the release, protocol version and Plutus Core version of the evaluation
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds the model's ceiling
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(
      UplcAst.Term term, CostModel cost, MachineParameters parameters) {
    return runWithinBudget(term, cost, java.util.Objects.requireNonNull(parameters, "parameters"));
  }

  /** The restricting-mode evaluation; {@code parameters} is {@code null} when none was given. */
  private static EvalResult runWithinBudget(
      UplcAst.Term term, CostModel cost, MachineParameters parameters) {
    // Run on a large fixed stack (DeepStack): the CEK loop is iterative, but several Data builtins
    // (serialiseData/equalsData via canonicalizeData/dataStructEquals) recurse over the Data tree,
    // whose depth is attacker-influenced (a ~16 KiB redeemer can encode a ~8 000-deep Data, which
    // cardano-node — with its large Haskell stack — serialises fine). On a default platform stack
    // that would StackOverflow (~7k frames), crashing phase-2 and diverging from the node. The big
    // stack lets bean handle realistic-deep Data like the node (no wedge), with MAX_DATA_DEPTH as
    // the explicit fail-closed backstop. (lode/research/fuzzing/uplc-attack-surface.md U-2.)
    return DeepStack.run(
        "uplc-eval",
        () -> {
          cost.chargeStartup(); // one-time CEK startup cost (may already exceed a tiny limit)
          CekValue val = evaluate(term, CekEnvironment.EMPTY, cost, parameters);
          return new EvalResult(val, cost.total());
        });
  }

  /**
   * Evaluate a UPLC term with an initial environment and optional cost tracking.
   *
   * @param term the UPLC term to evaluate
   * @param initialEnv the initial CEK environment (may be {@link CekEnvironment#EMPTY})
   * @param costModel optional cost model for tracking execution units; pass {@code null} to skip
   *     cost tracking
   * @return the CEK value result
   * @throws CekException on error
   */
  static CekValue evaluate(UplcAst.Term term, CekEnvironment initialEnv, CostModel costModel) {
    return evaluate(term, initialEnv, costModel, null);
  }

  /** As above, under the machine {@code parameters} ({@code null} when none were given). */
  private static CekValue evaluate(
      UplcAst.Term term,
      CekEnvironment initialEnv,
      CostModel costModel,
      MachineParameters parameters) {
    return runFast(term, initialEnv, costModel, parameters);
  }

  private static final byte FK_APPLY_FUN = 1;
  private static final byte FK_APPLY_ARG = 2;
  private static final byte FK_FORCE = 3;
  private static final byte FK_CONSTR_ARG = 4;
  private static final byte FK_CASE = 5;
  private static final byte FK_APP_VALUE = 6;

  /**
   * Unboxed, zero-state/frame-allocation CEK machine driver loop. Keeps the current machine state
   * in local registers ({@code computing}, {@code curTerm}, {@code curEnv}, {@code curVal}) and the
   * continuation stack in flat parallel arrays ({@code fk}, {@code fa}, {@code fb}), eliminating
   * per-step {@link CekState} and {@link CekFrame} record allocations while preserving 100%
   * step-for-step behavioral and budget parity with {@link #step}.
   */
  private static CekValue runFast(
      UplcAst.Term initialTerm,
      CekEnvironment initialEnv,
      CostModel costModel,
      MachineParameters parameters) {
    boolean computing = true;
    UplcAst.Term curTerm = initialTerm;
    CekEnvironment curEnv = initialEnv;
    CekValue curVal = null;

    byte[] fk = new byte[64];
    Object[] fa = new Object[64];
    Object[] fb = new Object[64];
    int sp = 0;

    while (true) {
      if (computing) {
        switch (curTerm) {
          case UplcAst.Term.Variable(var name) -> {
            chargeStep(costModel, CostModel.STEP_VAR, curTerm);
            CekValue val = curEnv != null ? curEnv.lookup(name.deBruijnIndex()) : null;
            if (val == null) {
              throw new CekException("Unbound variable at de Bruijn index " + name.deBruijnIndex());
            }
            curVal = val;
            computing = false;
          }

          case UplcAst.Term.Lambda(var name, var body) -> {
            chargeStep(costModel, CostModel.STEP_LAMBDA, curTerm);
            curVal = new CekValue.Delayed(curTerm, curEnv);
            computing = false;
          }

          case UplcAst.Term.Apply(var fn, var arg) -> {
            chargeStep(costModel, CostModel.STEP_APPLY, curTerm);
            if (sp == fk.length) {
              int nextCap = fk.length << 1;
              fk = java.util.Arrays.copyOf(fk, nextCap);
              fa = java.util.Arrays.copyOf(fa, nextCap);
              fb = java.util.Arrays.copyOf(fb, nextCap);
            }
            fk[sp] = FK_APPLY_FUN;
            fa[sp] = curEnv;
            fb[sp] = arg;
            sp++;
            curTerm = fn;
          }

          case UplcAst.Term.Constant(var constVal) -> {
            chargeStep(costModel, CostModel.STEP_CONSTANT, curTerm);
            curVal = CekValue.Con.of(constVal);
            computing = false;
          }

          case UplcAst.Term.Builtin(int index) -> {
            chargeStep(costModel, CostModel.STEP_BUILTIN, curTerm);
            var builtin = UplcAst.BuiltinFunction.byIndex(index);
            curVal = INITIAL_BUILTINS[builtin.ordinal()];
            computing = false;
          }

          case UplcAst.Term.Delay(var body) -> {
            chargeStep(costModel, CostModel.STEP_DELAY, curTerm);
            curVal = new CekValue.Delayed(body, curEnv, true);
            computing = false;
          }

          case UplcAst.Term.Force(var body) -> {
            chargeStep(costModel, CostModel.STEP_FORCE, curTerm);
            if (sp == fk.length) {
              int nextCap = fk.length << 1;
              fk = java.util.Arrays.copyOf(fk, nextCap);
              fa = java.util.Arrays.copyOf(fa, nextCap);
              fb = java.util.Arrays.copyOf(fb, nextCap);
            }
            fk[sp] = FK_FORCE;
            sp++;
            curTerm = body;
          }

          case UplcAst.Term.Error() -> {
            chargeStep(costModel, CostModel.STEP_ERROR, curTerm);
            throw new CekException("Encountered error term");
          }

          case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) -> {
            chargeStep(costModel, CostModel.STEP_CONSTR, curTerm);
            if (fields.isEmpty()) {
              curVal = new CekValue.ConstrApp(tag, List.of());
              computing = false;
            } else {
              var first = fields.getFirst();
              var remaining = new RemainingTerms(fields, 1);
              if (sp == fk.length) {
                int nextCap = fk.length << 1;
                fk = java.util.Arrays.copyOf(fk, nextCap);
                fa = java.util.Arrays.copyOf(fa, nextCap);
                fb = java.util.Arrays.copyOf(fb, nextCap);
              }
              fk[sp] = FK_CONSTR_ARG;
              fa[sp] =
                  new CekFrame.ConstrArg(curEnv, tag, new ArrayList<>(fields.size()), remaining);
              sp++;
              curTerm = first;
            }
          }

          case UplcAst.Term.Case(var scrutinee, var branches) -> {
            chargeStep(costModel, CostModel.STEP_CASE, curTerm);
            if (sp == fk.length) {
              int nextCap = fk.length << 1;
              fk = java.util.Arrays.copyOf(fk, nextCap);
              fa = java.util.Arrays.copyOf(fa, nextCap);
              fb = java.util.Arrays.copyOf(fb, nextCap);
            }
            fk[sp] = FK_CASE;
            fa[sp] = curEnv;
            fb[sp] = branches;
            sp++;
            curTerm = scrutinee;
          }
        }
      } else {
        if (sp == 0) {
          if (curVal instanceof CekValue.BuiltinApp(var b, var args, var f)) {
            int req = requiredForceCount(b);
            if (f > req || (!args.isEmpty() && f < req)) {
              throw new CekException(
                  "Builtin "
                      + b.name()
                      + " requires "
                      + req
                      + " force(s) but got "
                      + f
                      + " with "
                      + args.size()
                      + " arg(s)");
            }
          }
          return curVal;
        }
        int top = sp - 1;
        byte kind = fk[top];
        switch (kind) {
          case FK_APPLY_FUN -> {
            CekEnvironment env = (CekEnvironment) fa[top];
            UplcAst.Term arg = (UplcAst.Term) fb[top];
            fk[top] = FK_APPLY_ARG;
            fa[top] = curVal;
            fb[top] = null;
            curTerm = arg;
            curEnv = env;
            computing = true;
          }

          case FK_APPLY_ARG, FK_APP_VALUE -> {
            CekValue fun;
            CekValue arg;
            if (kind == FK_APPLY_ARG) {
              fun = (CekValue) fa[top];
              arg = curVal;
            } else {
              fun = curVal;
              arg = (CekValue) fa[top];
            }
            fa[top] = null;
            sp = top;
            switch (fun) {
              case CekValue.Delayed(
                      UplcAst.Term body,
                      CekEnvironment closureEnv,
                      boolean fromDelay) -> {
                if (fromDelay) {
                  throw new CekException(
                      "Cannot apply a delayed computation to an argument (not a function)");
                }
                if (body instanceof UplcAst.Term.Lambda(var ignored, var lambdaBody)) {
                  curEnv =
                      closureEnv != null
                          ? closureEnv.extend(arg)
                          : new CekEnvironment(arg, CekEnvironment.EMPTY);
                  curTerm = lambdaBody;
                  computing = true;
                } else {
                  throw new CekException(
                      "Cannot apply value of type: " + body.getClass().getSimpleName());
                }
              }

              case CekValue.BuiltinApp app -> {
                var builtin = app.builtin();
                var args = (BuiltinArgs) app.args();
                var f = app.forces();
                int reqForces = requiredForceCount(builtin);
                if (f != reqForces) {
                  throw new CekException(
                      "Builtin "
                          + builtin.name()
                          + " requires "
                          + reqForces
                          + " force(s) before its arguments but got "
                          + f);
                }
                if (args.size() + 1 != builtin.arity()) {
                  curVal = new CekValue.BuiltinApp(builtin, args.append(arg), f);
                } else {
                  BuiltinArgs saturatedArgs = args.append(arg);
                  try {
                    CekValue r = evalBuiltin(builtin, saturatedArgs, costModel);
                    if (TRACE) {
                      traceBuiltin(builtin, saturatedArgs, r);
                    }
                    curVal = r;
                  } catch (CostModel.BudgetExhausted e) {
                    throw e;
                  } catch (UnsupportedOperationException e) {
                    throw new CekException("Builtin not implemented: " + builtin.name());
                  } catch (RuntimeException e) {
                    throw new CekException(
                        "Builtin " + builtin.name() + " failed: " + e.getMessage());
                  }
                }
              }

              default ->
                  throw new CekException(
                      "Cannot apply value of type: " + fun.getClass().getSimpleName());
            }
          }

          case FK_FORCE -> {
            sp = top;
            switch (curVal) {
              case CekValue.Delayed(
                      UplcAst.Term body,
                      CekEnvironment closureEnv,
                      boolean fromDelay) -> {
                if (!fromDelay) {
                  throw new CekException(
                      "Cannot force a lambda — only delayed computations can be forced");
                }
                curTerm = body;
                curEnv = closureEnv;
                computing = true;
              }
              case CekValue.BuiltinApp(var b, var a, var f) -> {
                int req = requiredForceCount(b);
                if (f >= req || !a.isEmpty()) {
                  throw new CekException(
                      "Builtin "
                          + b.name()
                          + " expects no further force ("
                          + req
                          + " required, "
                          + f
                          + " applied, "
                          + a.size()
                          + " arg(s) collected)");
                }
                curVal =
                    f == 0
                        ? FORCED_1_BUILTINS[b.ordinal()]
                        : (f == 1
                            ? FORCED_2_BUILTINS[b.ordinal()]
                            : new CekValue.BuiltinApp(b, a, f + 1));
              }
              default ->
                  throw new CekException(
                      "Cannot force value of type: " + curVal.getClass().getSimpleName());
            }
          }

          case FK_CONSTR_ARG -> {
            CekFrame.ConstrArg ca = (CekFrame.ConstrArg) fa[top];
            List<CekValue> collected = ca.collected();
            collected.add(curVal);
            RemainingTerms remaining = ca.remaining();
            if (remaining.isEmpty()) {
              fa[top] = null;
              sp = top;
              curVal = new CekValue.ConstrApp(ca.tag(), collected);
            } else {
              curTerm = remaining.poll();
              curEnv = ca.env();
              computing = true;
            }
          }

          case FK_CASE -> {
            CekEnvironment env = (CekEnvironment) fa[top];
            @SuppressWarnings("unchecked")
            List<UplcAst.Term.Branch> branches = (List<UplcAst.Term.Branch>) fb[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            switch (curVal) {
              case CekValue.ConstrApp(java.math.BigInteger tag, List<CekValue> args) -> {
                UplcAst.Term.Branch branch = null;
                if (tag.bitLength() <= 63) {
                  long target = tag.longValue();
                  if (branches instanceof UplcFlatDecoder.PositionalBranches) {
                    if (target >= 0 && target < branches.size()) {
                      branch = branches.get((int) target);
                    }
                  } else {
                    for (int i = 0, n = branches.size(); i < n; i++) {
                      UplcAst.Term.Branch b = branches.get(i);
                      if (b.constrTag() == target) {
                        branch = b;
                        break;
                      }
                    }
                  }
                }
                if (branch == null) {
                  throw new CekException("Case: no branch for constr tag " + tag);
                }
                int nArgs = args.size();
                if (sp + nArgs > fk.length) {
                  int nextCap = fk.length;
                  while (nextCap < sp + nArgs) {
                    nextCap <<= 1;
                  }
                  fk = java.util.Arrays.copyOf(fk, nextCap);
                  fa = java.util.Arrays.copyOf(fa, nextCap);
                  fb = java.util.Arrays.copyOf(fb, nextCap);
                }
                for (int i = nArgs - 1; i >= 0; i--) {
                  fk[sp] = FK_APP_VALUE;
                  fa[sp] = args.get(i);
                  sp++;
                }
                curTerm = branch.body();
                curEnv = env;
                computing = true;
              }
              case CekValue.Con(var c) -> {
                if (!caseOnConstantsAvailable(costModel)) {
                  throw new CekException(
                      "'case' on values of built-in types is not supported in protocol version "
                          + "< 11 (vanRossem)");
                }
                ConstCase cc = reflectConstForCase(c, caseOnDataAvailable(parameters));
                if (cc == null) {
                  throw new CekException(
                      "Case scrutinee must be a constructor, got: "
                          + curVal.getClass().getSimpleName());
                }
                if (cc.maxCtors() >= 0 && branches.size() > cc.maxCtors()) {
                  throw new CekException(
                      "Case: "
                          + branches.size()
                          + " branches for a "
                          + cc.maxCtors()
                          + "-constructor type");
                }
                if (cc.tag().signum() < 0
                    || cc.tag().compareTo(java.math.BigInteger.valueOf(branches.size())) >= 0) {
                  throw new CekException(
                      "Case: constructor tag "
                          + cc.tag()
                          + " out of range for "
                          + branches.size()
                          + " branches");
                }
                UplcAst.Term.Branch branch = branches.get(cc.tag().intValueExact());
                List<CekValue> fields = cc.fields();
                int nFields = fields.size();
                if (sp + nFields > fk.length) {
                  int nextCap = fk.length;
                  while (nextCap < sp + nFields) {
                    nextCap <<= 1;
                  }
                  fk = java.util.Arrays.copyOf(fk, nextCap);
                  fa = java.util.Arrays.copyOf(fa, nextCap);
                  fb = java.util.Arrays.copyOf(fb, nextCap);
                }
                for (int i = nFields - 1; i >= 0; i--) {
                  fk[sp] = FK_APP_VALUE;
                  fa[sp] = fields.get(i);
                  sp++;
                }
                curTerm = branch.body();
                curEnv = env;
                computing = true;
              }
              default ->
                  throw new CekException(
                      "Case scrutinee must be a constructor, got: "
                          + curVal.getClass().getSimpleName());
            }
          }
          default -> throw new IllegalStateException("Unexpected frame kind: " + kind);
        }
      }
    }
  }

  /**
   * Drive the CEK machine from {@code state} (with {@code stack} as the initial continuation) until
   * it halts, returning the final value. This is the single driver loop, entered once per
   * evaluation by {@link #evaluate} with an empty stack — there is exactly one stepper, no
   * duplicated drift-prone evaluator, and (since AR2-06 removed the {@code forceToConst} re-entry)
   * no native recursion: every continuation lives on the heap-allocated {@code stack}.
   */
  private static CekValue run(
      CekState state, List<CekFrame> stack, CostModel costModel, MachineParameters parameters) {
    while (true) {
      state = step(state, stack, costModel, parameters);
      if (state instanceof CekState.Halted(var result)) {
        // Fail-closed backstop. Since P-FORCE this is unreachable: handleReturn's Force case
        // refuses a force unless the builtin still expects one, and applyFunToArg refuses an
        // argument unless every force has been supplied, so no ill-formed BuiltinApp can be
        // constructed in the first place. It used to be the ONLY arity check, which is exactly why
        // a mis-forced builtin that never became the top-level result went unnoticed. Kept as an
        // assertion of that invariant, not as the enforcement point.
        if (result instanceof CekValue.BuiltinApp(var b, var args, var f)) {
          int req = requiredForceCount(b);
          if (f > req || (!args.isEmpty() && f < req)) {
            throw new CekException(
                "Builtin "
                    + b.name()
                    + " requires "
                    + req
                    + " force(s) but got "
                    + f
                    + " with "
                    + args.size()
                    + " arg(s)");
          }
        }
        return result;
      }
      if (state instanceof CekState.Error(var message)) {
        throw new CekException(message);
      }
    }
  }

  /**
   * Charge one machine step of the statically known {@code kind} (see {@link #stepKind}): a single
   * table lookup with no per-step term dispatch. Each interpreter arm passes its own kind, so the
   * charge is resolved at the arm, not by re-examining the term.
   */
  private static void chargeStep(CostModel costModel, int kind, UplcAst.Term term) {
    if (costModel != null) {
      costModel.addTermCost(kind, term);
    }
  }

  /**
   * Perform a single CEK transition: interpret the current {@code state} against the continuation
   * {@code stack}. The only place UPLC terms are interpreted.
   */
  /**
   * Package-visible for the differential oracle test ({@code ReferenceCekMachineTest}), which
   * drives this stepper directly and cross-checks it against {@link #evaluate} / {@link
   * #evaluateWithBudget} / {@link #evaluateWithinBudget}.
   */
  static CekState step(
      CekState state, List<CekFrame> stack, CostModel costModel, MachineParameters parameters) {
    return switch (state) {
      case CekState.Computing(UplcAst.Term t, CekEnvironment env) -> {
        yield switch (t) {
          case UplcAst.Term.Variable(var name) -> {
            chargeStep(costModel, CostModel.STEP_VAR, t);
            CekValue val = env != null ? env.lookup(name.deBruijnIndex()) : null;
            if (val == null) {
              yield new CekState.Error(
                  "Unbound variable at de Bruijn index " + name.deBruijnIndex());
            }
            yield new CekState.Returning(val);
          }

          case UplcAst.Term.Lambda(var name, var body) -> {
            chargeStep(costModel, CostModel.STEP_LAMBDA, t);
            yield new CekState.Returning(new CekValue.Delayed(t, env));
          }

          case UplcAst.Term.Apply(var fn, var arg) -> {
            chargeStep(costModel, CostModel.STEP_APPLY, t);
            stack.add(new CekFrame.ApplyFun(env, arg));
            yield new CekState.Computing(fn, env);
          }

          case UplcAst.Term.Constant(var constVal) -> {
            chargeStep(costModel, CostModel.STEP_CONSTANT, t);
            yield new CekState.Returning(new CekValue.Con(constVal));
          }

          case UplcAst.Term.Builtin(int index) -> {
            chargeStep(costModel, CostModel.STEP_BUILTIN, t);
            var builtin = UplcAst.BuiltinFunction.byIndex(index);
            yield new CekState.Returning(INITIAL_BUILTINS[builtin.ordinal()]);
          }

          case UplcAst.Term.Delay(var body) -> {
            chargeStep(costModel, CostModel.STEP_DELAY, t);
            yield new CekState.Returning(new CekValue.Delayed(body, env, true));
          }

          case UplcAst.Term.Force(var body) -> {
            chargeStep(costModel, CostModel.STEP_FORCE, t);
            stack.add(CekFrame.Force.INSTANCE);
            yield new CekState.Computing(body, env);
          }

          case UplcAst.Term.Error() -> {
            chargeStep(costModel, CostModel.STEP_ERROR, t);
            yield new CekState.Error("Encountered error term");
          }

          case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) -> {
            chargeStep(costModel, CostModel.STEP_CONSTR, t);
            if (fields.isEmpty()) {
              yield new CekState.Returning(new CekValue.ConstrApp(tag, List.of()));
            }
            // PLT-5: one O(n) snapshot with O(1) head removal; every later step below is
            // O(1) amortized, so an n-field Constr costs O(n) list work, not O(n^2).
            var first = fields.getFirst();
            var remaining = new RemainingTerms(fields, 1);
            stack.add(new CekFrame.ConstrArg(env, tag, new ArrayList<>(fields.size()), remaining));
            yield new CekState.Computing(first, env);
          }
          case UplcAst.Term.Case(var scrutinee, var branches) -> {
            chargeStep(costModel, CostModel.STEP_CASE, t);
            stack.add(new CekFrame.Case(env, branches));
            yield new CekState.Computing(scrutinee, env);
          }
        };
      }

      case CekState.Returning(CekValue value) -> {
        if (stack.isEmpty()) {
          yield new CekState.Halted(value);
        }
        var frame = stack.removeLast();
        yield handleReturn(value, frame, stack, costModel, parameters);
      }

      case CekState.Halted _, CekState.Error _ -> state;
    };
  }

  /** Handle a value being returned against the top-of-stack frame, with no machine parameters. */
  static CekState handleReturn(
      CekValue value, CekFrame frame, List<CekFrame> stack, CostModel costModel) {
    return handleReturn(value, frame, stack, costModel, null);
  }

  /**
   * Handle a value being returned against the top-of-stack frame, under the machine {@code
   * parameters} ({@code null} when none were given). They reach the {@code case} on a builtin
   * constant below, the decision upstream's caser makes from them ({@link MachineParameters},
   * {@link #caseOnDataAvailable}).
   */
  static CekState handleReturn(
      CekValue value,
      CekFrame frame,
      List<CekFrame> stack,
      CostModel costModel,
      MachineParameters parameters) {
    return switch (frame) {
      case CekFrame.ApplyFun(CekEnvironment env, UplcAst.Term arg) -> {
        stack.add(new CekFrame.ApplyArg(env, value));
        yield new CekState.Computing(arg, env);
      }

      case CekFrame.ApplyArg(CekEnvironment env, CekValue fun) -> {
        yield applyFunToArg(fun, value, env, stack, costModel);
      }

      case CekFrame.Force() -> {
        yield switch (value) {
          case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv, boolean fromDelay) ->
              fromDelay
                  ? new CekState.Computing(body, closureEnv)
                  : new CekState.Error(
                      "Cannot force a lambda — only delayed computations can be forced");
          case CekValue.BuiltinApp(var b, var a, var f) -> {
            // P-FORCE. A builtin may be forced only while it still *expects* a type argument.
            // Upstream's `forceEvaluate` matches the runtime against `BuiltinExpectForce` and
            // otherwise throws BuiltinTermArgumentExpectedMachineError *there and then*
            // (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
            // untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs
            // `forceEvaluate`). Every DefaultFun's type scheme puts all its foralls before its term
            // arguments, so "still expects a force" is exactly `forces < requiredForceCount` with
            // no argument collected yet.
            //
            // bean used to just increment the counter here and let the halt-time check in run()
            // catch the mismatch. That check only ever sees the *top-level* value, so a mis-forced
            // builtin that is DISCARDED — bound to an unused lambda parameter, dropped in an
            // ifThenElse branch — was never checked at all and the script succeeded where every
            // other node fails it: is_valid=true against the network's false, from a ~20-byte
            // script anyone can post.
            int req = requiredForceCount(b);
            if (f >= req || !a.isEmpty()) {
              yield new CekState.Error(
                  "Builtin "
                      + b.name()
                      + " expects no further force ("
                      + req
                      + " required, "
                      + f
                      + " applied, "
                      + a.size()
                      + " arg(s) collected)");
            }
            yield new CekState.Returning(new CekValue.BuiltinApp(b, a, f + 1));
          }
          default ->
              new CekState.Error("Cannot force value of type: " + value.getClass().getSimpleName());
        };
      }

      case CekFrame.ConstrArg(
              CekEnvironment env,
              java.math.BigInteger tag,
              List<CekValue> collected,
              RemainingTerms remaining) -> {
        // PLT-5: append in place on the single-owner list (production always passes a private
        // ArrayList); copy only for a foreign immutable list, which stays correct but not linear.
        List<CekValue> newCollected =
            collected instanceof ArrayList<CekValue> owned ? owned : new ArrayList<>(collected);
        newCollected.add(value);
        if (remaining.isEmpty()) {
          yield new CekState.Returning(new CekValue.ConstrApp(tag, newCollected));
        }
        // O(1) head removal on the RemainingTerms cursor.
        var next = remaining.poll();
        stack.add(new CekFrame.ConstrArg(env, tag, newCollected, remaining));
        yield new CekState.Computing(next, env);
      }

      case CekFrame.Case(CekEnvironment env, List<UplcAst.Term.Branch> branches) -> {
        yield switch (value) {
          case CekValue.ConstrApp(java.math.BigInteger tag, List<CekValue> args) -> {
            // Find branch by constrTag (a BigInteger-exact match), not by list index. A branch tag
            // is a long, so a scrutinee tag that fits one compares as primitives with zero
            // allocation; a wider tag matches no branch (exactly what the BigInteger comparison
            // said) — first matching branch, or null.
            UplcAst.Term.Branch branch = null;
            if (tag.bitLength() <= 63) {
              long target = tag.longValue();
              if (branches instanceof UplcFlatDecoder.PositionalBranches) {
                if (target >= 0 && target < branches.size()) {
                  branch = branches.get((int) target);
                }
              } else {
                for (int i = 0, n = branches.size(); i < n; i++) {
                  UplcAst.Term.Branch b = branches.get(i);
                  if (b.constrTag() == target) {
                    branch = b;
                    break;
                  }
                }
              }
            }
            if (branch == null) {
              yield new CekState.Error("Case: no branch for constr tag " + tag);
            }
            // Push APP_VALUE frames in reverse order so they're applied left-to-right
            for (int i = args.size() - 1; i >= 0; i--) {
              stack.add(new CekFrame.AppValue(args.get(i)));
            }
            yield new CekState.Computing(branch.body(), env);
          }
          case CekValue.Con(var c) -> {
            // case-on-constants (UPLC 1.1.0): reflect a builtin constant as a
            // constructor (tag + fields) and dispatch like a Constr.
            //
            // P-CASECONST: gated at vanRossem (PV11), NOT by the UPLC version. Upstream reaches a
            // non-constr scrutinee through an implicit caser —
            //   VCon val -> case unCaserBuiltin ?cekCaserBuiltin val cs of
            //                 HeadError err -> throwErrorDischarged (OperationalError …) e
            // (Cek/Internal.hs @252301c) — and every ledger language installs that caser by
            // protocol version, identically (PlutusLedgerApi.V{1,2,3}.EvaluationContext):
            //   \pv -> if pv < vanRossemPV then unavailableCaserBuiltin (getMajorProtocolVersion
            // pv)
            //                              else CaserBuiltin caseBuiltin
            // so below PV11 casing ANY builtin constant is an evaluation failure, even though V3
            // may declare UPLC 1.1.0 from Chang (PV9). A Data scrutinee is case-able only where
            // plutus 1.71 installs the full caser (caseOnDataAvailable).
            if (!caseOnConstantsAvailable(costModel)) {
              yield new CekState.Error(
                  "'case' on values of built-in types is not supported in protocol version "
                      + "< 11 (vanRossem)");
            }
            ConstCase cc = reflectConstForCase(c, caseOnDataAvailable(parameters));
            if (cc == null) {
              yield new CekState.Error(
                  "Case scrutinee must be a constructor, got: " + value.getClass().getSimpleName());
            }
            if (cc.maxCtors() >= 0 && branches.size() > cc.maxCtors()) {
              yield new CekState.Error(
                  "Case: "
                      + branches.size()
                      + " branches for a "
                      + cc.maxCtors()
                      + "-constructor type");
            }
            if (cc.tag().signum() < 0
                || cc.tag().compareTo(java.math.BigInteger.valueOf(branches.size())) >= 0) {
              yield new CekState.Error(
                  "Case: constructor tag "
                      + cc.tag()
                      + " out of range for "
                      + branches.size()
                      + " branches");
            }
            UplcAst.Term.Branch branch = branches.get(cc.tag().intValueExact());
            for (int i = cc.fields().size() - 1; i >= 0; i--) {
              stack.add(new CekFrame.AppValue(cc.fields().get(i)));
            }
            yield new CekState.Computing(branch.body(), env);
          }
          default ->
              new CekState.Error(
                  "Case scrutinee must be a constructor, got: " + value.getClass().getSimpleName());
        };
      }

      case CekFrame.AppValue(CekValue arg) -> {
        yield applyFunToArg(value, arg, CekEnvironment.EMPTY, stack, costModel);
      }
    };
  }

  /**
   * Apply a function value to an argument value. If the function is a lambda closure (a {@link
   * CekValue.Delayed} with {@code fromDelay == false}), perform beta-reduction. If it's a {@link
   * CekValue.BuiltinApp}, collect the argument and evaluate when saturated. Anything else — a
   * constant, a constructor value, or a {@code (delay …)} thunk — is a non-functional application
   * and errors, matching upstream {@code applyEvaluate}'s catch-all {@code
   * NonFunctionalApplicationMachineError}.
   */
  static CekState applyFunToArg(
      CekValue fun,
      CekValue arg,
      CekEnvironment callEnv,
      List<CekFrame> stack,
      CostModel costModel) {
    return switch (fun) {
      // A `Delayed` is bean's representation of BOTH a lambda closure (fromDelay == false, body is
      // the Lambda term — see step()'s Term.Lambda case) and a `(delay …)` thunk (fromDelay ==
      // true). Only the former is a function.
      case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv, boolean fromDelay) -> {
        if (fromDelay) {
          // AR2-06: applying a delayed computation is an ERROR upstream, whatever its body.
          // IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
          // untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:991-1008 —
          // `applyEvaluate` has clauses for VLamAbs and VBuiltin only, and everything else falls to
          //     applyEvaluate !_ val _ =
          //       throwErrorDischarged (StructuralError NonFunctionalApplicationMachineError) val
          // which covers VDelay. bean instead beta-reduced `[(delay (lam x x)) (con integer 1)]`
          // and force-evaluated any other delayed body before applying it, so a script upstream
          // fails succeeded here — invalid-script-accepted at every protocol version, and a
          // `delay`-wrapping route around the -06 chooseData fix.
          yield new CekState.Error(
              "Cannot apply a delayed computation to an argument (not a function)");
        }
        yield switch (body) {
          case UplcAst.Term.Lambda(var name, var lambdaBody) -> {
            var newEnv =
                (closureEnv != null
                    ? closureEnv.extend(arg)
                    : new CekEnvironment(arg, CekEnvironment.EMPTY));
            yield new CekState.Computing(lambdaBody, newEnv);
          }
          // Unreachable: a non-delay Delayed is only ever built from a Lambda term. Fail closed
          // rather than silently evaluating-then-applying, which is what upstream rejects above.
          default ->
              new CekState.Error("Cannot apply value of type: " + body.getClass().getSimpleName());
        };
      }

      case CekValue.BuiltinApp app -> {
        // P-FORCE. A builtin may take a term argument only once every type argument it expects has
        // been supplied. Upstream's `applyEvaluate` matches the runtime against
        // `BuiltinExpectArgument` and otherwise throws UnexpectedBuiltinTermArgumentMachineError
        // *at this apply* (Cek/Internal.hs `applyEvaluate`). Collecting the argument and only
        // noticing at saturation — or, for a never-saturated builtin, at halt — let a mis-forced
        // builtin be discarded unchecked and the script succeed. Checked before `withArg` so the
        // error is raised where upstream raises it, whatever happens to the value afterwards.
        var builtin = app.builtin();
        var args = app.args();
        var f = app.forces();
        int reqForces = requiredForceCount(builtin);
        if (f != reqForces) {
          yield new CekState.Error(
              "Builtin "
                  + builtin.name()
                  + " requires "
                  + reqForces
                  + " force(s) before its arguments but got "
                  + f);
        }
        if (args.size() + 1 != builtin.arity()) {
          // Still unsaturated (or over-applied, which the machine carries as before): collect the
          // argument onto the existing value without allocating a throwaway intermediate.
          yield new CekState.Returning(app.withArg(arg));
        }
        // Saturated: build the final argument list directly, without the intermediate BuiltinApp.
        BuiltinArgs saturatedArgs = ((BuiltinArgs) args).append(arg);
        try {
          CekValue r = evalBuiltin(builtin, saturatedArgs, costModel);
          if (TRACE) {
            traceBuiltin(builtin, saturatedArgs, r);
          }
          yield new CekState.Returning(r);
        } catch (CostModel.BudgetExhausted e) {
          // A builtin's cost is charged inside evalBuiltin (before it allocates — U-5), so the
          // overrun surfaces here. Budget exhaustion is NOT a builtin failure: re-throw so it
          // propagates out of the CEK loop as BudgetExhausted (its documented contract), exactly
          // as a per-step overrun in addTermCost does — never masked as a generic "Builtin
          // failed".
          throw e;
        } catch (UnsupportedOperationException e) {
          yield new CekState.Error("Builtin not implemented: " + builtin.name());
        } catch (RuntimeException e) {
          yield new CekState.Error("Builtin " + builtin.name() + " failed: " + e.getMessage());
        }
      }

      default ->
          new CekState.Error("Cannot apply value of type: " + fun.getClass().getSimpleName());
    };
  }

  /** Diagnostic flag: when {@code -Dcardano.bean.cek.trace=true}, log each saturated builtin. */
  private static final boolean TRACE = Boolean.getBoolean("cardano.bean.cek.trace");

  /**
   * When tracing is enabled, log a saturated builtin application and its result to stderr — the
   * tail of this trace (before an {@code Encountered error term}) localises an eval divergence
   * against the canonical evaluator (which succeeds on the same script+context). No-op otherwise.
   */
  private static void traceBuiltin(
      UplcAst.BuiltinFunction b, List<CekValue> args, CekValue result) {
    if (!TRACE) {
      return;
    }
    StringBuilder sb = new StringBuilder(b.name()).append('(');
    for (int i = 0; i < args.size(); i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(valueSummary(args.get(i)));
    }
    sb.append(") = ").append(valueSummary(result));
    LOG.log(System.Logger.Level.WARNING, "[cek] " + sb);
  }

  private static String valueSummary(CekValue v) {
    if (v instanceof CekValue.Con(var c)) {
      return switch (c) {
        case UplcAst.Const.BoolValue(var b) -> "Bool " + b;
        case UplcAst.Const.IntegerValue(var n) -> "Int " + n;
        case UplcAst.Const.ByteStringValue(var bs) -> "Bytes[" + bs.length + "] " + hexPrefix(bs);
        case UplcAst.Const.DataValue(var d) -> "Data[" + d.length + "] " + hexPrefix(d);
        case UplcAst.Const.StringValue(var s) -> "String \"" + s + "\"";
        default -> c.getClass().getSimpleName();
      };
    }
    return v.getClass().getSimpleName();
  }

  private static String hexPrefix(byte[] b) {
    int n = Math.min(b.length, 24);
    String s = java.util.HexFormat.of().formatHex(b, 0, n);
    return b.length > n ? s + ".." : s;
  }

  /**
   * Evaluate a builtin function with its CEK value arguments. Unwraps each CekValue.Con to its
   * underlying Const and delegates to {@link Builtins#evaluateBuiltin}.
   */
  /**
   * The validated constants of a saturated builtin application, viewed (not copied) over the
   * argument list. Every element is a {@link CekValue.Con} — checked by the caller before
   * constructing the view — so {@link #get} is a plain unwrap.
   */
  private static final class ConstArgsView extends AbstractList<UplcAst.Const>
      implements RandomAccess {
    private final List<CekValue> args;

    ConstArgsView(List<CekValue> args) {
      this.args = args;
    }

    @Override
    public UplcAst.Const get(int index) {
      return ((CekValue.Con) args.get(index)).value();
    }

    @Override
    public int size() {
      return args.size();
    }
  }

  static CekValue evalBuiltin(
      UplcAst.BuiltinFunction builtin, List<CekValue> args, CostModel costModel) {
    // The "special" builtins below may return non-constant values (a branch,
    // a function, the second argument), so they bypass the generic
    // const-argument path that charges builtin cost. Each is constant_cost in
    // the cost model, so its cost is independent of argument sizes and is safe to
    // charge here from an EMPTY argument-size vector.
    //
    // PLUTUS-5 — make that constant_cost assumption explicit and fail LOUDLY. A
    // non-constant cost function evaluated on an empty size vector indexes sizes[i]
    // out of range, which would otherwise surface as an opaque
    // ArrayIndexOutOfBoundsException deep in the cost model. If a future model
    // change (or a new entry added to isSpecialBuiltin) makes a special builtin
    // size-dependent, convert that into a clear invariant violation here instead.
    // The try/catch is free on the happy path (constant_cost never throws), so the
    // hot path stays cheap.
    if (costModel != null && isSpecialBuiltin(builtin)) {
      try {
        costModel.addBuiltinCost(builtin, List.of());
      } catch (IndexOutOfBoundsException e) {
        throw new IllegalStateException(
            "special builtin "
                + builtin
                + " has a size-dependent cost function but is charged with an empty size vector;"
                + " the constant_cost invariant for the special-builtin set (isSpecialBuiltin) is"
                + " violated — route it through the generic const-argument cost path instead",
            e);
      }
    }
    switch (builtin) {
      // ifThenElse: select branch (returns Delayed, caller forces it)
      case IF_THEN_ELSE -> {
        if (args.size() != 3) throw new CekException("ifThenElse expects 3 args");
        boolean cond =
            switch (args.get(0)) {
              case CekValue.Con(UplcAst.Const.BoolValue(var b)) -> b;
              default -> throw new CekException("ifThenElse condition must be BoolValue");
            };
        return cond ? args.get(1) : args.get(2);
      }
      // chooseUnit: the second argument is returned as-is (may be non-constant)
      case CHOOSE_UNIT -> {
        if (args.size() != 2) throw new CekException("chooseUnit expects 2 args");
        UplcAst.Const u = forceToConst(args.get(0));
        if (!(u instanceof UplcAst.Const.UnitValue))
          throw new CekException("chooseUnit first arg must be unit");
        return args.get(1);
      }
      // trace: Text -> a -> a (Builtins.hs:1623). The first argument is unlifted as a string; the
      // second is returned as-is (may be non-constant)
      case TRACE -> {
        if (args.size() != 2) throw new CekException("trace expects 2 args");
        UplcAst.Const msg = forceToConst(args.get(0));
        if (!(msg instanceof UplcAst.Const.StringValue))
          throw new CekException("trace first arg must be string");
        return args.get(1);
      }
      // chooseList: may have non-constant arguments
      case CHOOSE_LIST -> {
        if (args.size() != 3) throw new CekException("chooseList expects 3 args");
        var list = forceToConst(args.get(0));
        if (!(list instanceof UplcAst.Const.ProtoList))
          throw new CekException("chooseList first arg must be list");
        var pList = (UplcAst.Const.ProtoList) list;
        if (pList.elements().isEmpty()) return args.get(1); // nil case
        return args.get(2); // cons case
      }
      // chooseData: may have non-constant arguments (case functions)
      case CHOOSE_DATA -> {
        if (args.size() != 6) throw new CekException("chooseData expects 6 args");
        var data = forceToConst(args.get(0));
        // Upstream (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
        // plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1724-1734) types this builtin
        // as `chooseDataDenotation :: Data -> a -> a -> a -> a -> a -> a` — the first argument is
        // unlifted AS Data. A constant that is not of the `data` universe fails unlifting, which is
        // a BuiltinResult error, i.e. evaluation failure. Every sibling choice builtin already
        // enforces this (CHOOSE_UNIT above, CHOOSE_LIST below); chooseData must too, rather than
        // silently defaulting to the Constr branch (BEAN-AR-20260818-06).
        if (!(data instanceof UplcAst.Const.DataValue dv))
          throw new CekException("chooseData first arg must be Data");
        // Classify by the *Plutus* Data shape, not the raw CBOR major type. The earlier inline
        // classifier routed ALL major-type-6 values (including bignums 0xC2/0xC3 = CBOR tag 2/3)
        // to the Constr branch — but a bignum is a Plutus Integer, so `unConstrData` on it failed
        // "not a constructor (tag 2)". `Builtins.classifyData` reads the CBOR tag and maps tag
        // 2/3
        // → integer, the Constr tags (121-127 / 1280-1400 / 102) → constr. Its return value IS
        // the
        // branch index: 1=Constr, 2=Map, 3=List, 4=Integer, 5=ByteString — so the args layout
        // [data, fConstr, fMap, fList, fInteger, fByteString] = args[0..5] maps directly (this is
        // exactly how the shadowed Builtins.chooseData routes). See
        // lode/research/plutus/choosedata-bignum-misclassify.md. classifyData itself now throws
        // (rather than defaulting) on a CBOR shape that isn't one of the five real Data
        // constructors — see BuiltinCbor.classifyData.
        return args.get(Builtins.classifyData(dv.cbor()));
      }
      default -> {
        // not special — fall through to the generic const-argument path below
      }
    }
    // Validate up front (the exact same failure as the per-element unwrap below), then expose
    // the constants through a view: no per-argument ArrayList, no per-constant copy.
    for (int i = 0, n = args.size(); i < n; i++) {
      if (!(args.get(i) instanceof CekValue.Con)) {
        throw new CekException(
            "Builtin argument must be a constant, got " + args.get(i).getClass().getSimpleName());
      }
    }
    List<UplcAst.Const> constArgs = new ConstArgsView(args);
    // U-5: charge the builtin's cost BEFORE executing it. The cost is a function of the (already
    // forced) input arg sizes, so it is known here; charging first means a builtin whose result
    // would exceed the budget throws BudgetExhausted before materializing that (potentially large)
    // result on the heap — closing the allocate-then-charge gap and matching the reference
    // machine's
    // charge-then-execute order. (lode/research/fuzzing/uplc-attack-surface.md U-5.) The total
    // spend
    // for a successful evaluation is unchanged.
    if (costModel != null) {
      costModel.addBuiltinCost(builtin, constArgs);
    }
    // Thread the active model's builtin-semantics variant into the denotation: variant-sensitive
    // builtins (currently consByteString — wrap mod 256 under PlutusV1/V2 vs strict under PlutusV3)
    // must use the variant the chain evaluated under. A null cost model (the bare conformance/
    // counting path) defaults to the strict variant E, exactly as the variant-less entry does.
    CostModelFromFlat.CostModelTemplate variant =
        costModel != null
            ? costModel.semanticsVariant()
            : CostModelFromFlat.CostModelTemplate.VARIANT_E;
    UplcAst.Const result = Builtins.evaluateBuiltin(builtin, constArgs, variant);
    return CekValue.Con.of(result);
  }

  /**
   * Whether {@code case} on a <em>builtin constant</em> is available — upstream's {@code
   * ?cekCaserBuiltin} being {@code CaserBuiltin caseBuiltin} rather than {@code
   * unavailableCaserBuiltin} (P-CASECONST).
   *
   * <p>Upstream keys it on the protocol version; bean keys it on the builtin-semantics variant, and
   * upstream's two PV thresholds coincide exactly. {@code PlutusLedgerApi.V{1,2}.EvaluationContext}
   * takes variant D at {@code pv >= vanRossemPV} (A below Chang, B between) and {@code V3} takes
   * variant E at {@code pv >= vanRossemPV} (C below) — while the caser is installed at precisely
   * {@code pv >= vanRossemPV} for all three languages (plutus 1.71 adds F and G above it, with the
   * caser still installed). So "caser available" ⟺ "variant is D, E, F or G" for every model folded
   * from a deployed vector at its protocol version. The phase-2 path now also hands the machine the
   * protocol version ({@link MachineParameters}); the decision stays on the variant so that an
   * evaluation without a deployed model (the variant-E default) keeps its verdict.
   *
   * <p>A {@code null} cost model is the bare conformance / diagnostics path and defaults to variant
   * E, exactly as {@link #evalBuiltin}'s variant-sensitive denotations do.
   */
  private static boolean caseOnConstantsAvailable(CostModel costModel) {
    CostModelFromFlat.CostModelTemplate variant =
        costModel != null
            ? costModel.semanticsVariant()
            : CostModelFromFlat.CostModelTemplate.VARIANT_E;
    return switch (variant) {
      case VARIANT_D, VARIANT_E -> true; // vanRossem+ (PV >= 11)
      // dijkstraPV+ (PV >= 12, plutus 1.71): the caser stays installed (Eval.hs:144-148)
      case VARIANT_F, VARIANT_G -> true;
      case VARIANT_A, VARIANT_B, VARIANT_C -> false; // pre-vanRossem: unavailableCaserBuiltin
    };
  }

  /** plutus {@code dijkstraPV} ({@code PlutusLedgerApi/Common/ProtocolVersions.hs:90-91}). */
  private static final int DIJKSTRA_PV = 12;

  /**
   * Whether {@code case} on a {@code Data} constant is available: upstream's caser being the full
   * {@code caseBuiltin} rather than {@code caseBuiltinNoData}. plutus 1.71.0.0 ({@code 261766ad})
   * {@code PlutusLedgerApi/Common/Eval.hs:144-148}:
   *
   * <pre>
   * defaultCaserBuiltinFor pv plcVersion
   *   | pv &lt; vanRossemPV = unavailableCaserBuiltin $ getMajorProtocolVersion pv
   *   | pv &lt; dijkstraPV || plcVersion &lt; plcVersion120 = CaserBuiltin caseBuiltinNoData
   *   | otherwise = CaserBuiltin caseBuiltin
   * </pre>
   *
   * so only under that release, at protocol version 12 or later, for a program that declares Plutus
   * Core 1.2.0 or later. plutus 1.68.0.0 ({@code 0768946c}) has no Data arm in any row, and an
   * evaluation without {@code parameters} (the bare conformance / diagnostics path, and every
   * caller before the release reached the machine) keeps the caser without one.
   */
  private static boolean caseOnDataAvailable(MachineParameters parameters) {
    return parameters != null
        && parameters.rules() == PlutusRules.DIJKSTRA_1_71
        && parameters.protocolMajor() >= DIJKSTRA_PV
        && atLeast(parameters.programVersion(), UplcAst.Version.V1_2_0);
  }

  /** {@code version >= floor} in plutus's {@code Ord Version} (major, then minor, then patch). */
  private static boolean atLeast(UplcAst.Version version, UplcAst.Version floor) {
    if (version.major() != floor.major()) return version.major() > floor.major();
    if (version.minor() != floor.minor()) return version.minor() > floor.minor();
    return version.patch() >= floor.patch();
  }

  /**
   * A builtin constant reflected as a constructor for case-on-constants: its constructor {@code
   * tag}, the field values to apply the branch to, and the type's constructor count ({@code -1} =
   * unbounded, for Integer).
   */
  private record ConstCase(java.math.BigInteger tag, List<CekValue> fields, int maxCtors) {}

  /**
   * Reflect a builtin constant as a constructor (UPLC 1.1.0 case-on-constants): Bool False/True →
   * tag 0/1; Unit → 0; Integer i → i (unbounded); a pair → tag 0 with [fst, snd]; a list → cons
   * (tag 0, [head, tail]) or nil (tag 1); when {@code dataAvailable}, a {@code Data.Constr} → its
   * tag (unbounded) with one field, its arguments as a {@code (list data)}. Other constant types
   * are not case-able → {@code null}.
   */
  private static ConstCase reflectConstForCase(UplcAst.Const c, boolean dataAvailable) {
    return switch (c) {
      // plutus 1.71.0.0 `caseBuiltinData` (PlutusCore/Default/Universe.hs:1035-1050): only
      // `Data.Constr tag fields`, the branch applied to ONE argument, `someValueOf (DefaultUniList
      // DefaultUniData) fields`; the range check 0 <= tag < #branches is the caller's (maxCtors -1,
      // as for Integer). Any other Data shape is a HeadError ("Casing on data only supports
      // Data.Constr values") -> null, an evaluation failure.
      case UplcAst.Const.DataValue(var cbor) when dataAvailable -> {
        if (Builtins.classifyData(cbor) != 1) { // 1 = Constr (BuiltinCbor.classifyData)
          yield null;
        }
        UplcAst.Const.ProtoPair constr = Builtins.decodeCborConstr(cbor);
        java.math.BigInteger tag = ((UplcAst.Const.IntegerValue) constr.fst()).value();
        List<UplcAst.Const> args = ((UplcAst.Const.ProtoList) constr.snd()).elements();
        yield new ConstCase(
            tag,
            List.of(new CekValue.Con(new UplcAst.Const.ProtoList(UplcAst.Type.DATA, args))),
            -1);
      }
      case UplcAst.Const.BoolValue(boolean b) ->
          new ConstCase(b ? java.math.BigInteger.ONE : java.math.BigInteger.ZERO, List.of(), 2);
      case UplcAst.Const.UnitValue() -> new ConstCase(java.math.BigInteger.ZERO, List.of(), 1);
      case UplcAst.Const.IntegerValue(var n) -> new ConstCase(n, List.of(), -1);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          new ConstCase(
              java.math.BigInteger.ZERO, List.of(new CekValue.Con(fst), new CekValue.Con(snd)), 1);
      // The tail is a list of the same type as the list it is taken from (upstream hands the
      // branch `someValueOf uni ys`, plutus-core PlutusCore/Default/Universe.hs:929-937 at
      // 1.67.0.0), so it keeps the element type: a `mkCons` onto it still checks its head.
      case UplcAst.Const.ProtoList(var elementType, var elems) ->
          elems.isEmpty()
              ? new ConstCase(java.math.BigInteger.ONE, List.of(), 2)
              : new ConstCase(
                  java.math.BigInteger.ZERO,
                  List.of(
                      new CekValue.Con(elems.get(0)),
                      new CekValue.Con(
                          new UplcAst.Const.ProtoList(
                              elementType, elems.subList(1, elems.size())))),
                  2);
      default -> null;
    };
  }

  /**
   * Builtins that may return non-constant values and so are evaluated by a dedicated branch in
   * {@link #evalBuiltin} (bypassing the generic const-argument cost path). All are {@code
   * constant_cost} in the model.
   */
  private static boolean isSpecialBuiltin(UplcAst.BuiltinFunction b) {
    return switch (b) {
      case IF_THEN_ELSE, CHOOSE_UNIT, TRACE, CHOOSE_LIST, CHOOSE_DATA -> true;
      default -> false;
    };
  }

  /**
   * The precomputed step kind of a term node — the canonical entity numbering the machine charges
   * by: Variable=0, Lambda=1, Apply=2, Constant=3, Builtin=4, Delay=5, Force=6, Constr=7, Case=8,
   * Error=9 (which charges nothing). The interpreter arms pass their static kind to {@link
   * CostModel#addTermCost(int)} so a step costs one table lookup with no per-step term dispatch;
   * this mapping is the shared definition the step arms, the tally categories ({@link
   * CostModel.CekMachineCosts#TallyStrings}) and the step-cost tables agree on.
   */
  public static int stepKind(UplcAst.Term term) {
    return switch (term) {
      case UplcAst.Term.Variable ignored -> 0;
      case UplcAst.Term.Lambda ignored -> 1;
      case UplcAst.Term.Apply ignored -> 2;
      case UplcAst.Term.Constant ignored -> 3;
      case UplcAst.Term.Builtin ignored -> 4;
      case UplcAst.Term.Delay ignored -> 5;
      case UplcAst.Term.Force ignored -> 6;
      case UplcAst.Term.Constr ignored -> 7;
      case UplcAst.Term.Case ignored -> 8;
      case UplcAst.Term.Error ignored -> 9;
    };
  }

  /** Number of force operations required before a builtin can accept arguments. */
  /**
   * Precomputed force counts indexed by {@link UplcAst.BuiltinFunction#ordinal()}: an O(1) array
   * load instead of a switch on every builtin step. Built once from {@link
   * #requiredForceCountSwitch} so the compiler still checks the mapping is exhaustive over every
   * builtin.
   */
  private static final byte[] REQUIRED_FORCES = buildRequiredForces();

  private static byte[] buildRequiredForces() {
    UplcAst.BuiltinFunction[] fns = UplcAst.BuiltinFunction.values();
    byte[] table = new byte[fns.length];
    for (UplcAst.BuiltinFunction fn : fns) {
      table[fn.ordinal()] = (byte) requiredForceCountSwitch(fn);
    }
    return table;
  }

  /**
   * Prebuilt zero-force, zero-argument builtin applications indexed by {@link
   * UplcAst.BuiltinFunction#ordinal()}, so a {@code Builtin} step returns a shared instance with
   * zero allocation. Safe to share: {@link CekValue.BuiltinApp#withArg} and the force path build
   * new instances instead of mutating.
   */
  private static final CekValue.BuiltinApp[] INITIAL_BUILTINS = buildInitialBuiltins(0);

  private static final CekValue.BuiltinApp[] FORCED_1_BUILTINS = buildInitialBuiltins(1);
  private static final CekValue.BuiltinApp[] FORCED_2_BUILTINS = buildInitialBuiltins(2);

  private static CekValue.BuiltinApp[] buildInitialBuiltins(int forces) {
    UplcAst.BuiltinFunction[] fns = UplcAst.BuiltinFunction.values();
    CekValue.BuiltinApp[] table = new CekValue.BuiltinApp[fns.length];
    for (UplcAst.BuiltinFunction fn : fns) {
      table[fn.ordinal()] = new CekValue.BuiltinApp(fn, BuiltinArgs.EMPTY, forces);
    }
    return table;
  }

  static int requiredForceCount(UplcAst.BuiltinFunction b) {
    return REQUIRED_FORCES[b.ordinal()];
  }

  private static int requiredForceCountSwitch(UplcAst.BuiltinFunction b) {
    return switch (b) {
      case CHOOSE_LIST, FST_PAIR, SND_PAIR -> 2;
      case IF_THEN_ELSE,
          CHOOSE_UNIT,
          CHOOSE_DATA,
          MK_CONS,
          HEAD_LIST,
          TAIL_LIST,
          NULL_LIST,
          TRACE,
          DROP_LIST,
          LENGTH_OF_ARRAY,
          LIST_TO_ARRAY,
          INDEX_ARRAY ->
          1;
      default -> 0;
    };
  }

  /**
   * Unlift a CEK value to its underlying constant, or {@code null} if it is not one.
   *
   * <p>AR2-06 ({@code forceToConst} half). This is bean's {@code asConstant}, and upstream's has
   * exactly two clauses (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4, {@code
   * untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:711-713}):
   *
   * <pre>
   *   instance HasConstant (CekValue uni fun ann) where
   *     asConstant (VCon val) = pure val
   *     asConstant _ = throwError notAConstant
   * </pre>
   *
   * <p>bean had two more: a {@code Delayed} whose body was a bare {@code Constant} was silently
   * unwrapped, and any other {@code Delayed} was force-evaluated by re-entering {@link #run} with a
   * {@link CekFrame.Force} frame pre-pushed. Both accept a {@code VDelay} where upstream throws
   * {@code notAConstant}, so a script that errors on every other node succeeded here — bean could
   * rule a transaction valid where the network does not, at every protocol version. A thunk reaches
   * a constant slot only by being {@code force}d first, which the {@link CekFrame.Force} case of
   * {@link #handleReturn} already does.
   *
   * <p>Only five {@code DefaultFun}s take an argument that is <em>not</em> unlifted — the branch
   * positions of {@code ifThenElse}, {@code chooseUnit}, {@code trace}, {@code chooseList} and
   * {@code chooseData} (Builtins.hs:1605, 1613, 1623, 1656, 1725) — and {@link #evalBuiltin}
   * handles all five ahead of the generic constant-argument loop, so nothing legitimate is refused.
   *
   * <p>Removing the re-entry also removed the machine's only native recursion: the driver is now
   * iterative over a heap-allocated frame stack, so the U-6 nested-thunk stack-exhaustion surface
   * (and the explicit depth cap that bounded it) is closed by construction rather than by a limit.
   */
  private static UplcAst.Const forceToConst(CekValue v) {
    return switch (v) {
      case CekValue.Con(var c) -> c;
      default -> null;
    };
  }

  // ── Exception ───────────────────────────────────────────────────────────

  /** Thrown when CEK evaluation encounters an unrecoverable error. */
  public static final class CekException extends RuntimeException {
    CekException(String message) {
      super(message);
    }
  }

  /**
   * Evaluate a term and throw a {@link CekException} on error, for callers that prefer exceptions
   * over checking the state.
   */
  public static CekValue evaluateOrThrow(UplcAst.Term term) {
    return evaluate(term, CekEnvironment.EMPTY);
  }
}
