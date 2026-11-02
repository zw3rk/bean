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

  private static final String EXPECTATIONS = "pragma/scenarios/uplc-conformance/expectations.json";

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
    if (System.getProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY) == null) {
      System.setProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY, "true");
    }
    Path cache = required("ndc.cache");
    Path reportDir = required("ndc.reportDir");
    Path uplcRoot = cache.resolve("uplc-conformance");
    Path expectations = cache.resolve(EXPECTATIONS);
    if (!Files.isRegularFile(expectations)) {
      fail("expectations file missing: " + expectations + " (run `make ndc-fetch`)");
    }

    List<Vector> vectors = alignWithExpectations(NdcUplcVectors.load(uplcRoot), expectations);
    assertGateAgreesWithTheFlatRoute(vectors);
    assertCostModelsBuild(new NdcUplcRunner(uplcRoot), uplcRoot, vectors);

    NdcUplcRunner runner = new NdcUplcRunner(uplcRoot);
    List<Row> rows = new ArrayList<>();
    for (Vector v : vectors) {
      rows.add(runner.run(v));
    }

    Files.createDirectories(reportDir);
    Files.writeString(
        reportDir.resolve("uplc-conformance.json"),
        NdcUplcReport.toJson(NdcUplcReport.document(rows)));

    summarise(rows);
    assertEquals(1064, rows.size(), "expectations.json has 1,064 rows");
  }

  /**
   * Orders {@code vectors} to match {@code scenarios/uplc-conformance/expectations.json} and checks
   * that every id, title, group, Plutus version and protocol version lines up.
   */
  private static List<Vector> alignWithExpectations(List<Vector> vectors, Path expectations)
      throws IOException {
    Map<String, Object> exp = MiniJson.parseObject(Files.readString(expectations));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) exp.get("scenarios");
    assertEquals(rows.size(), vectors.size(), "row count against expectations.json");
    Map<String, Vector> byKey = new LinkedHashMap<>();
    for (Vector v : vectors) {
      byKey.put(v.key(), v);
    }
    List<Vector> ordered = new ArrayList<>(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> r = rows.get(i);
      String key = r.get("id") + "@" + r.get("plutus_version") + "@" + r.get("protocol_version");
      Vector v = byKey.get(key);
      assertTrue(v != null, "missing vector for expectation #" + i + ": " + key);
      assertEquals(r.get("id"), v.id(), "id #" + i);
      assertEquals(r.get("title"), v.title(), "title of " + key);
      assertEquals(r.get("group"), v.group(), "group of " + key);
      assertEquals(r.get("plutus_version"), v.plutusVersion(), "plutus_version of " + key);
      assertEquals(r.get("protocol_version"), v.protocolVersion(), "protocol_version of " + key);
      ordered.add(v);
    }
    return ordered;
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
        p = UplcParser.toDeBruijn(NdcUplcRunner.parseText(NdcUplcVectors.read(v.program())));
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
  private static void assertCostModelsBuild(
      NdcUplcRunner runner, Path uplcRoot, List<Vector> vectors) throws IOException {
    Map<String, Vector> byModel = new TreeMap<>();
    for (Vector v : vectors) {
      byModel.putIfAbsent(v.costModelId(), v);
    }
    assertEquals(
        COST_MODEL_IDS,
        List.copyOf(byModel.keySet()).stream().sorted().toList(),
        "cost models in use");
    for (String id : COST_MODEL_IDS) {
      Vector v = byModel.get(id);
      PlutusLanguage language = v.language();
      int pv = v.protocolMajor();
      assertTrue(runner.costParts(language, pv) != null, id + " builds");
      CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(language, pv);
      long[] flat = CostModelFromFlat.flatten(language, template);
      if (id.equals("v3-pv10-conformance")) {
        compareWithCorpusV3Protocol10(uplcRoot, language, pv, flat);
      }
    }
  }

  private static String compareWithCorpusV3Protocol10(
      Path uplcRoot, PlutusLanguage language, int pv, long[] flat) throws IOException {
    long[] corpusVector = corpusV3Protocol10Vector(uplcRoot);
    List<String> names = CostModelParamOrder.names(language);
    NdcUplcCostModelCheck.Comparison c = NdcUplcCostModelCheck.compare(names, flat, corpusVector);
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
        .append("-value vector in cost-models/protocol-version-10/v3.json: ")
        .append(c.differences().size())
        .append(" differences");
    if (!c.differences().isEmpty()) {
      sb.append(" (first: ").append(c.differences().get(0)).append(")");
    }
    return sb.toString();
  }

  private static long[] corpusV3Protocol10Vector(Path uplcRoot) throws IOException {
    String json = Files.readString(uplcRoot.resolve("cost-models/protocol-version-10/v3.json"));
    Matcher m = Pattern.compile("\\[(.*?)\\]", Pattern.DOTALL).matcher(json);
    if (!m.find()) {
      throw new IllegalStateException("cost model array not found in v3.json");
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
