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

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tracks the execution budget (ex-units) for a single UPLC evaluation.
 *
 * <p>The budget is the sum of: a one-time CEK machine startup cost; a per-step machine cost for
 * every term node computed; and, for each saturated builtin, its CPU and memory cost functions
 * evaluated on the argument sizes. {@link CekMachineCosts} holds the machine step costs and {@link
 * BuiltinCostModel} the per-builtin functions. By default these come from the vendored variant-E
 * cost model (the conformance budget oracle — see {@code resources/cost-model/README.md}). For
 * consensus-correct phase-2 the model is instead the chain's <em>deployed,
 * per-protocol-version</em> cost model: {@link #CostModel(CostModelFromFlat.CostModelParts,
 * ExBudget, CostModelFromFlat.CostModelTemplate)} installs the machine / builtin halves
 * reconstructed from the on-chain {@code cost_models} vector (A4) with their semantics variant.
 * Variant-E <em>is</em> the PV11 PlutusV3 shape, so the deployed path is byte-identical to the
 * default on the current protocol version — conformance is unaffected.
 *
 * <p>This mirrors Plutus's CEK <em>counting</em> mode (the default, {@code new CostModel()}): the
 * budget accumulates with no ceiling (the conformance goldens record total spend). On-chain
 * <em>restricting</em> mode ({@code new CostModel(limit)}) caps the spend at a transaction-supplied
 * budget — the redeemer's declared {@code exUnits} — and aborts with {@link BudgetExhausted} the
 * moment either dimension exceeds the limit, exactly as the node fails a script that overruns its
 * declared budget.
 *
 * <p>Known reporting difference (HC30, kept): bean charges every machine step as it happens. The
 * upstream CEK machine accumulates steps and spends them only every {@code defaultSlippage = 200}
 * steps and at the final return ({@code Cek/Internal.hs}, plutus d42f3e6897:335-339, 748-750,
 * 852-865). With non-negative costs (every deployed model) its verdict and its spend on success are
 * therefore identical to bean's, but on a failure it has not charged up to 199 pending steps: it
 * reports less spend, and at the budget boundary it reports the script's own error where bean
 * reports {@link BudgetExhausted}. The ledger takes only success or failure from phase 2 ({@code
 * evaluateScriptRestricting} returns no budget on failure, {@code PlutusLedgerApi/Common/Eval.hs}
 * d42f3e6897:183-189), so the difference reaches only error text and tooling, never a verdict.
 *
 * <p>Negative charges (only a governance-enacted cost model can produce them): bean adds each
 * charge to the spend and fails as soon as the spend exceeds the ceiling; upstream subtracts from
 * the remaining budget and fails when it drops below zero ({@code ExBudgetMode.hs}). Without
 * saturation the two tests are the same at every check, but upstream checks pending steps only at
 * its 200-step spends, so with a non-monotone spend (a negative step cost) bean can exhaust at a
 * step where upstream's batched spend would have dipped back under the ceiling. Matching that needs
 * the slippage schedule in every tier (HC30, kept); no deployed model has a negative cost.
 */
public final class CostModel {

  /** CEK machine step costs, parsed from {@code cekMachineCostsE.json}. */
  static final CekMachineCosts MACHINE = CekMachineCosts.load("/cost-model/cekMachineCostsE.json");

  /** Per-builtin CPU/memory cost functions, parsed from {@code builtinCostModelE.json}. */
  static final BuiltinCostModel BUILTINS = BuiltinCostModel.DEFAULT;

  /**
   * Thrown the moment the accumulated budget exceeds the restricting ceiling — a script that
   * overruns its declared {@code exUnits}. Unchecked so it propagates out of the CEK loop (which
   * does not catch it) to the phase-2 validator, where it is treated as a failed script (collateral
   * consumed).
   */
  public static final class BudgetExhausted extends RuntimeException {
    public BudgetExhausted(ExBudget spent, ExBudget limit) {
      super("execution budget exhausted: spent " + spent + " exceeds limit " + limit);
    }
  }

  // ── CEK step kinds ──────────────────────────────────────────────────────

  /**
   * The canonical step-kind numbering the machine charges by (see {@link CekMachine#stepKind}):
   * {@code Variable=0, Lambda=1, Apply=2, Constant=3, Builtin=4, Delay=5, Force=6, Constr=7,
   * Case=8}. {@link #STEP_ERROR} is the local extension for the {@code Error} arm, whose table
   * slots charge nothing.
   */
  public static final int STEP_VAR = 0;

  public static final int STEP_LAMBDA = 1;
  public static final int STEP_APPLY = 2;
  public static final int STEP_CONSTANT = 3;
  public static final int STEP_BUILTIN = 4;
  public static final int STEP_DELAY = 5;
  public static final int STEP_FORCE = 6;
  public static final int STEP_CONSTR = 7;
  public static final int STEP_CASE = 8;
  public static final int STEP_ERROR = 9;

  // ── Accumulator ─────────────────────────────────────────────────────────

