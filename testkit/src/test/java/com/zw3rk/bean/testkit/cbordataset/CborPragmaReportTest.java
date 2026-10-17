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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.RuleMapping.Codec;
import com.zw3rk.bean.testkit.ndc.CborPragmaReport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The pragma wrapper ({@link CborPragmaReport}) on a tiny hand-built corpus: the envelope and the
 * reference key names, and the strict accounting of NDC-8 with a positive and a negative case (a
 * decode-only valid sample is not counted as re-encoded; a round-trip one is). No dataset bytes. It
 * sits in this package to use {@link TinyCorpus} and to compare with {@link ReportWriter}.
 */
@SuppressWarnings("unchecked")
class CborPragmaReportTest {

  @TempDir Path tmp;

  private static final String EP = "Toy.java:1";
  private static final Duration SHORT = Duration.ofMillis(400);
  private static final Instant WHEN = Instant.parse("2026-10-17T10:15:30.987Z");

  /** Rejects an input that starts with 0x02, accepts everything else. */
  private static final Codec DECODE =
      in -> {
        reject02(in);
        return null;
      };

  /** As {@link #DECODE}, and returns its input unchanged as the re-encoding. */
  private static final Codec IDENTITY =
      in -> {
        reject02(in);
        return in;
      };

  /** As {@link #IDENTITY}, but re-encodes to something else. */
  private static final Codec WRONG =
      in -> {
        reject02(in);
        return new byte[] {0x18, 0x63};
      };

  private static void reject02(byte[] in) {
    if (in.length > 0 && in[0] == 0x02) {
      throw new IllegalArgumentException("no");
    }
  }

  private static EraResult run(TinyCorpus c, Duration t, RuleMapping... m) {
    return EraCheck.run(c.config(t), "tiny", ctx -> List.of(m), s -> {});
  }

  private static RuleMapping decodeOnly(String rule) {
    return RuleMapping.decodeOnly(
        rule, EP, "toy: no encoder", DECODE, IllegalArgumentException.class);
  }

  private static RuleMapping roundTrip(String rule, Codec codec) {
    return RuleMapping.roundTrip(rule, EP, codec, IllegalArgumentException.class);
  }

  private static Map<String, Object> parse(String json) {
    return (Map<String, Object>) MiniJson.parse(json);
  }

  private static Map<String, Object> rule(Map<String, Object> report, String rule) {
    return (Map<String, Object>) ((Map<String, Object>) report.get("rules")).get(rule);
  }

  /** Two valid samples, one generated reject and one zap, all as DECODE and IDENTITY treat them. */
  private TinyCorpus corpus(String... rules) {
    TinyCorpus c = new TinyCorpus(tmp, "tiny");
    for (String r : rules) {
      c.valid(r, "01", "01").valid(r, "03", "03").zap(r, 0, "02").zap(r, 1, "02");
    }
    return c.finish();
  }

  @Test
  void aDecodedValidSampleOfADecodeOnlyRuleIsNotCountedAsReencoded() {
    EraResult r = run(corpus("d"), SHORT, decodeOnly("d"));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> d = rule(rep, "d");
    // negative: both valid samples decoded, neither was re-encoded, so neither counts
    assertEquals(2L, d.get("generated_decoded_reencoded_expected"));
    assertEquals(0L, d.get("generated_decoded_reencoded_actual"));
    assertEquals("not-implemented", d.get("reencoding"));
    assertEquals(2L, d.get("generated_decoded_not_reencoded"));
    // the rejections are still counted: they need no encoder
    assertEquals(1L, d.get("generated_must_be_rejected_expected"));
    assertEquals(1L, d.get("generated_must_be_rejected_actual"));
    assertEquals(1L, d.get("zap_must_be_rejected_expected"));
    assertEquals(1L, d.get("zap_must_be_rejected_actual"));
    // the totals follow the rule, and the harness's own count is kept apart
    Map<String, Object> totals = (Map<String, Object>) rep.get("totals");
    assertEquals(0L, totals.get("generated_decoded_reencoded_actual"));
    assertEquals(
        2L,
        ((Map<String, Object>) rep.get("harness_totals"))
            .get("generated_decoded_reencoded_actual"));
    assertEquals(Boolean.FALSE, rep.get("successful"));
    assertEquals(List.of(), rep.get("failures"));
  }

