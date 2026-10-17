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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcUplcRunner.Row;
import com.zw3rk.bean.plutus.uplc.NdcUplcVectors.Vector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Writes bean's {@code uplc-conformance} report for the node-diversity-conformance suite ({@code
 * conformance/ndc/README.md}): amaru's 1,059 UPLC vectors, run in restricting mode, evaluation and
 * budget scored separately. {@code ./gradlew :plutus-uplc:ndcUplcReport}; excluded from {@code
 * test}.
 *
 * <p>The inputs are the fetched amaru checkout ({@code <ndc.cache>/amaru}) and, to prove the rows
 * line up with the suite's reference report, pragma's {@code uplc-conformance/preview/amaru.json}.
 * A missing input fails the run: there is no skipped or empty report. A row that does not pass does
 * <em>not</em> fail the run: the report is the result. What fails it is a malformed run (the rows
 * do not match the reference, or the cost models do not build).
 */
@Tag("ndc")
@Tag("ndc-uplc")
final class NdcUplcConformanceTest {

  private static final String REFERENCE = "pragma/scenarios/uplc-conformance/preview/amaru.json";

  /** The six cost-model ids of the reference report, in its order. */
  private static final List<String> COST_MODEL_IDS =
      List.of(
          "v1-pv10-default",
          "v1-pv11-default",
          "v2-pv10-default",
          "v2-pv11-default",
          "v3-pv10-conformance",
          "v3-pv11-default");

  @Test
  void writesTheUplcConformanceReport() throws IOException {
    Path cache = required("ndc.cache");
    Path reportDir = required("ndc.reportDir");
    Path amaru = cache.resolve("amaru");
    Path reference = cache.resolve(REFERENCE);
    if (!Files.isRegularFile(reference)) {
      fail("reference report missing: " + reference + " (run `make ndc-fetch`)");
    }

    List<Vector> vectors = NdcUplcVectors.load(amaru);
    assertLinesUpWithReference(vectors, reference);

    NdcUplcRunner runner = new NdcUplcRunner();
    List<Row> rows = new ArrayList<>();
    for (Vector v : vectors) {
      rows.add(runner.run(v));
    }
    List<Map<String, Object>> costModels = costModels(runner, amaru, vectors);

    Files.createDirectories(reportDir);
    Files.writeString(
        reportDir.resolve("uplc-conformance.json"),
        NdcUplcReport.toJson(NdcUplcReport.document(rows, costModels)));

    summarise(rows);
    assertEquals(1059, rows.size(), "the reference has 1,059 rows");
  }

