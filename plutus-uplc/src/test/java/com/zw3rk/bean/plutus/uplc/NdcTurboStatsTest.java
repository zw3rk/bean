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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.NdcTurboStats.Row;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests of the uplc-turbo helpers: best-30-of-50 aggregation, epoch to protocol-version
 * mapping, and the error-row shape. They carry the NDC tags so they run (with evidence) in the
 * {@code ndcTurboReport} task and never in the plain {@code test} task.
 */
@Tag("ndc")
@Tag("ndc-turbo")
class NdcTurboStatsTest {

  @Test
  void bestMeanKeepsTheSmallestThirtyOfFifty() {
    double[] v = new double[50];
    for (int i = 0; i < 50; i++) {
      v[i] = 50 - i; // 50, 49, ..., 1 : the best 30 are 1..30, mean 15.5
    }
    assertEquals(15.5, NdcTurboStats.bestMean(v, 30), 1e-12);
    // The 20 slow outliers (31..50) do not move the result.
    v[0] = 1.0e9;
    assertEquals(15.5, NdcTurboStats.bestMean(v, 30), 1e-12);
    // The input is untouched.
    assertEquals(1.0e9, v[0], 0);
  }

  @Test
  void bestMeanIsExactForConstantAndRejectsTooFewSamples() {
    double[] v = new double[50];
    Arrays.fill(v, 7.0);
    assertEquals(7.0, NdcTurboStats.bestMean(v, NdcTurboStats.KEEP), 0);
    assertThrows(IllegalArgumentException.class, () -> NdcTurboStats.bestMean(new double[29], 30));
    assertThrows(IllegalArgumentException.class, () -> NdcTurboStats.bestMean(v, 0));
  }

  @Test
  void bestIndicesPickTheSameIterationsAsBestMean() {
    double[] v = {5, 1, 4, 2, 3};
    assertArrayEquals(new int[] {1, 3, 4}, NdcTurboStats.bestIndices(v, 3));
    assertEquals(2.0, NdcTurboStats.bestMean(v, 3), 1e-12);
  }

  @Test
  void epochMapsToProtocolMajorAtEveryBoundary() {
    assertEquals(8, NdcTurboStats.protocolMajorForEpoch(0));
    assertEquals(8, NdcTurboStats.protocolMajorForEpoch(290));
    assertEquals(8, NdcTurboStats.protocolMajorForEpoch(506));
    assertEquals(9, NdcTurboStats.protocolMajorForEpoch(507));
    assertEquals(9, NdcTurboStats.protocolMajorForEpoch(536));
    assertEquals(10, NdcTurboStats.protocolMajorForEpoch(537));
    assertEquals(10, NdcTurboStats.protocolMajorForEpoch(643));
    assertEquals(11, NdcTurboStats.protocolMajorForEpoch(644));
    assertEquals(11, NdcTurboStats.protocolMajorForEpoch(10_000));
    assertEquals("8.0", NdcTurboStats.protocolLabel(8));
    assertEquals("11.0", NdcTurboStats.protocolLabel(11));
  }

  @Test
  void plutusVersionComesFromTheIdSuffix() {
    assertEquals("V1", NdcTurboStats.plutusVersionOf("AB-0-CD-v1.flat"));
    assertEquals("V2", NdcTurboStats.plutusVersionOf("AB-0-CD-v2.flat"));
    assertEquals("V3", NdcTurboStats.plutusVersionOf("AB-0-CD-v3.flat"));
    assertThrows(
        IllegalArgumentException.class, () -> NdcTurboStats.plutusVersionOf("AB-0-CD.flat"));
  }

  @Test
  void anErrorRowHasNullMeasurementsAndAnErrorString() {
    Row r = Row.failed("AB-0-CD-v1.flat", "V1", 8, 123L, "evaluation failed: boom \"x\"");
    String json = r.toJson();
    assertTrue(json.contains("\"budget_cpu\":null"), json);
    assertTrue(json.contains("\"budget_mem\":null"), json);
    assertTrue(json.contains("\"cpu_us\":null"), json);
    assertTrue(json.contains("\"flat_us\":null"), json);
    assertTrue(json.contains("\"mem_bytes\":null"), json);
    assertTrue(json.contains("\"size_bytes\":123"), json);
    assertTrue(json.contains("\"error\":\"evaluation failed: boom \\\"x\\\"\""), json);
    assertTrue(json.contains("\"protocol_version\":\"8.0\""), json);
    assertThrows(IllegalArgumentException.class, () -> Row.failed("b", "V1", 8, null, ""));
  }

