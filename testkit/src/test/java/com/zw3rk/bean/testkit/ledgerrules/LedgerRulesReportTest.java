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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.ledgerrules.LedgerRulesReport.Row;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The pragma envelope, the totals rule and the split between report and details. */
class LedgerRulesReportTest {

  @TempDir Path tmp;

  private static Row row(String id, boolean matched, String reported, String observed) {
    Map<String, Object> d = new LinkedHashMap<>();
    d.put("observed", observed);
    d.put("monitored", Map.of());
    d.put("unwired", List.of("committee"));
    d.put("message", "a \"quoted\" message");
    return new Row(id, matched, reported, d);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object o) {
    return (Map<String, Object>) o;
  }

  @Test
  void passedCountsOnlyRowsWhoseExpectationWasMet() throws IOException {
    Path dir = tmp.resolve("build/reports/ndc");
    List<Row> rows =
        List.of(
            row("00001", true, "Accepted", "Accepted"),
            row("00002", true, "BadInputsUTxO", "BadInputsUTxO"),
            row("00003", false, "Accepted", "Accepted"),
            row("00004", false, "FeeTooSmallUTxO", "FeeTooSmallUTxO"));
    var w =
        LedgerRulesReport.write(
            dir,
            Instant.parse("2026-10-17T12:34:56.789Z"),
            "test corpus",
            Map.of("name", "cardano-bean", "language", "Java"),
            Map.of("posture", Map.of("k", "v")),
            rows);
    assertEquals(2, w.passed());
    assertEquals(2, w.failed());
    assertEquals(4, w.total());
    assertEquals(dir.resolve("ledger-rules.json"), w.report());
    assertEquals(tmp.resolve("build/reports/ndc-details/ledger-rules.json"), w.details());

    Map<String, Object> r = obj(Json.parse(Files.readString(w.report())));
    assertEquals(
        List.of(
            "version",
            "scenario",
            "generated_at",
            "implementation",
            "corpus",
            "totals",
            "scenarios"),
        List.copyOf(r.keySet()));
    assertEquals("1", r.get("version"));
    assertEquals("ledger-rules", r.get("scenario"));
    assertEquals("2026-10-17T12:34:56Z", r.get("generated_at"));
    assertEquals(Map.of("passed", 2L, "failed", 2L, "total", 4L), obj(r.get("totals")));
    List<?> sc = (List<?>) r.get("scenarios");
    assertEquals(4, sc.size());
    for (Object o : sc) {
      // The schema allows nothing but id and result in a row.
      assertEquals(List.of("id", "result"), List.copyOf(obj(o).keySet()));
    }
    assertEquals(Map.of("id", "00001", "result", "pass"), obj(sc.get(0)));
    assertEquals(Map.of("id", "00002", "result", "BadInputsUTxO"), obj(sc.get(1)));
    // A fail fixture that bean accepted is never "pass".
    assertEquals(Map.of("id", "00003", "result", "Accepted"), obj(sc.get(2)));
    assertEquals(Map.of("id", "00004", "result", "FeeTooSmallUTxO"), obj(sc.get(3)));
    assertFalse(Files.readString(w.report()).contains("quoted"), "details leak into the report");
  }

  @Test
  void datasetCommitIsRecordedWhenGiven() throws IOException {
    Path dir = tmp.resolve("dataset/out");
    var w =
        LedgerRulesReport.write(
            dir,
            Instant.parse("2026-11-07T09:16:32Z"),
            "40ba995081b2b066cab497eade9abfbc0e350970",
            "c",
            Map.of("name", "cardano-bean"),
            Map.of(),
            List.of(row("00001", true, "Accepted", "Accepted")));
    Map<String, Object> r = obj(Json.parse(Files.readString(w.report())));
    assertEquals("40ba995081b2b066cab497eade9abfbc0e350970", r.get("dataset_commit"));
    assertEquals(
        List.of(
            "version",
            "scenario",
            "generated_at",
            "dataset_commit",
            "implementation",
            "corpus",
            "totals",
            "scenarios"),
        List.copyOf(r.keySet()));
  }

  @Test
  void datasetCommitMustBeFortyHex() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerRulesReport.write(
                tmp.resolve("dataset/bad"),
                Instant.now(),
                "not-a-commit",
                "c",
                Map.of("name", "cardano-bean"),
                Map.of(),
                List.of(row("00001", true, "Accepted", "Accepted"))));
  }

  @Test
  void detailsKeepEverythingOutsideTheValidatedDirectory() throws IOException {
    Path dir = tmp.resolve("build/reports/ndc");
    var w =
        LedgerRulesReport.write(
            dir,
            Instant.parse("2026-10-17T12:34:56Z"),
            "c",
            Map.of("name", "cardano-bean"),
            Map.of("posture", Map.of("k", "v")),
            List.of(row("00009", false, "Accepted", "Accepted")));
    Map<String, Object> d = obj(Json.parse(Files.readString(w.details())));
    assertEquals(Map.of("k", "v"), d.get("posture"));
    Map<String, Object> f = obj(((List<?>) d.get("fixtures")).get(0));
    assertEquals("00009", f.get("id"));
    assertEquals("Accepted", f.get("result"));
    assertEquals("a \"quoted\" message", f.get("message"));
    assertEquals(List.of("committee"), f.get("unwired"));
    assertTrue(Files.isDirectory(dir));
    try (var s = Files.list(dir)) {
      assertEquals(List.of("ledger-rules.json"), s.map(p -> p.getFileName().toString()).toList());
    }
  }

  @Test
  void aNonPassRowCannotCallItselfPass() {
    assertThrows(IllegalArgumentException.class, () -> row("00001", false, "pass", "x"));
    assertThrows(IllegalArgumentException.class, () -> row("00001", false, "", "x"));
    assertThrows(IllegalArgumentException.class, () -> row("1", true, "x", "x"));
  }

  @Test
  void duplicateIdsAreRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerRulesReport.write(
                tmp.resolve("r/ndc"),
                Instant.now(),
                "c",
                Map.of("name", "cardano-bean"),
                Map.of(),
                List.of(row("00001", true, "a", "a"), row("00001", true, "a", "a"))));
  }
}
