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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.Divergence.Verdict;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping.Codec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The harness must prove it is not vacuous (CBD rule 11), on a tiny hand-built corpus: a decoder
 * that accepts everything fails on the zaps, one that rejects everything fails on the valid
 * samples, an encoder that does not transform fails where the reference transforms, a decoder that
 * overflows the stack is a CRASH and not a REJECT, a hang is a HANG, a missing corpus fails loudly,
 * and the ratchet fails on a new divergence and on a stale entry.
 */
class HarnessSelfTest {

  @TempDir Path tmp;

  private static final String EP = "Toy.java:1";
  private static final Duration SHORT = Duration.ofMillis(400);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static final Codec ACCEPT_ALL = in -> null;
  private static final Codec REJECT_ALL =
      in -> {
        throw new IllegalArgumentException("no");
      };

  private static EraCheck.Mappings one(RuleMapping m) {
    return ctx -> List.of(m);
  }

  private static List<String> lines() {
    return new ArrayList<>();
  }

  private TinyCorpus tiny() {
    return new TinyCorpus(tmp, "tiny");
  }

  private EraResult run(TinyCorpus c, RuleMapping m) {
    return EraCheck.run(c.config(SHORT), "tiny", one(m), s -> {});
  }

  // ----------------------------------------------------------------------- the two trivial
  // decoders