  /**
   * The running budget as primitive accumulators — the same saturating totals the old {@code
   * ExBudget} field held, without allocating one per charge. Materialized into an {@link ExBudget}
   * only where the value escapes ({@link #total()}, {@link BudgetExhausted}, {@link
   * #textMeasureWouldChangeVerdict()}).
   */
  private long budgetCpu;

  private long budgetMemory;

  /** The restricting ceiling, or {@code null} for unbounded (counting) mode. */
  private final ExBudget ceiling;

  /**
   * The CEK machine step costs this instance charges — defaults to the static variant-E {@link
   * #MACHINE} (so the no-arg / ceiling-only constructors are byte-identical to before A4), but can
   * be overridden with the deployed per-protocol-version model via {@link
   * #CostModel(CostModelFromFlat.CostModelParts, ExBudget, CostModelFromFlat.CostModelTemplate)}.
   */
  private final CekMachineCosts machine;

  /**
   * The per-builtin CPU/memory cost functions this instance charges — defaults to the static
   * variant-E {@link #BUILTINS}; overridden alongside {@link #machine} for the deployed model.
   */
  private final BuiltinCostModel builtins;

  /**
   * The builtin-<em>semantics</em> variant this model evaluates under — defaults to {@link
   * CostModelFromFlat.CostModelTemplate#VARIANT_E} (the strict PlutusV3 / conformance shape, so the
   * no-arg / ceiling-only / deployed-without-template constructors are byte-identical to before).
   * The deployed phase-2 path supplies the PV-keyed variant ({@link
   * CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}) so every variant-dependent builtin
   * behaviour — {@code consByteString} (wrap mod 256 under PlutusV1/V2 vs strict under PlutusV3),
   * {@code constrData} (integer vs {@code Word64} index), {@code shiftByteString}/{@code
   * rotateByteString} (amount type), BLS scalar multiplication (512-byte scalar bound),
   * integer/byte-string argument bounds, and text cost-measurement/shadowing — matches the chain,
   * via the predicates on {@link CostModelFromFlat.CostModelTemplate} ({@code
   * consByteStringWrapsByte}, {@code constrDataIndexMustFitWord64}, {@code
   * shiftAndRotateAmountIsInt}, {@code scalarMulEnforcesScalarBound}, {@code
   * boundsIntegerArguments}, {@code boundsByteStringArguments}, {@code textCostedByByteLength}).
   * The cost-function <em>shape</em> still comes from {@link #builtins} / {@link #machine}; this
   * field carries only the semantics signal the {@link CekMachine} threads to {@link
   * Builtins#evaluateBuiltin(UplcAst.BuiltinFunction, java.util.List,
   * CostModelFromFlat.CostModelTemplate)}.
   */
  private final CostModelFromFlat.CostModelTemplate variant;

  /**
   * Per-category budget tally (machine-step kind / builtin / startup), or {@code null} when
   * disabled. Enabled with {@code -Dcardano.bean.cek.tally=true} for cost-divergence diagnosis — it
   * mirrors the reference CEK's {@code TallyingSt} so a per-category diff against the canonical
   * evaluator localises a budget drift to a specific builtin or step kind. Zero overhead when off.
   */
  private static final boolean TALLY = Boolean.getBoolean("cardano.bean.cek.tally");

  private final java.util.Map<String, ExBudget> tally =
      TALLY ? new java.util.LinkedHashMap<>() : null;

  /**
   * How a {@code Text} argument of {@code appendString}/{@code equalsString}/{@code encodeUtf8} is
   * charged under the pre-vanRossem semantics variants A, B and C (NDC-1). Variants D-G are
   * unaffected: they size a string by UTF-8 bytes {@code quot} 4 in either mode.
   */
  public enum TextMeasureMode {
    /** Charge the variant's own measure: the character count under A/B/C (upstream). */
    ENFORCE,
    /**
     * Charge the legacy UTF-8 bytes {@code quot} 4 (the verdicts unchanged), and accumulate in a
     * shadow the signed difference to what {@link #ENFORCE} would have charged, so {@link
     * #textMeasureWouldChangeVerdict} can say whether the correct measure would have flipped the
     * outcome.
     */
    COUNT
  }

  /** The Text measure mode; constructors without one use {@link TextMeasureMode#ENFORCE}. */
  private final TextMeasureMode textMode;

  /** Whether {@code Text} arguments are sized by UTF-8 bytes {@code quot} 4 (cached, hot path). */
  private final boolean textByBytes;

  /** Whether the count-mode shadow is maintained (COUNT under a character-measure variant). */
  private final boolean textShadowing;

  /**
   * Signed sum, over the text builtins charged so far, of {@code cost(variant measure) −
   * cost(legacy measure)}. {@link ExBudget#ZERO} unless {@link TextMeasureMode#COUNT} under
   * variants A/B/C met a string whose two measures differ.
   */
  private ExBudget shadow = ExBudget.ZERO;

