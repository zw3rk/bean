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
 * The pragma wrapper ({@link CborPragmaReport}) on a tiny hand-built corpus: the v2 envelope and
 * per-sample {@code results} map, and the strict accounting of NDC-8 with a positive and a negative
 * case (a decode-only valid sample is not counted as re-encoded; a round-trip one is). No dataset
 * bytes. It sits in this package to use {@link TinyCorpus} and to compare with {@link ReportWriter}.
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

  private static Map<String, Object> results(Map<String, Object> report) {
    return (Map<String, Object>) report.get("results");
  }

  private static long countPassed(Map<String, Object> report) {
    return results(report).values().stream().filter(Boolean.TRUE::equals).count();
  }

  private static String sampleKey(String rule, String category, int serial) {
    return String.format("%s/%s/%05d-%016x.input.cbor", rule, category, serial, serial);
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
    Map<String, Object> res = results(rep);
    assertEquals(4, res.size());
    // negative: both valid samples decoded, neither was re-encoded, so neither counts
    assertInstanceOf(String.class, res.get(sampleKey("d", "valid", 1)));
    assertTrue(((String) res.get(sampleKey("d", "valid", 1))).startsWith("encode:"));
    assertInstanceOf(String.class, res.get(sampleKey("d", "valid", 2)));
    assertTrue(((String) res.get(sampleKey("d", "valid", 2))).startsWith("encode:"));
    // the rejections are still counted: they need no encoder
    assertEquals(Boolean.TRUE, res.get(sampleKey("d", "invalid-zap-0", 3)));
    assertEquals(Boolean.TRUE, res.get(sampleKey("d", "invalid-zap-1", 4)));
    // the strict totals match the passed sample count, and the harness's own count is kept apart
    assertEquals(0, CborPragmaReport.strictTotals(r).decodedReencodedActual());
    assertEquals(2, CborPragmaReport.harnessTotals(r).decodedReencodedActual());
    assertEquals(2L, countPassed(rep));
  }

  /** Accepts everything and refuses to write any re-encoding (an empty byte string). */
  private static final Codec REFUSES =
      in -> {
        reject02(in);
        return new byte[0];
      };

  @Test
  void aRefusedSampleIsBookedAsAnEncoderThatWroteNoBytes() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", REFUSES));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> res = results(rep);
    for (String key : List.of(sampleKey("t", "valid", 1), sampleKey("t", "valid", 2))) {
      String reason = (String) res.get(key);
      assertTrue(reason.startsWith("encode: " + CborPragmaReport.REFUSED_NO_BYTES_CLASS), reason);
      assertTrue(reason.contains("returned no bytes"), reason);
      assertTrue(reason.contains("not recorded for this rule"), reason);
      assertFalse(reason.contains("cannot carry"), reason);
      assertFalse(reason.contains("typed object"), reason);
    }
    // still a non-pass in the strict accounting
    assertEquals(0, CborPragmaReport.strict(r.rules().get("t")).decodedReencodedActual());
    assertEquals(2L, countPassed(rep));
  }

  @Test
  void aRoundTrippedValidSampleIsCounted() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> res = results(rep);
    assertEquals(4, res.size());
    assertEquals(4L, countPassed(rep));
    assertEquals(2, CborPragmaReport.strict(r.rules().get("t")).decodedReencodedActual());
  }

  @Test
  void aRoundTripThatDiffersIsNotCountedAndIsAFailure() {
    EraResult r = run(corpus("w"), SHORT, roundTrip("w", WRONG));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> res = results(rep);
    assertEquals(0, CborPragmaReport.strict(r.rules().get("w")).decodedReencodedActual());
    assertTrue(((String) res.get(sampleKey("w", "valid", 1))).startsWith("encode:"));
    assertTrue(((String) res.get(sampleKey("w", "valid", 2))).startsWith("encode:"));
    assertEquals(2L, countPassed(rep));
  }

  @Test
  void anUnmappedRuleIsNotRunKeepsItsDenominatorsAndScoresNothing() {
    EraResult r = run(corpus("u"), SHORT, RuleMapping.unmapped("u", "toy: not run"));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> res = results(rep);
    assertEquals(4, res.size());
    assertEquals(0L, countPassed(rep));
    for (Object v : res.values()) {
      assertTrue(v instanceof String s && s.startsWith("decode: rule not run"), String.valueOf(v));
    }
    assertEquals(4, CborPragmaReport.strictTotals(r).expectedSum());
    assertEquals(0, CborPragmaReport.strictTotals(r).actualSum());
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
    Map<String, Object> res = results(rep);
    assertEquals(1, CborPragmaReport.strict(r.rules().get("r")).decodedReencodedActual());
    String fail = (String) res.get(sampleKey("r", "valid", 1));
    assertTrue(
        fail.startsWith("decode: bean rejected a sample the reference decoder accepts"), fail);
    assertEquals(Boolean.TRUE, res.get(sampleKey("r", "valid", 2)));
    assertEquals(3L, countPassed(rep));
  }

  @Test
  void mixedRulesSumIntoTheTotalsAndTheSuiteScore() {
    EraResult r = run(corpus("d", "t"), SHORT, decodeOnly("d"), roundTrip("t", IDENTITY));
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN));
    Map<String, Object> res = results(rep);
    // 8 samples total, 2 decode-only valid samples not re-encoded -> 6 pass
    assertEquals(8, res.size());
    assertEquals(6L, countPassed(rep));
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
  void theEnvelopeCarriesTheV2SuiteFieldsAndTakesVersionFromTheReference() {
    EraResult r = run(corpus("t"), SHORT, roundTrip("t", IDENTITY));
    String commit = "1234567890abcdef1234567890abcdef12345678";
    Map<String, Object> rep = parse(CborPragmaReport.render(r, WHEN, commit));
    assertEquals("2", rep.get("version"));
    assertEquals(WHEN.toEpochMilli(), rep.get("generated_at"));
    assertEquals("11.0", rep.get("protocol_version"));
    assertEquals(TinyCorpus.PIN, rep.get("dataset_commit"));
    assertEquals(commit, rep.get("implementation_commit"));
    assertInstanceOf(Map.class, rep.get("results"));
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
    Map<String, Object> res = results(rep);
    assertEquals(1, res.size());
    assertTrue(((String) res.get(sampleKey("q", "valid", 1))).contains("\"quote\""));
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
