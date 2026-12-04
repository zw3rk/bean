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

import java.math.BigInteger;
import java.util.List;

/**
 * Level 2b shared error surface for the CEK evaluation tiers.
 *
 * <p>Every CEK tier — the baseline {@link CekMachine} stepper ({@code runCore}), the validator
 * prefix resume ({code CekMachine.evaluateApplied}), and the compiled {@link CompiledCek} loop —
 * must fail with byte-identical exception types and messages: phase-2 validity is the exception (or
 * lack of one), so any drift between tiers is a consensus divergence. This class is the single
 * definition of every evaluation-failure message, the top-level halt check, the saturated-builtin
 * call wrapper (with its {@link CostModel.BudgetExhausted} rethrow precedence), and the
 * case-on-constant availability rules. New tiers call these factories instead of inlining their own
 * strings; the baseline loop was rewired to the same factories so the sharing is structural, not
 * aspirational. The legacy {@code step}/{@code handleReturn} stepper keeps its inline copies: it is
 * the differential oracle ({@code ReferenceCekMachineTest}), and its messages were verified
 * identical rather than rewritten.
 */
public final class CekErrors {

  private CekErrors() {}

  /** Unbound variable at de Bruijn index {@code index}. */
  public static CekMachine.CekException unboundVariable(int index) {
    return new CekMachine.CekException("Unbound variable at de Bruijn index " + index);
  }

  /** The {@code Error} term: charged (nothing) and thrown. */
  public static CekMachine.CekException errorTerm() {
    return new CekMachine.CekException("Encountered error term");
  }

  /** A halted partially-applied builtin that still expects forces or already took arguments. */
  public static CekMachine.CekException haltBuiltinArity(
      String name, int required, int got, int args) {
    return new CekMachine.CekException(
        "Builtin "
            + name
            + " requires "
            + required
            + " force(s) but got "
            + got
            + " with "
            + args
            + " arg(s)");
  }

  /** A builtin applied to a term argument before all its forces were supplied. */
  public static CekMachine.CekException applyBuiltinForces(String name, int required, int got) {
    return new CekMachine.CekException(
        "Builtin "
            + name
            + " requires "
            + required
            + " force(s) before its arguments but got "
            + got);
  }

  /** Applying a {@code (delay …)} thunk as a function. */
  public static CekMachine.CekException cannotApplyDelayed() {
    return new CekMachine.CekException(
        "Cannot apply a delayed computation to an argument (not a function)");
  }

  /** Applying a non-function value ({@code simpleName} of its class). */
  public static CekMachine.CekException cannotApplyType(String simpleName) {
    return new CekMachine.CekException("Cannot apply value of type: " + simpleName);
  }

  /** Forcing a lambda closure (only {@code (delay …)} thunks force). */
  public static CekMachine.CekException cannotForceLambda() {
    return new CekMachine.CekException(
        "Cannot force a lambda — only delayed computations can be forced");
  }

  /** Forcing a builtin application that expects no further force. */
  public static CekMachine.CekException cannotForceBuiltin(
      String name, int required, int applied, int args) {
    return new CekMachine.CekException(
        "Builtin "
            + name
            + " expects no further force ("
            + required
            + " required, "
            + applied
            + " applied, "
            + args
            + " arg(s) collected)");
  }

  /** Forcing a non-delayable value. */
  public static CekMachine.CekException cannotForceType(String simpleName) {
    return new CekMachine.CekException("Cannot force value of type: " + simpleName);
  }

  /** {@code case} found no branch for the scrutinee tag. */
  public static CekMachine.CekException caseNoBranch(BigInteger tag) {
    return new CekMachine.CekException("Case: no branch for constr tag " + tag);
  }

  /** {@code case} on a builtin constant below vanRossem (PV11). */
  public static CekMachine.CekException caseConstUnsupported() {
    return new CekMachine.CekException(
        "'case' on values of built-in types is not supported in protocol version "
            + "< 11 (vanRossem)");
  }

  /** {@code case} on a value that is neither a constructor nor a case-able constant. */
  public static CekMachine.CekException caseScrutinee(String simpleName) {
    return new CekMachine.CekException("Case scrutinee must be a constructor, got: " + simpleName);
  }

