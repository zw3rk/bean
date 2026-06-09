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
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.StringJoiner;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs PluC conformance test vectors through the Java CEK evaluator.
 * Forms evaluator output as UPLC text matching the expected format,
 * compares term-for-term. Gated on PluC data directory presence.
 */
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
      String actual = formatValue(result.value());
      String expected = extractTerm(c.expectedProgram());
      assertEquals(expected, actual,
          "Result mismatch for " + c.name() + "\nexpected: " + expected + "\nactual:   " + actual);
      assertTrue(result.budget().cpu() >= 0, "CPU budget non-negative");
      assertTrue(result.budget().memory() >= 0, "Memory budget non-negative");
    } catch (CekMachine.CekException e) {
      if (isExpectedFailure(c.expectedProgram())) {
        return; // expected failure — pass
      }
      throw new AssertionError("Unexpected evaluation failure for " + c.name(), e);
    }
  }

  private boolean isExpectedFailure(String expected) {
    return expected.strip().startsWith("evaluation failure");
  }

  /** Extract the inner term from (program version term). Handles multi-line. */
  static String extractTerm(String expected) {
    // Normalize whitespace: join lines, collapse multiple spaces
    String s = expected.replace('\n', ' ').replaceAll("\\s+", " ").trim();
    if (s.startsWith("(program ")) {
      // Find the term: skip "(program " and version "1.0.0 "
      int afterProgram = s.indexOf(' ', 9); // after "(program "
      if (afterProgram < 0) return s;
      int termStart = s.indexOf(' ', afterProgram + 1);
      if (termStart < 0) return s;
      termStart++; // skip the space after version
      // Return everything up to the matching closing paren
      int termEnd = s.length() - 1;
      while (termEnd > termStart && s.charAt(termEnd) == ' ') termEnd--;
      if (s.charAt(termEnd) == ')') termEnd--;
      return s.substring(termStart, termEnd + 1).trim();
    }
    return s;
  }

  // --- CekValue → UPLC textual format -----------------------------------------

  static String formatValue(CekMachine.CekValue v) {
    return switch (v) {
      case CekMachine.CekValue.Con(var c) -> formatConst(c);
      case CekMachine.CekValue.Delayed(UplcAst.Term body, var _) -> formatTerm(body);
      case CekMachine.CekValue.ConstrApp(int tag, var fields) -> formatConstr(tag, fields);
      default -> "<" + v.getClass().getSimpleName() + ">";
    };
  }

  static String formatTerm(UplcAst.Term t) {
    return switch (t) {
      case UplcAst.Term.Lambda(var name, var body) ->
          "(lam " + name.text() + " " + formatTerm(body) + ")";
      case UplcAst.Term.Apply(var fn, var arg) ->
          "[" + formatTerm(fn) + " " + formatTerm(arg) + "]";
      case UplcAst.Term.Constant(var c) -> formatConst(c);
      case UplcAst.Term.Delay(var body) -> "(delay " + formatTerm(body) + ")";
      case UplcAst.Term.Force(var body) -> "(force " + formatTerm(body) + ")";
      case UplcAst.Term.Error() -> "(error)";
      case UplcAst.Term.Builtin(int idx, var _) ->
          "(builtin " + UplcAst.BuiltinFunction.byIndex(idx).name() + ")";
      case UplcAst.Term.Variable(var name) -> name.text();
      case UplcAst.Term.Constr(int tag, var fields) -> formatConstrTerm(tag, fields);
    };
  }

  static String formatConst(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> "(con integer " + n + ")";
      case UplcAst.Const.BoolValue(boolean b) -> "(con bool " + b + ")";
      case UplcAst.Const.UnitValue() -> "(con unit ())";
      case UplcAst.Const.ByteStringValue(var bs) ->
          "(con bytestring #" + HEX.formatHex(bs) + ")";
      case UplcAst.Const.StringValue(var s) ->
          "(con string " + escapeString(s) + ")";
      case UplcAst.Const.ProtoList(var elems) -> formatProtoList(elems);
      case UplcAst.Const.ProtoPair(var fst, var snd) ->
          "(con (pair value value) (" + formatConst(fst) + ", " + formatConst(snd) + "))";
      case UplcAst.Const.DataValue(var cbor) -> formatData(cbor);
      default -> "<const:" + c.getClass().getSimpleName() + ">";
    };
  }

  static String formatProtoList(List<UplcAst.Const> elems) {
    if (elems.isEmpty()) {
      return "(con (list value) [])";
    }
    StringJoiner sj = new StringJoiner(", ");
    for (UplcAst.Const e : elems) {
      sj.add(formatConst(e));
    }
    return "(con (list value) [" + sj + "])";
  }

  static String formatData(byte[] cbor) {
    // Decode the CBOR back into a readable Plutus Data form.
    // For now, format as hex — we'll refine after getting most tests to pass.
    return "(con data #" + HEX.formatHex(cbor) + ")";
  }

  static String formatConstr(int tag, List<CekMachine.CekValue> fields) {
    StringJoiner sj = new StringJoiner(" ");
    for (CekMachine.CekValue f : fields) {
      sj.add(formatValue(f));
    }
    return "(constr " + tag + " " + sj + ")";
  }

  static String formatConstrTerm(int tag, List<UplcAst.Term> fields) {
    StringJoiner sj = new StringJoiner(" ");
    for (UplcAst.Term f : fields) {
      sj.add(formatTerm(f));
    }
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
    sb.append('"');
    return sb.toString();
  }
}
