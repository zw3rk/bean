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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Writes bean's {@code cbor-decoding} report for the node-diversity-conformance suite: the same
 * Conway harness {@link ConwayCborDatasetTest} runs ({@link ConwayCborDatasetMappings}) with the
 * decode-only rules re-encoded by {@link ConwayNdcReencoders}, and the result wrapped in the
 * suite's envelope and strict re-encoding accounting by {@link CborPragmaReport}. Tagged {@code
 * ndc} and {@code ndc-cbor}, so {@code gradle test} never runs it; {@code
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
    // the harness's mappings, with the decode-only rules that have valid samples re-encoded from
    // bean's typed objects (NDC #15); the dataset ratchet keeps running the original mappings
    EraResult result =
        EraCheck.run(
            cfg,
            "conway",
            ctx ->
                ConwayNdcReencoders.overlay(
                    ConwayCborDatasetMappings.rules(ctx), ctx.protocolMajor()),
            System.out::println);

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
    assertEquals(harness.expectedSum(), strict.expectedSum());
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
