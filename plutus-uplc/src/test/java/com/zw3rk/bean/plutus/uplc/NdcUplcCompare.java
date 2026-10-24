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
import java.util.Optional;

/**
 * The comparison and classification rules of the NDC {@code uplc-conformance} runner, as pure
 * functions.
 *
 * <ul>
 *   <li>{@link #equal(UplcAst.Term, UplcAst.Term)}: structural equality of two terms, modulo the
 *       names of binders. Both sides must be in de Bruijn form. Constants compare by value (byte
 *       arrays by content, list and array element types included, {@code Data} by structure), never
 *       by a printed string.
 *   <li>{@link #discharge(CekMachine.CekValue)}: the term a result value reads back as (plutus
 *       {@code dischargeCekValue}), so that it can be compared with the golden term.
 *   <li>{@link #classifyParse} / {@link #classifyEvaluation}: which of the scenario's outcome
 *       classes an exception stands for. An exception of any other kind stands for none: the row is
 *       a runner failure, never mapped to an expected class.
 * </ul>
 */
final class NdcUplcCompare {

  private NdcUplcCompare() {}

  /** The scenario's outcome classes (the strings of the reference report). */
  static final String SUCCESS = "success";

  static final String PARSE_ERROR = "parse error";
  static final String EVALUATION_FAILURE = "evaluation failure";
  static final String OUT_OF_BUDGET = "out of budget";

  /**
   * The program was refused before it ran, because its Plutus Core version or one of its builtins
   * is not available to the script's Plutus language at its protocol version. Upstream raises this
   * from {@code mkTermToEvaluate} ({@code PlutusLedgerApi/Common/Eval.hs:118-121}) and the ledger
   * treats it as a failed script, i.e. an evaluation failure.
   */
  static final class GateFailure extends RuntimeException {
    GateFailure(String message) {
      super(message);
    }
  }

  /**
   * The outcome class of an exception thrown by the textual parser (or the de Bruijn conversion):
   * {@link IllegalArgumentException} is a parse error. Anything else is not a class.
   */
  static Optional<String> classifyParse(Throwable t) {
    return t instanceof IllegalArgumentException ? Optional.of(PARSE_ERROR) : Optional.empty();
  }

  /**
   * The outcome class of an exception thrown while a program is checked for availability and
   * evaluated: {@link CostModel.BudgetExhausted} is out of budget, {@link CekMachine.CekException}
   * and {@link GateFailure} are evaluation failures. Anything else (an {@link
   * IllegalArgumentException} here is <em>not</em> a parse error) is not a class.
   */
  static Optional<String> classifyEvaluation(Throwable t) {
    if (t instanceof CostModel.BudgetExhausted) {
      return Optional.of(OUT_OF_BUDGET);
    }
    if (t instanceof CekMachine.CekException || t instanceof GateFailure) {
      return Optional.of(EVALUATION_FAILURE);
    }
    return Optional.empty();
  }

  // ── reading a value back as a term ──────────────────────────────────────

  /**
   * The closed term a result value stands for. A closure is read back with its environment
   * substituted, as plutus does; a partially applied builtin as the builtin, forced as often as it
   * was, applied to its arguments.
   */
  static UplcAst.Term discharge(CekMachine.CekValue value) {
    return switch (value) {
      case CekMachine.CekValue.Con(var c) -> new UplcAst.Term.Constant(c);
      case CekMachine.CekValue.Delayed(var body, var env, var fromDelay) -> {
        UplcAst.Term t = substitute(body, env, 0);
        yield fromDelay ? new UplcAst.Term.Delay(t) : t;
      }
      case CekMachine.CekValue.BuiltinApp(var b, var args, var forces) -> {
        UplcAst.Term t = new UplcAst.Term.Builtin(b.index());
        for (int i = 0; i < forces; i++) {
          t = new UplcAst.Term.Force(t);
        }
        for (CekMachine.CekValue a : args) {
          t = new UplcAst.Term.Apply(t, discharge(a));
        }
        yield t;
      }
      case CekMachine.CekValue.ConstrApp(var tag, var args) ->
          new UplcAst.Term.Constr(tag, args.stream().map(NdcUplcCompare::discharge).toList());
    };
  }