  /** More branches than the reflected constant type has constructors. */
  public static CekMachine.CekException caseBranchCount(int branches, int maxCtors) {
    return new CekMachine.CekException(
        "Case: " + branches + " branches for a " + maxCtors + "-constructor type");
  }

  /** Reflected constructor tag outside the branch range. */
  public static CekMachine.CekException caseTagOutOfRange(BigInteger tag, int branches) {
    return new CekMachine.CekException(
        "Case: constructor tag " + tag + " out of range for " + branches + " branches");
  }

  /** A builtin the denotation does not implement. */
  public static CekMachine.CekException builtinNotImplemented(String name) {
    return new CekMachine.CekException("Builtin not implemented: " + name);
  }

  /** A builtin denotation failure (never masks budget exhaustion; see {@link #callSaturated}). */
  public static CekMachine.CekException builtinFailed(String name, String message) {
    return new CekMachine.CekException("Builtin " + name + " failed: " + message);
  }

  /** A saturated builtin called with a non-constant argument. */
  public static CekMachine.CekException builtinArgMustBeConst(String simpleName) {
    return new CekMachine.CekException("Builtin argument must be a constant, got " + simpleName);
  }

  /** {@code ifThenElse} applied to a non-boolean condition. */
  public static CekMachine.CekException ifCondMustBeBool() {
    return new CekMachine.CekException("ifThenElse condition must be BoolValue");
  }

  /**
   * The fail-closed backstop every tier runs when its continuation is empty: a halted value that is
   * a partially-applied builtin still expecting forces (or already holding arguments) is an
   * evaluation error, never a result. Unreachable for well-forced programs — the force/apply checks
   * fire first — but kept as the enforcement point the force sites assume.
   */
  public static void checkHalt(CekMachine.CekValue value) {
    if (value instanceof CekMachine.CekValue.BuiltinApp app) {
      checkHaltBuiltin(app);
    }
  }

  private static void checkHaltBuiltin(CekMachine.CekValue.BuiltinApp app) {
    var b = app.builtin();
    var args = app.args();
    int f = app.forces();
    int req = CekMachine.requiredForceCount(b);
    if (f > req || (!args.isEmpty() && f < req)) {
      throw haltBuiltinArity(b.name(), req, f, args.size());
    }
  }

  /**
   * Evaluate a saturated builtin application with the baseline's exact failure mapping: {@link
   * PrefixTemplate.LogCapExceeded} (prefix recording abort) and {@link CostModel.BudgetExhausted}
   * propagate untouched, an unimplemented builtin becomes {@link #builtinNotImplemented}, and any
   * other {@link RuntimeException} becomes {@link #builtinFailed}. The mapping itself lives in
   * {@code CekMachine.evalSaturated}, so this stays a direct delegation — catching here as well
   * would apply it twice.
   */
  public static CekMachine.CekValue callSaturated(
      UplcAst.BuiltinFunction builtin,
      CekMachine.BuiltinArgs prefix,
      CekMachine.CekValue last,
      CostModel costModel,
      CekMachine.SaturatedArgs scratch) {
    return CekMachine.evalSaturated(builtin, prefix, last, costModel, scratch);
  }

  /**
   * Whether {@code case} on a <em>builtin constant</em> is available — upstream's {@code
   * ?cekCaserBuiltin} being {@code CaserBuiltin caseBuiltin} rather than {@code
   * unavailableCaserBuiltin}. Keyed on the builtin-semantics variant exactly as the baseline
   * machine: "caser available" ⟺ variant D, E, F or G (PV11+); A/B/C have no caser.
   */
  public static boolean caseOnConstantsAvailable(CostModel costModel) {
    CostModelFromFlat.CostModelTemplate variant =
        costModel != null
            ? costModel.semanticsVariant()
            : CostModelFromFlat.CostModelTemplate.VARIANT_E;
    return switch (variant) {
      case VARIANT_D, VARIANT_E -> true;
      case VARIANT_F, VARIANT_G -> true;
      case VARIANT_A, VARIANT_B, VARIANT_C -> false;
    };
  }