  /** The vectors are exactly the reference's rows: same ids, titles, groups and cost-model ids. */
  private static void assertLinesUpWithReference(List<Vector> vectors, Path reference)
      throws IOException {
    Map<String, Object> ref = MiniJson.parseObject(Files.readString(reference));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) ref.get("scenarios");
    assertEquals(rows.size(), vectors.size(), "row count against the reference");
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> r = rows.get(i);
      Vector v = vectors.get(i);
      assertEquals(r.get("id"), v.id(), "id #" + i);
      assertEquals(r.get("title"), v.title(), "title of " + v.id());
      assertEquals(r.get("group"), v.group(), "group of " + v.id());
      assertEquals(r.get("cost_model_id"), v.costModelId(), "cost model of " + v.id());
    }
  }

  // ── cost models ─────────────────────────────────────────────────────────

  /**
   * One entry per cost-model id of the reference. Every one is built by {@link
   * NdcUplcRunner#costParts} from the template {@link CostModelTemplate#forLanguageAndProtocol}
   * names, so a model that cannot be built fails the run. What each was checked against is stated
   * only where this run checked it: amaru's V3 protocol-10 vector is embedded in {@code
   * conformance_extra.rs} and is compared leaf by leaf with bean's.
   */
  private static List<Map<String, Object>> costModels(
      NdcUplcRunner runner, Path amaru, List<Vector> vectors) throws IOException {
    Map<String, Vector> byModel = new TreeMap<>();
    for (Vector v : vectors) {
      byModel.putIfAbsent(v.costModelId(), v);
    }
    assertEquals(
        COST_MODEL_IDS,
        List.copyOf(byModel.keySet()).stream().sorted().toList(),
        "cost models in use");
    List<Map<String, Object>> out = new ArrayList<>();
    for (String id : COST_MODEL_IDS) {
      Vector v = byModel.get(id);
      PlutusLanguage language = v.language();
      int pv = v.protocolMajor();
      assertTrue(runner.costParts(language, pv) != null, id + " builds");
      CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(language, pv);
      long[] flat = CostModelFromFlat.flatten(language, template);
      String check;
      if (id.equals("v3-pv10-conformance")) {
        long[] amaruVector = amaruV3Protocol10Vector(amaru);
        int diffs = 0;
        for (int i = 0; i < amaruVector.length; i++) {
          if (i >= flat.length || flat[i] != amaruVector[i]) {
            diffs++;
          }
        }
        check =
            "compared in this run with the "
                + amaruVector.length
                + "-parameter vector embedded in amaru's conformance_extra.rs: "
                + diffs
                + " differences";
      } else {
        check =
            "not compared with amaru's built-in defaults in this run (not in the fetched paths)";
      }
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", id);
      m.put(
          "description",
          "bean's cost model for Plutus"
              + id.substring(0, 2).toUpperCase()
              + " at protocol version "
              + pv
              + ": the "
              + flat.length
              + "-parameter order folded onto bean's "
              + template
              + " template ("
              + check
              + ").");
      m.put("plutus_version", id.substring(0, 2).toUpperCase());
      m.put("protocol_version", pv + ".0");
      m.put(
          "source",
          "cardano-bean plutus-uplc CostModelFromFlat.flatten + fromFlatList, template "
              + template);
      out.add(m);
    }
    return out;
  }

  /** The {@code v3_costs} array of amaru's {@code conformance_extra.rs}. */
  private static long[] amaruV3Protocol10Vector(Path amaru) throws IOException {
    String rs =
        Files.readString(amaru.resolve(NdcUplcVectors.TESTS).resolve("conformance_extra.rs"));
    Matcher m =
        Pattern.compile("let v3_costs:\\s*&\\[i64\\]\\s*=\\s*&\\[(.*?)\\];", Pattern.DOTALL)
            .matcher(rs);
    if (!m.find()) {
      throw new IllegalStateException("v3_costs not found in conformance_extra.rs");
    }
    return java.util.Arrays.stream(m.group(1).split(","))
        .map(String::strip)
        .filter(s -> !s.isEmpty())
        .mapToLong(Long::parseLong)
        .toArray();
  }

  // ── output ──────────────────────────────────────────────────────────────

  private static void summarise(List<Row> rows) {
    NdcUplcReport.Totals all = NdcUplcReport.rowTotals(rows);
    NdcUplcReport.Totals eval = NdcUplcReport.evaluationTotals(rows);
    NdcUplcReport.Totals budget = NdcUplcReport.budgetTotals(rows);
    System.out.printf(
        "NDC uplc-conformance: %d/%d rows passed; evaluation %d/%d; budget %d/%d%n",
        all.passed(), all.total(), eval.passed(), eval.total(), budget.passed(), budget.total());
    for (Row r : rows) {
      if (!r.passed()) {
        System.out.printf(
            "NDC-UPLC-FAIL %s [%s] eval=%s/%s budget=%s %s%n",
            r.vector().id(),
            r.vector().costModelId(),
            r.evaluation().expected(),
            r.evaluation().actual(),
            r.budget().passed(),
            r.error());
      }
    }
  }

  private static Path required(String property) {
    String v = System.getProperty(property);
    if (v == null || v.isBlank()) {
      fail("system property " + property + " is unset (run through the ndcUplcReport task)");
    }
    return Path.of(v);
  }
}