  /** Counting mode with the default variant-E model: accumulate with no ceiling. */
  public CostModel() {
    this(null, MACHINE, BUILTINS, CostModelFromFlat.CostModelTemplate.VARIANT_E);
  }

  /**
   * Restricting mode with the default variant-E model: abort with {@link BudgetExhausted} once
   * {@code ceiling} is exceeded.
   */
  public CostModel(ExBudget ceiling) {
    this(ceiling, MACHINE, BUILTINS, CostModelFromFlat.CostModelTemplate.VARIANT_E);
  }

  /**
   * Restricting mode against a <em>deployed</em>, per-protocol-version cost model (A4) — the
   * consensus-correct path. The CEK machine costs + per-builtin functions come from {@code parts}
   * (reconstructed from the on-chain {@code cost_models} vector via {@link
   * #fromFlatList(CostModelParamOrder.PlutusLanguage, long[],
   * CostModelFromFlat.CostModelTemplate)}) instead of the static variant-E defaults; the budget is
   * bounded by {@code ceiling} exactly as the default restricting constructor. {@code variant} is
   * the builtin-<em>semantics</em> variant the script is evaluated under (the deployed phase-2
   * path's PV-keyed variant) and must be the template {@code parts} was folded onto: it selects the
   * variant-sensitive denotations ({@code consByteString}, {@code constrData}, {@code
   * shiftByteString}/{@code rotateByteString}, BLS scalar multiplication, integer/byte-string
   * argument bounds, and text cost-measurement/ shadowing). There is deliberately no overload
   * without it (HC34): a default would impose variant-E semantics on a V1/V2 model.
   *
   * @param parts the reconstructed CEK machine costs + per-builtin cost functions
   * @param ceiling the restricting ceiling (the redeemer's declared {@code exUnits}), or {@code
   *     null} for counting mode
   * @param variant the builtin-semantics variant
   */
  public CostModel(
      CostModelFromFlat.CostModelParts parts,
      ExBudget ceiling,
      CostModelFromFlat.CostModelTemplate variant) {
    this(ceiling, parts.machine(), parts.builtins(), variant);
  }

  /**
   * As {@link #CostModel(CostModelFromFlat.CostModelParts, ExBudget,
   * CostModelFromFlat.CostModelTemplate)}, selecting how a {@code Text} argument is measured under
   * the pre-vanRossem variants A-C (NDC-1; see {@link TextMeasureMode}). The deployed phase-2 path
   * passes {@link TextMeasureMode#ENFORCE} when {@code MonitoredRule.PLUTUS_TEXT_MEMORY} is
   * enforced, {@link TextMeasureMode#COUNT} otherwise.
   */
  public CostModel(
      CostModelFromFlat.CostModelParts parts,
      ExBudget ceiling,
      CostModelFromFlat.CostModelTemplate variant,
      TextMeasureMode mode) {
    this(ceiling, parts.machine(), parts.builtins(), variant, mode);
  }

  /** The shared delegating constructor: install the (possibly deployed) model halves + ceiling. */
  private CostModel(
      ExBudget ceiling,
      CekMachineCosts machine,
      BuiltinCostModel builtins,
      CostModelFromFlat.CostModelTemplate variant) {
    this(ceiling, machine, builtins, variant, TextMeasureMode.ENFORCE);
  }

  private CostModel(
      ExBudget ceiling,
      CekMachineCosts machine,
      BuiltinCostModel builtins,
      CostModelFromFlat.CostModelTemplate variant,
      TextMeasureMode mode) {
    this.ceiling = ceiling;
    this.machine = machine;
    this.builtins = builtins;
    this.variant = variant;
    this.textMode = java.util.Objects.requireNonNull(mode, "mode");
    boolean bytesVariant = variant.textCostedByByteLength();
    this.textByBytes = bytesVariant || mode == TextMeasureMode.COUNT;
    this.textShadowing = !bytesVariant && mode == TextMeasureMode.COUNT;
  }

  /**
   * The builtin-semantics variant this model evaluates under (the {@link CekMachine} threads it to
   * the variant-sensitive builtin denotations). Defaults to the strict variant-E (PlutusV3 /
   * conformance) shape.
   */
  public CostModelFromFlat.CostModelTemplate semanticsVariant() {
    return variant;
  }

  /**
   * Reconstruct a cost model from the on-chain flat vector, folding it onto the structural {@code
   * template} (G4). The on-chain Conway {@code cost_models} field is a map {@code {language_id ->
   * [Int64]}} whose value is an ordered, unnamed list of cost-model parameter values; this zips it
   * with the canonical param order (A2) and folds it back into the template's shape (see {@link
   * CostModelFromFlat}). This is the A4 entry point. PlutusV1/V2's cost-function shape is
   * protocol-version dependent (variant A/B/D — see {@link CostModelFromFlat.CostModelTemplate});
   * the caller selects it with {@link CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}.
   * The flat vector carries only coefficients, so the same vector reconstructs correctly under
   * whichever variant the deployed protocol version dictates — with no {@code maxBound} padding of
   * the legacy integer-division leaves that the variant-E template lacked. There is no overload
   * that defaults the template (HC34).
   */
  public static CostModelFromFlat.CostModelParts fromFlatList(
      CostModelParamOrder.PlutusLanguage language,
      long[] flatValues,
      CostModelFromFlat.CostModelTemplate template) {
    return CostModelFromFlat.fromFlatList(language, flatValues, template);
  }

