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
package com.zw3rk.bean.testkit.ledgerrules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes bean's {@code ledger-rules} report in the pragma format: the envelope ({@code
 * schema_version}, {@code scenario}, {@code generated_at}, {@code implementation}), the {@code
 * corpus}, {@code totals} and one {@code {id, result}} row per fixture, nothing else (the schema
 * allows no more, and the suite keeps fixture metadata itself).
 *
 * <p>A row's {@code result} is exactly {@code "pass"} when the fixture's expectation was met (a
 * pass fixture accepted, or a fail fixture rejected with the expected predicate). Otherwise it is
 * what bean did: the observed predicate name, or {@code Accepted} for a fail fixture that bean
 * accepted. The suite scores only {@code result == "pass"}, so {@code totals.passed} is the number
 * of such rows.
 *
 * <p>The details file, written beside the report directory so it is outside the validated one,
 * keeps for every row the expectation, the observed name and bean's own message, path and
 * structured variant.
 */
public final class LedgerRulesReport {

  /** The scenario id of this report. */
  public static final String SCENARIO = "ledger-rules";

  /**
   * One fixture's row.
   *
   * @param id the five-digit fixture id
   * @param matched whether the fixture's expectation was met
   * @param reported what a non-pass row says (the observed predicate name)
   * @param detail everything else worth keeping for the details file: String, Number, Boolean,
   *     null, List and Map values only
   */
  public record Row(String id, boolean matched, String reported, Map<String, Object> detail) {
    public Row {
      if (!id.matches("[0-9]{5}")) {
        throw new IllegalArgumentException("fixture id must be five digits: " + id);
      }
      if (!matched && (reported == null || reported.isEmpty() || reported.equals("pass"))) {
        throw new IllegalArgumentException(id + ": a non-pass row needs a name other than pass");
      }
    }

    /** The report's {@code result} string. */
    public String result() {
      return matched && reported.equals("Accepted") ? "pass" : reported;
    }
  }

  /** What {@link #write} produced. */
  public record Written(Path report, Path details, int passed, int failed, int total) {}

  private LedgerRulesReport() {}

  /**
   * Write {@code <reportDir>/ledger-rules.json} and {@code
   * <reportDir>/../ndc-details/ledger-rules.json}.
   *
   * @param corpus the corpus string of the envelope
   * @param implementation the {@code implementation} object (must name the implementation)
   * @param detailsHeader extra top-level entries of the details file (posture, counters)
   * @param rows one row per fixture; ids must be unique
   */
  public static Written write(
      Path reportDir,
      Instant generatedAt,
      String corpus,
      Map<String, Object> implementation,
      Map<String, Object> detailsHeader,
      List<Row> rows) {
    return write(reportDir, generatedAt, null, corpus, implementation, detailsHeader, rows);
  }

