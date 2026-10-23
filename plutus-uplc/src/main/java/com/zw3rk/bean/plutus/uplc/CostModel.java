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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
 * ExBudget)} installs the machine / builtin halves reconstructed from the on-chain {@code
 * cost_models} vector (A4). Variant-E <em>is</em> the PV11 PlutusV3 shape, so the deployed path is
 * byte-identical to the default on the current protocol version — conformance is unaffected.
 *
 * <p>This mirrors Plutus's CEK <em>counting</em> mode (the default, {@code new CostModel()}): the
 * budget accumulates with no ceiling (the conformance goldens record total spend). On-chain
 * <em>restricting</em> mode ({@code new CostModel(limit)}) caps the spend at a transaction-supplied
 * budget — the redeemer's declared {@code exUnits} — and aborts with {@link BudgetExhausted} the
 * moment either dimension exceeds the limit, exactly as the node fails a script that overruns its
 * declared budget.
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

  // ── Accumulator ─────────────────────────────────────────────────────────

  private ExBudget budget = ExBudget.ZERO;

  /** The restricting ceiling, or {@code null} for unbounded (counting) mode. */
  private final ExBudget ceiling;

  /**
   * The CEK machine step costs this instance charges — defaults to the static variant-E {@link
   * #MACHINE} (so the no-arg / ceiling-only constructors are byte-identical to before A4), but can
   * be overridden with the deployed per-protocol-version model via {@link
   * #CostModel(CostModelFromFlat.CostModelParts, ExBudget)}.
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
   * CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}) so variant-sensitive denotations —
   * currently only {@code consByteString} (wrap mod 256 under PlutusV1/V2 vs strict under PlutusV3)
   * — match the chain. The cost-function <em>shape</em> still comes from {@link #builtins} / {@link
   * #machine}; this field carries only the semantics signal the {@link CekMachine} threads to
   * {@link Builtins#evaluateBuiltin(UplcAst.BuiltinFunction, java.util.List,
   * CostModelFromFlat.CostModelTemplate)}.
   */
  private final CostModelFromFlat.CostModelTemplate variant;

  /**
   * Per-category budget tally (machine-step kind / builtin / startup), or {@code null} when
   * disabled. Enabled with {@code -Dcardano.bean.cek.tally=true} for cost-divergence diagnosis — it
   * mirrors the reference CEK's {@code TallyingSt} so a per-category diff against the canonical
   * evaluator localises a budget drift to a specific builtin or step kind. Zero overhead when off.
   */
  private final java.util.Map<String, ExBudget> tally =
      Boolean.getBoolean("cardano.bean.cek.tally") ? new java.util.LinkedHashMap<>() : null;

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
   * (reconstructed from the on-chain {@code cost_models} vector via {@link #fromFlatList}) instead
   * of the static variant-E defaults; the budget is bounded by {@code ceiling} exactly as the
   * default restricting constructor. When the active protocol parameters carry no cost model the
   * caller falls back to {@link #CostModel(ExBudget)} — byte-identical to today's behaviour and to
   * the conformance oracle (variant-E <em>is</em> the PV11 PlutusV3 shape).
   *
   * @param parts the reconstructed CEK machine costs + per-builtin cost functions
   * @param ceiling the restricting ceiling (the redeemer's declared {@code exUnits}), or {@code
   *     null} for counting mode
   */
  public CostModel(CostModelFromFlat.CostModelParts parts, ExBudget ceiling) {
    this(ceiling, parts.machine(), parts.builtins(), CostModelFromFlat.CostModelTemplate.VARIANT_E);
  }

  /**
   * As {@link #CostModel(CostModelFromFlat.CostModelParts, ExBudget)}, but recording the
   * builtin-<em>semantics</em> {@code variant} the script is evaluated under (the deployed phase-2
   * path's PV-keyed variant). The cost-function shape still comes from {@code parts}; {@code
   * variant} only selects variant-sensitive denotations (currently {@code consByteString}).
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

  /** The shared delegating constructor: install the (possibly deployed) model halves + ceiling. */
  private CostModel(
      ExBudget ceiling,
      CekMachineCosts machine,
      BuiltinCostModel builtins,
      CostModelFromFlat.CostModelTemplate variant) {
    this.ceiling = ceiling;
    this.machine = machine;
    this.builtins = builtins;
    this.variant = variant;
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
   * Build a usable cost model from an on-chain flat {@code cost_models} vector for {@code
   * language}.
   *
   * <p>The on-chain Conway {@code cost_models} field is a map {@code {language_id -> [Int64]}}
   * whose value is an ordered, unnamed list of cost-model parameter values; this reconstructs the
   * CEK machine costs + per-builtin cost functions by zipping it with the canonical param order
   * (A2) and folding it back into the vendored cost-model shape. See {@link CostModelFromFlat} for
   * the full mapping (truncation/surplus rules, the template-shape subtlety). This is the A4 entry
   * point — the consensus-correct model for evaluating a script under a given deployed protocol
   * version.
   *
   * @param language the on-chain Plutus language (selects param order + structural shape)
   * @param flatValues the on-chain ordered parameter values (defensively copied)
   * @return the reconstructed CEK machine costs + per-builtin cost functions
   */
  public static CostModelFromFlat.CostModelParts fromFlatList(
      CostModelParamOrder.PlutusLanguage language, long[] flatValues) {
    return CostModelFromFlat.fromFlatList(language, flatValues);
  }

  /**
   * As {@link #fromFlatList(CostModelParamOrder.PlutusLanguage, long[])}, but folding the flat
   * vector onto an explicit structural {@code template} (G4). PlutusV1/V2's cost-function shape is
   * protocol-version dependent (variant A/B/D — see {@link CostModelFromFlat.CostModelTemplate});
   * the caller selects it with {@link CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}.
   * The flat vector carries only coefficients, so the same vector reconstructs correctly under
   * whichever variant the deployed protocol version dictates — with no {@code maxBound} padding of
   * the legacy integer-division leaves that the variant-E template lacked.
   */
  public static CostModelFromFlat.CostModelParts fromFlatList(
      CostModelParamOrder.PlutusLanguage language,
      long[] flatValues,
      CostModelFromFlat.CostModelTemplate template) {
    return CostModelFromFlat.fromFlatList(language, flatValues, template);
  }

  /**
   * Add {@code delta} to the running budget; in restricting mode, abort if either CPU or memory now
   * exceeds the ceiling (the node fails on either).
   */
  private void charge(ExBudget delta) {
    budget = budget.add(delta);
    if (ceiling != null && (budget.cpu() > ceiling.cpu() || budget.memory() > ceiling.memory())) {
      throw new BudgetExhausted(budget, ceiling);
    }
  }

  /** Charge the one-time machine startup cost. Called once before evaluation. */
  public void chargeStartup() {
    ExBudget delta = machine.startup();
    tally("BStartup", delta);
    charge(delta);
  }

  /**
   * Add the CEK step cost for computing a term node. {@code Error} spends nothing — the reference
   * machine throws without charging (it is not a reducible step).
   */
  public void addTermCost(UplcAst.Term term) {
    ExBudget delta = machine.stepCost(term);
    if (tally != null) {
      tally("BStep " + stepCategory(term), delta);
    }
    charge(delta);
  }

  /**
   * Add the cost of a saturated builtin application from its argument sizes, measured under this
   * model's builtin-semantics variant (so pre-vanRossem string builtins are costed by character
   * count — see {@link BuiltinCostModel#cost(UplcAst.BuiltinFunction, List,
   * CostModelFromFlat.CostModelTemplate)}).
   */
  public void addBuiltinCost(UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
    ExBudget delta = builtins.cost(builtin, args, variant);
    if (tally != null) {
      tally("BBuiltinApp " + builtin, delta);
    }
    charge(delta);
  }

  /** Accumulate {@code delta} under {@code category} when the tally is enabled (else no-op). */
  private void tally(String category, ExBudget delta) {
    if (tally != null) {
      tally.merge(category, delta, ExBudget::add);
    }
  }

  /** The reference CEK's step-kind name for a term node (matches the canonical {@code BStep …}). */
  private static String stepCategory(UplcAst.Term term) {
    return switch (term) {
      case UplcAst.Term.Variable ignored -> "BVar";
      case UplcAst.Term.Lambda ignored -> "BLamAbs";
      case UplcAst.Term.Apply ignored -> "BApply";
      case UplcAst.Term.Constant ignored -> "BConst";
      case UplcAst.Term.Builtin ignored -> "BBuiltin";
      case UplcAst.Term.Delay ignored -> "BDelay";
      case UplcAst.Term.Force ignored -> "BForce";
      case UplcAst.Term.Constr ignored -> "BConstr";
      case UplcAst.Term.Case ignored -> "BCase";
      case UplcAst.Term.Error ignored -> "BError";
    };
  }

  /**
   * The per-category budget tally, or {@code null} unless {@code -Dcardano.bean.cek.tally=true}.
   */
  public java.util.Map<String, ExBudget> tallyByCategory() {
    return tally;
  }

  /** The total accumulated execution budget so far. */
  public ExBudget total() {
    return budget;
  }

  /** Reset the budget to zero. */
  public void reset() {
    budget = ExBudget.ZERO;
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
      ExBudget casee) {

    /** The machine cost for computing a given term node. */
    ExBudget stepCost(UplcAst.Term term) {
      return switch (term) {
        case UplcAst.Term.Variable ignored -> var;
        case UplcAst.Term.Lambda ignored -> lambda;
        case UplcAst.Term.Apply ignored -> apply;
        case UplcAst.Term.Constant ignored -> constant;
        case UplcAst.Term.Builtin ignored -> builtin;
        case UplcAst.Term.Delay ignored -> delay;
        case UplcAst.Term.Force ignored -> force;
        case UplcAst.Term.Error ignored -> ExBudget.ZERO; // no spend on error
        case UplcAst.Term.Constr ignored -> constr;
        case UplcAst.Term.Case ignored -> casee;
      };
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
      return new CekMachineCosts(
          budget(o, "cekStartupCost"), budget(o, "cekVarCost"),
          budget(o, "cekConstCost"), budget(o, "cekLamCost"),
          budget(o, "cekDelayCost"), budget(o, "cekForceCost"),
          budget(o, "cekApplyCost"), budget(o, "cekBuiltinCost"),
          budget(o, "cekConstrCost"), budget(o, "cekCaseCost"));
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
    try (InputStream in = CostModel.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("cost-model resource not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException ex) {
      throw new IllegalStateException("failed to read cost-model resource " + resource, ex);
    }
  }
}