  /**
   * Add {@code delta} to the running budget; in restricting mode, abort if either CPU or memory now
   * exceeds the ceiling (the node fails on either), or if a positive charge overflowed {@code long}
   * and saturated the budget at {@code Long.MAX_VALUE} (which no strict comparison with a {@code
   * Long.MAX_VALUE} ceiling can catch).
   */
  private void charge(ExBudget delta) {
    charge(delta.cpu(), delta.memory());
  }

  /**
   * Add a raw CPU/memory charge to the running primitive accumulators. The accumulation is the same
   * saturating {@code SatInt} addition {@link ExBudget#add} performs (via {@link
   * CostingFun#satAdd}), so the running totals — and every verdict derived from them — are
   * numerically identical; only the per-charge {@code ExBudget} allocation is gone.
   */
  private void charge(long deltaCpu, long deltaMemory) {
    long c = budgetCpu;
    long m = budgetMemory;
    long nc = c + deltaCpu;
    long nm = m + deltaMemory;
    if ((c | m | deltaCpu | deltaMemory | nc | nm) >= 0) {
      budgetCpu = nc;
      budgetMemory = nm;
      if (ceiling != null && (nc > ceiling.cpu() || nm > ceiling.memory())) {
        throwBudgetExhausted(nc, nm, ceiling);
      }
      return;
    }
    chargeSlow(deltaCpu, deltaMemory);
  }

  /**
   * Cold path for {@link #charge(long, long)}: a negative total, delta or result, or a positive
   * charge that wrapped past {@code Long.MAX_VALUE}. A positive charge past {@code Long.MAX_VALUE}
   * saturates the running budget at {@code Long.MAX_VALUE}, which is never strictly greater than a
   * {@code Long.MAX_VALUE} ceiling (ExBudgetMode.hs:125-172 fails as soon as the remaining budget
   * goes negative instead). Detect the overflow first.
   */
  private void chargeSlow(long deltaCpu, long deltaMemory) {
    boolean cpuOverflow = deltaCpu > 0 && budgetCpu > Long.MAX_VALUE - deltaCpu;
    boolean memOverflow = deltaMemory > 0 && budgetMemory > Long.MAX_VALUE - deltaMemory;
    budgetCpu = CostingFun.satAdd(budgetCpu, deltaCpu);
    budgetMemory = CostingFun.satAdd(budgetMemory, deltaMemory);
    if (ceiling != null
        && (budgetCpu > ceiling.cpu()
            || budgetMemory > ceiling.memory()
            || cpuOverflow
            || memOverflow)) {
      throwBudgetExhausted(budgetCpu, budgetMemory, ceiling);
    }
  }

  private static void throwBudgetExhausted(long cpu, long mem, ExBudget ceiling) {
    throw new BudgetExhausted(new ExBudget(cpu, mem), ceiling);
  }

  /** Charge the one-time machine startup cost. Called once before evaluation. */
  public void chargeStartup() {
    ExBudget delta = machine.startup();
    tally("BStartup", delta);
    charge(delta);
  }

  /**
   * Fused step-charge API for {@code CekMachine.runFast}. The fast loop keeps the running
   * CPU/memory totals in locals (register-allocated, no per-step field traffic) and flushes them
   * back with {@link #fusedFlush} on every exit path; the per-step arithmetic below replicates
   * {@link #charge(long, long)} exactly (saturating addition, overflow and ceiling verdicts), so
   * budgets — including every failure verdict — are bit-identical.
   */
  long[] fusedStepCpu() {
    return machine.stepCpu();
  }

  /** As {@link #fusedStepCpu}, for memory. */
  long[] fusedStepMem() {
    return machine.stepMem();
  }

  /** The running CPU total, for the fused loop to accumulate locally. */
  long fusedCpu() {
    return budgetCpu;
  }

  /** The running memory total, for the fused loop to accumulate locally. */
  long fusedMem() {
    return budgetMemory;
  }

  /** The restricting ceiling (possibly {@code null} in counting mode). */
  ExBudget fusedCeiling() {
    return ceiling;
  }

  /** Whether per-step tallying is enabled (diagnostics only; forces the exact slow step path). */
  boolean fusedTallying() {
    return tally != null || recordLog != null;
  }

  /** Write back locally accumulated totals (see the fused step-charge API above). */
  void fusedFlush(long cpu, long mem) {
    budgetCpu = cpu;
    budgetMemory = mem;
  }