  /** plutus {@code dijkstraPV} ({@code PlutusLedgerApi/Common/ProtocolVersions.hs:90-91}). */
  private static final int DIJKSTRA_PV = 12;

  /**
   * Whether {@code case} on a {@code Data} constant is available: only under plutus 1.71+, at
   * protocol version 12+, for a program declaring Plutus Core 1.2.0+. 1.73 keeps the 1.2.0 caser
   * ({@code defaultCaserBuiltinFor} is unchanged). Without parameters (the bare conformance path)
   * the caser has no Data arm.
   */
  public static boolean caseOnDataAvailable(CekMachine.MachineParameters parameters) {
    if (parameters == null) {
      return false;
    }
    boolean dijkstraRelease =
        parameters.rules() == PlutusRules.DIJKSTRA_1_71 || parameters.rules().isDijkstra173();
    return dijkstraRelease
        && parameters.protocolMajor() >= DIJKSTRA_PV
        && atLeast(parameters.programVersion(), UplcAst.Version.V1_2_0);
  }

  /** {@code version >= floor} in plutus's {@code Ord Version} (major, then minor, then patch). */
  private static boolean atLeast(UplcAst.Version version, UplcAst.Version floor) {
    if (version.major() != floor.major()) {
      return version.major() > floor.major();
    }
    if (version.minor() != floor.minor()) {
      return version.minor() > floor.minor();
    }
    return version.patch() >= floor.patch();
  }

  /**
   * A builtin constant reflected as a constructor for case-on-constants: its constructor {@code
   * tag}, the field values to apply the branch to, and the type's constructor count ({@code -1} =
   * unbounded, for Integer). Moved here from the baseline machine so every tier reflects through
   * the same mapping.
   */
  public record ConstCase(BigInteger tag, List<CekMachine.CekValue> fields, int maxCtors) {}

  /**
   * Reflect a builtin constant as a constructor (UPLC 1.1.0 case-on-constants): Bool False/True →
   * tag 0/1; Unit → 0; Integer i → i (unbounded); a pair → tag 0 with [fst, snd]; a list → cons
   * (tag 0, [head, tail]) or nil (tag 1); when {@code dataAvailable}, a {@code Data.Constr} → its
   * tag (unbounded) with one argument, its fields as a {@code (list data)}. Other constant types
   * are not case-able → {@code null}.
   */
  public static ConstCase reflectConstForCase(UplcAst.Const c, boolean dataAvailable) {
    return switch (c) {
      case UplcAst.Const.DataValue dv when dataAvailable -> {
        if (DataNodes.classify(dv) != 1) {
          yield null;
        }
        UplcAst.Const.ProtoPair constr = DataNodes.unConstr(dv);
        BigInteger tag = ((UplcAst.Const.IntegerValue) constr.fst()).value();
        List<UplcAst.Const> args = ((UplcAst.Const.ProtoList) constr.snd()).elements();
        yield new ConstCase(
            tag,
            List.of(
                new CekMachine.CekValue.Con(new UplcAst.Const.ProtoList(UplcAst.Type.DATA, args))),
            -1);
      }
      case UplcAst.Const.BoolValue(boolean b) ->
          new ConstCase(b ? BigInteger.ONE : BigInteger.ZERO, List.of(), 2);
      case UplcAst.Const.UnitValue() -> new ConstCase(BigInteger.ZERO, List.of(), 1);
      case UplcAst.Const.IntegerValue(var n) -> new ConstCase(n, List.of(), -1);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          new ConstCase(
              BigInteger.ZERO,
              List.of(new CekMachine.CekValue.Con(fst), new CekMachine.CekValue.Con(snd)),
              1);
      case UplcAst.Const.ProtoList(var elementType, var elems) ->
          elems.isEmpty()
              ? new ConstCase(BigInteger.ONE, List.of(), 2)
              : new ConstCase(
                  BigInteger.ZERO,
                  List.of(
                      new CekMachine.CekValue.Con(elems.get(0)),
                      new CekMachine.CekValue.Con(
                          new UplcAst.Const.ProtoList(
                              elementType, elems.subList(1, elems.size())))),
                  2);
      default -> null;
    };
  }
}