  /**
   * {@code term} with every variable that points past its {@code depth} local binders replaced by
   * the (discharged, hence closed) value {@code env} holds for it.
   */
  private static UplcAst.Term substitute(
      UplcAst.Term term, CekMachine.CekEnvironment env, int depth) {
    return switch (term) {
      case UplcAst.Term.Variable(var name) -> {
        int index = name.deBruijnIndex();
        if (index <= depth || env == null) {
          yield term;
        }
        CekMachine.CekValue bound = env.lookup(index - depth);
        yield bound == null ? term : discharge(bound);
      }
      case UplcAst.Term.Lambda(var name, var body) ->
          new UplcAst.Term.Lambda(name, substitute(body, env, depth + 1));
      case UplcAst.Term.Apply(var f, var a) ->
          new UplcAst.Term.Apply(substitute(f, env, depth), substitute(a, env, depth));
      case UplcAst.Term.Delay(var body) -> new UplcAst.Term.Delay(substitute(body, env, depth));
      case UplcAst.Term.Force(var body) -> new UplcAst.Term.Force(substitute(body, env, depth));
      case UplcAst.Term.Constr(var tag, var fields) ->
          new UplcAst.Term.Constr(
              tag, fields.stream().map(f -> substitute(f, env, depth)).toList());
      case UplcAst.Term.Case(var scrutinee, var branches) ->
          new UplcAst.Term.Case(
              substitute(scrutinee, env, depth),
              branches.stream()
                  .map(
                      b ->
                          new UplcAst.Term.Branch(
                              b.constrTag(),
                              b.bindings(),
                              substitute(b.body(), env, depth + b.bindings().size())))
                  .toList());
      case UplcAst.Term.Constant c -> c;
      case UplcAst.Term.Builtin b -> b;
      case UplcAst.Term.Error e -> e;
    };
  }

  // ── structural equality ─────────────────────────────────────────────────

  /**
   * Whether two de Bruijn terms are the same term. Names of binders are ignored (variables are
   * their indices); everything else must be equal.
   */
  static boolean equal(UplcAst.Term a, UplcAst.Term b) {
    return switch (a) {
      case UplcAst.Term.Variable(var x) ->
          b instanceof UplcAst.Term.Variable(var y) && x.deBruijnIndex() == y.deBruijnIndex();
      case UplcAst.Term.Lambda(var n, var body) ->
          b instanceof UplcAst.Term.Lambda(var m, var other) && equal(body, other);
      case UplcAst.Term.Apply(var f, var x) ->
          b instanceof UplcAst.Term.Apply(var g, var y) && equal(f, g) && equal(x, y);
      case UplcAst.Term.Constant(var c) -> b instanceof UplcAst.Term.Constant(var d) && equal(c, d);
      case UplcAst.Term.Builtin(var i) -> b instanceof UplcAst.Term.Builtin(var j) && i == j;
      case UplcAst.Term.Delay(var x) -> b instanceof UplcAst.Term.Delay(var y) && equal(x, y);
      case UplcAst.Term.Force(var x) -> b instanceof UplcAst.Term.Force(var y) && equal(x, y);
      case UplcAst.Term.Error e -> b instanceof UplcAst.Term.Error;
      case UplcAst.Term.Constr(var t, var fs) ->
          b instanceof UplcAst.Term.Constr(var u, var gs) && t.equals(u) && equalTerms(fs, gs);
      case UplcAst.Term.Case(var s, var bs) ->
          b instanceof UplcAst.Term.Case(var r, var cs) && equal(s, r) && equalBranches(bs, cs);
    };
  }