  /**
   * Add the CEK step cost for the precomputed step kind (see {@link CekMachine#stepKind}): a table
   * lookup, with no per-step term dispatch. {@code Error} spends nothing — the reference machine
   * throws without charging (it is not a reducible step).
   */
  public void addTermCost(int stepKind) {
    if (recordLog != null) {
      recordLog.addRun(stepKind);
    }
    long cpu = machine.stepCpu()[stepKind];
    long mem = machine.stepMem()[stepKind];
    if (tally != null) {
      tally(CekMachineCosts.TallyStrings[stepKind], new ExBudget(cpu, mem));
    }
    charge(cpu, mem);
  }

  /**
   * Fast-path step charge called from the fused {@code CekMachine} switch branches: the kind is the
   * arm's static {@code STEP_*} constant, so the step costs one table lookup with no per-step term
   * dispatch. The {@code term} is carried for diagnostics only and is never dispatched on.
   */
  public void addTermCost(int stepKind, UplcAst.Term term) {
    addTermCost(stepKind);
  }

  /**
   * Add the CEK step cost for computing a term node. {@code Error} spends nothing — the reference
   * machine throws without charging (it is not a reducible step).
   */
  public void addTermCost(UplcAst.Term term) {
    addTermCost(CekMachine.stepKind(term));
  }

  /**
   * Add the cost of a saturated builtin application from its argument sizes, measured under this
   * model's builtin-semantics variant (so pre-vanRossem string builtins are costed by character
   * count — see {@link BuiltinCostModel#cost(UplcAst.BuiltinFunction, List,
   * CostModelFromFlat.CostModelTemplate)}).
   */
  /**
   * Scratch CPU/memory pair for the allocation-free builtin charge below. Only ever touched while
   * charging one builtin on this evaluator's thread, so no two charges share it.
   */
  private final long[] costScratch = new long[2];

  public void addBuiltinCost(UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    if (!textShadowing && tally == null && recordLog == null) {
      // No shadow, no tally, no log: charge the builtin straight out of the scratch pair,
      // allocating nothing on the hot path.
      builtins.costInto(builtin, args, textByBytes, costScratch);
      charge(costScratch[0], costScratch[1]);
      return;
    }
    addBuiltinCostSlow(builtin, args);
  }

  /**
   * Direct 2-argument builtin cost charge from precomputed argument sizes (for non-text builtins
   * when tallying and prefix recording are inactive).
   */
  void addBuiltinCostSized2(UplcAst.BuiltinFunction builtin, long s0, long s1) {
    builtins.costFromSizes2Into(builtin, s0, s1, costScratch);
    charge(costScratch[0], costScratch[1]);
  }

  private void addBuiltinCostSlow(UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    if (recordLog != null) {
      recordLog.addBuiltin(builtin, args);
    }
    ExBudget delta = builtins.cost(builtin, args, textByBytes);
    if (textShadowing && isTextMeasuredBuiltin(builtin)) {
      // COUNT under A/B/C: `delta` is the legacy (bytes quot 4) charge; remember how far the
      // variant's character measure would have moved it.
      shadow = shadow.add(builtins.cost(builtin, args, false).subtract(delta));
    }
    if (tally != null) {
      tally("BBuiltinApp " + builtin, delta);
    }
    charge(delta);
  }

  /**
   * The only builtins whose cost functions read a {@code Text} size (plutus {@code Builtins.hs}).
   */
  private static boolean isTextMeasuredBuiltin(UplcAst.BuiltinFunction builtin) {
    return builtin == UplcAst.BuiltinFunction.APPEND_STRING
        || builtin == UplcAst.BuiltinFunction.EQUALS_STRING
        || builtin == UplcAst.BuiltinFunction.ENCODE_UTF8;
  }

  /** How this model measures a {@code Text} argument under the A-C variants. */
  public TextMeasureMode textMeasureMode() {
    return textMode;
  }

  /**
   * The signed difference, summed over the text builtins charged so far, between the variant's
   * {@code Text} measure and the legacy one; {@link ExBudget#ZERO} outside {@link
   * TextMeasureMode#COUNT} under variants A/B/C. {@code total() + shadowTotal()} is what the whole
   * evaluation would have cost under {@link TextMeasureMode#ENFORCE}.
   */
  public ExBudget shadowTotal() {
    return shadow;
  }

  /**
   * Whether, after a <em>successful</em> evaluation in {@link TextMeasureMode#COUNT} mode, the
   * variant's own {@code Text} measure would have exceeded the restricting ceiling that the legacy
   * measure stayed within, i.e. whether {@link TextMeasureMode#ENFORCE} would have failed the
   * script. Exact in that direction: every charge is non-negative, so the running total only grows
   * and the evaluation exhausts the budget iff its final total exceeds the ceiling.
   *
   * <p>One-sided: if the legacy run itself exhausted the budget it stopped early, and this cannot
   * say whether the variant measure would have passed (only {@code equalsString} can charge less
   * under the character measure, where the equal-size test differs between the two measures); that
   * direction is visible only by enforcing the measure.
   */
  public boolean textMeasureWouldChangeVerdict() {
    if (ceiling == null || !textShadowing || shadow.equals(ExBudget.ZERO)) {
      return false;
    }
    ExBudget variantTotal =
        new ExBudget(
            CostingFun.satAdd(budgetCpu, shadow.cpu()),
            CostingFun.satAdd(budgetMemory, shadow.memory()));
    return variantTotal.cpu() > ceiling.cpu() || variantTotal.memory() > ceiling.memory();
  }

