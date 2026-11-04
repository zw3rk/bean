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
package com.zw3rk.bean.testkit.cbordataset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Writes {@code <reportDir>/<era>.json} in the dataset's own <em>Report output format</em> (CBD
 * rule 10), so bean's result sits beside the Haskell reference report. The required fields are
 * exactly the README's; the extra top-level {@code harness} object carries what the format has no
 * place for (rule states, the four outcome classes, rules not run).
 */
final class ReportWriter {

  private ReportWriter() {}

  static Path write(EraResult result, Path reportDir) {
    StringBuilder b = new StringBuilder(1 << 16);
    int[] totals = new int[7];
    for (RuleResult r : result.rules().values()) {
      int[] c = counts(r);
      for (int k = 0; k < totals.length; k++) {
        totals[k] += c[k];
      }
    }
    boolean successful =
        result.divergences().isEmpty()
            && result.rules().values().stream().allMatch(r -> r.notRun() == 0);
    b.append("{\n");
    b.append("  \"corpus\": ").append(MiniJson.quote(result.context().corpus())).append(",\n");
    b.append("  \"protocol_version\": ")
        .append(MiniJson.quote(result.context().protocolVersion()))
        .append(",\n");
    b.append("  \"successful\": ").append(successful).append(",\n");
    b.append("  \"totals\": ").append(outcome(totals, "  ")).append(",\n");
    b.append("  \"rules\": {\n");
    int n = 0;
    for (Map.Entry<String, RuleResult> e : result.rules().entrySet()) {
      b.append("    ").append(MiniJson.quote(e.getKey())).append(": ");
      b.append(outcome(counts(e.getValue()), "    "));
      b.append(++n < result.rules().size() ? ",\n" : "\n");
    }
    b.append("  },\n");
    b.append("  \"failures\": [");
    boolean first = true;
    for (Divergence d : result.divergences()) {
      b.append(first ? "\n" : ",\n");
      first = false;
      b.append("    {\"sample\": ").append(MiniJson.quote(d.sampleId()));
      b.append(", \"rule\": ").append(MiniJson.quote(d.rule()));
      b.append(", \"class\": ").append(MiniJson.quote(d.label()));
      b.append(", \"reason\": ").append(MiniJson.quote(d.reason())).append('}');
    }
    b.append(first ? "],\n" : "\n  ],\n");
    b.append("  \"harness\": {\n    \"states\": {\n");
    n = 0;
    for (Map.Entry<String, RuleResult> e : result.rules().entrySet()) {
      RuleMapping m = e.getValue().mapping();
      b.append("      ").append(MiniJson.quote(e.getKey())).append(": {\"state\": ");
      b.append(MiniJson.quote(m.state().name()));
      b.append(", \"entry_point\": ")
          .append(MiniJson.quote(m.entryPoint() == null ? "" : m.entryPoint()));
      b.append(", \"reason\": ").append(MiniJson.quote(m.reason() == null ? "" : m.reason()));
      b.append(", \"not_run\": ").append(e.getValue().notRun());
      for (Outcome o : Outcome.values()) {
        b.append(", \"").append(o.name()).append("\": ").append(e.getValue().outcomes().get(o));
      }
      b.append('}').append(++n < result.rules().size() ? ",\n" : "\n");
    }
    b.append("    }\n  }\n}\n");
    try {
      Files.createDirectories(reportDir);
      Path file = reportDir.resolve(result.context().era() + ".json");
      Files.writeString(file, b.toString(), StandardCharsets.UTF_8);
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The seven README counters of one rule, in README order. */
  static int[] counts(RuleResult r) {
    int valid = r.total("valid", true) + r.total("manual-valid", true);
    int validAgree = r.agree("valid", true) + r.agree("manual-valid", true);
    int zap0 = r.total("invalid-zap-0", true) + r.total("manual-invalid", true);
    int zap0Agree = r.agree("invalid-zap-0", true) + r.agree("manual-invalid", true);
    int zapAll = r.total("invalid-zap-", false);
    int zapAllAgree = r.agree("invalid-zap-", false);
    return new int[] {
      valid + zap0,
      valid,
      validAgree,
      zap0,
      zap0Agree,
      zapAll - r.total("invalid-zap-0", true),
      zapAllAgree - r.agree("invalid-zap-0", true)
    };
  }

  private static String outcome(int[] c, String indent) {
    String pad = indent + "  ";
    int zapExpected = c[5];
    return "{\n"
        + pad
        + "\"generated_total\": "
        + c[0]
        + ",\n"
        + pad
        + "\"generated_decoded_reencoded_expected\": "
        + c[1]
        + ",\n"
        + pad
        + "\"generated_decoded_reencoded_actual\": "
        + c[2]
        + ",\n"
        + pad
        + "\"generated_must_be_rejected_expected\": "
        + c[3]
        + ",\n"
        + pad
        + "\"generated_must_be_rejected_actual\": "
        + c[4]
        + ",\n"
        + pad
        + "\"zap_must_be_rejected_expected\": "
        + zapExpected
        + ",\n"
        + pad
        + "\"zap_must_be_rejected_actual\": "
        + c[6]
        + "\n"
        + indent
        + "}";
  }
}