  private static boolean equalTerms(List<UplcAst.Term> a, List<UplcAst.Term> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!equal(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean equalBranches(List<UplcAst.Term.Branch> a, List<UplcAst.Term.Branch> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      UplcAst.Term.Branch x = a.get(i);
      UplcAst.Term.Branch y = b.get(i);
      if (x.constrTag() != y.constrTag()
          || x.bindings().size() != y.bindings().size()
          || !equal(x.body(), y.body())) {
        return false;
      }
    }
    return true;
  }

  /** Whether two constants are equal: same type (element types included) and same value. */
  static boolean equal(UplcAst.Const a, UplcAst.Const b) {
    return switch (a) {
      case UplcAst.Const.IntegerValue(var x) ->
          b instanceof UplcAst.Const.IntegerValue(var y) && x.equals(y);
      case UplcAst.Const.ByteStringValue(var x) ->
          b instanceof UplcAst.Const.ByteStringValue(var y) && Arrays.equals(x, y);
      case UplcAst.Const.StringValue(var x) ->
          b instanceof UplcAst.Const.StringValue(var y) && x.equals(y);
      case UplcAst.Const.UnitValue u -> b instanceof UplcAst.Const.UnitValue;
      case UplcAst.Const.BoolValue(var x) -> b instanceof UplcAst.Const.BoolValue(var y) && x == y;
      case UplcAst.Const.DataValue(var x) ->
          b instanceof UplcAst.Const.DataValue(var y) && dataEqual(x, y);
      case UplcAst.Const.Bls12_381_G1_Element(var x) ->
          b instanceof UplcAst.Const.Bls12_381_G1_Element(var y) && Arrays.equals(x, y);
      case UplcAst.Const.Bls12_381_G2_Element(var x) ->
          b instanceof UplcAst.Const.Bls12_381_G2_Element(var y) && Arrays.equals(x, y);
      case UplcAst.Const.Bls12_381_MlResult(var x) ->
          b instanceof UplcAst.Const.Bls12_381_MlResult(var y) && Arrays.equals(x, y);
      case UplcAst.Const.ProtoList(var t, var xs) ->
          b instanceof UplcAst.Const.ProtoList(var u, var ys)
              && sameType(t, u)
              && equalConsts(xs, ys);
      case UplcAst.Const.ProtoArray(var t, var xs) ->
          b instanceof UplcAst.Const.ProtoArray(var u, var ys)
              && sameType(t, u)
              && equalConsts(xs, ys);
      case UplcAst.Const.ProtoPair(var f, var s) ->
          b instanceof UplcAst.Const.ProtoPair(var g, var t) && equal(f, g) && equal(s, t);
      case UplcAst.Const.ValueValue(var x) ->
          b instanceof UplcAst.Const.ValueValue(var y) && x.equals(y);
    };
  }

  /** Element types are part of a list's or array's identity; an absent type matches only absent. */
  private static boolean sameType(UplcAst.Type a, UplcAst.Type b) {
    return a == null ? b == null : a.equals(b);
  }

  private static boolean equalConsts(List<UplcAst.Const> a, List<UplcAst.Const> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!equal(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether two {@code Data} CBOR encodings are the same {@code Data} value: byte-identical, or the
   * same constructor / map / list / integer / bytestring shape with equal parts (so a definite and
   * an indefinite encoding of one list are equal, as {@code Data} values are).
   */
  static boolean dataEqual(byte[] a, byte[] b) {
    if (Arrays.equals(a, b)) {
      return true;
    }
    try {
      int kind = BuiltinCbor.classifyData(a);
      if (kind != BuiltinCbor.classifyData(b)) {
        return false;
      }
      return switch (kind) {
        case 1 -> equal(BuiltinCbor.decodeCborConstr(a), BuiltinCbor.decodeCborConstr(b));
        case 2 -> equal(BuiltinCbor.decodeCborMap(a), BuiltinCbor.decodeCborMap(b));
        case 3 -> equal(BuiltinCbor.decodeCborList(a), BuiltinCbor.decodeCborList(b));
        case 4 -> BuiltinCbor.decodeCborInteger(a).equals(BuiltinCbor.decodeCborInteger(b));
        case 5 ->
            Arrays.equals(BuiltinCbor.decodeCborByteString(a), BuiltinCbor.decodeCborByteString(b));
        default -> false;
      };
    } catch (RuntimeException e) {
      // A malformed Data cannot be shown equal to anything but itself, and itself was byte-checked.
      return false;
    }
  }
}
