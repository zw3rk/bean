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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Loads UPLC conformance test cases from PluC's test vector directory.
 * Each test case is three files:
 * <ul>
 *   <li>{@code <name>.uplc} — the UPLC program (textual format)
 *   <li>{@code <name>.uplc.expected} — the expected result (textual format)
 *   <li>{@code <name>.uplc.budget.expected} — the expected execution budget
 *       {@code ({cpu: N | mem: M})}
 * </ul>
 *
 * <p>Tests are loaded lazily via {@link Stream} and gated on the PluC data
 * directory being present (an {@code Assumptions.assumeTrue} guard). This
 * means CI without PluC checked out still passes — it just skips these tests.
 *
 * <p>Usage in a JUnit 5 test:
 * <pre>{@code
 *   ConformanceTests.load().forEach(test -> {
 *     UplcAst.Program program = Parser.parse(test.program());
 *     EvalResult result = Evaluator.evaluate(program);
 *     assertEquals(test.expectedProgram(), result.toTextual());
 *     assertEquals(test.expectedBudget(), result.budget());
 *   });
 * }</pre>
 */
public final class ConformanceTests {

  private ConformanceTests() {}

  /**
   * Default path to PluC's conformance test data, relative to the bean repo.
   * Override with system property {@code pluc.conformance.dir}.
   */
  private static final String DEFAULT_PLUC_DIR =
      System.getProperty("user.home") + "/Projects/zw3rk/pluc-claude-code/data/conformance-tests/uplc/evaluation";

  /** A single conformance test case. */
  public record Case(
      String name,
      String program,
      String expectedProgram,
      String expectedBudget) {

    /** Parse the expected CPU budget from the budget string {@code ({cpu: N | mem: M})}. */
    public long expectedCpu() {
      String cpu = expectedBudget.replaceAll(".*cpu:\\s*(\\d+).*", "$1");
      return Long.parseLong(cpu.trim());
    }

    /** Parse the expected memory budget. */
    public long expectedMem() {
      String mem = expectedBudget.replaceAll(".*mem:\\s*(\\d+).*", "$1");
      return Long.parseLong(mem.trim());
    }
  }

  /** Load all conformance test cases. Returns empty stream if PluC data is absent. */
  public static List<Case> load() throws IOException {
    return load(Path.of(plucDir()));
  }

  /** Load from a specific directory. */
  public static List<Case> load(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      List<Case> result = files
          .filter(p -> p.toString().endsWith(".uplc"))
          .filter(p -> !p.toString().contains(".expected"))
          .filter(p -> !p.toString().contains(".budget"))
          .map(p -> loadCase(p))
          .toList();
      return result;
    }
  }

  private static Case loadCase(Path uplcFile) {
    String name = uplcFile.getFileName().toString().replace(".uplc", "");
    String parent = uplcFile.getParent().getFileName().toString();
    String fullName = parent + "/" + name;
    try {
      String program = Files.readString(uplcFile);
      String expected = Files.readString(
          uplcFile.resolveSibling(name + ".uplc.expected"));
      // The expected budget is optional — we don't assert on it yet, and the
      // vendored corpus omits *.uplc.budget.expected (see conformance/README.md).
      Path budgetFile = uplcFile.resolveSibling(name + ".uplc.budget.expected");
      String budget = Files.exists(budgetFile) ? Files.readString(budgetFile) : "";
      return new Case(fullName, program, expected, budget);
    } catch (IOException e) {
      throw new RuntimeException("failed to load conformance test " + fullName, e);
    }
  }

  /** The PluC data directory, configurable via system property. */
  public static String plucDir() {
    return System.getProperty("pluc.conformance.dir", DEFAULT_PLUC_DIR);
  }
}