  /**
   * Write {@code <reportDir>/ledger-rules.json} and {@code
   * <reportDir>/../ndc-details/ledger-rules.json}.
   *
   * @param datasetCommit the 40-hex Amaru commit that last changed the scenario corpus, recorded
   *     as {@code dataset_commit} (the suite marks a report without it Outdated); null or empty
   *     omits the field
   * @param corpus the corpus string of the envelope
   * @param implementation the {@code implementation} object (must name the implementation)
   * @param detailsHeader extra top-level entries of the details file (posture, counters)
   * @param rows one row per fixture; ids must be unique
   */
  public static Written write(
      Path reportDir,
      Instant generatedAt,
      String datasetCommit,
      String corpus,
      Map<String, Object> implementation,
      Map<String, Object> detailsHeader,
      List<Row> rows) {
    Set<String> seen = new HashSet<>();
    int passed = 0;
    for (Row r : rows) {
      if (!seen.add(r.id())) {
        throw new IllegalArgumentException("duplicate fixture id " + r.id());
      }
      if (r.matched()) {
        passed++;
      }
    }
    int total = rows.size();
    String stamp = generatedAt.truncatedTo(ChronoUnit.SECONDS).toString();

    if (datasetCommit != null && !datasetCommit.isEmpty() && !datasetCommit.matches("[0-9a-f]{40}")) {
      throw new IllegalArgumentException("dataset_commit must be 40 hex, got: " + datasetCommit);
    }
    StringBuilder rep = new StringBuilder();
    rep.append("{\n  \"version\": \"1\",\n  \"scenario\": ").append(Json.quote(SCENARIO));
    rep.append(",\n  \"generated_at\": ").append(Json.quote(stamp));
    if (datasetCommit != null && !datasetCommit.isEmpty()) {
      rep.append(",\n  \"dataset_commit\": ").append(Json.quote(datasetCommit));
    }
    rep.append(",\n  \"implementation\": ").append(render(implementation, 2));
    rep.append(",\n  \"corpus\": ").append(Json.quote(corpus));
    rep.append(",\n  \"totals\": {\"passed\": ").append(passed);
    rep.append(", \"failed\": ").append(total - passed);
    rep.append(", \"total\": ").append(total).append("},\n  \"scenarios\": [\n");
    for (int i = 0; i < rows.size(); i++) {
      Row r = rows.get(i);
      rep.append("    {\"id\": ").append(Json.quote(r.id()));
      rep.append(", \"result\": ").append(Json.quote(r.result())).append("}");
      rep.append(i + 1 < rows.size() ? ",\n" : "\n");
    }
    rep.append("  ]\n}\n");

    StringBuilder det = new StringBuilder("{\n  \"generated_at\": ").append(Json.quote(stamp));
    for (Map.Entry<String, Object> e : detailsHeader.entrySet()) {
      det.append(",\n  ")
          .append(Json.quote(e.getKey()))
          .append(": ")
          .append(render(e.getValue(), 2));
    }
    det.append(",\n  \"totals\": {\"passed\": ").append(passed);
    det.append(", \"failed\": ").append(total - passed);
    det.append(", \"total\": ").append(total).append("},\n  \"fixtures\": [\n");
    for (int i = 0; i < rows.size(); i++) {
      Row r = rows.get(i);
      det.append("    {\"id\": ").append(Json.quote(r.id()));
      det.append(", \"result\": ").append(Json.quote(r.result()));
      for (Map.Entry<String, Object> e : r.detail().entrySet()) {
        det.append(", ")
            .append(Json.quote(e.getKey()))
            .append(": ")
            .append(render(e.getValue(), 4));
      }
      det.append("}").append(i + 1 < rows.size() ? ",\n" : "\n");
    }
    det.append("  ]\n}\n");

    Path report = reportDir.resolve(SCENARIO + ".json");
    Path details = detailsFile(reportDir);
    try {
      Files.createDirectories(reportDir);
      Files.createDirectories(details.getParent());
      Files.writeString(report, rep.toString(), StandardCharsets.UTF_8);
      Files.writeString(details, det.toString(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("cannot write the ledger-rules report under " + reportDir, e);
    }
    return new Written(report, details, passed, total - passed, total);
  }

  /** Where the details file of a report directory goes: outside the validated directory. */
  public static Path detailsFile(Path reportDir) {
    return reportDir.resolveSibling("ndc-details").resolve(SCENARIO + ".json");
  }

  /** JSON for String, Number, Boolean, null, List and Map values; anything else is a bug. */
  static String render(Object v, int indent) {
    if (v == null) {
      return "null";
    }
    if (v instanceof String s) {
      return Json.quote(s);
    }
    if (v instanceof Number || v instanceof Boolean) {
      return v.toString();
    }
    if (v instanceof List<?> l) {
      StringBuilder sb = new StringBuilder("[");
      for (int i = 0; i < l.size(); i++) {
        sb.append(i == 0 ? "" : ", ").append(render(l.get(i), indent));
      }
      return sb.append("]").toString();
    }
    if (v instanceof Map<?, ?> m) {
      StringBuilder sb = new StringBuilder("{");
      boolean first = true;
      for (Map.Entry<?, ?> e : m.entrySet()) {
        sb.append(first ? "" : ", ").append(Json.quote(String.valueOf(e.getKey()))).append(": ");
        sb.append(render(e.getValue(), indent));
        first = false;
      }
      return sb.append("}").toString();
    }
    throw new IllegalArgumentException("cannot render " + v.getClass());
  }
}