  @Test
  void aDecoderThatAcceptsEverythingFailsOnTheZapSamples() {
    TinyCorpus c =
        tiny()
            .valid("r", "01", "01")
            .zap("r", 0, "02")
            .zap("r", 1, "03")
            .zap("r", 3, "04")
            .finish();
    EraResult r =
        run(c, RuleMapping.decodeOnly("r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class));
    List<Divergence> d = r.divergences();
    assertEquals(3, d.size());
    for (Divergence x : d) {
      assertEquals(Verdict.REJECT, x.expected());
      assertEquals(Outcome.ACCEPT, x.outcome());
    }
    assertThrows(
        AssertionError.class,
        () ->
            EraCheck.runAndVerify(
                c.config(SHORT),
                "tiny",
                one(
                    RuleMapping.decodeOnly(
                        "r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class)),
                s -> {}));
  }

  @Test
  void aDecoderThatRejectsEverythingFailsOnTheValidSamples() {
    TinyCorpus c = tiny().valid("r", "01", "01").valid("r", "02", "02").zap("r", 1, "03").finish();
    EraResult r =
        run(c, RuleMapping.decodeOnly("r", EP, "toy", REJECT_ALL, IllegalArgumentException.class));
    assertEquals(2, r.divergences().size());
    for (Divergence x : r.divergences()) {
      assertEquals(Verdict.ACCEPT, x.expected());
      assertEquals(Outcome.REJECT, x.outcome());
    }
  }

  @Test
  void aCorrectDecoderAgreesOnEverySample() {
    Codec onlyEvenFirstByte =
        in -> {
          if ((in[0] & 1) != 0) {
            throw new IllegalArgumentException("odd");
          }
          return null;
        };
    TinyCorpus c = tiny().valid("r", "02", "02").zap("r", 0, "03").zap("r", 2, "05").finish();
    EraResult r =
        run(
            c,
            RuleMapping.decodeOnly(
                "r", EP, "toy", onlyEvenFirstByte, IllegalArgumentException.class));
    assertTrue(r.divergences().isEmpty());
  }

  // --------------------------------------------------------------------------------- re-encoding

  @Test
  void anEncoderThatDoesNotTransformFailsWhereTheReferenceTransforms() {
    // [5, {}] is the ada-only value the reference re-encodes as the bare coin 5.
    TinyCorpus c = tiny().valid("r", "82 05 a0", "05").finish();
    Codec identity = in -> in;
    EraResult r = run(c, RuleMapping.roundTrip("r", EP, identity, IllegalArgumentException.class));
    assertEquals(1, r.divergences().size());
    Divergence d = r.divergences().get(0);
    assertEquals(Outcome.ACCEPT, d.outcome());
    assertEquals("REENCODE_DIFFERS", d.note());
    Codec transforms = in -> hex("05");
    assertTrue(
        run(c, RuleMapping.roundTrip("r", EP, transforms, IllegalArgumentException.class))
            .divergences()
            .isEmpty());
  }

  @Test
  void aNonHashedRuleIsComparedAfterNormalisationOnBothSidesOfTheFormOnly() {
    // The reference file is normal; bean may emit the indefinite form and still agree.
    TinyCorpus c = tiny().valid("r", "9f 05 06 ff", "82 05 06").finish();
    Codec indefinite = in -> hex("9f 05 06 ff");
    assertTrue(
        run(c, RuleMapping.roundTrip("r", EP, indefinite, IllegalArgumentException.class))
            .divergences()
            .isEmpty());
    // but a different CONTENT still fails
    Codec wrong = in -> hex("9f 05 07 ff");
    assertEquals(
        1,
        run(c, RuleMapping.roundTrip("r", EP, wrong, IllegalArgumentException.class))
            .divergences()
            .size());
  }

  @Test
  void aHashedRuleIsNeverNormalisedSoAnotherEncodingOfTheSameDataFails() {
    TinyCorpus c = tiny().valid("plutus_data", "9f 01 ff", "9f 01 ff").finish();
    Codec definite = in -> hex("81 01"); // same data, other container form
    EraResult r =
        run(c, RuleMapping.roundTrip("plutus_data", EP, definite, IllegalArgumentException.class));
    assertEquals(1, r.divergences().size());
    assertEquals("REENCODE_DIFFERS", r.divergences().get(0).note());
    Codec exact = in -> in;
    assertTrue(
        run(c, RuleMapping.roundTrip("plutus_data", EP, exact, IllegalArgumentException.class))
            .divergences()
            .isEmpty());
  }

  @Test
  void aReEncodingThatIsNotCborIsADivergenceNotAHarnessCrash() {
    TinyCorpus c = tiny().valid("r", "01", "01").finish();
    Codec garbage = in -> hex("ff");
    EraResult r = run(c, RuleMapping.roundTrip("r", EP, garbage, IllegalArgumentException.class));
    assertEquals("REENCODE_UNNORMALISABLE", r.divergences().get(0).note());
  }

  // ------------------------------------------------------------------------------ crash and hang

  private static int recurse(int n) {
    return recurse(n + 1) + 1;
  }

  @Test
  void aStackOverflowIsACrashAndNotARejection() {
    TinyCorpus c = tiny().valid("r", "01", "01").zap("r", 1, "02").finish();
    Codec overflow = in -> new byte[recurse(0)];
    // an Error is never a rejection: it is outside the declared type, and a mapping cannot declare
    // one that covers it (see aMappingCannotDeclareARejectionTypeThatCoversProgrammingErrors)
    EraResult r =
        run(c, RuleMapping.decodeOnly("r", EP, "toy", overflow, IllegalArgumentException.class));
    assertEquals(2, r.divergences().size());
    for (Divergence d : r.divergences()) {
      assertEquals(Outcome.CRASH, d.outcome());
      assertEquals("java.lang.StackOverflowError", d.note());
    }
    assertEquals(2, r.rules().get("r").outcomes().get(Outcome.CRASH));
    assertEquals(0, r.rules().get("r").outcomes().get(Outcome.REJECT));
  }

  @Test
  void anExceptionOutsideTheDeclaredRejectionTypesIsACrashEvenWhenItIsARuntimeException() {
    TinyCorpus c = tiny().zap("r", 1, "02").zap("r", 2, "03").zap("r", 3, "04").finish();
    Codec npe =
        in -> {
          if (in[0] == 2) {
            throw new NullPointerException("x");
          }
          if (in[0] == 3) {
            throw new IndexOutOfBoundsException("y");
          }
          throw new IllegalArgumentException("declared");
        };
    EraResult r =
        run(c, RuleMapping.decodeOnly("r", EP, "toy", npe, IllegalArgumentException.class));
    Map<Outcome, Integer> o = r.rules().get("r").outcomes();
    assertEquals(2, o.get(Outcome.CRASH));
    assertEquals(1, o.get(Outcome.REJECT));
    assertEquals(2, r.divergences().size()); // the declared rejection of a zap is no divergence
  }

  @Test
  void aSampleThatExceedsTheBoundIsAHangAndTheRunContinues() {
    TinyCorpus c = tiny().zap("r", 1, "02").zap("r", 2, "03").finish();
    Codec slow =
        in -> {
          if (in[0] == 2) {
            Thread.sleep(60_000);
          }
          throw new IllegalArgumentException("fine");
        };
    EraResult r =
        run(c, RuleMapping.decodeOnly("r", EP, "toy", slow, IllegalArgumentException.class));
    Map<Outcome, Integer> o = r.rules().get("r").outcomes();
    assertEquals(1, o.get(Outcome.HANG));
    assertEquals(1, o.get(Outcome.REJECT));
    assertEquals(Outcome.HANG, r.divergences().get(0).outcome());
  }

  // ------------------------------------------------------------------------- corpus and the pin

  @Test
  void aMissingCorpusFailsLoudlyNamingTheFetchTarget() {
    DatasetConfig cfg =
        new DatasetConfig(tmp.resolve("nowhere"), tmp.resolve("pin"), tmp, tmp, SHORT, false);
    CorpusException e =
        assertThrows(
            CorpusException.class, () -> EraCheck.run(cfg, "tiny", ctx -> List.of(), s -> {}));
    assertTrue(e.getMessage().contains("make cbor-dataset-fetch"), e.getMessage());
  }

  @Test
  void aCacheThatIsNotAtThePinFailsLoudly() throws IOException {
    TinyCorpus c = tiny().valid("r", "01", "01").finish();
    Files.writeString(c.root().resolve(".verified-commit"), "f".repeat(40) + "\n");
    CorpusException e =
        assertThrows(
            CorpusException.class,
            () ->
                run(
                    c,
                    RuleMapping.decodeOnly(
                        "r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class)));
    assertTrue(e.getMessage().contains("make cbor-dataset-fetch"), e.getMessage());
  }

  @Test
  void aCorpusThatIsNotWhatTheReferenceReportCountsFailsLoudly() throws IOException {
    TinyCorpus c = tiny().valid("r", "01", "01").valid("r", "02", "02").finish();
    Path victim = c.root().resolve("dataset/tiny/r/valid/00001-0000000000000001");
    Files.delete(victim.resolveSibling(victim.getFileName() + ".input.cbor"));
    Files.delete(victim.resolveSibling(victim.getFileName() + ".expected.cbor"));
    CorpusException e =
        assertThrows(
            CorpusException.class,
            () ->
                run(
                    c,
                    RuleMapping.decodeOnly(
                        "r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class)));
    assertTrue(e.getMessage().contains("reference report"), e.getMessage());
  }

  @Test
  void aWrongNormalizationVectorFailsTheRun() {
    TinyCorpus c = tiny().valid("r", "01", "01").finish().vectors("9f 02 ff", "9f 02 ff");
    assertThrows(
        AssertionError.class,
        () ->
            run(
                c,
                RuleMapping.decodeOnly(
                    "r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class)));
  }

  @Test
  void everyCorpusRuleNeedsAMappingAndEveryMappingARule() {
    TinyCorpus c = tiny().valid("r", "01", "01").valid("s", "01", "01").finish();
    assertThrows(
        IllegalStateException.class,
        () ->
            run(
                c,
                RuleMapping.decodeOnly(
                    "r", EP, "toy", ACCEPT_ALL, IllegalArgumentException.class)));
    TinyCorpus d = new TinyCorpus(tmp.resolve("d"), "tiny").valid("r", "01", "01").finish();
    assertThrows(
        IllegalStateException.class,
        () ->
            EraCheck.run(
                d.config(SHORT),
                "tiny",
                ctx ->
                    List.of(RuleMapping.unmapped("r", "toy"), RuleMapping.unmapped("ghost", "toy")),
                s -> {}));
  }

  @Test
  void anUnmappedRuleIsCountedAsNotRunAndTheReportIsNotSuccessful() throws IOException {
    TinyCorpus c = tiny().valid("r", "01", "01").zap("r", 1, "02").finish();
    EraResult r = run(c, RuleMapping.unmapped("r", "bean has no decoder for r"));
    assertEquals(2, r.rules().get("r").notRun());
    assertTrue(r.divergences().isEmpty());
    @SuppressWarnings("unchecked")
    Map<String, Object> rep =
        (Map<String, Object>) MiniJson.parse(Files.readString(c.reports().resolve("tiny.json")));
    assertEquals(Boolean.FALSE, rep.get("successful"));
  }

  @Test
  void aMappingMustStateItsStateAndItsEntryPoint() {
    assertThrows(IllegalArgumentException.class, () -> RuleMapping.unmapped("r", " "));
    assertThrows(
        IllegalArgumentException.class,
        () -> RuleMapping.decodeOnly("r", EP, "", ACCEPT_ALL, IllegalArgumentException.class));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RuleMapping.roundTrip("r", "no citation", ACCEPT_ALL, IllegalArgumentException.class));
    assertThrows(IllegalArgumentException.class, () -> RuleMapping.roundTrip("r", EP, ACCEPT_ALL));
  }

  @Test
  void aMappingCannotDeclareARejectionTypeThatCoversProgrammingErrors() {
    // A NullPointerException, IndexOutOfBoundsException or ClassCastException from a decoder is a
    // CRASH (CBD rule 5); a declared type that would fold them into REJECT is refused up front.
    for (Class<? extends Throwable> broad :
        List.of(
            Throwable.class,
            Exception.class,
            RuntimeException.class,
            Error.class,
            IndexOutOfBoundsException.class)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> RuleMapping.roundTrip("r", EP, ACCEPT_ALL, broad),
          broad.getName());
      assertThrows(
          IllegalArgumentException.class,
          () -> RuleMapping.decodeOnly("r", EP, "toy", ACCEPT_ALL, broad),
          broad.getName());
    }
    // the narrow types the era mappings declare stay legal
    RuleMapping.roundTrip(
        "r", EP, ACCEPT_ALL, IllegalStateException.class, IllegalArgumentException.class);
  }

  // ----------------------------------------------------------------------------------- the ratchet

  private EraCheck.Mappings rejectingEven() {
    Codec c =
        in -> {
          if ((in[0] & 1) == 0) {
            throw new IllegalArgumentException("even");
          }
          return null;
        };
    return one(RuleMapping.decodeOnly("r", EP, "toy", c, IllegalArgumentException.class));
  }

  @Test
  void theRatchetFailsOnANewDivergenceAndPassesOnceItIsAcknowledged() throws IOException {
    // 03 is odd, so this decoder accepts the zap: one divergence
    TinyCorpus c = tiny().zap("r", 1, "02").zap("r", 2, "03").finish();
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () -> EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {}));
    assertTrue(e.getMessage().contains("NEW divergence"), e.getMessage());
    DatasetConfig base =
        new DatasetConfig(
            c.root(), c.root().resolveSibling("pin"), c.acknowledged(), c.reports(), SHORT, true);
    EraCheck.runAndVerify(base, "tiny", rejectingEven(), s -> {});
    assertTrue(Files.isRegularFile(c.acknowledged().resolve("tiny/r.txt")));
    EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {});
  }

  @Test
  void theRatchetFailsOnAStaleEntry() throws IOException {
    TinyCorpus c = tiny().zap("r", 1, "02").zap("r", 2, "03").finish();
    Path file = c.acknowledged().resolve("tiny/r.txt");
    Files.createDirectories(file.getParent());
    String real = "r/invalid-zap-2/00002-0000000000000002\tREJECT\tACCEPT\t-\tUNTRIAGED\n";
    String stale = "r/invalid-zap-1/00001-0000000000000001\tREJECT\tACCEPT\t-\tUNTRIAGED\n";
    Files.writeString(file, real + stale);
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () -> EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {}));
    assertTrue(e.getMessage().contains("STALE"), e.getMessage());
    assertFalse(e.getMessage().contains("NEW divergence"), e.getMessage());
    Files.writeString(file, real);
    EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {});
  }

  @Test
  void anAcknowledgedFileOfARuleWithNoDivergenceIsStaleToo() throws IOException {
    TinyCorpus c = tiny().zap("r", 1, "02").finish();
    Path file = c.acknowledged().resolve("tiny/r.txt");
    Files.createDirectories(file.getParent());
    Files.writeString(
        file, "r/invalid-zap-1/00001-0000000000000001\tREJECT\tACCEPT\t-\tUNTRIAGED\n");
    assertThrows(
        AssertionError.class,
        () -> EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {}));
  }

  @Test
  void aBaselineKeepsTheTriageStatusOfAnEntryThatStays() throws IOException {
    TinyCorpus c = tiny().zap("r", 2, "03").finish();
    DatasetConfig base =
        new DatasetConfig(
            c.root(), c.root().resolveSibling("pin"), c.acknowledged(), c.reports(), SHORT, true);
    EraCheck.runAndVerify(base, "tiny", rejectingEven(), s -> {});
    Path file = c.acknowledged().resolve("tiny/r.txt");
    Files.writeString(file, Files.readString(file).replace("UNTRIAGED", "BUG"));
    EraCheck.runAndVerify(base, "tiny", rejectingEven(), s -> {});
    assertTrue(Files.readString(file).contains("\tBUG\n"));
    EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {});
  }

  @Test
  void aMalformedAcknowledgedFileFails() throws IOException {
    TinyCorpus c = tiny().zap("r", 1, "02").finish();
    Path file = c.acknowledged().resolve("tiny/r.txt");
    Files.createDirectories(file.getParent());
    Files.writeString(file, "r/invalid-zap-1/00001-0000000000000001\tREJECT\tACCEPT\t-\tMAYBE\n");
    assertThrows(
        AssertionError.class,
        () -> EraCheck.runAndVerify(c.config(SHORT), "tiny", rejectingEven(), s -> {}));
  }

  // ------------------------------------------------------------------------------------- the
  // report

  @Test
  @SuppressWarnings("unchecked")
  void theReportHasTheDatasetsFieldsAndItsCountsAddUp() throws IOException {
    TinyCorpus c =
        tiny()
            .valid("r", "02", "02")
            .valid("r", "04", "04")
            .zap("r", 0, "03")
            .zap("r", 1, "01")
            .finish();
    Codec evenOnly =
        in -> {
          if ((in[0] & 1) != 0) {
            throw new IllegalArgumentException("odd");
          }
          return in;
        };
    run(c, RuleMapping.roundTrip("r", EP, evenOnly, IllegalArgumentException.class));
    Map<String, Object> rep =
        (Map<String, Object>) MiniJson.parse(Files.readString(c.reports().resolve("tiny.json")));
    assertEquals("tiny-1-1", rep.get("corpus"));
    assertEquals("11.0", rep.get("protocol_version"));
    assertEquals(Boolean.TRUE, rep.get("successful"));
    Map<String, Object> r = (Map<String, Object>) ((Map<String, Object>) rep.get("rules")).get("r");
    assertEquals(3L, r.get("generated_total"));
    assertEquals(2L, r.get("generated_decoded_reencoded_expected"));
    assertEquals(2L, r.get("generated_decoded_reencoded_actual"));
    assertEquals(1L, r.get("generated_must_be_rejected_expected"));
    assertEquals(1L, r.get("generated_must_be_rejected_actual"));
    assertEquals(1L, r.get("zap_must_be_rejected_expected"));
    assertEquals(1L, r.get("zap_must_be_rejected_actual"));
    assertEquals(
        r.get("generated_total"),
        (Long) r.get("generated_decoded_reencoded_expected")
            + (Long) r.get("generated_must_be_rejected_expected"));
    assertTrue(((List<Object>) rep.get("failures")).isEmpty());
  }

  @Test
  @SuppressWarnings("unchecked")
  void aDivergenceIsAFailureEntryInTheDatasetsFormat() throws IOException {
    TinyCorpus c = tiny().zap("r", 2, "03").finish();
    run(c, RuleMapping.decodeOnly("r", EP, "toy", in -> null, IllegalArgumentException.class));
    Map<String, Object> rep =
        (Map<String, Object>) MiniJson.parse(Files.readString(c.reports().resolve("tiny.json")));
    assertEquals(Boolean.FALSE, rep.get("successful"));
    Map<String, Object> f = (Map<String, Object>) ((List<Object>) rep.get("failures")).get(0);
    assertEquals("r/invalid-zap-2/00001-0000000000000001", f.get("sample"));
    assertEquals("r", f.get("rule"));
    assertEquals("bean accepted a sample the reference decoder rejects", f.get("class"));
    assertTrue(f.containsKey("reason"));
  }

  @Test
  void jsonQuotingRoundTrips() {
    String nasty = "a\"b\\c\nd\te\u0001f";
    assertEquals(nasty, MiniJson.parse(MiniJson.quote(nasty)));
  }
}
