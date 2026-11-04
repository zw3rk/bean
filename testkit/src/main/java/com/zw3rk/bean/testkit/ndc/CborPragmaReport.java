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
package com.zw3rk.bean.testkit.ndc;

import com.zw3rk.bean.testkit.cbordataset.Divergence;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.EraResult;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import com.zw3rk.bean.testkit.cbordataset.RuleResult;
import com.zw3rk.bean.testkit.cbordataset.Sample;
import com.zw3rk.bean.testkit.ledgerrules.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Turns one era's CBOR dataset result into bean's {@code cbor-decoding} report in the format of
 * pragma-org/node-diversity-conformance: the scenario envelope ({@code schema_version}, {@code
 * scenario}, {@code generated_at}, {@code implementation}) around the reference report's own {@code
 * corpus}, {@code protocol_version}, {@code totals}, {@code rules} and {@code failures}. {@code
 * corpus} and {@code protocol_version} come from the {@link EraContext}, which the harness read
 * from the dataset's reference report; nothing is hard-coded here.
 *
 * <h2>Strict accounting (NDC-8)</h2>
 *
 * The scenario scores {@code generated_decoded_reencoded_actual}: a valid sample counts only if the
 * node decoded it <em>and its re-encoding, normalised as the dataset README prescribes (exact for
 * the hashed rules), equals the reference's {@code .expected.cbor}</em>. The harness ({@code
 * EraCheck}, {@code ReportWriter}, kept as is for its other consumers) compares a re-encoding only
 * for {@link RuleMapping.State#ROUND_TRIP} rules; for a {@link RuleMapping.State#DECODE_ONLY} rule
 * bean has no encoder, nothing is re-encoded, and an accepted valid sample is "agreement" in the
 * harness's own sense. This report does not book such a sample as re-encoded: for a decode-only
 * rule {@code generated_decoded_reencoded_actual} is {@code 0}. The rule carries {@code
 * "reencoding": "not-implemented"} and {@code generated_decoded_not_reencoded}, the number of valid
 * samples bean decoded and did not re-encode, so a reader sees what was decoded. A rule that is
 * compared byte for byte carries {@code "reencoding": "verified"}, and, when its mapping states how
 * the bytes are produced (the production encoders of NDC-13), a {@code "reencoding_basis"}. The
 * top-level {@code note} states this, and {@code harness_totals} holds the harness's own counts for
 * comparison. The extra fields are scalars, as the scenario schema's {@code outcome} definition
 * requires, and are not summed by the suite's score ({@code totals} only, keys ending in {@code
 * _expected} and {@code _actual}).
 *
 * <p>An {@link RuleMapping.State#UNMAPPED} rule is not run: all its actual counts are 0 and its
 * {@code reencoding} is {@code "not-run"}.
 */
public final class CborPragmaReport {

  /** The scenario id of the suite. */
  public static final String SCENARIO = "cbor-decoding";

  /** The seven counters of one rule or of the total, in the reference report's order. */
  public record Counts(
      int generatedTotal,
      int decodedReencodedExpected,
      int decodedReencodedActual,
      int mustBeRejectedExpected,
      int mustBeRejectedActual,
      int zapExpected,
      int zapActual) {

    Counts plus(Counts o) {
      return new Counts(
          generatedTotal + o.generatedTotal,
          decodedReencodedExpected + o.decodedReencodedExpected,
          decodedReencodedActual + o.decodedReencodedActual,
          mustBeRejectedExpected + o.mustBeRejectedExpected,
          mustBeRejectedActual + o.mustBeRejectedActual,
          zapExpected + o.zapExpected,
          zapActual + o.zapActual);
    }

    /** Everything the suite scores as expected. */
    public int expectedSum() {
      return decodedReencodedExpected + mustBeRejectedExpected + zapExpected;
    }

    /** Everything the suite scores as passed. */
    public int actualSum() {
      return decodedReencodedActual + mustBeRejectedActual + zapActual;
    }
  }

  private CborPragmaReport() {}

  /** The strict counters of one rule (see the class comment). */
  public static Counts strict(RuleResult r) {
    Counts legacy = harness(r);
    boolean compared = r.mapping().state() == RuleMapping.State.ROUND_TRIP;
    return new Counts(
        legacy.generatedTotal,
        legacy.decodedReencodedExpected,
        compared ? legacy.decodedReencodedActual : 0,
        legacy.mustBeRejectedExpected,
        legacy.mustBeRejectedActual,
        legacy.zapExpected,
        legacy.zapActual);
  }

  /**
   * The dataset harness's own counters of one rule: what {@code ReportWriter} writes (a valid
   * sample counts when bean's decoder agreed with the reference, whether or not it was re-encoded).
   */
  public static Counts harness(RuleResult r) {
    int valid = total(r, "valid", true) + total(r, "manual-valid", true);
    int validAgree = agree(r, "valid", true) + agree(r, "manual-valid", true);
    int zap0 = total(r, "invalid-zap-0", true) + total(r, "manual-invalid", true);
    int zap0Agree = agree(r, "invalid-zap-0", true) + agree(r, "manual-invalid", true);
    int zapAll = total(r, "invalid-zap-", false);
    int zapAllAgree = agree(r, "invalid-zap-", false);
    return new Counts(
        valid + zap0,
        valid,
        validAgree,
        zap0,
        zap0Agree,
        zapAll - total(r, "invalid-zap-0", true),
        zapAllAgree - agree(r, "invalid-zap-0", true));
  }

  private static int total(RuleResult r, String prefix, boolean exact) {
    return sum(r, prefix, exact, true);
  }

  private static int agree(RuleResult r, String prefix, boolean exact) {
    return sum(r, prefix, exact, false);
  }

  private static int sum(RuleResult r, String prefix, boolean exact, boolean total) {
    int n = 0;
    for (Map.Entry<String, RuleResult.Counts> e : r.byCategory().entrySet()) {
      boolean match = exact ? e.getKey().equals(prefix) : e.getKey().startsWith(prefix);
      if (match) {
        n += total ? e.getValue().total() : e.getValue().agree();
      }
    }
    return n;
  }

  /** The strict totals of the era. */
  public static Counts strictTotals(EraResult result) {
    Counts t = new Counts(0, 0, 0, 0, 0, 0, 0);
    for (RuleResult r : result.rules().values()) {
      t = t.plus(strict(r));
    }
    return t;
  }

  /** The harness-style totals of the era. */
  public static Counts harnessTotals(EraResult result) {
    Counts t = new Counts(0, 0, 0, 0, 0, 0, 0);
    for (RuleResult r : result.rules().values()) {
      t = t.plus(harness(r));
    }
    return t;
  }

  /** The v2 CBOR report as JSON text; {@code generatedAt} is rendered in epoch milliseconds. */
  public static String render(EraResult result, Instant generatedAt) {
    return render(result, generatedAt, resolveImplementationCommit());
  }

  /** The v2 CBOR report as JSON text with an explicit 40-hex {@code implementationCommit}. */
  public static String render(
      EraResult result, Instant generatedAt, String implementationCommit) {
    EraContext ctx = result.context();
    String datasetCommit =
        ctx.datasetCommit() != null && ctx.datasetCommit().matches("[0-9a-f]{40}")
            ? ctx.datasetCommit()
            : "0".repeat(40);
    String implCommit =
        implementationCommit != null && implementationCommit.matches("[0-9a-f]{40}")
            ? implementationCommit
            : "0".repeat(40);
    StringBuilder b = new StringBuilder(1 << 20);
    b.append("{\n");
    b.append("  \"version\": \"2\",\n");
    b.append("  \"generated_at\": ").append(generatedAt.toEpochMilli()).append(",\n");
    b.append("  \"protocol_version\": ").append(quote(ctx.protocolVersion())).append(",\n");
    b.append("  \"dataset_commit\": ").append(quote(datasetCommit)).append(",\n");
    b.append("  \"implementation_commit\": ").append(quote(implCommit)).append(",\n");
    b.append("  \"results\": {");
    boolean first = true;
    for (RuleResult r : result.rules().values()) {
      Map<String, Divergence> divById = new HashMap<>();
      for (Divergence d : r.divergences()) {
        divById.put(d.sampleId(), d);
      }
      RuleMapping.State state = r.mapping().state();
      for (Sample s : r.samples()) {
        b.append(first ? "\n" : ",\n");
        first = false;
        b.append("    ").append(quote(s.id() + ".input.cbor")).append(": ");
        Divergence d = divById.get(s.id());
        if (state == RuleMapping.State.UNMAPPED) {
          b.append(quote("decode: rule not run (UNMAPPED: " + r.mapping().reason() + ")"));
        } else if (d != null) {
          if (refusal(d)) {
            b.append(
                quote("encode: " + REFUSED_NO_BYTES_CLASS + " — " + refusalReason(d, result)));
          } else if ("REENCODE_DIFFERS".equals(d.note())
              || "REENCODE_UNNORMALISABLE".equals(d.note())) {
            b.append(quote("encode: " + d.label() + " — " + d.reason()));
          } else {
            b.append(quote("decode: " + d.label() + " — " + d.reason()));
          }
        } else if (s.valid() && state == RuleMapping.State.DECODE_ONLY) {
          b.append(
              quote(
                  "encode: decoded without re-encoding (DECODE_ONLY: "
                      + r.mapping().reason()
                      + ")"));
        } else {
          b.append("true");
        }
      }
    }
    b.append(first ? "}\n" : "\n  }\n");
    b.append("}\n");
    return b.toString();
  }

  private static String resolveImplementationCommit() {
    String prop = System.getProperty("ndc.cbor.implementationCommit");
    if (prop != null && prop.trim().matches("[0-9a-f]{40}")) {
      return prop.trim();
    }
    try {
      Process p =
          new ProcessBuilder("git", "rev-parse", "HEAD")
              .redirectErrorStream(true)
              .start();
      String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      if (p.waitFor() == 0 && out.matches("[0-9a-f]{40}")) {
        return out;
      }
    } catch (IOException | InterruptedException ignored) {
      if (ignored instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
    }
    return "0".repeat(40);
  }

  /**
   * The {@code failures[].class} of a valid sample bean's decoder accepted and whose production
   * encoder refused to write (it returned no bytes). All the harness sees is that the encoder wrote
   * nothing, so the report says that and no more.
   */
  public static final String REFUSED_NO_BYTES_CLASS =
      "re-encoding refused: the production encoder wrote no bytes";

  /**
   * True for a valid sample bean's decoder accepted and whose production encoder refused to write
   * (it returned no bytes). The harness books it as {@code REENCODE_UNNORMALISABLE} with the empty
   * re-encoding ({@code "bean wrote "} and nothing after it), which reads as a malformed
   * re-encoding unless said otherwise. The cause of the refusal is not carried through the harness.
   */
  private static boolean refusal(Divergence d) {
    return "REENCODE_UNNORMALISABLE".equals(d.note()) && d.reason().endsWith("\nbean wrote ");
  }

  /**
   * The reason of a refused sample: the encoder returned no bytes and the cause is not known to the
   * report; the rule's re-encoding basis names the encoder.
   */
  private static String refusalReason(Divergence d, EraResult result) {
    RuleResult r = result.rules().get(d.rule());
    String basis = r == null || r.mapping().reason() == null ? "" : r.mapping().reason();
    return "bean's decoder accepted this sample, but the production encoder returned no bytes for"
        + " it (the cause of the refusal is not recorded for this rule): the sample is not"
        + " re-encoded and does not score (the normaliser's \"truncated item\" is only the"
        + " empty re-encoding). Rule basis: "
        + basis;
  }

  /** Write {@code <reportDir>/cbor-decoding.json}; returns the file. */
  public static Path write(EraResult result, Path reportDir, Instant generatedAt) {
    try {
      Files.createDirectories(reportDir);
      Path file = reportDir.resolve(SCENARIO + ".json");
      Files.writeString(file, render(result, generatedAt), StandardCharsets.UTF_8);
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** {@code s} as a quoted JSON string. */
  static String quote(String s) {
    return Json.quote(s);
  }
}
