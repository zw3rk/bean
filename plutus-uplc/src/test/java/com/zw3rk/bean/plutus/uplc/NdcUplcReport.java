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

import com.zw3rk.bean.plutus.uplc.NdcUplcRunner.Dimension;
import com.zw3rk.bean.plutus.uplc.NdcUplcRunner.Row;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code uplc-conformance} report in the suite's format ({@code
 * scenarios/uplc-conformance/schema.json}): the envelope, the cost models, the totals and one row
 * per vector, as a JSON document.
 */
final class NdcUplcReport {

  private NdcUplcReport() {}

  /** What a reader of the report needs to know about how the runner decides a row. */
  private static final List<String> NOTES =
      List.of(
          "Availability gate: the declared Plutus Core version and every builtin of a program are"
              + " checked with production's PlcVersionAvailability.isAvailable and"
              + " BuiltinAvailability.isAvailable, the two predicates the flat decoder calls"
              + " (UplcFlatDecoder.decodeProgram, decodeBuiltinIndex). The walk over the term is"
              + " test code, because the flat route checks while it decodes bytes; NdcUplcGateTest"
              + " shows it equivalent to the flat route, in every language at protocol versions 1"
              + " to 14, for each canonical builtin (tags below 200) alone as the whole term of a"
              + " 1.0.0 program and for the Plutus Core versions 0.0.0, 1.0.0, 1.1.0, 1.2.0, 2.0.0"
              + " and 999.0.0 on a unit constant, and for dropList under nine term forms in"
              + " PlutusV3 at protocol versions 10 and 11. The report run also compares the two on"
              + " each vector's own program (inconclusive where the flat route stops for another"
              + " reason). The decoder's bounds refusals (constr fields, constant type size) are"
              + " not availability refusals and are not compared. A refusal is an evaluation"
              + " failure.");

  /** Said in the report of a run under {@code -Dndc.uplc.strictParse=true}. */
  private static final String STRICT_NOTE =
      "Strict textual parse (-Dndc.uplc.strictParse=true): programs and goldens are read with"
          + " UplcParser.parse(text, PlutusRules.LEGACY_1_68), which refuses a value literal that"
          + " is not in canonical form, instead of the canonicalising reading the vendored corpus"
          + " pins. This is an opt-in measurement, not bean's default report.";

  /** The notes of this run: {@link #NOTES}, and the parse mode when it is not the default. */
  static List<String> notes() {
    if (!NdcUplcRunner.strictParse()) {
      return NOTES;
    }
    List<String> all = new ArrayList<>(NOTES);
    all.add(STRICT_NOTE);
    return all;
  }

  /** Totals of one dimension, or of the report. */
  record Totals(int total, int passed, int failed) {
    Map<String, Object> json() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("passed", passed);
      m.put("failed", failed);
      m.put("total", total);
      return m;
    }
  }

  static Totals evaluationTotals(List<Row> rows) {
    int passed =
        (int) rows.stream().filter(r -> Boolean.TRUE.equals(r.evaluation().passed())).count();
    return new Totals(rows.size(), passed, rows.size() - passed);
  }

  /**
   * Budget is scored only for the rows whose golden is a success (those with a non-null verdict).
   */
  static Totals budgetTotals(List<Row> rows) {
    int total = (int) rows.stream().filter(r -> r.budget().passed() != null).count();
    int passed = (int) rows.stream().filter(r -> Boolean.TRUE.equals(r.budget().passed())).count();
    return new Totals(total, passed, total - passed);
  }

  static Totals rowTotals(List<Row> rows) {
    int passed = (int) rows.stream().filter(Row::passed).count();
    return new Totals(rows.size(), passed, rows.size() - passed);
  }

  /** The report document: {@code costModels} are ready-made objects of the schema's cost_model. */
  static Map<String, Object> document(List<Row> rows, List<Map<String, Object>> costModels) {
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("schema_version", "1");
    doc.put("scenario", "uplc-conformance");
    doc.put(
        "generated_at",
        OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toString());
    Map<String, Object> impl = new LinkedHashMap<>();
    impl.put("name", "cardano-bean");
    impl.put("language", "Java");
    impl.put("notes", notes());
    doc.put("implementation", impl);
    doc.put("corpus", "amaru-uplc/conformance");
    // The vectors run under several (language, protocol version) pairs, each with its own model.
    doc.put("protocol_version", "mixed");
    doc.put("cost_models", costModels);

    Totals all = rowTotals(rows);
    Map<String, Object> totals = new LinkedHashMap<>();
    totals.put("total", all.total());
    totals.put("passed", all.passed());
    totals.put("failed", all.failed());
    totals.put("evaluation", evaluationTotals(rows).json());
    totals.put("budget", budgetTotals(rows).json());
    doc.put("totals", totals);

    List<Object> scenarios = new ArrayList<>();
    for (Row r : rows) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", r.vector().id());
      m.put("title", r.vector().title());
      m.put("group", r.vector().group());
      m.put("evaluation", dimension(r.evaluation()));
      m.put("budget", dimension(r.budget()));
      m.put("cost_model_id", r.vector().costModelId());
      m.put("passed", r.passed());
      if (r.error() != null) {
        m.put("error", r.error());
      }
      scenarios.add(m);
    }
    doc.put("scenarios", scenarios);
    return doc;
  }

  private static Map<String, Object> dimension(Dimension d) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("expected", d.expected());
    m.put("actual", d.actual());
    m.put("passed", d.passed());
    return m;
  }

  // ── JSON ────────────────────────────────────────────────────────────────

  /** Serialise maps (insertion order), lists, strings, numbers, booleans and {@code null}. */
  static String toJson(Object value) {
    StringBuilder sb = new StringBuilder();
    write(sb, value, 0);
    return sb.append('\n').toString();
  }

  private static void write(StringBuilder sb, Object v, int indent) {
    switch (v) {
      case null -> sb.append("null");
      case String s -> string(sb, s);
      case Boolean b -> sb.append(b);
      case Number n -> sb.append(n);
      case Map<?, ?> m -> {
        if (m.isEmpty()) {
          sb.append("{}");
          return;
        }
        sb.append("{\n");
        int i = 0;
        for (Map.Entry<?, ?> e : m.entrySet()) {
          pad(sb, indent + 1);
          string(sb, String.valueOf(e.getKey()));
          sb.append(": ");
          write(sb, e.getValue(), indent + 1);
          sb.append(++i < m.size() ? ",\n" : "\n");
        }
        pad(sb, indent);
        sb.append('}');
      }
      case List<?> l -> {
        if (l.isEmpty()) {
          sb.append("[]");
          return;
        }
        sb.append("[\n");
        for (int i = 0; i < l.size(); i++) {
          pad(sb, indent + 1);
          write(sb, l.get(i), indent + 1);
          sb.append(i + 1 < l.size() ? ",\n" : "\n");
        }
        pad(sb, indent);
        sb.append(']');
      }
      default -> throw new IllegalArgumentException("not JSON: " + v.getClass());
    }
  }

  private static void pad(StringBuilder sb, int indent) {
    sb.append("  ".repeat(indent));
  }

  private static void string(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append('"');
  }
}