  @Test
  void aMeasuredRowHasNoErrorKeyAndAllMeasurements() {
    String json =
        Row.measured("AB-0-CD-v2.flat", "V2", 9, 10L, 20L, 1.5, 2.25, 300.0, 40L).toJson();
    assertEquals(
        "{\"bench\":\"AB-0-CD-v2.flat\",\"plutus_version\":\"V2\",\"protocol_version\":\"9.0\","
            + "\"budget_cpu\":10,\"budget_mem\":20,\"cpu_us\":1.500,\"flat_us\":2.250,"
            + "\"mem_bytes\":300.000,\"size_bytes\":40}",
        json);
  }

  @Test
  void cborByteStringUnwrapHandlesDefiniteAndIndefiniteHeads() {
    assertArrayEquals(
        new byte[] {1, 2, 3}, NdcTurboMeasure.unwrapCborBytes(new byte[] {0x43, 1, 2, 3}));
    assertArrayEquals(
        new byte[] {9, 8}, NdcTurboMeasure.unwrapCborBytes(new byte[] {0x58, 2, 9, 8, 0x77}));
    assertArrayEquals(
        new byte[] {1, 2, 3},
        NdcTurboMeasure.unwrapCborBytes(new byte[] {0x5f, 0x41, 1, 0x42, 2, 3, (byte) 0xff}));
    assertThrows(
        IllegalArgumentException.class, () -> NdcTurboMeasure.unwrapCborBytes(new byte[] {0x63}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NdcTurboMeasure.unwrapCborBytes(new byte[] {0x45, 1, 2}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NdcTurboMeasure.unwrapCborBytes(new byte[] {0x5f, 0x41, 1}));
  }

  @Test
  void diagnosticsGoBesideTheReportDirectoryNotIntoIt() {
    Path reportDir = Path.of("plutus-uplc/build/reports/ndc");
    assertEquals(
        Path.of("plutus-uplc/build/reports/ndc-details/uplc-turbo.diagnostics.json"),
        NdcTurboStats.diagnosticsPath(reportDir, false));
    assertEquals(
        Path.of("plutus-uplc/build/reports/ndc-details/uplc-turbo.smoke.diagnostics.json"),
        NdcTurboStats.diagnosticsPath(reportDir, true));
  }

  @Test
  void smokeRunsNeverUseTheRealFileNames() {
    assertEquals(
        List.of("uplc-turbo.as-shipped.json", "uplc-turbo.current-thread.json"),
        NdcTurboStats.reportNames(false));
    assertEquals(
        List.of("uplc-turbo.smoke.as-shipped.json", "uplc-turbo.smoke.current-thread.json"),
        NdcTurboStats.reportNames(true));
    for (String n : NdcTurboStats.reportNames(true)) {
      assertTrue(n.startsWith("uplc-turbo.smoke."), n);
    }
  }

  @Test
  void smokeSamplingIsSeedDeterministicAndDrawsAcrossTheFullCorpus() {
    List<NdcTurboReportTest.Entry> corpus = new java.util.ArrayList<>();
    for (int i = 0; i < 10_000; i++) {
      corpus.add(new NdcTurboReportTest.Entry("id-" + i, 290 + (i * 28 / 10_000)));
    }
    var a1 = NdcTurboReportTest.sampleSmokeEntries(corpus, 500, 42L);
    var a2 = NdcTurboReportTest.sampleSmokeEntries(corpus, 500, 42L);
    var b = NdcTurboReportTest.sampleSmokeEntries(corpus, 500, 99L);
    assertEquals(500, a1.size());
    assertEquals(a1, a2, "same seed must replay the exact same sample");
    org.junit.jupiter.api.Assertions.assertNotEquals(
        a1, b, "different seeds must draw different samples");
    assertTrue(
        a1.stream().anyMatch(e -> e.epoch() >= 315),
        "sample must reach the tail epochs of the 10,000-entry corpus");
  }
}
