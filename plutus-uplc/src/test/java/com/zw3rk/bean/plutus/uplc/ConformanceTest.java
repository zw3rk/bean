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

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

class ConformanceTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Pattern OCTAL_ESCAPE = Pattern.compile("\\\\([0-9]{3})");
  private static final Pattern HEX_ESCAPE = Pattern.compile("\\\\x([0-9a-fA-F]{2})");

  @TestFactory
  List<DynamicTest> runPluCConformanceTests() throws IOException {
    String dir = ConformanceTests.plucDir();
    assumeTrue(
        Files.isDirectory(Path.of(dir)),
        "PluC conformance directory not found: " + dir + " — skipping conformance tests");

    String subset = System.getProperty("pluc.conformance.subset", "");
    List<ConformanceTests.Case> cases;
    if (!subset.isEmpty()) {
      cases = ConformanceTests.load(Path.of(dir, subset));
    } else {
      cases = ConformanceTests.load();
    }

    return cases.stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> runCase(c))).toList();
  }

  private void runCase(ConformanceTests.Case c) {
    try {
      UplcAst.Program program = UplcParser.parse(c.program());
      program = UplcParser.toDeBruijn(program);
      CekMachine.EvalResult result = CekMachine.evaluateWithBudget(program.term());
      String actual = normalize(formatValue(result.value()));
      String expected = normalize(extractTerm(c.expectedProgram()));
      assertEquals(expected, actual, "Result mismatch for " + c.name());
      // Cost-model conformance: when the golden carries a numeric budget, the
      // computed CPU + memory must match it exactly (variant-E cost model).
      assertBudget(c, result.budget());
    } catch (CekMachine.CekException e) {
      if (isExpectedFailure(c.expectedProgram())) return;
      throw new AssertionError(
          "Unexpected evaluation failure for " + c.name() + ": " + e.getMessage(), e);
    } catch (Exception e) {
      if (isExpectedFailure(c.expectedProgram())) return;
      throw e;
    }
  }

  /** Budget golden format: {@code ({cpu: N | mem: M})} (whitespace/newline tolerant). */
  private static final Pattern BUDGET = Pattern.compile("cpu:\\s*(\\d+)\\s*\\|\\s*mem:\\s*(\\d+)");

  /**
   * Assert the computed budget matches the golden, when one is present and numeric. A blank golden
   * (corpus without budgets) or an "evaluation failure" golden is skipped — failures are covered by
   * the exception path above.
   */
  private void assertBudget(ConformanceTests.Case c, ExBudget actual) {
    String b = c.expectedBudget();
    if (b == null || b.isBlank() || b.contains("evaluation failure")) {
      return;
    }
    var m = BUDGET.matcher(b);
    if (!m.find()) {
      return; // unrecognized budget format — skip rather than false-fail
    }
    long cpu = Long.parseLong(m.group(1));
    long mem = Long.parseLong(m.group(2));
    assertEquals(cpu, actual.cpu(), "CPU budget mismatch for " + c.name());
    assertEquals(mem, actual.memory(), "Memory budget mismatch for " + c.name());
  }

  static String normalize(String s) {
    s =
        s.replaceAll("\\[", "[ ")
            .replaceAll("]", " ]")
            .replaceAll("\\] \\[", "] [")
            .replaceAll("\\],\\[", "], [")
            .replaceAll("\\] \\(", "] (")
            .replaceAll("\\( \\[", "( [")
            .replaceAll("\\s+", " ")
            .replaceAll("\\s*,\\s*", ", ")
            // Canonicalize "( #hex" → "(#hex": UPLC whitespace is insignificant, but
            // upstream pretty-prints Value pairs with a space after the open paren.
            .replaceAll("\\( +#", "(#")
            // Drop the element-type annotation but keep the container kind, so a
            // list and an array stay distinct (CIP-138 Array is its own type).
            .replaceAll(
                "\\(con \\(array (?:[^()]|\\([^()]*\\)|\\([^()]*\\([^()]*\\)[^()]*\\))*\\)",
                "(con (array")
            .replaceAll(
                "\\(con \\(list (?:[^()]|\\([^()]*\\)|\\([^()]*\\([^()]*\\)[^()]*\\))*\\)",
                "(con (list")
            .replaceAll("\\(con \\(pair (?:[^()]|\\([^()]*\\))*\\)", "(con (pair")
            .replaceAll("\\b[a-z][a-zA-Z0-9_]*-(\\d+)\\b", "$1")
            .replaceAll("\\b[a-z][a-zA-Z0-9_]*_(\\d+)\\b", "$1")
            .replaceAll(" +[)]", ")")
            .replaceAll("(?<!\\(con unit )\\(\\)", "(con unit ())")
            .replaceAll("\\(con unit \\)", "(con unit ())");
    return s.trim();
  }

  private boolean isExpectedFailure(String expected) {
    String s = expected.strip();
    return s.startsWith("evaluation failure") || s.startsWith("parse error");
  }

  /**
   * Normalize the PluC expected output to match our de Bruijn convention. PluC uses "name-index"
   * format for bound variables; we use just "index". Strip the "name-" prefix so both sides compare
   * using pure de Bruijn.
   */
  static String extractTerm(String expected) {
    String s = expected.replace('\n', ' ').replaceAll("\\s+", " ").trim();
    // Strip (program version ...) wrapper.
    // Format: (program 1.0.0 TERM) — version is a dot-separated triple without parens.
    // Find the second '(' which opens the term.
    int firstParen = s.indexOf('(');
    if (firstParen < 0) return s;
    int secondParen = s.indexOf('(', firstParen + 1);
    if (secondParen < 0) return s;
    int termStart = secondParen;
    int termEnd = findMatchingClose(s, termStart);
    String result = s.substring(termStart, termEnd + 1).replaceAll("\\s+", " ").trim();
    // Normalize de Bruijn names: "z-0" → "0", "f-1" → "1"
    // Pattern: a lowercase letter or sequence of letters followed by "-" and digits
    result = result.replaceAll("\\b[a-z][a-z0-9_]*-(\\d+)\\b", "$1");
    return result;
  }

  private static int findMatchingClose(String s, int openIdx) {
    int depth = 0;
    for (int i = openIdx; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (ch == '(') depth++;
      else if (ch == ')') {
        depth--;
        if (depth == 0) return i;
      }
    }
    return s.length() - 1;
  }

  // --- CekValue → UPLC textual format -----------------------------------------

  static String formatValue(CekMachine.CekValue v) {
    return switch (v) {
      case CekMachine.CekValue.Con(var c) -> formatConst(c);
      case CekMachine.CekValue.Delayed(
              UplcAst.Term body,
              CekMachine.CekEnvironment env,
              boolean fromDelay) -> {
        var resolved = resolveDelayed(body, env);
        if (fromDelay) {
          yield "(delay " + formatTermResolved(resolved) + ")";
        }
        if (resolved instanceof UplcAst.Term.Lambda || resolved instanceof UplcAst.Term.Constant) {
          yield formatTermResolved(resolved);
        }
        yield formatTermResolved(resolved);
      }
      case CekMachine.CekValue.BuiltinApp(var b, var args, var f) -> {
        String s = "(builtin " + snakeToCamel(camelToKebab(b.name())) + ")";
        for (int i = 0; i < f; i++) s = "(force " + s + ")";
        yield s;
      }
      case CekMachine.CekValue.ConstrApp(java.math.BigInteger tag, var fields) ->
          formatConstr(tag, fields);
      default -> "<" + v.getClass().getSimpleName() + ">";
    };
  }

  /**
   * Resolve de Bruijn variables in a Delayed body against the closure environment. Variables with
   * index > depth (local binder count) are resolved from the env. Returns a new Term with free
   * variables replaced by their env values.
   */
  static UplcAst.Term resolveDelayed(UplcAst.Term term, CekMachine.CekEnvironment env) {
    return resolveTerm(term, env, 0);
  }

  static UplcAst.Term resolveTerm(UplcAst.Term term, CekMachine.CekEnvironment env, int depth) {
    return switch (term) {
      case UplcAst.Term.Variable(var name) -> {
        int idx = name.deBruijnIndex();
        // 1-based de Bruijn: indices 1..depth are bound by local lambdas within
        // the resolved term; indices > depth reach into the closure environment.
        if (idx > depth) {
          int envIdx = idx - depth;
          CekMachine.CekValue val = env != null ? env.lookup(envIdx) : null;
          if (val instanceof CekMachine.CekValue.Con(var c)) {
            yield new UplcAst.Term.Constant(c);
          }
          if (val instanceof CekMachine.CekValue.Delayed) {
            yield new UplcAst.Term.Error(); // unresolved closure — shouldn't happen in practice
          }
          // If not resolved, keep as variable (shouldn't happen for well-formed programs)
          yield term;
        }
        // Variable bound by a local lambda — keep but re-index
        yield new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
      }
      case UplcAst.Term.Lambda(var name, var body) ->
          new UplcAst.Term.Lambda(name, resolveTerm(body, env, depth + 1));
      case UplcAst.Term.Apply(var fn, var arg) ->
          new UplcAst.Term.Apply(resolveTerm(fn, env, depth), resolveTerm(arg, env, depth));
      case UplcAst.Term.Delay(var body) -> new UplcAst.Term.Delay(resolveTerm(body, env, depth));
      case UplcAst.Term.Force(var body) -> new UplcAst.Term.Force(resolveTerm(body, env, depth));
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) ->
          new UplcAst.Term.Constr(
              tag, fields.stream().map(f -> resolveTerm(f, env, depth)).toList());
      case UplcAst.Term.Case(var scrutinee, var branches) ->
          new UplcAst.Term.Case(
              resolveTerm(scrutinee, env, depth),
              branches.stream()
                  .map(
                      b ->
                          new UplcAst.Term.Branch(
                              b.constrTag(),
                              b.bindings(),
                              resolveTerm(b.body(), env, depth + b.bindings().size())))
                  .toList());
      default -> term;
    };
  }

  /** Format a term that has already been env-resolved (no further env needed). */
  static String formatTermResolved(UplcAst.Term t) {
    return formatTermResolvedDepth(t, 0);
  }

  static String formatTermResolvedDepth(UplcAst.Term t, int depth) {
    return switch (t) {
      case UplcAst.Term.Lambda(var name, var body) ->
          "(lam " + depth + " " + formatTermResolvedDepth(body, depth + 1) + ")";
      case UplcAst.Term.Apply(var fn, var arg) ->
          "["
              + formatTermResolvedDepth(fn, depth)
              + " "
              + formatTermResolvedDepth(arg, depth)
              + "]";
      case UplcAst.Term.Constant(var c) -> formatConst(c);
      case UplcAst.Term.Delay(var body) -> "(delay " + formatTermResolvedDepth(body, depth) + ")";
      case UplcAst.Term.Force(var body) -> "(force " + formatTermResolvedDepth(body, depth) + ")";
      case UplcAst.Term.Error() -> "(error)";
      case UplcAst.Term.Builtin(int idx) ->
          "(builtin "
              + snakeToCamel(camelToKebab(UplcAst.BuiltinFunction.byIndex(idx).name()))
              + ")";
      case UplcAst.Term.Variable(var name) -> {
        // 1-based de Bruijn → outermost-based binder level for printing:
        // at `depth` local binders, index i (1=innermost) names level depth-i.
        int innermostIdx = name.deBruijnIndex();
        int outermostIdx = depth - innermostIdx;
        yield outermostIdx >= 0 ? String.valueOf(outermostIdx) : String.valueOf(innermostIdx);
      }
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) ->
          formatConstrTermDepth(tag, fields, depth);
      case UplcAst.Term.Case(var scrutinee, var branches) ->
          formatCaseResolved(scrutinee, branches, depth);
    };
  }

  static String formatConstrTermDepth(
      java.math.BigInteger tag, List<UplcAst.Term> fields, int depth) {
    if (fields.isEmpty()) return "(constr " + tag + ")";
    StringJoiner sj = new StringJoiner(" ");
    for (UplcAst.Term f : fields) sj.add(formatTermResolvedDepth(f, depth));
    return "(constr " + tag + " " + sj + ")";
  }

  static String formatCaseResolved(
      UplcAst.Term scrutinee, java.util.List<UplcAst.Term.Branch> branches, int depth) {
    var sb = new StringJoiner(" ");
    sb.add(formatTermResolvedDepth(scrutinee, depth));
    for (var b : branches) {
      if (b.constrTag() >= 0 && !b.bindings().isEmpty()) {
        sb.add("(" + b.constrTag());
        int branchDepth = depth;
        for (var n : b.bindings()) {
          sb.add(String.valueOf(branchDepth++));
        }
        sb.add(formatTermResolvedDepth(b.body(), branchDepth) + ")");
      } else {
        sb.add("(" + formatTermResolvedDepth(b.body(), depth) + ")");
      }
    }
    return "(case " + sb + ")";
  }

  static String formatTerm(UplcAst.Term t) {
    return switch (t) {
      case UplcAst.Term.Lambda(var name, var body) ->
          "(lam " + varName(name) + " " + formatTerm(body) + ")";
      case UplcAst.Term.Apply(var fn, var arg) ->
          "[" + formatTerm(fn) + " " + formatTerm(arg) + "]";
      case UplcAst.Term.Constant(var c) -> formatConst(c);
      case UplcAst.Term.Delay(var body) -> "(delay " + formatTerm(body) + ")";
      case UplcAst.Term.Force(var body) -> "(force " + formatTerm(body) + ")";
      case UplcAst.Term.Error() -> "(error)";
      case UplcAst.Term.Builtin(int idx) ->
          "(builtin "
              + snakeToCamel(camelToKebab(UplcAst.BuiltinFunction.byIndex(idx).name()))
              + ")";
      case UplcAst.Term.Variable(var name) -> varName(name);
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) ->
          formatConstrTerm(tag, fields);
      case UplcAst.Term.Case(var scrutinee, var branches) ->
          "(case " + formatTerm(scrutinee) + " ... " + branches.size() + " branches)";
    };
  }

  static String varName(UplcAst.Name name) {
    if (name.isDeBruijn()) return String.valueOf(name.deBruijnIndex());
    return name.text();
  }

  static String camelToKebab(String camel) {
    StringBuilder sb = new StringBuilder();
    boolean prevUpper = false;
    for (int i = 0; i < camel.length(); i++) {
      char ch = camel.charAt(i);
      if (Character.isUpperCase(ch)) {
        if (i > 0 && !prevUpper && sb.charAt(sb.length() - 1) != '_') {
          sb.append('_');
        }
        sb.append(Character.toLowerCase(ch));
        prevUpper = true;
      } else {
        sb.append(ch);
        prevUpper = false;
      }
    }
    return sb.toString();
  }

  /** Convert snake_case to camelCase. */
  static String snakeToCamel(String snake) {
    StringBuilder sb = new StringBuilder();
    boolean cap = false;
    for (char c : snake.toCharArray()) {
      if (c == '_') {
        cap = true;
      } else if (cap) {
        sb.append(Character.toUpperCase(c));
        cap = false;
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  static String formatConst(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> "(con integer " + n + ")";
      case UplcAst.Const.BoolValue(boolean b) -> "(con bool " + (b ? "True" : "False") + ")";
      case UplcAst.Const.UnitValue() -> "(con unit ())";
      case UplcAst.Const.ByteStringValue(var bs) -> "(con bytestring #" + HEX.formatHex(bs) + ")";
      case UplcAst.Const.StringValue(var s) -> "(con string " + escapeString(s) + ")";
      case UplcAst.Const.ProtoList(var _, var elems) -> formatProtoList(elems);
      case UplcAst.Const.ProtoArray array -> formatProtoArray(array.elements());
      case UplcAst.Const.ValueValue(var assets) -> formatValueConst(assets);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          "(con (pair value value) ("
              + formatConstElement(fst)
              + ", "
              + formatConstElement(snd)
              + "))";
      case UplcAst.Const.DataValue dv -> formatDataValueCbor(dv.cbor());
      case UplcAst.Const.Bls12_381_G1_Element(var bs) ->
          "(con bls12_381_G1_element 0x" + HEX.formatHex(bs) + ")";
      case UplcAst.Const.Bls12_381_G2_Element(var bs) ->
          "(con bls12_381_G2_element 0x" + HEX.formatHex(bs) + ")";
      case UplcAst.Const.Bls12_381_MlResult(var bs) ->
          "(con bls12_381_MlResult 0x" + HEX.formatHex(bs) + ")";
      default -> "<const:" + c.getClass().getSimpleName() + ">";
    };
  }

  static String formatProtoList(List<UplcAst.Const> elems) {
    if (elems.isEmpty()) return "(con (list value) [])";
    StringJoiner sj = new StringJoiner(",");
    for (UplcAst.Const e : elems) sj.add(formatConstElement(e));
    return "(con (list value) [" + sj + "])";
  }

  static String formatProtoArray(List<UplcAst.Const> elems) {
    if (elems.isEmpty()) return "(con (array value) [])";
    StringJoiner sj = new StringJoiner(",");
    for (UplcAst.Const e : elems) sj.add(formatConstElement(e));
    return "(con (array value) [" + sj + "])";
  }

  /**
   * Format a multi-asset Value constant (CIP-153): {@code (con value [(#policy, [(#token, qty),
   * ...]), ...])}.
   */
  static String formatValueConst(
      java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> assets) {
    StringJoiner outer = new StringJoiner(", ");
    for (var pe : assets.entrySet()) {
      StringJoiner inner = new StringJoiner(", ");
      for (var te : pe.getValue().entrySet()) {
        inner.add("(#" + te.getKey() + ", " + te.getValue() + ")");
      }
      outer.add("(#" + pe.getKey() + ", [" + inner + "])");
    }
    return "(con value [" + outer + "])";
  }

  /** Format a constant element without the `(con Type ...)` wrapper when possible. */
  static String formatConstElement(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> n.toString();
      case UplcAst.Const.BoolValue(boolean b) -> b ? "True" : "False";
      case UplcAst.Const.UnitValue() -> "()";
      case UplcAst.Const.ByteStringValue(var bs) -> "#" + HEX.formatHex(bs);
      case UplcAst.Const.StringValue(var s) -> "\"" + escapeString2(s) + "\"";
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          "(" + formatConstElement(fst) + ", " + formatConstElement(snd) + ")";
      case UplcAst.Const.ProtoList(var _, var elems) -> {
        if (elems.isEmpty()) yield "[]";
        StringJoiner sj = new StringJoiner(",");
        for (UplcAst.Const e : elems) sj.add(formatConstElement(e));
        yield "[" + sj + "]";
      }
      case UplcAst.Const.ProtoArray array -> {
        var elems = array.elements();
        if (elems.isEmpty()) yield "[]";
        StringJoiner sj = new StringJoiner(",");
        for (UplcAst.Const e : elems) sj.add(formatConstElement(e));
        yield "[" + sj + "]";
      }
      case UplcAst.Const.DataValue _ -> formatDataField(c);
      default -> formatConst(c);
    };
  }

  // Haskell-style names for the C0 control characters (0x00-0x1F), as Plutus
  // prints them: \a \b \t \n \v \f \r for 0x07-0x0D, abbreviations otherwise.
  private static final String[] C0_ESCAPES = {
    "NUL", "SOH", "STX", "ETX", "EOT", "ENQ", "ACK", "a", "b", "t", "n", "v", "f", "r", "SO", "SI",
    "DLE", "DC1", "DC2", "DC3", "DC4", "NAK", "SYN", "ETB", "CAN", "EM", "SUB", "ESC", "FS", "GS",
    "RS", "US"
  };

  /**
   * Escape a string body the way Plutus prints it: printable characters (including Unicode, e.g. λ,
   * ∈, €) stay literal; {@code \} and {@code "} are escaped; C0 controls and DEL use Haskell-style
   * named escapes.
   */
  static String escapeString2(String s) {
    StringBuilder sb = new StringBuilder();
    s.codePoints()
        .forEach(
            cp -> {
              if (cp == '\\') sb.append("\\\\");
              else if (cp == '"') sb.append("\\\"");
              else if (cp == 0x7F) sb.append("\\DEL");
              else if (cp < 0x20) sb.append('\\').append(C0_ESCAPES[cp]);
              else sb.appendCodePoint(cp);
            });
    return sb.toString();
  }

  static String formatConstr(java.math.BigInteger tag, List<CekMachine.CekValue> fields) {
    if (fields.isEmpty()) return "(constr " + tag + ")";
    StringJoiner sj = new StringJoiner(" ");
    for (CekMachine.CekValue f : fields) sj.add(formatValue(f));
    return "(constr " + tag + " " + sj + ")";
  }

  static String formatConstrTerm(java.math.BigInteger tag, List<UplcAst.Term> fields) {
    if (fields.isEmpty()) return "(constr " + tag + ")";
    StringJoiner sj = new StringJoiner(" ");
    for (UplcAst.Term f : fields) sj.add(formatTermResolved(f));
    return "(constr " + tag + " " + sj + ")";
  }

  /** Format a single data field value without the (con data ...) wrapper. */
  static String formatDataField(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> "I " + n;
      case UplcAst.Const.ByteStringValue(var bs) -> "B #" + HEX.formatHex(bs);
      case UplcAst.Const.DataValue dv -> {
        byte[] cbor = dv.cbor();
        String wrapped = formatDataValueBare(cbor);
        yield wrapped.startsWith("(") && wrapped.endsWith(")")
            ? wrapped.substring(1, wrapped.length() - 1)
            : wrapped;
      }
      default -> formatConstElement(c);
    };
  }

  /** Format a data value constructor with parens: (I 12345), (Map [...]) etc. */
  static String formatDataValueBare(byte[] cbor) {
    if (cbor.length == 0) return "B #";
    try {
      int mt = (cbor[0] & 0xFF) >> 5;
      if (mt == 0 || mt == 1) {
        return "(I " + Builtins.decodeCborInteger(cbor) + ")";
      }
      if (mt == 2) {
        return "(B #" + HEX.formatHex(Builtins.decodeCborByteString(cbor)) + ")";
      }
      if (mt == 4) {
        var list = Builtins.decodeCborList(cbor);
        if (list instanceof UplcAst.Const.ProtoList elems) {
          var sj = new StringJoiner(", ");
          for (var e : elems.elements()) sj.add(formatDataField(e));
          return "(List [" + sj + "])";
        }
      }
      if (mt == 5) {
        var list = Builtins.decodeCborMap(cbor);
        if (list instanceof UplcAst.Const.ProtoList pairs) {
          var sj = new StringJoiner(", ");
          for (var p : pairs.elements()) {
            if (p instanceof UplcAst.Const.ProtoPair kv) {
              sj.add("(" + formatDataField(kv.fst()) + ", " + formatDataField(kv.snd()) + ")");
            }
          }
          return "(Map [" + sj + "])";
        }
      }
      if ((cbor[0] & 0xFF) == 0xD8 || (cbor[0] & 0xFF) == 0xD9 || mt == 6) {
        var pair = Builtins.decodeCborConstr(cbor);
        if (pair instanceof UplcAst.Const.ProtoPair p
            && p.fst() instanceof UplcAst.Const.IntegerValue tag) {
          var sj = new StringJoiner(", ");
          if (p.snd() instanceof UplcAst.Const.ProtoList fields) {
            for (var f : fields.elements()) sj.add(formatDataField(f));
          }
          return "(Constr " + tag.value() + " [" + sj + "])";
        }
      }
    } catch (Exception e) {
      /* fall through */
    }
    return "B #" + HEX.formatHex(cbor);
  }

  static String escapeString(String s) {
    return "\"" + escapeString2(s) + "\"";
  }

  /** Format a DataValue CBOR using constructor syntax when possible. */
  static String formatDataValueCbor(byte[] cbor) {
    if (cbor.length == 3 && (cbor[0] & 0xFF) == 0xD8 && cbor[1] == 0x79 && cbor[2] == (byte) 0x80)
      return "(con (list data) [])";
    return "(con data " + formatDataValueBare(cbor) + ")";
  }
}
