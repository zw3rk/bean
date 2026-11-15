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
  static final String PARSE_DECODE_ERROR = "parse/decode error";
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
      case CekMachine.CekValue.NodeClosure(var body, var env, var fromDelay) ->
          throw new IllegalStateException("compiled closures do not discharge to terms");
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
      case UplcAst.Const.DataValue x ->
          b instanceof UplcAst.Const.DataValue y && dataEqual(x.cbor(), y.cbor());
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

  /**
   * Formats a resolved UPLC program in the canonical {@code uplc} text syntax used by the {@code
   * uplc-conformance} schema and {@code expectations.json}.
   */
  static String formatProgram(UplcAst.Version version, UplcAst.Term term) {
    StringBuilder sb = new StringBuilder(128);
    sb.append("(program ")
        .append(version.major())
        .append('.')
        .append(version.minor())
        .append('.')
        .append(version.patch())
        .append(' ');
    formatTerm(term, 0, sb);
    sb.append(')');
    return sb.toString();
  }

  private static void formatTerm(UplcAst.Term t, int depth, StringBuilder sb) {
    switch (t) {
      case UplcAst.Term.Variable(var name) -> sb.append("i-").append(depth - name.deBruijnIndex());
      case UplcAst.Term.Lambda(_, var body) -> {
        sb.append("(lam i-").append(depth).append(' ');
        formatTerm(body, depth + 1, sb);
        sb.append(')');
      }
      case UplcAst.Term.Apply(var fn, var arg) -> {
        sb.append('[');
        formatTerm(fn, depth, sb);
        sb.append(' ');
        formatTerm(arg, depth, sb);
        sb.append(']');
      }
      case UplcAst.Term.Delay(var body) -> {
        sb.append("(delay ");
        formatTerm(body, depth, sb);
        sb.append(')');
      }
      case UplcAst.Term.Force(var body) -> {
        sb.append("(force ");
        formatTerm(body, depth, sb);
        sb.append(')');
      }
      case UplcAst.Term.Constant(var c) -> {
        sb.append("(con ");
        formatType(typeOf(c), sb);
        sb.append(' ');
        formatConst(c, true, sb);
        sb.append(')');
      }
      case UplcAst.Term.Builtin(var idx) ->
          sb.append("(builtin ")
              .append(BuiltinNames.of(UplcAst.BuiltinFunction.byIndex(idx)))
              .append(')');
      case UplcAst.Term.Error() -> sb.append("(error)");
      case UplcAst.Term.Constr(var tag, var fields) -> {
        sb.append("(constr ").append(tag);
        for (UplcAst.Term f : fields) {
          sb.append(' ');
          formatTerm(f, depth, sb);
        }
        sb.append(')');
      }
      case UplcAst.Term.Case(var scrut, var branches) -> {
        sb.append("(case ");
        formatTerm(scrut, depth, sb);
        for (UplcAst.Term.Branch b : branches) {
          sb.append(' ');
          formatTerm(b.body(), depth + b.bindings().size(), sb);
        }
        sb.append(')');
      }
    }
  }

  private static UplcAst.Type typeOf(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue _ -> UplcAst.Type.INTEGER;
      case UplcAst.Const.ByteStringValue _ -> UplcAst.Type.BYTESTRING;
      case UplcAst.Const.StringValue _ -> UplcAst.Type.STRING;
      case UplcAst.Const.UnitValue _ -> UplcAst.Type.UNIT;
      case UplcAst.Const.BoolValue _ -> UplcAst.Type.BOOL;
      case UplcAst.Const.DataValue _ -> UplcAst.Type.DATA;
      case UplcAst.Const.ProtoList(var elemType, _) -> new UplcAst.Type.ListOf(elemType);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          new UplcAst.Type.PairOf(typeOf(fst), typeOf(snd));
      case UplcAst.Const.ProtoArray(var elemType, _) -> new UplcAst.Type.ArrayOf(elemType);
      case UplcAst.Const.Bls12_381_G1_Element _ -> UplcAst.Type.BLS12_381_G1_ELEMENT;
      case UplcAst.Const.Bls12_381_G2_Element _ -> UplcAst.Type.BLS12_381_G2_ELEMENT;
      case UplcAst.Const.Bls12_381_MlResult _ -> UplcAst.Type.BLS12_381_ML_RESULT;
      case UplcAst.Const.ValueValue _ -> UplcAst.Type.VALUE;
    };
  }

  private static void formatType(UplcAst.Type type, StringBuilder sb) {
    switch (type) {
      case UplcAst.Type.Ground ground -> sb.append(ground);
      case UplcAst.Type.ListOf(var element) -> {
        sb.append("(list ");
        formatType(element, sb);
        sb.append(')');
      }
      case UplcAst.Type.ArrayOf(var element) -> {
        sb.append("(array ");
        formatType(element, sb);
        sb.append(')');
      }
      case UplcAst.Type.PairOf(var first, var second) -> {
        sb.append("(pair ");
        formatType(first, sb);
        sb.append(' ');
        formatType(second, sb);
        sb.append(')');
      }
    }
  }

  private static void formatConst(UplcAst.Const c, boolean topLevel, StringBuilder sb) {
    switch (c) {
      case UplcAst.Const.IntegerValue(var v) -> sb.append(v);
      case UplcAst.Const.ByteStringValue(var bytes) -> {
        sb.append('#');
        for (byte b : bytes) {
          sb.append(String.format("%02x", b & 0xff));
        }
      }
      case UplcAst.Const.StringValue(var v) -> {
        sb.append('"');
        for (int i = 0; i < v.length(); i++) {
          char ch = v.charAt(i);
          switch (ch) {
            case '"' -> sb.append("\\\"");
            case '\\' -> sb.append("\\\\");
            case '\u0007' -> sb.append("\\a");
            case '\b' -> sb.append("\\b");
            case '\f' -> sb.append("\\f");
            case '\n' -> sb.append("\\n");
            case '\r' -> sb.append("\\r");
            case '\t' -> sb.append("\\t");
            case '\u000b' -> sb.append("\\v");
            case '\u007f' -> sb.append("\\DEL");
            default -> {
              if (ch < 0x20) {
                sb.append('\\').append((int) ch);
              } else {
                sb.append(ch);
              }
            }
          }
        }
        sb.append('"');
      }
      case UplcAst.Const.UnitValue() -> sb.append("()");
      case UplcAst.Const.BoolValue(var v) -> sb.append(v ? "True" : "False");
      case UplcAst.Const.DataValue dv -> {
        byte[] cbor = dv.cbor();
        if (topLevel) {
          sb.append('(');
        }
        formatData(cbor, sb);
        if (topLevel) {
          sb.append(')');
        }
      }
      case UplcAst.Const.ProtoList(_, var elems) -> {
        sb.append('[');
        for (int i = 0; i < elems.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          formatConst(elems.get(i), false, sb);
        }
        sb.append(']');
      }
      case UplcAst.Const.ProtoPair(var fst, var snd) -> {
        sb.append('(');
        formatConst(fst, false, sb);
        sb.append(", ");
        formatConst(snd, false, sb);
        sb.append(')');
      }
      case UplcAst.Const.ProtoArray(_, var elems) -> {
        sb.append('[');
        for (int i = 0; i < elems.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          formatConst(elems.get(i), false, sb);
        }
        sb.append(']');
      }
      case UplcAst.Const.Bls12_381_G1_Element(var bytes) -> {
        sb.append("0x");
        for (byte b : bytes) {
          sb.append(String.format("%02x", b & 0xff));
        }
      }
      case UplcAst.Const.Bls12_381_G2_Element(var bytes) -> {
        sb.append("0x");
        for (byte b : bytes) {
          sb.append(String.format("%02x", b & 0xff));
        }
      }
      case UplcAst.Const.Bls12_381_MlResult _ -> sb.append("<mlresult>");
      case UplcAst.Const.ValueValue(var assets) -> {
        sb.append('[');
        int i = 0;
        for (var e : assets.entrySet()) {
          if (i++ > 0) {
            sb.append(", ");
          }
          sb.append("(#").append(e.getKey()).append(", [");
          int j = 0;
          for (var tok : e.getValue().entrySet()) {
            if (j++ > 0) {
              sb.append(", ");
            }
            sb.append("(#").append(tok.getKey()).append(", ").append(tok.getValue()).append(')');
          }
          sb.append("])");
        }
        sb.append(']');
      }
    }
  }

  private static void formatData(byte[] cbor, StringBuilder sb) {
    int kind = BuiltinCbor.classifyData(cbor);
    switch (kind) {
      case 1 -> {
        UplcAst.Const.ProtoPair p = BuiltinCbor.decodeCborConstr(cbor);
        var tag = ((UplcAst.Const.IntegerValue) p.fst()).value();
        var fields = ((UplcAst.Const.ProtoList) p.snd()).elements();
        sb.append("Constr ").append(tag).append(" [");
        for (int i = 0; i < fields.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          formatConst(fields.get(i), false, sb);
        }
        sb.append(']');
      }
      case 2 -> {
        UplcAst.Const.ProtoList entries = BuiltinCbor.decodeCborMap(cbor);
        sb.append("Map [");
        var list = entries.elements();
        for (int i = 0; i < list.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          var pair = (UplcAst.Const.ProtoPair) list.get(i);
          sb.append('(');
          formatConst(pair.fst(), false, sb);
          sb.append(", ");
          formatConst(pair.snd(), false, sb);
          sb.append(')');
        }
        sb.append(']');
      }
      case 3 -> {
        UplcAst.Const.ProtoList elems = BuiltinCbor.decodeCborList(cbor);
        sb.append("List [");
        var list = elems.elements();
        for (int i = 0; i < list.size(); i++) {
          if (i > 0) {
            sb.append(", ");
          }
          formatConst(list.get(i), false, sb);
        }
        sb.append(']');
      }
      case 4 -> sb.append("I ").append(BuiltinCbor.decodeCborInteger(cbor));
      case 5 -> {
        byte[] bs = BuiltinCbor.decodeCborByteString(cbor);
        sb.append("B #");
        for (byte b : bs) {
          sb.append(String.format("%02x", b & 0xff));
        }
      }
      default -> throw new IllegalStateException("unexpected Data classification: " + kind);
    }
  }
}
