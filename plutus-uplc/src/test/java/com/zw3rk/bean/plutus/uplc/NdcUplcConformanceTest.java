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
    assertGateAgreesWithTheFlatRoute(vectors);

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

  /**
   * The runner's availability gate against the flat route on every vector's own program: where the
   * flat route decodes the program as the vector's language at its protocol version the gate must
   * accept it, and where it refuses it for availability the gate must refuse it too ({@code
   * NdcUplcGateTest} proves the same over every builtin and version).
   */
  private static void assertGateAgreesWithTheFlatRoute(List<Vector> vectors) {
    int agree = 0;
    int inconclusive = 0;
    List<String> disagreements = new ArrayList<>();
    for (Vector v : vectors) {
      UplcAst.Program p;
      try {
        p = UplcParser.toDeBruijn(UplcParser.parse(NdcUplcVectors.read(v.program())));
      } catch (RuntimeException e) {
        continue; // does not parse: no gate to compare
      }
      String d = NdcUplcGateTest.disagreement(p, v.language(), v.protocolMajor());
      if (d == null) {
        agree++;
      } else if (d.equals(NdcUplcGateTest.INCONCLUSIVE)) {
        inconclusive++;
      } else {
        disagreements.add(v.id() + ": " + d);
      }
    }
    System.out.printf(
        "NDC uplc gate vs flat route: %d agree, %d inconclusive, %d disagree%n",
        agree, inconclusive, disagreements.size());
    assertTrue(disagreements.isEmpty(), "gate and flat route disagree: " + disagreements);
  }

  // ── cost models ─────────────────────────────────────────────────────────

  /**
   * One entry per cost-model id of the reference. Every one is built by {@link
   * NdcUplcRunner#costParts} from the template {@link CostModelTemplate#forLanguageAndProtocol}
   * names, so a model that cannot be built fails the run. What each was checked against is stated
   * only where this run checked it: amaru's V3 protocol-10 vector is embedded in {@code
   * conformance_extra.rs} and is compared leaf by leaf with bean's, see {@link
   * #compareWithAmaruV3Protocol10}.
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
        check = compareWithAmaruV3Protocol10(amaru, language, pv, flat);
      } else {
        check =
            "no leaf compared with amaru's built-in defaults in this run (not in the fetched"
                + " paths)";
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
              + " template; "
              + check
              + ".");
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

  /**
   * The statement of what this run compared of the {@code v3-pv10-conformance} model, built from
   * the comparison itself so that it claims only what was compared. Amaru's vector has fewer values
   * than the 350 leaves bean builds; every leaf past its end is named as not compared, with the
   * builtins it belongs to and whether a script at this language and protocol version can reach
   * them.
   */
  private static String compareWithAmaruV3Protocol10(
      Path amaru, PlutusLanguage language, int pv, long[] flat) throws IOException {
    long[] amaruVector = amaruV3Protocol10Vector(amaru);
    List<String> names = CostModelParamOrder.names(language);
    NdcUplcCostModelCheck.Comparison c = NdcUplcCostModelCheck.compare(names, flat, amaruVector);
    StringBuilder sb = new StringBuilder();
    sb.append("bean builds ")
        .append(c.beanLeaves())
        .append(" leaves; the first ")
        .append(c.compared())
        .append(" (")
        .append(names.get(0))
        .append(" .. ")
        .append(names.get(c.compared() - 1))
        .append(") were compared one by one with the ")
        .append(c.referenceValues())
        .append("-value vector embedded in amaru's conformance_extra.rs: ")
        .append(c.differences().size())
        .append(" differences");
    if (!c.differences().isEmpty()) {
      sb.append(" (first: ").append(c.differences().get(0)).append(")");
    }
    if (c.notCompared().isEmpty()) {
      return sb.toString();
    }
    List<String> builtins = NdcUplcCostModelCheck.builtinsOf(c.notCompared());
    List<String> reachable = NdcUplcCostModelCheck.reachable(builtins, language, pv);
    sb.append("; the remaining ")
        .append(c.notCompared().size())
        .append(" leaves (")
        .append(c.compared() + 1)
        .append("-")
        .append(c.beanLeaves())
        .append(", ")
        .append("the cost functions of ")
        .append(String.join(", ", builtins))
        .append(") NOT compared: amaru's vector has no value for them, bean fills them from its ")
        .append(CostModelTemplate.forLanguageAndProtocol(language, pv))
        .append(" template. ");
    if (reachable.isEmpty()) {
      sb.append("None of those builtins is available to a PlutusV3 script at protocol version ")
          .append(pv)
          .append(
              " (BuiltinAvailability), so the gate refuses them and no vector scored under"
                  + " this model reaches their cost");
    } else {
      sb.append("These are available to a PlutusV3 script at protocol version ")
          .append(pv)
          .append(" and so can be reached, uncompared: ")
          .append(String.join(", ", reachable));
    }
    return sb.toString();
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
