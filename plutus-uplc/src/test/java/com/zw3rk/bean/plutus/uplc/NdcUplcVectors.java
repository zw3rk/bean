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

  /**
   * The seven {@code dropList} vectors that exhaust the scenario's 10B CPU ceiling in restricting
   * mode ({@code scenarios/uplc-conformance/expectations.json}).
   */
  static final Set<String> OUT_OF_BUDGET_IDS =
      Set.of(
          "builtin_semantics_droplist_count_beyond_u64_v3",
          "builtin_semantics_droplist_droplist_09_v3",
          "builtin_semantics_droplist_droplist_10_v3",
          "builtin_semantics_droplist_droplist_14_v3",
          "builtin_semantics_droplist_droplist_15_v3",
          "builtin_semantics_droplist_droplist_16_v3",
          "builtin_semantics_droplist_negative_count_beyond_u64_v3");

  /** One vector: where it is, and the language and protocol version it runs under. */
  record Vector(
      String id,
      String title,
      String group,
      Path program,
      PlutusLanguage language,
      int protocolMajor,
      boolean overriddenToOutOfBudget) {

    String plutusVersion() {
      return switch (language) {
        case PLUTUS_V1 -> "V1";
        case PLUTUS_V2 -> "V2";
        case PLUTUS_V3 -> "V3";
      };
    }

    String protocolVersion() {
      return protocolMajor + ".0";
    }

    String key() {
      return id + "@" + plutusVersion() + "@" + protocolVersion();
    }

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
      String file = program.getFileName().toString();
      String stem = file.endsWith(".uplc") ? file.substring(0, file.length() - 5) : file;
      Path dotBudget = program.resolveSibling(stem + ".budget");
      return Files.isRegularFile(dotBudget)
          ? dotBudget
          : program.resolveSibling(file + ".budget.expected");
    }
  }

  /** All vectors of the unpacked {@code uplc-conformance} corpus at {@code uplcRoot}. */
  static List<Vector> load(Path uplcRoot) throws IOException {
    if (!Files.isDirectory(uplcRoot.resolve("protocol-version-10"))
        || !Files.isDirectory(uplcRoot.resolve("protocol-version-11"))) {
      throw new IllegalStateException(
          "uplc-conformance corpus missing under " + uplcRoot + " (run `make ndc-fetch`)");
    }
    List<Vector> out = new ArrayList<>();
    Set<String> overridden = new HashSet<>();
    for (int pv : List.of(10, 11)) {
      Path pvDir = uplcRoot.resolve("protocol-version-" + pv);
      try (Stream<Path> files = Files.walk(pvDir)) {
        for (Path p : (Iterable<Path>) files.filter(NdcUplcVectors::isProgram)::iterator) {
          Path dir = p.getParent();
          String rel = pvDir.relativize(dir).toString().replace('\\', '/');
          int slash = rel.indexOf('/');
          if (slash <= 0) {
            throw new IllegalStateException("unexpected vector path: " + p);
          }
          String langTag = rel.substring(0, slash);
          String caseRel = rel.substring(slash + 1);
          PlutusLanguage language =
              switch (langTag) {
                case "v1" -> PlutusLanguage.PLUTUS_V1;
                case "v2" -> PlutusLanguage.PLUTUS_V2;
                case "v3" -> PlutusLanguage.PLUTUS_V3;
                default -> throw new IllegalStateException("unknown language dir: " + langTag);
              };
          String id = slug(caseRel, '_') + "_" + langTag;
          String title =
              dir.getFileName()
                  .toString()
                  .toLowerCase(java.util.Locale.ROOT)
                  .replace('-', ' ')
                  .replace('_', ' ');
          String group =
              caseRel.contains("/") ? caseRel.substring(0, caseRel.lastIndexOf('/')) : "";
          boolean override = OUT_OF_BUDGET_IDS.contains(id);
          if (override) {
            overridden.add(id);
          }
          out.add(new Vector(id, title, group, p, language, pv, override));
        }
      }
    }
    if (!overridden.equals(OUT_OF_BUDGET_IDS)) {
      throw new IllegalStateException(
          "OUT_OF_BUDGET_IDS names vectors that do not exist: "
              + OUT_OF_BUDGET_IDS
              + " vs "
              + overridden);
    }
    out.sort(Comparator.comparing(Vector::key));
    Set<String> seen = new HashSet<>();
    for (Vector v : out) {
      if (!seen.add(v.key())) {
        throw new IllegalStateException("duplicate vector key " + v.key());
      }
    }
    return out;
  }

  /** Test name: the case directory, every non-alphanumeric character as {@code sep}. */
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

  /** Read a vector file, with the CRLF normalisation amaru's harness applies. */
  static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
