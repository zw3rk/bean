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
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

class ConformanceTest {

  private static final HexFormat HEX = HexFormat.of();

  @TestFactory
  List<DynamicTest> runPluCConformanceTests() throws IOException {
    String dir = ConformanceTests.plucDir();
    assumeTrue(Files.isDirectory(Path.of(dir)),
        "PluC conformance directory not found: " + dir + " — skipping conformance tests");

    String subset = System.getProperty("pluc.conformance.subset", "");
    List<ConformanceTests.Case> cases;
    if (!subset.isEmpty()) {
      cases = ConformanceTests.load(Path.of(dir, subset));
    } else {
      cases = ConformanceTests.load();
    }

    return cases.stream()
        .map(c -> DynamicTest.dynamicTest(c.name(), () -> runCase(c)))
        .toList();
  }

  private void runCase(ConformanceTests.Case c) {
    try {
      UplcAst.Program program = UplcParser.parse(c.program());
      program = UplcParser.toDeBruijn(program);
      CekMachine.EvalResult result = CekMachine.evaluateWithBudget(program.term());
      String actual = normalize(formatValue(result.value()));
      String expected = normalize(extractTerm(c.expectedProgram()));
      assertEquals(expected, actual,
          "Result mismatch for " + c.name());
      assertTrue(result.budget().cpu() >= 0);
      assertTrue(result.budget().memory() >= 0);
    } catch (CekMachine.CekException e) {
      if (isExpectedFailure(c.expectedProgram())) return;
      throw new AssertionError("Unexpected evaluation failure for " + c.name()
          + ": " + e.getMessage(), e);
    } catch (Exception e) {
      if (isExpectedFailure(c.expectedProgram())) return;
      throw e;
    }
  }

  /** Normalize both sides for comparison: de Bruijn, unit, whitespace. */
  static String normalize(String s) {
    return s.replaceAll("\\s+", " ")
            .replaceAll("\\b[a-z][a-z0-9_]*-(\\d+)\\b", "$1")  // z-0 → 0
            .replaceAll(" +[)]", ")")                            // remove space before closing paren
            .replaceAll("(?<!\\(con unit )\\(\\)", "(con unit ())") // () → (con unit ()) unless already wrapped
            .replaceAll("\\(con unit \\)", "(con unit ())")         // (con unit ) → (con unit ())
            .trim();
  }

  private boolean isExpectedFailure(String expected) {
    String s = expected.strip();
    return s.startsWith("evaluation failure") || s.startsWith("parse error");
  }
  /** Normalize the PluC expected output to match our de Bruijn convention.
   *  PluC uses "name-index" format for bound variables; we use just "index".
   *  Strip the "name-" prefix so both sides compare using pure de Bruijn. */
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
      else if (ch == ')') { depth--; if (depth == 0) return i; }
    }
    return s.length() - 1;
  }

  // --- CekValue → UPLC textual format -----------------------------------------

  static String formatValue(CekMachine.CekValue v) {
    return switch (v) {
      case CekMachine.CekValue.Con(var c) -> formatConst(c);
      case CekMachine.CekValue.Delayed(UplcAst.Term body, var _) -> {
        // A program returning a lambda: Delayed(Lambda(...)) → just the lambda
        // A program returning a delayed constant: Delayed(Constant(...)) → the constant
        // A program returning anything else: Delayed(body) → (delay body)
        if (body instanceof UplcAst.Term.Lambda || body instanceof UplcAst.Term.Constant) {
          yield formatTerm(body);
        }
        yield "(delay " + formatTerm(body) + ")";
      }
      case CekMachine.CekValue.BuiltinApp(var b, var args, var f) -> {
        String s = "(builtin " + snakeToCamel(camelToKebab(b.name())) + ")";
        for (int i = 0; i < f; i++) s = "(force " + s + ")";
        yield s;
      }
      case CekMachine.CekValue.ConstrApp(int tag, var fields) -> formatConstr(tag, fields);
      default -> "<" + v.getClass().getSimpleName() + ">";
    };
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
      case UplcAst.Term.Builtin(int idx, var _) ->
          "(builtin " + snakeToCamel(camelToKebab(UplcAst.BuiltinFunction.byIndex(idx).name())) + ")";
      case UplcAst.Term.Variable(var name) -> varName(name);
      case UplcAst.Term.Constr(int tag, var fields) -> formatConstrTerm(tag, fields);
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
      if (c == '_') { cap = true; }
      else if (cap) { sb.append(Character.toUpperCase(c)); cap = false; }
      else { sb.append(c); }
    }
    return sb.toString();
  }


  static String formatConst(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> "(con integer " + n + ")";
      case UplcAst.Const.BoolValue(boolean b) -> "(con bool " + (b ? "True" : "False") + ")";
      case UplcAst.Const.UnitValue() -> "(con unit ())";
      case UplcAst.Const.ByteStringValue(var bs) ->
          "(con bytestring #" + HEX.formatHex(bs) + ")";
      case UplcAst.Const.StringValue(var s) ->
          "(con string " + escapeString(s) + ")";
      case UplcAst.Const.ProtoList(var elems) -> formatProtoList(elems);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          "(con (pair value value) (" + formatConst(fst) + ", " + formatConst(snd) + "))";
      case UplcAst.Const.DataValue(var cbor) -> "(con data #" + HEX.formatHex(cbor) + ")";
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
    StringJoiner sj = new StringJoiner(", ");
    for (UplcAst.Const e : elems) sj.add(formatConst(e));
    return "(con (list value) [" + sj + "])";
  }

  static String formatConstr(int tag, List<CekMachine.CekValue> fields) {
    if (fields.isEmpty()) return "(constr " + tag + ")";
    StringJoiner sj = new StringJoiner(" ");
    for (CekMachine.CekValue f : fields) sj.add(formatValue(f));
    return "(constr " + tag + " " + sj + ")";
  }

  static String formatConstrTerm(int tag, List<UplcAst.Term> fields) {
    if (fields.isEmpty()) return "(constr " + tag + ")";
    StringJoiner sj = new StringJoiner(" ");
    for (UplcAst.Term f : fields) sj.add(formatTerm(f));
    return "(constr " + tag + " " + sj + ")";
  }

  static String escapeString(String s) {
    StringBuilder sb = new StringBuilder("\"");
    for (char ch : s.toCharArray()) {
      switch (ch) {
        case '\\' -> sb.append("\\\\");
        case '"' -> sb.append("\\\"");
        case '\n' -> sb.append("\\n");
        case '\t' -> sb.append("\\t");
        default -> sb.append(ch);
      }
    }
    return sb.append('"').toString();
  }
}
