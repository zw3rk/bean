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

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The 1,059 UPLC conformance vectors of the node-diversity-conformance {@code uplc-conformance}
 * scenario, found under the fetched amaru checkout ({@code <ndc.cache>/amaru}; never vendored).
 *
 * <p>Two sets, run the way amaru runs them ({@code crates/amaru-uplc}):
 *
 * <ul>
 *   <li>{@code tests/conformance}: the Plutus corpus (999 cases). {@code tests/conformance.rs} runs
 *       each as PlutusV3 at the default protocol version (11, the {@code v3-pv11-default} model).
 *       {@code build.rs} turns five of them into "out of budget" ({@code OUT_OF_BUDGET_TESTS}),
 *       because amaru evaluates in restricting mode.
 *   <li>{@code tests/conformance_extra}: amaru's regression vectors. {@code
 *       tests/conformance_extra.rs} lists 60 {@code regression_case!} invocations over 55 program
 *       files: a file is run once per (Plutus version, protocol version) the macro names, so seven
 *       files give two or three rows. Default is PlutusV3 at protocol version 10.
 * </ul>
 *
 * Ids, titles and groups follow the reference report ({@code scenarios/uplc-conformance/preview/
 * amaru.json}); the test checks that they line up with it exactly.
 */
final class NdcUplcVectors {

  private NdcUplcVectors() {}

  /** Where the vectors live inside the amaru checkout. */
  static final String TESTS = "crates/amaru-uplc/tests";

  /** One vector: where it is, and the language and protocol version it runs under. */
  record Vector(
      String id,
      String title,
      String group,
      Path program,
      PlutusLanguage language,
      int protocolMajor,
      boolean overriddenToOutOfBudget) {

    /** The cost-model id of the reference report: {@code v<n>-pv<pv>-(default|conformance)}. */
    String costModelId() {
      return costModelId(language, protocolMajor);
    }

    static String costModelId(PlutusLanguage language, int protocolMajor) {
      String v =
          switch (language) {
            case PLUTUS_V1 -> "v1";
            case PLUTUS_V2 -> "v2";
            case PLUTUS_V3 -> "v3";
          };
      // amaru embeds its own V3 cost model for protocol 10 (conformance_extra.rs); every other
      // (language, protocol version) is a default model.
      String kind =
          language == PlutusLanguage.PLUTUS_V3 && protocolMajor == 10 ? "conformance" : "default";
      return v + "-pv" + protocolMajor + "-" + kind;
    }

    Path expectedFile() {
      return program.resolveSibling(program.getFileName() + ".expected");
    }

    Path budgetFile() {
      return program.resolveSibling(program.getFileName() + ".budget.expected");
    }
  }

  /** All vectors of the checkout at {@code amaru}, sorted by id (the reference report's order). */
  static List<Vector> load(Path amaru) throws IOException {
    Path tests = amaru.resolve(TESTS);
    if (!Files.isDirectory(tests.resolve("conformance"))
        || !Files.isDirectory(tests.resolve("conformance_extra"))) {
      throw new IllegalStateException(
          "amaru UPLC vectors missing under " + tests + " (run `make ndc-fetch`)");
    }
    List<Vector> out = new ArrayList<>(corpus(amaru));
    out.addAll(regressions(amaru));
    out.sort(Comparator.comparing(Vector::id));
    Set<String> seen = new HashSet<>();
    for (Vector v : out) {
      if (!seen.add(v.id())) {
        throw new IllegalStateException("duplicate vector id " + v.id());
      }
    }
    return out;
  }

  // ── tests/conformance ───────────────────────────────────────────────────

  /**
   * The ids amaru's {@code build.rs} overrides to "out of budget" ({@code OUT_OF_BUDGET_TESTS}),
   * read from the checkout so a pin bump follows it.
   */
  static Set<String> outOfBudgetOverrides(Path amaru) throws IOException {
    String rs = Files.readString(amaru.resolve("crates/amaru-uplc/build.rs"));
    Matcher m =
        Pattern.compile(
                "const OUT_OF_BUDGET_TESTS:\\s*&\\[&str\\]\\s*=\\s*&\\[(.*?)\\];", Pattern.DOTALL)
            .matcher(rs);
    if (!m.find()) {
      throw new IllegalStateException("OUT_OF_BUDGET_TESTS not found in build.rs");
    }
    Set<String> ids = new HashSet<>();
    Matcher s = Pattern.compile("\"([^\"]+)\"").matcher(m.group(1));
    while (s.find()) {
      ids.add(s.group(1));
    }
    return ids;
  }

