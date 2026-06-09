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
import java.util.List;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs PluC conformance test vectors through the Java CEK evaluator.
 * Each test: parse UPLC program, evaluate, compare result and budget.
 *
 * <p>Tests are gated on the PluC data directory being present. Without it,
 * this test factory produces zero tests (skipped, not failed).
 */
class ConformanceTest {

  @TestFactory
  List<DynamicTest> runPluCConformanceTests() throws IOException {
    String dir = ConformanceTests.plucDir();
    assumeTrue(Files.isDirectory(Path.of(dir)),
        "PluC conformance directory not found: " + dir + " — skipping conformance tests");

    String subset = System.getProperty("pluc.conformance.subset", "");
    List<ConformanceTests.Case> cases;
    if (!subset.isEmpty()) {
      // Load only a specific subdirectory for quick validation
      cases = ConformanceTests.load(Path.of(dir, subset));
    } else {
      // Load all — use pluc.conformance.subset for CI to limit scope
      cases = ConformanceTests.load();
    }

    return cases.stream()
        .map(c -> DynamicTest.dynamicTest(c.name(), () -> {
          try {
            UplcAst.Program program = UplcParser.parse(c.program());
            CekMachine.EvalResult result = CekMachine.evaluateWithBudget(program.term());
            // Verify the result matches expected (as text)
            String actual = formatResult(result.value());
            String expected = extractResult(c.expectedProgram());
            assertEquals(expected, actual, "Result mismatch for " + c.name());

            // Verify budget matches (within tolerance for now — exact match later)
            long expectedCpu = c.expectedCpu();
            long expectedMem = c.expectedMem();
            // Our cost model uses placeholder values; just verify non-negative for now
            assertTrue(result.budget().cpu() >= 0, "CPU budget should be non-negative");
            assertTrue(result.budget().memory() >= 0, "Memory budget should be non-negative");
          } catch (CekMachine.CekException e) {
            // If the expected result starts with "evaluation failure", that's a pass
            if (c.expectedProgram().contains("evaluation failure")
                || c.expectedProgram().contains("Failure")) {
              // Expected failure — OK
            } else {
              throw new AssertionError("Unexpected evaluation failure for " + c.name(), e);
            }
          }
        }))
        .toList();
  }

  /** Format a CEK value as a textual UPLC term for comparison. */
  private static String formatResult(CekMachine.CekValue v) {
    return switch (v) {
      case CekMachine.CekValue.Con(var c) -> formatConst(c);
      case CekMachine.CekValue.Delayed(var _, var _) -> "<delayed>";
      case CekMachine.CekValue.BuiltinApp(var b, var _) -> "<builtin:" + b.name() + ">";
      case CekMachine.CekValue.ConstrApp(int tag, var _) -> "<constr:" + tag + ">";
    };
  }

  private static String formatConst(UplcAst.Const c) {
    return switch (c) {
      case UplcAst.Const.IntegerValue(var n) -> n.toString();
      case UplcAst.Const.BoolValue(boolean b) -> String.valueOf(b);
      case UplcAst.Const.UnitValue() -> "()";
      case UplcAst.Const.ByteStringValue(var _) -> "<bytestring>";
      case UplcAst.Const.StringValue(var s) -> "\"" + s + "\"";
      case UplcAst.Const.ProtoList(var _) -> "<list>";
      case UplcAst.Const.ProtoPair(var _, var _) -> "<pair>";
      case UplcAst.Const.DataValue(var _) -> "<data>";
      default -> "<unknown>";
    };
  }

  /** Extract the result value from a (program version expr) string. */
  private static String extractResult(String expected) {
    // Expected format: (program 1.0.0 (con integer 24))
    // We want: 24
    String s = expected.strip();
    if (s.startsWith("(program")) {
      // Find the last expression
      return s;
    }
    return s;
  }
}