  /** Accumulate {@code delta} under {@code category} when the tally is enabled (else no-op). */
  private void tally(String category, ExBudget delta) {
    if (tally != null) {
      tally.merge(category, delta, ExBudget::add);
    }
  }

  /**
   * The per-category budget tally, or {@code null} unless {@code -Dcardano.bean.cek.tally=true}.
   */
  public java.util.Map<String, ExBudget> tallyByCategory() {
    return tally;
  }

  /** The total accumulated execution budget so far. */
  public ExBudget total() {
    return new ExBudget(budgetCpu, budgetMemory);
  }

  /** Reset the budget to zero. */
  public void reset() {
    budgetCpu = 0;
    budgetMemory = 0;
    shadow = ExBudget.ZERO;
  }

  // ── Level 2 recording / replay ────────────────────────────────────────────

  /**
   * The live prefix-recording sink, or {@code null} outside recording. While set, every step and
   * builtin charge is also appended to the log (see {@link PrefixTemplate.ChargeLog}), and the
   * fused loop takes its exact slow path so no charge bypasses the sink.
   */
  private PrefixTemplate.ChargeLog recordLog;

  /** Install (or clear) the prefix-recording sink. Only the prefix recorder calls this. */
  void setChargeLog(PrefixTemplate.ChargeLog log) {
    this.recordLog = log;
  }

  /**
   * HC31: the {@code trace} log of the evaluation charged to this model, or {@code null} (the
   * default — upstream's Quiet mode, nothing recorded). Upstream's {@code traceDenotation} emits
   * its message after the builtin is charged ({@code Default/Builtins.hs} d42f3e6897:1398-1399,
   * {@code Cek/Internal.hs} :654-661), and only Verbose evaluation keeps the log ({@code
   * PlutusLedgerApi/Common/Eval.hs} :155-159). The log never feeds back into a charge or a verdict.
   */
  private List<String> traceLog;

  /**
   * Record every {@code trace} message of the evaluation charged to this model, in order, into
   * {@code sink} (upstream Verbose mode); {@code null} turns recording off. Recording follows the
   * evaluation this model is passed to: the plain interpreter and the compiled tier record every
   * message; the prefix tier replays a recorded prefix's charges, not its messages, so a verbose
   * consumer evaluates on the plain interpreter ({@link CekMachine#evaluateWithinBudget}).
   */
  public void collectTraces(List<String> sink) {
    this.traceLog = sink;
  }

  /** Append one {@code trace} message to the log, if one is being collected. */
  void emitTrace(String message) {
    List<String> log = traceLog;
    if (log != null) {
      log.add(message);
    }
  }

  /**
   * Whether this model charges plainly: no per-category tally and no NDC-1 text shadowing. Only a
   * plain model may take the memoized fast paths ({@link #chargePrefix}, {@link #chargeGroup}); any
   * other model replays charge-by-charge so its tally/shadow stays exact.
   */
  public boolean isPlain() {
    return tally == null && !textShadowing;
  }

  /** This model's CEK machine step costs (the replay/simulation key half). */
  CekMachineCosts machineCosts() {
    return machine;
  }

  /** This model's per-builtin cost functions (the replay/simulation key half). */
  BuiltinCostModel builtinModel() {
    return builtins;
  }

  /** Whether this model sizes {@code Text} by UTF-8 bytes (the memo key's third leg). */
  boolean textByBytes() {
    return textByBytes;
  }

  /**
   * A fresh recording counterpart of this model: the same machine halves and builtin-semantics
   * variant, bounded by {@code ceiling}, with the text measure in {@link TextMeasureMode#ENFORCE}
   * (the variant's own measure — characters under A-C — and no count-mode shadow), whatever this
   * model's mode. Recording discards costs; only the charge sequence and the evaluated value
   * matter, and the replay re-charges every recorded builtin through the live model's own measure.
   * The measure therefore only decides where the recording run meets {@code ceiling}. The
   * denotation variant is what the recorded evaluation must share with the live run, so it is
   * carried over.
   */
  CostModel copyForRecording(ExBudget ceiling) {
    return new CostModel(ceiling, machine, builtins, variant, TextMeasureMode.ENFORCE);
  }

