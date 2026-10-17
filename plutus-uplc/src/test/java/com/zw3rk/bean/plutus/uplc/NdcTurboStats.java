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

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Pure helpers of the {@code uplc-turbo} NDC measurement (conformance/ndc/README.md): the
 * best-30-of-50 aggregation, the epoch to protocol-version mapping, the benchmark-id parsing and
 * the report rows with their JSON shape. Test scope only; nothing here touches the evaluator.
 */
final class NdcTurboStats {

  private NdcTurboStats() {}

  /** Evaluations per script ("evaluate each program 50 times", scenarios/uplc-turbo/README.md). */
  static final int RUNS = 50;

  /** Evaluations kept per script ("take the best 30"). */
  static final int KEEP = 30;

  /** Directory (beside the report directory) that holds everything that is not a pragma report. */
  static final String DETAILS_DIR = "ndc-details";

  /**
   * File-name prefix of the reports and diagnostics: {@code smoke} runs never use the real names.
   */
  static String filePrefix(boolean smoke) {
    return smoke ? "uplc-turbo.smoke." : "uplc-turbo.";
  }

  /** The two report file names of a run, as-shipped first. */
  static List<String> reportNames(boolean smoke) {
    String p = filePrefix(smoke);
    return List.of(p + "as-shipped.json", p + "current-thread.json");
  }

  /**
   * Where the diagnostics go: {@code
   * <reportDir>/../ndc-details/uplc-turbo[.smoke].diagnostics.json}, so {@code build/reports/ndc}
   * holds only the two pragma reports (and nothing there can be taken for a third report).
   */
  static Path diagnosticsPath(Path reportDir, boolean smoke) {
    return reportDir.resolveSibling(DETAILS_DIR).resolve(filePrefix(smoke) + "diagnostics.json");
  }

  /**
   * The mean of the {@code keep} smallest values: the scenario's "evaluate 50 times, take the best
   * 30, report the mean". The input is not modified.
   *
   * @throws IllegalArgumentException when fewer than {@code keep} values are given or {@code keep}
   *     is not positive
   */
  static double bestMean(double[] values, int keep) {
    if (keep <= 0 || values.length < keep) {
      throw new IllegalArgumentException(
          "need at least " + keep + " samples (keep > 0), got " + values.length);
    }
    double[] sorted = values.clone();
    Arrays.sort(sorted);
    double sum = 0;
    for (int i = 0; i < keep; i++) {
      sum += sorted[i];
    }
    return sum / keep;
  }

  /**
   * The indices of the {@code keep} smallest values (ties broken by index), so a second metric
   * (allocation) can be averaged over exactly the iterations whose timing was kept.
   */
  static int[] bestIndices(double[] values, int keep) {
    if (keep <= 0 || values.length < keep) {
      throw new IllegalArgumentException(
          "need at least " + keep + " samples (keep > 0), got " + values.length);
    }
    Integer[] order = new Integer[values.length];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    Arrays.sort(order, (a, b) -> Double.compare(values[a], values[b]));
    int[] out = new int[keep];
    for (int i = 0; i < keep; i++) {
      out[i] = order[i];
    }
    return out;
  }

  /**
   * The protocol major version a corpus epoch is evaluated under: {@code >= 644 -> 11}, {@code >=
   * 537 -> 10}, {@code >= 507 -> 9}, else 8. The scenario README's table prints the last row as
   * {@code < 537}, which overlaps the pv 9 row; the ordered reading above is the only consistent
   * one (and matches the reference reports, which label every one of their 10,000 ids, all in early
   * epochs, as pv 8).
   */
  static int protocolMajorForEpoch(int epoch) {
    if (epoch >= 644) {
      return 11;
    }
    if (epoch >= 537) {
      return 10;
    }
    if (epoch >= 507) {
      return 9;
    }
    return 8;
  }

  /** The report's {@code protocol_version} label, in the reference reports' format ("8.0"). */
  static String protocolLabel(int major) {
    return major + ".0";
  }

  /**
   * The Plutus language of a benchmark id, from its file-name suffix ({@code ...-v1.flat} is {@code
   * V1}), as the corpus and amaru's harness name it.
   *
   * @throws IllegalArgumentException for an id with no {@code -v1|-v2|-v3.flat} suffix
   */
  static String plutusVersionOf(String id) {
    for (String v : new String[] {"v1", "v2", "v3"}) {
      if (id.endsWith("-" + v + ".flat")) {
        return v.toUpperCase(Locale.ROOT);
      }
    }
    throw new IllegalArgumentException("cannot read the Plutus version from the id: " + id);
  }

  /** One benchmark row of the report; {@code error != null} makes it an error row. */
  record Row(
      String bench,
      String plutusVersion,
      int protocolMajor,
      Long budgetCpu,
      Long budgetMem,
      Double cpuUs,
      Double flatUs,
      Double memBytes,
      Long sizeBytes,
      String error) {

    /** A measured script. */
    static Row measured(
        String bench,
        String plutusVersion,
        int protocolMajor,
        long budgetCpu,
        long budgetMem,
        double cpuUs,
        double flatUs,
        double memBytes,
        long sizeBytes) {
      return new Row(
          bench,
          plutusVersion,
          protocolMajor,
          budgetCpu,
          budgetMem,
          cpuUs,
          flatUs,
          memBytes,
          sizeBytes,
          null);
    }

    /**
     * A script that could not be measured: it stays in the report with null measurements and an
     * {@code error} (the schema's allOf rule), and counts as a failed benchmark. {@code sizeBytes}
     * may be known (the flat size) or {@code null}.
     */
    static Row failed(
        String bench, String plutusVersion, int protocolMajor, Long sizeBytes, String error) {
      if (error == null || error.isEmpty()) {
        throw new IllegalArgumentException("an error row needs a non-empty error string");
      }
      return new Row(
          bench, plutusVersion, protocolMajor, null, null, null, null, null, sizeBytes, error);
    }

    String toJson() {
      StringBuilder b = new StringBuilder(256);
      b.append("{\"bench\":").append(str(bench));
      b.append(",\"plutus_version\":").append(str(plutusVersion));
      b.append(",\"protocol_version\":").append(str(protocolLabel(protocolMajor)));
      b.append(",\"budget_cpu\":").append(num(budgetCpu));
      b.append(",\"budget_mem\":").append(num(budgetMem));
      b.append(",\"cpu_us\":").append(dec(cpuUs));
      b.append(",\"flat_us\":").append(dec(flatUs));
      b.append(",\"mem_bytes\":").append(dec(memBytes));
      b.append(",\"size_bytes\":").append(num(sizeBytes));
      if (error != null) {
        b.append(",\"error\":").append(str(error));
      }
      return b.append('}').toString();
    }
  }

  /** A JSON number for an integer, or {@code null}. */
  static String num(Long v) {
    return v == null ? "null" : Long.toString(v);
  }

  /** A JSON number with three decimals, or {@code null}. */
  static String dec(Double v) {
    return v == null ? "null" : String.format(Locale.ROOT, "%.3f", v);
  }

  /** A JSON string literal. */
  static String str(String s) {
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }
}