  /** Accepts everything and refuses to write any re-encoding (an empty byte string). */
  private static final Codec REFUSES =
      in -> {
        reject02(in);
        return new byte[0];
      };

  @Test
  void aRefusedSampleOfAnotherRuleIsNotGivenTheTypedObjectCause() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", REFUSES));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    List<Object> failures = (List<Object>) rep.get("failures");
    assertEquals(2, failures.size(), failures.toString());
    for (Object f : failures) {
      Map<String, Object> m = (Map<String, Object>) f;
      assertEquals(CborPragmaReport.REFUSED_NO_BYTES_CLASS, m.get("class"));
      String reason = (String) m.get("reason");
      assertTrue(reason.contains("returned no bytes"), reason);
      assertTrue(reason.contains("not recorded for this rule"), reason);
      assertFalse(reason.contains("cannot carry"), reason);
      assertFalse(reason.contains("typed object"), reason);
    }
    // still a non-pass in the strict accounting
    assertEquals(0L, rule(rep, "t").get("generated_decoded_reencoded_actual"));
  }

  @Test
  void aRefusedCertificateSampleKeepsTheTypedObjectCause() {
    EraResult r = run(corpus("certificate"), SHORT, roundTrip("certificate", REFUSES));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    List<Object> failures = (List<Object>) rep.get("failures");
    assertEquals(2, failures.size(), failures.toString());
    for (Object f : failures) {
      Map<String, Object> m = (Map<String, Object>) f;
      assertEquals(CborPragmaReport.REFUSED_CLASS, m.get("class"));
      assertTrue(((String) m.get("reason")).contains("typed object cannot carry"));
    }
  }

  @Test
  void aRoundTrippedValidSampleIsCounted() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> t = rule(rep, "t");
    // positive: the re-encoding equals the reference bytes
    assertEquals(2L, t.get("generated_decoded_reencoded_expected"));
    assertEquals(2L, t.get("generated_decoded_reencoded_actual"));
    assertEquals("verified", t.get("reencoding"));
    assertNull(t.get("generated_decoded_not_reencoded"));
    assertEquals(Boolean.TRUE, rep.get("successful"));
    assertEquals(List.of(), rep.get("failures"));
  }

  @Test
  void aRoundTripThatDiffersIsNotCountedAndIsAFailure() {
    EraResult r = run(corpus("w"), SHORT, roundTrip("w", WRONG));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    assertEquals(0L, rule(rep, "w").get("generated_decoded_reencoded_actual"));
    List<?> failures = (List<?>) rep.get("failures");
    assertEquals(2, failures.size());
    assertEquals("w", ((Map<?, ?>) failures.get(0)).get("rule"));
    assertEquals(Boolean.FALSE, rep.get("successful"));
  }

  @Test
  void anUnmappedRuleIsNotRunKeepsItsDenominatorsAndScoresNothing() {
    EraResult r = run(corpus("u"), SHORT, RuleMapping.unmapped("u", "toy: not run"));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> u = rule(rep, "u");
    assertEquals("not-run", u.get("reencoding"));
    assertNull(u.get("generated_decoded_not_reencoded"));
    // the reference counts stay in the denominators, so not running a rule cannot raise the score
    assertEquals(3L, u.get("generated_total"));
    assertEquals(2L, u.get("generated_decoded_reencoded_expected"));
    assertEquals(1L, u.get("generated_must_be_rejected_expected"));
    assertEquals(1L, u.get("zap_must_be_rejected_expected"));
    // and nothing is booked as passed
    assertEquals(0L, u.get("generated_decoded_reencoded_actual"));
    assertEquals(0L, u.get("generated_must_be_rejected_actual"));
    assertEquals(0L, u.get("zap_must_be_rejected_actual"));
    Map<String, Object> totals = (Map<String, Object>) rep.get("totals");
    assertEquals(0L, totals.get("generated_decoded_reencoded_actual"));
    assertEquals(4L, CborPragmaReport.strictTotals(r).expectedSum());
    assertEquals(0, CborPragmaReport.strictTotals(r).actualSum());
    assertEquals(Boolean.FALSE, rep.get("successful"));
  }

  @Test
  void aRoundTripRuleThatRejectsAValidSampleIsNotCountedAndIsAClassifiedFailure() {
    // valid sample 01 is rejected by the codec; the other valid sample (03) round-trips
    Codec rejectsOne =
        in -> {
          reject02(in);
          if (in.length > 0 && in[0] == 0x01) {
            throw new IllegalArgumentException("toy: refuses 01");
          }
          return in;
        };
    EraResult r = run(corpus("r"), SHORT, roundTrip("r", rejectsOne));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> rr = rule(rep, "r");
    assertEquals(2L, rr.get("generated_decoded_reencoded_expected"));
    assertEquals(1L, rr.get("generated_decoded_reencoded_actual"));
    assertEquals("verified", rr.get("reencoding"));
    List<?> failures = (List<?>) rep.get("failures");
    assertEquals(1, failures.size());
    Map<?, ?> f = (Map<?, ?>) failures.get(0);
    assertEquals("r", f.get("rule"));
    assertEquals("bean rejected a sample the reference decoder accepts", f.get("class"));
    assertEquals(Boolean.FALSE, rep.get("successful"));
  }

  @Test
  void mixedRulesSumIntoTheTotalsAndTheSuiteScore() {
    EraResult r = run(corpus("d", "t"), SHORT, decodeOnly("d"), roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> totals = (Map<String, Object>) rep.get("totals");
    long expected = 0;
    long actual = 0;
    for (Map.Entry<String, Object> e : totals.entrySet()) {
      if (e.getKey().endsWith("_expected")) {
        expected += (Long) e.getValue();
      }
      if (e.getKey().endsWith("_actual")) {
        actual += (Long) e.getValue();
      }
    }
    // build.py report_score: sum(*_actual) / sum(*_expected) over totals; 8 samples, 2 not
    // re-encoded
    assertEquals(8L, expected);
    assertEquals(6L, actual);
    CborPragmaReport.Counts strict = CborPragmaReport.strictTotals(r);
    CborPragmaReport.Counts harness = CborPragmaReport.harnessTotals(r);
    assertEquals(6, strict.actualSum());
    assertEquals(8, harness.actualSum());
    assertEquals(8, strict.expectedSum());
    assertEquals(6, strict.generatedTotal()); // per rule: 2 valid + 1 generated reject
  }

  @Test
  void theHarnessCountsEqualReportWriterAndTheStrictOnesDifferOnlyForDecodeOnly() {
    EraResult r = run(corpus("d", "t"), SHORT, decodeOnly("d"), roundTrip("t", IDENTITY));
    for (Map.Entry<String, RuleResult> e : r.rules().entrySet()) {
      int[] w = ReportWriter.counts(e.getValue());
      CborPragmaReport.Counts h = CborPragmaReport.harness(e.getValue());
      assertEquals(
          List.of(w[0], w[1], w[2], w[3], w[4], w[5], w[6]),
          List.of(
              h.generatedTotal(),
              h.decodedReencodedExpected(),
              h.decodedReencodedActual(),
              h.mustBeRejectedExpected(),
              h.mustBeRejectedActual(),
              h.zapExpected(),
              h.zapActual()),
          e.getKey());
    }
    assertEquals(
        CborPragmaReport.harness(r.rules().get("t")), CborPragmaReport.strict(r.rules().get("t")));
    assertEquals(0, CborPragmaReport.strict(r.rules().get("d")).decodedReencodedActual());
  }

  @Test
  void theEnvelopeCarriesTheSuiteFieldsAndTakesCorpusAndVersionFromTheReference() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    assertEquals("1", rep.get("schema_version"));
    assertEquals("cbor-decoding", rep.get("scenario"));
    assertEquals("2026-10-17T10:15:30Z", rep.get("generated_at"));
    assertEquals(Map.of("name", "cardano-bean", "language", "Java"), rep.get("implementation"));
    // TinyCorpus's reference report says tiny-1-1 / 11.0; neither string is in the wrapper
    assertEquals("tiny-1-1", rep.get("corpus"));
    assertEquals("11.0", rep.get("protocol_version"));
    assertFalse(rep.containsKey("error"));
    assertInstanceOf(String.class, rep.get("note"));
    assertTrue(((String) rep.get("note")).contains("Strict accounting"));
    assertEquals(
        List.of(
            "generated_total",
            "generated_decoded_reencoded_expected",
            "generated_decoded_reencoded_actual",
            "generated_must_be_rejected_expected",
            "generated_must_be_rejected_actual",
            "zap_must_be_rejected_expected",
            "zap_must_be_rejected_actual"),
        List.copyOf(((Map<?, ?>) rep.get("totals")).keySet()).stream()
            .map(Object::toString)
            .toList());
  }

  @Test
  void everyScalarIsAnIntegerOrAStringAsTheSchemaRequires() {
    EraResult r = run(corpus("d", "t"), SHORT, decodeOnly("d"), roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    for (Object o : ((Map<?, ?>) rep.get("rules")).values()) {
      for (Object v : ((Map<?, ?>) o).values()) {
        assertTrue(v instanceof Long || v instanceof String, String.valueOf(v));
        if (v instanceof Long n) {
          assertTrue(n >= 0);
        }
      }
    }
    for (Object v : ((Map<?, ?>) rep.get("totals")).values()) {
      assertTrue(v instanceof Long n && n >= 0);
    }
  }

  @Test
  void aReasonWithQuotesAndNewlinesStaysValidJson() {
    Codec crashes =
        in -> {
          throw new IllegalStateException("bad \"quote\"\n\tand \\ slash");
        };
    // IllegalStateException is not declared as a rejection here, so it is a CRASH divergence
    RuleMapping m = RuleMapping.decodeOnly("q", EP, "toy", crashes, IllegalArgumentException.class);
    TinyCorpus c = new TinyCorpus(tmp, "tiny").valid("q", "01", "01").finish();
    Map<String, Object> rep = parse(CborPragmaReport.render(run(c, SHORT, m), WHEN));
    List<?> failures = (List<?>) rep.get("failures");
    assertEquals(1, failures.size());
    assertTrue(((String) ((Map<?, ?>) failures.get(0)).get("reason")).contains("\"quote\""));
  }

  @Test
  void aRoundTripRuleStatesItsBasisOnlyWhenItsMappingDoes() {
    RuleMapping withBasis =
        new RuleMapping(
            "b",
            RuleMapping.State.ROUND_TRIP,
            EP,
            "typed \"fields\" encoder",
            List.of(IllegalArgumentException.class),
            IDENTITY);
    EraResult r =
        run(corpus("b", "p", "d"), SHORT, withBasis, roundTrip("p", IDENTITY), decodeOnly("d"));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    assertEquals("verified", rule(rep, "b").get("reencoding"));
    assertEquals("typed \"fields\" encoder", rule(rep, "b").get("reencoding_basis"));
    assertEquals("verified", rule(rep, "p").get("reencoding"));
    assertFalse(rule(rep, "p").containsKey("reencoding_basis"));
    // a decode-only rule states no basis either
    assertFalse(rule(rep, "d").containsKey("reencoding_basis"));
  }

  @Test
  void writeCreatesCborDecodingJsonInTheReportDirectory() throws IOException {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", IDENTITY));
    Path dir = tmp.resolve("out/ndc");
    Path file = CborPragmaReport.write(r, dir, WHEN);
    assertEquals(dir.resolve("cbor-decoding.json"), file);
    assertEquals(CborPragmaReport.render(r, WHEN), Files.readString(file));
  }
}