  /**
   * Charge a pre-evaluated validator prefix ({@code startup + k APPLY + trace}) for an application
   * of {@code k} arguments (phase-2: 3 for a V1/V2 spend, 2 for any other V1/V2 script, 1 for
   * V3/V4). Expects a fresh model, as phase-2 provides; a non-fresh model still charges exactly via
   * the slow path.
   *
   * <p>Fast path (plain model, nothing saturated, simulated peaks within the ceiling, zero running
   * budget): add the memoized totals directly — with no saturation the sequential charges are plain
   * additions that can neither clamp nor breach. Otherwise replay {@code startup}, the {@code k}
   * APPLY steps and the log through the exact per-charge methods, so the {@link BudgetExhausted}
   * failure point, the spent budget, the tally and the NDC-1 shadow are identical to the baseline.
   * When the recorded trace itself failed, charges first and then throws its message — the
   * baseline's charges-then-throws.
   */
  public void chargePrefix(PrefixTemplate template, int k) {
    if (k < 1 || k > 3) {
      throw new IllegalArgumentException("prefix arity k must be 1..3, got " + k);
    }
    PrefixTemplate.CostedPrefix costed = template.costedFor(this);
    if (isPlain()
        && !costed.overflow[k]
        && budgetCpu == 0
        && budgetMemory == 0
        && fitsCeiling(costed.peakCpu[k], costed.peakMem[k])) {
      charge(costed.cpu[k], costed.mem[k]);
    } else {
      chargeStartup();
      for (int i = 0; i < k; i++) {
        addTermCost(STEP_APPLY);
      }
      template.replayInto(this);
    }
    String prefixError = template.prefixError();
    if (prefixError != null) {
      throw new CekMachine.CekException(prefixError);
    }
  }

  /**
   * Charge one fused node group of a {@link CompiledProgram}: either the memoized group totals
   * (plain model, nothing saturated, peaks plus the running budget within the ceiling) or the
   * group's step kinds replayed one by one — exact in either case, including the failure point.
   */
  public void chargeGroup(CompiledProgram program, int gid) {
    chargeGroup(program, program.costsFor(machine, builtins, textByBytes), gid);
  }

  /**
   * Charge one fused node group from a pre-resolved {@code groupTable} (see {@link
   * CompiledProgram#costsFor}): identical to {@link #chargeGroup(CompiledProgram, int)} but without
   * the per-step table lookup, for loops that charge many groups under one model.
   */
  public void chargeGroup(CompiledProgram program, CompiledProgram.GroupCosts[] table, int gid) {
    CompiledProgram.GroupCosts group = table[gid];
    if (isPlain()
        && !group.overflow()
        && budgetCpu >= 0
        && budgetMemory >= 0
        && group.peakCpu() >= 0
        && group.peakMem() >= 0
        && fitsCeilingFrom(budgetCpu, group.peakCpu(), budgetMemory, group.peakMem())) {
      charge(group.cpu(), group.mem());
    } else {
      byte[] kinds = program.groupKinds[gid];
      for (byte kind : kinds) {
        addTermCost(kind & 0xFF);
      }
    }
  }

  /** Whether the given peaks fit the restricting ceiling (vacuous in counting mode). */
  private boolean fitsCeiling(long peakCpu, long peakMem) {
    return ceiling == null || (peakCpu <= ceiling.cpu() && peakMem <= ceiling.memory());
  }

  /**
   * Whether peaks measured from a zero start still fit the ceiling on top of a running budget. The
   * running budget never exceeds the ceiling without throwing, so the subtractions cannot
   * underflow; every operand is non-negative, so no sum is formed and nothing can overflow.
   */
  private boolean fitsCeilingFrom(long cpu, long peakCpu, long mem, long peakMem) {
    return ceiling == null || (peakCpu <= ceiling.cpu() - cpu && peakMem <= ceiling.memory() - mem);
  }

  // ── CEK machine step costs ────────────────────────────────────────────────

