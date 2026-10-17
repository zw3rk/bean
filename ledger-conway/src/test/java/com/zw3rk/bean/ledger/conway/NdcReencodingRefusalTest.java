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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.DatasetConfig;
import com.zw3rk.bean.testkit.cbordataset.Divergence;
import com.zw3rk.bean.testkit.cbordataset.EraCheck;
import com.zw3rk.bean.testkit.cbordataset.EraResult;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import com.zw3rk.bean.testkit.ndc.CborPragmaReport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives the overlaid {@code certificate} mapping ({@link ConwayNdcReencoders}) through the real
 * harness ({@link EraCheck#run}) on a tiny hand-built corpus in the dataset's layout, to show that
 * an arm the typed object cannot carry (tags 15 and 18 drop the anchor) is booked as a re-encoding
 * refusal ({@code REENCODE_UNNORMALISABLE}) and scores nothing in the strict accounting, while a
 * carried arm (tag 14) passes. The samples are a few bytes chosen here, not dataset content.
 */
class NdcReencodingRefusalTest {

  private static final String PIN = "0123456789abcdef0123456789abcdef01234567";
  private static final String ERA = "conway";

  @TempDir Path tmp;

  private static byte[] cred(int kind, int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return cat(hex("820" + kind), bstr(h));
  }

  /** {@code [tag, cold, x]}: a three-element certificate. */
  private static byte[] cert3(String tagHex, byte[] second) {
    return cat(hex("83" + tagHex), cred(0, 1), second);
  }

  private void write(Path root, String rule, String name, byte[] input, byte[] expected)
      throws IOException {
    Path dir = root.resolve("dataset").resolve(ERA).resolve(rule).resolve("valid");
    Files.createDirectories(dir);
    Files.write(dir.resolve(name + ".input.cbor"), input);
    Files.write(dir.resolve(name + ".expected.cbor"), expected);
  }

  private EraResult run() throws IOException {
    Path root = tmp.resolve("cache");
    // tag 14 (auth_committee_hot) is carried by the typed object; 15 and 18 are not
    byte[] auth = cert3("0e", cred(1, 2));
    byte[] resign = cert3("0f", hex("f6"));
    byte[] update = cert3("12", hex("f6"));
    write(root, "certificate", "00001-0000000000000001", auth, auth);
    write(root, "certificate", "00002-0000000000000002", resign, resign);
    write(root, "certificate", "00003-0000000000000003", update, update);
    Path rep = root.resolve("dataset/reports").resolve(ERA);
    Files.createDirectories(rep);
    Files.writeString(
        rep.resolve("latest.json"),
        "{\"corpus\":\"conway-1-1\",\"protocol_version\":\"11.0\",\"successful\":true,"
            + "\"totals\":{},\"rules\":{\"certificate\":{\"generated_total\":3,"
            + "\"generated_decoded_reencoded_expected\":3,\"generated_decoded_reencoded_actual\":3,"
            + "\"generated_must_be_rejected_expected\":0,\"generated_must_be_rejected_actual\":0,"
            + "\"zap_must_be_rejected_expected\":0,\"zap_must_be_rejected_actual\":0}},"
            + "\"failures\":[]}");
    Path vectors = root.resolve("normalization-vectors");
    Files.createDirectories(vectors);
    Files.write(vectors.resolve("0001.in.cbor"), hex("9f01ff"));
    Files.write(vectors.resolve("0001.out.cbor"), hex("8101"));
    Files.write(vectors.resolve("0002.in.cbor"), hex("01"));
    Files.write(vectors.resolve("0002.out.cbor"), hex("01"));
    Files.writeString(root.resolve(".verified-commit"), PIN + "\n");
    Path pin = tmp.resolve("pin");
    Files.writeString(pin, PIN + "\n");
    DatasetConfig cfg =
        new DatasetConfig(
            root,
            pin,
            tmp.resolve("acknowledged"),
            tmp.resolve("reports"),
            Duration.ofSeconds(20),
            false);
    return EraCheck.run(
        cfg,
        ERA,
        ctx -> {
          List<RuleMapping> only =
              ConwayNdcReencoders.overlay(ConwayCborDatasetMappings.rules(ctx), 11).stream()
                  .filter(m -> m.rule().equals("certificate"))
                  .toList();
          assertEquals(1, only.size());
          return only;
        },
        s -> {});
  }

  @Test
  void anArmTheTypedCertificateCannotCarryIsAReencodingRefusalAndScoresNothing()
      throws IOException {
    EraResult r = run();
    List<Divergence> d = r.divergences();
    assertEquals(2, d.size(), "exactly tags 15 and 18: " + d);
    for (Divergence x : d) {
      assertEquals("REENCODE_UNNORMALISABLE", x.note());
      assertTrue(
          x.sampleId().contains("00002-") || x.sampleId().contains("00003-"),
          "the carried tag-14 sample is not among them: " + x.sampleId());
    }
    // strict accounting: only the tag-14 sample counts as decoded and re-encoded
    CborPragmaReport.Counts strict = CborPragmaReport.strictTotals(r);
    assertEquals(3, strict.expectedSum());
    assertEquals(1, strict.actualSum());
  }

  @Test
  void theReportSaysWhyTheRefusedSamplesAreNotReencoded() throws IOException {
    EraResult r = run();
    String json = CborPragmaReport.render(r, Instant.parse("2026-01-01T00:00:00Z"));
    String failures = json.substring(json.indexOf("\"failures\""));
    // the two refused samples carry the cause, not the normaliser's "truncated item" text
    assertEquals(2, count(failures, CborPragmaReport.REFUSED_CLASS), failures);
    assertEquals(2, count(failures, "drop the anchor"), failures);
    assertEquals(2, count(failures, "the sample is not re-encoded and does not score"), failures);
    assertEquals(0, count(failures, "re-encoding is not one well-formed CBOR item"), failures);
  }

  private static int count(String text, String needle) {
    int n = 0;
    for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }
}
