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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * the bytes are produced (the typed re-encoders of NDC #15), a {@code "reencoding_basis"}. The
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

  private static final String NOTE =
      "Strict accounting. A valid sample counts in generated_decoded_reencoded_actual only if bean"
          + " decoded it and its re-encoding, normalised as the dataset README prescribes (exact"
          + " for the hashed rules), equals the reference's .expected.cbor. For a rule marked"
          + " \"reencoding\": \"not-implemented\" bean has no encoder for the type, so nothing was"
          + " re-encoded and no valid sample of that rule counts there;"
          + " generated_decoded_not_reencoded is the number it decoded without re-encoding."
          + " harness_totals holds the counts of the dataset harness, which books those decoded"
          + " samples as re-encoded. A rule with a reencoding_basis was re-encoded by a test-scope"
          + " encoder from the typed object bean's production decoder built, serialised field by"
          + " field (a memoised upstream item inside a record is bean's retained slice of it);"
          + " the basis names the upstream type and what bean's typed object cannot carry. No"
          + " production code is involved in the encoders.";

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
    int valid = total(r, "valid", true);
    int zap0 = total(r, "invalid-zap-0", true);
    int zapAll = total(r, "invalid-zap-", false);
    int zapAllAgree = agree(r, "invalid-zap-", false);
    int zap0Agree = agree(r, "invalid-zap-0", true);
    return new Counts(
        valid + zap0,
        valid,
        agree(r, "valid", true),
        zap0,
        zap0Agree,
        zapAll - zap0,
        zapAllAgree - zap0Agree);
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

  /** The report as JSON text; {@code generatedAt} is rendered in UTC to the second. */
  public static String render(EraResult result, Instant generatedAt) {
    EraContext ctx = result.context();
    Counts strict = strictTotals(result);
    Counts harness = harnessTotals(result);
    boolean successful =
        result.divergences().isEmpty() && strict.actualSum() == strict.expectedSum();
    StringBuilder b = new StringBuilder(1 << 16);
    b.append("{\n");
    b.append("  \"schema_version\": \"1\",\n");
    b.append("  \"scenario\": ").append(quote(SCENARIO)).append(",\n");
    b.append("  \"generated_at\": ")
        .append(quote(generatedAt.truncatedTo(ChronoUnit.SECONDS).toString()))
        .append(",\n");
    b.append("  \"implementation\": {\"name\": \"cardano-bean\", \"language\": \"Java\"},\n");
    b.append("  \"corpus\": ").append(quote(ctx.corpus())).append(",\n");
    b.append("  \"protocol_version\": ").append(quote(ctx.protocolVersion())).append(",\n");
    b.append("  \"successful\": ").append(successful).append(",\n");
    b.append("  \"note\": ").append(quote(NOTE)).append(",\n");
    b.append("  \"totals\": ").append(counts(strict, "  ", null)).append(",\n");
    b.append("  \"harness_totals\": ").append(counts(harness, "  ", null)).append(",\n");
    b.append("  \"rules\": {\n");
    int n = 0;
    for (Map.Entry<String, RuleResult> e : result.rules().entrySet()) {
      RuleResult r = e.getValue();
      b.append("    ").append(quote(e.getKey())).append(": ");
      b.append(counts(strict(r), "    ", extra(r)));
      b.append(++n < result.rules().size() ? ",\n" : "\n");
    }
    b.append("  },\n");
    b.append("  \"failures\": [");
    boolean first = true;
    for (Divergence d : result.divergences()) {
      b.append(first ? "\n" : ",\n");
      first = false;
      b.append("    {\"sample\": ").append(quote(d.sampleId()));
      b.append(", \"rule\": ").append(quote(d.rule()));
      boolean refused = refusal(d);
      b.append(", \"class\": ").append(quote(refused ? refusedClass(d) : d.label()));
      b.append(", \"reason\": ").append(quote(refused ? refusalReason(d, result) : d.reason()));
      b.append('}');
    }
    b.append(first ? "]\n" : "\n  ]\n");
    b.append("}\n");
    return b.toString();
  }

  /**
   * The rule whose refusals are known: the typed {@code Cert} of the NDC certificate re-encoder
   * cannot carry the anchor of tags 15 and 18 (nor a pool registration), and refuses those arms.
   */
  private static final String CERTIFICATE_RULE = "certificate";

  /**
   * The {@code failures[].class} of a {@code certificate} sample bean decoded but its typed
   * re-encoder refused to write: the cause is known (the typed {@code Cert} drops part of it).
   */
  public static final String REFUSED_CLASS =
      "re-encoding refused: the typed object cannot carry the sample";

  /**
   * The {@code failures[].class} of any other rule's refused sample: all the harness saw is that
   * the test-scope re-encoder returned no bytes, so the report says that and no more.
   */
  public static final String REFUSED_NO_BYTES_CLASS =
      "re-encoding refused: the test-scope re-encoder wrote no bytes";

  /**
   * True for a valid sample bean's decoder accepted and whose test-scope re-encoder refused to
   * write (it returned no bytes). The harness books it as {@code REENCODE_UNNORMALISABLE} with the
   * empty re-encoding ({@code "bean wrote "} and nothing after it), which reads as a malformed
   * re-encoding unless said otherwise. That the typed object cannot carry the sample is known only
   * for {@link #CERTIFICATE_RULE}; for any other rule the cause is not recorded.
   */
  private static boolean refusal(Divergence d) {
    return "REENCODE_UNNORMALISABLE".equals(d.note()) && d.reason().endsWith("\nbean wrote ");
  }

  private static String refusedClass(Divergence d) {
    return CERTIFICATE_RULE.equals(d.rule()) ? REFUSED_CLASS : REFUSED_NO_BYTES_CLASS;
  }

  /**
   * The reason of a refused sample. {@code certificate}: bean decoded it, the typed object cannot
   * carry all of it (the rule's re-encoding basis says what it drops: the anchor of tags 15 and 18,
   * a pool registration), so it is not re-encoded and does not score. Any other rule: the
   * re-encoder wrote no bytes and the cause is not known to the report.
   */
  private static String refusalReason(Divergence d, EraResult result) {
    RuleResult r = result.rules().get(d.rule());
    String basis = r == null || r.mapping().reason() == null ? "" : r.mapping().reason();
    String effect =
        " the sample is not re-encoded and does not score (the normaliser's \"truncated item\" is"
            + " only the empty re-encoding). Rule basis: "
            + basis;
    if (CERTIFICATE_RULE.equals(d.rule())) {
      return "bean's decoder accepted this sample, but its typed object cannot carry all of it, so"
          + " the test-scope re-encoder refused to write it:"
          + effect;
    }
    return "bean's decoder accepted this sample, but the test-scope re-encoder returned no bytes"
        + " for it (the cause of the refusal is not recorded for this rule):"
        + effect;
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

  /** The scalar fields a rule carries beyond the seven counters. */
  private static String extra(RuleResult r) {
    RuleMapping.State state = r.mapping().state();
    String reencoding =
        switch (state) {
          case ROUND_TRIP -> "verified";
          case DECODE_ONLY -> "not-implemented";
          case UNMAPPED -> "not-run";
        };
    StringBuilder b = new StringBuilder();
    b.append("\"reencoding\": ").append(quote(reencoding));
    if (state == RuleMapping.State.ROUND_TRIP && r.mapping().reason() != null) {
      // a mapping that states how its re-encoding is produced (the NDC typed re-encoders)
      b.append(", \"reencoding_basis\": ").append(quote(r.mapping().reason()));
    }
    if (state == RuleMapping.State.DECODE_ONLY) {
      b.append(", \"generated_decoded_not_reencoded\": ").append(harness(r).decodedReencodedActual);
    }
    return b.toString();
  }

  private static String counts(Counts c, String indent, String extra) {
    String pad = indent + "  ";
    StringBuilder b = new StringBuilder("{\n");
    field(b, pad, "generated_total", c.generatedTotal, true);
    field(b, pad, "generated_decoded_reencoded_expected", c.decodedReencodedExpected, true);
    field(b, pad, "generated_decoded_reencoded_actual", c.decodedReencodedActual, true);
    field(b, pad, "generated_must_be_rejected_expected", c.mustBeRejectedExpected, true);
    field(b, pad, "generated_must_be_rejected_actual", c.mustBeRejectedActual, true);
    field(b, pad, "zap_must_be_rejected_expected", c.zapExpected, true);
    field(b, pad, "zap_must_be_rejected_actual", c.zapActual, extra != null);
    if (extra != null) {
      b.append(pad).append(extra).append('\n');
    }
    return b.append(indent).append('}').toString();
  }

  private static void field(StringBuilder b, String pad, String key, int v, boolean comma) {
    b.append(pad).append('"').append(key).append("\": ").append(v).append(comma ? ",\n" : "\n");
  }

  /** {@code s} as a quoted JSON string. */
  static String quote(String s) {
    StringBuilder b = new StringBuilder("\"");
    for (int k = 0; k < s.length(); k++) {
      char c = s.charAt(k);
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
