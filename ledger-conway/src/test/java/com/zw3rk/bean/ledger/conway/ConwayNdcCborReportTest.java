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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.DatasetConfig;
import com.zw3rk.bean.testkit.cbordataset.EraCheck;
import com.zw3rk.bean.testkit.cbordataset.EraResult;
import com.zw3rk.bean.testkit.ndc.CborPragmaReport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Writes bean's {@code cbor-decoding} report for the node-diversity-conformance suite: the same
 * Conway harness {@link ConwayCborDatasetTest} runs ({@link ConwayCborDatasetMappings}), whose
 * rules are re-encoded by bean's production encoders ({@link ConwayEncoders}), and the result
 * wrapped in the suite's envelope and strict re-encoding accounting by {@link CborPragmaReport}.
 * Tagged {@code ndc} and {@code ndc-cbor}, so {@code gradle test} never runs it; {@code
 * :ledger-conway:ndcCborReport} (driver {@code conformance/ndc/cbor.sh}) does. It reads the system
 * properties {@code ndc.cborDataset} (the fetched corpus), {@code ndc.conformance} and {@code
 * ndc.reportDir}, and writes {@code <ndc.reportDir>/cbor-decoding.json}.
 *
 * <p>It fails closed: an absent, unpinned or truncated corpus throws {@code CorpusException} from
 * {@link EraCheck#run}, and a missing property fails before anything runs. It records the
 * measurement and does not enforce the ratchet; {@code cborDatasetTest} does that.
 */
@Tag("ndc")
@Tag("ndc-cbor")
class ConwayNdcCborReportTest {

  @Test
  void writesTheConwayCborDecodingReport() throws Exception {
    Path reportDir = Path.of(required("ndc.reportDir"));
    Path conformance = Path.of(required("ndc.conformance"));
    Path dataset = conformance.resolveSibling("cbor-dataset");
    Path pin = dataset.resolve("pin");
    assertTrue(Files.isRegularFile(pin), "the CBOR dataset pin is missing: " + pin);
    DatasetConfig cfg =
        new DatasetConfig(
            Path.of(required("ndc.cborDataset")),
            pin,
            dataset.resolve("acknowledged"),
            // the harness's own legacy report goes where cborDatasetTest puts it, not into the
            // directory of pragma-format reports
            reportDir.resolveSibling("cbor-dataset"),
            Duration.ofMillis(Long.getLong("cbor.dataset.timeoutMillis", 20_000L)),
            false);
    // a failed run must never leave an earlier run's report behind for a driver to pick up
    Files.deleteIfExists(reportDir.resolve(CborPragmaReport.SCENARIO + ".json"));
    // the harness's own mappings: the rules that have a production encoder are ROUND_TRIP
    // (ConwayEncoders, NDC-13), so the dataset ratchet and this report run the same table
    EraResult result =
        EraCheck.run(cfg, "conway", ConwayCborDatasetMappings::ndcRules, System.out::println);

    Path file = CborPragmaReport.write(result, reportDir, Instant.now());

    CborPragmaReport.Counts strict = CborPragmaReport.strictTotals(result);
    CborPragmaReport.Counts harness = CborPragmaReport.harnessTotals(result);
    System.out.println(
        "ndc cbor-decoding: strict "
            + strict.actualSum()
            + "/"
            + strict.expectedSum()
            + ", harness-style "
            + harness.actualSum()
            + "/"
            + harness.expectedSum()
            + ", report "
            + file);
    assertTrue(strict.expectedSum() > 0, "the corpus held no scored samples");
    // The expected counts are the reference's, not bean's: compare them with the totals of the
    // Haskell reference report, read here directly from the fetched file (not through the harness
    // that produced the counts). A harness that skipped a sample or dropped a rule fails this.
    Map<String, Integer> reference =
        referenceTotals(Path.of(required("ndc.cborDataset")), "conway");
    assertEquals(
        reference.get("generated_decoded_reencoded_expected"), strict.decodedReencodedExpected());
    assertEquals(
        reference.get("generated_must_be_rejected_expected"), strict.mustBeRejectedExpected());
    assertEquals(reference.get("zap_must_be_rejected_expected"), strict.zapExpected());
    assertEquals(reference.get("generated_total"), strict.generatedTotal());
    // the strict accounting never scores more than the harness's
    assertTrue(strict.actualSum() <= harness.actualSum(), "strict scores more than the harness");
  }

  /**
   * The integer fields of {@code totals} in {@code <root>/dataset/reports/<era>/haskell-latest.json}
   * (or {@code latest.json}), the Haskell reference report. Plain text extraction, independent of
   * the harness's JSON reader.
   */
  static Map<String, Integer> referenceTotals(Path root, String era) throws IOException {
    Path dir = root.resolve("dataset/reports").resolve(era);
    Path haskellReport = dir.resolve("haskell-latest.json");
    if (Files.isRegularFile(haskellReport)) {
      String text = Files.readString(haskellReport);
      Matcher entry =
          Pattern.compile("\"[^\"/]+/([^\"/]+)/[^\"/]+\\.input\\.cbor\"\\s*:\\s*true")
              .matcher(text);
      int valid = 0;
      int zap0 = 0;
      int zapPlus = 0;
      while (entry.find()) {
        String cat = entry.group(1);
        if ("valid".equals(cat) || "manual-valid".equals(cat)) {
          valid++;
        } else if ("invalid-zap-0".equals(cat) || "manual-invalid".equals(cat)) {
          zap0++;
        } else if (cat.startsWith("invalid-zap-")) {
          zapPlus++;
        }
      }
      assertTrue(valid + zap0 + zapPlus > 0, "the reference report has no results entries");
      return Map.of(
          "generated_total", valid + zap0,
          "generated_decoded_reencoded_expected", valid,
          "generated_must_be_rejected_expected", zap0,
          "zap_must_be_rejected_expected", zapPlus);
    }
    String text = Files.readString(dir.resolve("latest.json"));
    Matcher block = Pattern.compile("\"totals\"\\s*:\\s*\\{([^}]*)\\}").matcher(text);
    assertTrue(block.find(), "the reference report has no totals block");
    Map<String, Integer> out = new HashMap<>();
    Matcher field = Pattern.compile("\"(\\w+)\"\\s*:\\s*(\\d+)").matcher(block.group(1));
    while (field.find()) {
      out.put(field.group(1), Integer.valueOf(field.group(2)));
    }
    for (String key :
        List.of(
            "generated_total",
            "generated_decoded_reencoded_expected",
            "generated_must_be_rejected_expected",
            "zap_must_be_rejected_expected")) {
      assertTrue(out.containsKey(key), "the reference totals lack " + key);
    }
    return out;
  }

  private static String required(String key) {
    String v = System.getProperty(key);
    if (v == null || v.isBlank()) {
      throw new IllegalStateException(
          "system property "
              + key
              + " is not set; run `make ndc-cbor` (:ledger-conway:ndcCborReport)");
    }
    return v;
  }
}