  /**
   * The constant per-step costs of the CEK machine, parsed from {@code cekMachineCosts*.json}.
   * Every reducible term node charges one of these; {@code Error} charges nothing.
   */
  public record CekMachineCosts(
      ExBudget startup,
      ExBudget var,
      ExBudget constant,
      ExBudget lambda,
      ExBudget delay,
      ExBudget force,
      ExBudget apply,
      ExBudget builtin,
      ExBudget constr,
      ExBudget casee,
      long[] stepCpu,
      long[] stepMem) {
    public CekMachineCosts {
      stepCpu = extendSteps(stepCpu);
      stepMem = extendSteps(stepMem);
    }

    /**
     * Extend a 10-slot step table to the 12-slot fused form: slots {@code 0..9} are the existing
     * step kinds ({@code STEP_VAR} .. {@code STEP_ERROR}), slot 10 ({@code Force(Builtin)}) costs
     * {@code STEP_FORCE + STEP_BUILTIN} and slot 11 ({@code Force(Force(Builtin))}) costs {@code 2
     * * STEP_FORCE + STEP_BUILTIN}, so every leaf site in {@code CekMachine.runCore} charges
     * uniformly from one table for {@code 0 <= lk <= 11}.
     */
    private static long[] extendSteps(long[] steps) {
      long[] full = Arrays.copyOf(steps, 12);
      if (steps.length > CostModel.STEP_BUILTIN && steps.length > CostModel.STEP_FORCE) {
        full[10] = steps[CostModel.STEP_FORCE] + steps[CostModel.STEP_BUILTIN];
        full[11] = 2 * steps[CostModel.STEP_FORCE] + steps[CostModel.STEP_BUILTIN];
      }
      return full;
    }

    /**
     * The tally category per step kind, indexed by {@link CekMachine#stepKind} — including the
     * leading {@code "BStep "}. The two trailing entries cover the fused force-builtin leaves,
     * which never reach the tally path (choice fusion rejects them) but must not index out of
     * bounds if a future caller tallies a composite kind.
     */
    static final String[] TallyStrings = {
      "BStep BVar",
      "BStep BLamAbs",
      "BStep BApply",
      "BStep BConst",
      "BStep BBuiltin",
      "BStep BDelay",
      "BStep BForce",
      "BStep BConstr",
      "BStep BCase",
      "BStep BError",
      "BStep BForceBuiltin",
      "BStep BForceForceBuiltin"
    };

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof CekMachineCosts other)) {
        return false;
      }
      return startup.equals(other.startup)
          && var.equals(other.var)
          && constant.equals(other.constant)
          && lambda.equals(other.lambda)
          && delay.equals(other.delay)
          && force.equals(other.force)
          && apply.equals(other.apply)
          && builtin.equals(other.builtin)
          && constr.equals(other.constr)
          && casee.equals(other.casee)
          && Arrays.equals(stepCpu, other.stepCpu)
          && Arrays.equals(stepMem, other.stepMem);
    }

    @Override
    public int hashCode() {
      int h = startup.hashCode();
      h = 31 * h + var.hashCode();
      h = 31 * h + constant.hashCode();
      h = 31 * h + lambda.hashCode();
      h = 31 * h + delay.hashCode();
      h = 31 * h + force.hashCode();
      h = 31 * h + apply.hashCode();
      h = 31 * h + builtin.hashCode();
      h = 31 * h + constr.hashCode();
      h = 31 * h + casee.hashCode();
      h = 31 * h + Arrays.hashCode(stepCpu);
      h = 31 * h + Arrays.hashCode(stepMem);
      return h;
    }

    static CekMachineCosts load(String resource) {
      return fromObject(MiniJson.parseObject(readResource(resource)));
    }

    /**
     * Build the CEK machine costs from an already-parsed {@code cekMachineCosts} object — the same
     * shape {@link #load} parses from JSON. Shared so a model reconstructed from an on-chain flat
     * vector ({@link CostModelFromFlat}) goes through the identical mapping as the vendored JSON.
     */
    static CekMachineCosts fromObject(Map<String, Object> o) {
      ExBudget startup = budget(o, "cekStartupCost");
      ExBudget var = budget(o, "cekVarCost");
      ExBudget constant = budget(o, "cekConstCost");
      ExBudget lambda = budget(o, "cekLamCost");
      ExBudget delay = budget(o, "cekDelayCost");
      ExBudget force = budget(o, "cekForceCost");
      ExBudget apply = budget(o, "cekApplyCost");
      ExBudget builtin = budget(o, "cekBuiltinCost");
      ExBudget constr = budget(o, "cekConstrCost");
      ExBudget cas = budget(o, "cekCaseCost");
      // Canonical step-kind order: Variable=0, Lambda=1, Apply=2, Constant=3, Builtin=4,
      // Delay=5, Force=6, Constr=7, Case=8, Error=9 (which charges nothing). Slots 10 and 11 are
      // the fused force-builtin leaves: Force(Builtin) = Force + Builtin, Force(Force(Builtin)) =
      // 2 * Force + Builtin.
      long[] stepCpu =
          new long[] {
            var.cpu(),
            lambda.cpu(),
            apply.cpu(),
            constant.cpu(),
            builtin.cpu(),
            delay.cpu(),
            force.cpu(),
            constr.cpu(),
            cas.cpu(),
            0,
            force.cpu() + builtin.cpu(),
            2 * force.cpu() + builtin.cpu()
          };
      long[] stepMem =
          new long[] {
            var.memory(),
            lambda.memory(),
            apply.memory(),
            constant.memory(),
            builtin.memory(),
            delay.memory(),
            force.memory(),
            constr.memory(),
            cas.memory(),
            0,
            force.memory() + builtin.memory(),
            2 * force.memory() + builtin.memory()
          };
      return new CekMachineCosts(
          startup, var, constant, lambda, delay, force, apply, builtin, constr, cas, stepCpu,
          stepMem);
    }

    @SuppressWarnings("unchecked")
    private static ExBudget budget(Map<String, Object> o, String key) {
      Map<String, Object> b = (Map<String, Object>) o.get(key);
      long cpu = ((Number) b.get("exBudgetCPU")).longValue();
      long mem = ((Number) b.get("exBudgetMemory")).longValue();
      return new ExBudget(cpu, mem);
    }
  }

  private static String readResource(String resource) {
    return CostModelResources.read(resource);
  }
}