  private static List<Vector> corpus(Path amaru) throws IOException {
    Path root = amaru.resolve(TESTS).resolve("conformance");
    Set<String> overrides = outOfBudgetOverrides(amaru);
    List<Vector> out = new ArrayList<>();
    Set<String> overridden = new HashSet<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path p : (Iterable<Path>) files.filter(NdcUplcVectors::isProgram)::iterator) {
        Path dir = p.getParent();
        String rel = root.relativize(dir).toString().replace('\\', '/');
        String id = slug(rel, '_');
        String title = slug(dir.getFileName().toString(), ' ');
        String group = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/')) : "";
        boolean override = overrides.contains(id);
        if (override) {
          overridden.add(id);
        }
        out.add(new Vector(id, title, group, p, PlutusLanguage.PLUTUS_V3, 11, override));
      }
    }
    if (!overridden.equals(overrides)) {
      throw new IllegalStateException(
          "OUT_OF_BUDGET_TESTS names vectors that do not exist: "
              + overrides
              + " vs "
              + overridden);
    }
    return out;
  }

  /** amaru's test name: the case directory, every non-alphanumeric character as {@code sep}. */
  private static String slug(String path, char sep) {
    StringBuilder sb = new StringBuilder();
    for (char c : path.toLowerCase().toCharArray()) {
      sb.append(Character.isLetterOrDigit(c) ? c : sep);
    }
    return sb.toString();
  }

  private static boolean isProgram(Path p) {
    return Files.isRegularFile(p) && p.getFileName().toString().endsWith(".uplc");
  }

  // ── tests/conformance_extra ─────────────────────────────────────────────

  /**
   * {@code regression_case!(name, "path"[, PlutusVersion::Vn, PROTOCOL_VERSION_nn]);}: the four-
   * argument form names the versions; the two-argument form means V3 at protocol version 10 (the
   * macro's first arm).
   */
  private static final Pattern REGRESSION_CASE =
      Pattern.compile(
          "^regression_case!\\(\\s*([a-z0-9_]+)\\s*,\\s*\"([^\"]+)\""
              + "(?:\\s*,\\s*PlutusVersion::(V[123])\\s*,\\s*PROTOCOL_VERSION_(\\d+))?\\s*\\)\\s*;",
          Pattern.MULTILINE);

  private static List<Vector> regressions(Path amaru) throws IOException {
    Path tests = amaru.resolve(TESTS);
    Path root = tests.resolve("conformance_extra");
    String rs = Files.readString(tests.resolve("conformance_extra.rs"), StandardCharsets.UTF_8);
    List<Vector> out = new ArrayList<>();
    Matcher m = REGRESSION_CASE.matcher(rs);
    while (m.find()) {
      String id = m.group(1);
      Path program = tests.resolve(m.group(2));
      if (!isProgram(program)) {
        throw new IllegalStateException("regression case " + id + ": no program at " + program);
      }
      PlutusLanguage language =
          m.group(3) == null
              ? PlutusLanguage.PLUTUS_V3
              : switch (m.group(3)) {
                case "V1" -> PlutusLanguage.PLUTUS_V1;
                case "V2" -> PlutusLanguage.PLUTUS_V2;
                default -> PlutusLanguage.PLUTUS_V3;
              };
      int pv = m.group(4) == null ? 10 : Integer.parseInt(m.group(4));
      String rel = root.relativize(program.getParent()).toString().replace('\\', '/');
      String group = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/')) : "";
      out.add(new Vector(id, id.replace('_', ' '), group, program, language, pv, false));
    }
    return out;
  }

  /** Read a vector file, with the CRLF normalisation amaru's harness applies. */
  static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
