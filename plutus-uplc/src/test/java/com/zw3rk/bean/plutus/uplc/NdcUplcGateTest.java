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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcUplcRunner.Row;
import com.zw3rk.bean.plutus.uplc.NdcUplcVectors.Vector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The availability gate of the NDC {@code uplc-conformance} runner ({@link NdcUplcRunner#gate}).
 *
 * <p>The gate asks production's predicates ({@link PlcVersionAvailability}, {@link
 * UplcFlatDecoder#builtinAdmitted}) but walks the term in test code. The equivalence tests prove
 * the walk equals the flat route on exactly what they cover. In every language at every protocol
 * version from 1 to 14 under every {@link PlutusRules}: each canonical builtin (index below {@link
 * UplcAst.BuiltinFunction#FIRST_NON_CANONICAL_INDEX}) alone as the whole term of a 1.0.0 program,
 * and the Plutus Core versions 0.0.0, 1.0.0, 1.1.0, 1.2.0, 2.0.0 and 999.0.0 on a unit constant.
 * Also dropList under nine term forms in PlutusV3 at protocol versions 10 and 11. The gate accepts
 * a program exactly when {@link UplcFlatDecoder#decode(byte[], PlutusLanguage, int, PlutusRules)}
 * accepts it encoded, and a flat refusal is the availability refusal, not some other decode error.
 * Programs beyond that (other versions, the decoder's bounds) are compared only by the report run
 * over the vectors, see {@link #disagreement}. The row tests show the runner's verdict: unavailable
 * is an evaluation failure, available at a later protocol version is a success.
 */
final class NdcUplcGateTest {

  private static final int LOWEST_PV = 1;
  private static final int HIGHEST_PV = 14;

  private static UplcAst.Program program(String version, String term) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program " + version + " " + term + ")"));
  }

  /** The gate's refusal message, or {@code null} when it accepts. */
  private static String gateVerdict(UplcAst.Program p, PlutusLanguage language, int pv) {
    return gateVerdict(p, language, pv, PlutusRules.LEGACY_1_68);
  }

  /** The gate's refusal message, or {@code null} when it accepts. */
  private static String gateVerdict(
      UplcAst.Program p, PlutusLanguage language, int pv, PlutusRules rules) {
    try {
      NdcUplcRunner.gate(p, language, pv, rules);
      return null;
    } catch (NdcUplcCompare.GateFailure e) {
      return e.getMessage();
    }
  }

  /** The flat route's refusal message for {@code p} encoded, or {@code null} when it decodes. */
  private static String flatVerdict(UplcAst.Program p, PlutusLanguage language, int pv) {
    return flatVerdict(p, language, pv, PlutusRules.LEGACY_1_68);
  }

  /** The flat route's refusal message for {@code p} encoded, or {@code null} when it decodes. */
  private static String flatVerdict(
      UplcAst.Program p, PlutusLanguage language, int pv, PlutusRules rules) {
    byte[] flat = UplcFlatEncoder.encode(p);
    try {
      UplcFlatDecoder.decode(flat, language, pv, rules);
      return null;
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }

  /**
   * Whether the gate and the flat route agree on {@code p} as {@code language} at {@code pv}, for
   * the corpus check of the report run: a flat acceptance needs a gate acceptance, and a flat
   * refusal for availability a gate refusal. A flat refusal for another reason (it stops before it
   * reaches the availability check) says nothing about the gate and is {@link #INCONCLUSIVE}.
   *
   * @return {@code null} when they agree, {@link #INCONCLUSIVE}, or a description of the
   *     disagreement
   */
  static String disagreement(UplcAst.Program p, PlutusLanguage language, int pv) {
    String gate = gateVerdict(p, language, pv);
    String flat;
    try {
      flat = flatVerdict(p, language, pv);
    } catch (RuntimeException e) {
      return INCONCLUSIVE; // the encoder cannot write this program
    }
    if (flat == null) {
      return gate == null ? null : "flat accepts, gate refuses: " + gate;
    }
    if (isAvailabilityRefusal(flat)) {
      return gate != null ? null : "flat refuses (" + flat + "), gate accepts";
    }
    return INCONCLUSIVE;
  }

  /**
   * Whether a flat-decoder message is an availability refusal: the two checks the gate mirrors,
   * {@code flat: Plutus Core language version ... is not available in language ...} (the header)
   * and {@code flat: builtin ... is not available in language ...} (a builtin tag). The decoder's
   * bounds refusals ({@code flat: constr with N fields exceeds the maximum of ...}, {@code flat:
   * constant type of size N exceeds the maximum type header size of ...}) use different wording,
   * are not availability refusals, and the gate has no such check, so they are not matched.
   */
  static boolean isAvailabilityRefusal(String flat) {
    return (flat.startsWith("flat: Plutus Core language version ")
            || flat.startsWith("flat: builtin "))
        && flat.contains(" is not available in language ");
  }

  /** The verdict of {@link #disagreement} when the flat route stopped for another reason. */
  static final String INCONCLUSIVE = "inconclusive";

  /** Why a refusal happened: the Plutus Core version, or a builtin. */
  private static String causeOfGate(String message) {
    return message.startsWith("Plutus Core ") ? "version" : "builtin";
  }

  private static String causeOfFlat(String message) {
    if (!isAvailabilityRefusal(message)) {
      return "other: " + message;
    }
    return message.startsWith("flat: Plutus Core language version ") ? "version" : "builtin";
  }

  // ── equivalence with the flat route ─────────────────────────────────────

  /** (+)(-) Every canonical builtin, every language, every protocol version, every rules. */
  @Test
  void theBuiltinGateEqualsTheFlatRoute() {
    int accepted = 0;
    int refused = 0;
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      if (b.index() >= UplcAst.BuiltinFunction.FIRST_NON_CANONICAL_INDEX) {
        continue;
      }
      UplcAst.Program p =
          new UplcAst.Program(new UplcAst.Version(1, 0, 0), new UplcAst.Term.Builtin(b.index()));
      for (PlutusRules rules : PlutusRules.values()) {
        for (PlutusLanguage language : PlutusLanguage.values()) {
          for (int pv = LOWEST_PV; pv <= HIGHEST_PV; pv++) {
            String where = b + " in " + language + " at protocol version " + pv + " under " + rules;
            String gate = gateVerdict(p, language, pv, rules);
            String flat = flatVerdict(p, language, pv, rules);
            assertEquals(gate == null, flat == null, where + ": gate " + gate + ", flat " + flat);
            if (flat == null) {
              accepted++;
            } else {
              // The same cause: a program whose version is not available is refused for that
              // before its builtins are reached, on both routes.
              assertEquals(causeOfFlat(flat), causeOfGate(gate), where);
              assertTrue(!causeOfFlat(flat).startsWith("other"), where + ": " + flat);
              if (causeOfFlat(flat).equals("builtin")) {
                assertTrue(flat.contains("builtin " + b), where + ": " + flat);
                refused++;
              }
            }
          }
        }
      }
    }
    // Not vacuous: both verdicts occur, in numbers a table of ~100 builtins must produce.
    assertTrue(accepted > 1000, "accepted " + accepted);
    assertTrue(refused > 500, "refused for the builtin " + refused);
  }

  /**
   * (+)(-) Plutus Core versions from 0.0.0 to 999.0.0, every language, every protocol version,
   * every rules (1.2.0 exists only from the 1.71 rules on).
   */
  @Test
  void theVersionGateEqualsTheFlatRoute() {
    int accepted = 0;
    int refused = 0;
    for (String version : List.of("0.0.0", "1.0.0", "1.1.0", "1.2.0", "2.0.0", "999.0.0")) {
      UplcAst.Program p = program(version, "(con unit ())");
      for (PlutusRules rules : PlutusRules.values()) {
        for (PlutusLanguage language : PlutusLanguage.values()) {
          for (int pv = LOWEST_PV; pv <= HIGHEST_PV; pv++) {
            String where =
                version + " in " + language + " at protocol version " + pv + " under " + rules;
            String gate = gateVerdict(p, language, pv, rules);
            String flat = flatVerdict(p, language, pv, rules);
            assertEquals(gate == null, flat == null, where + ": gate " + gate + ", flat " + flat);
            if (flat == null) {
              accepted++;
            } else {
              refused++;
              assertEquals("version", causeOfFlat(flat), where + ": " + flat);
              assertEquals("version", causeOfGate(gate), where);
            }
          }
        }
      }
    }
    assertTrue(accepted > 20, "accepted " + accepted);
    assertTrue(refused > 50, "refused " + refused);
  }

  /**
   * (+) The walk finds a builtin under every term form, and agrees with the flat route on it:
   * dropList (PlutusV3 from protocol version 11) is refused at 10 and accepted at 11 wherever it
   * sits; (-) addInteger in the same places is accepted at both.
   */
  @Test
  void theWalkReachesABuiltinUnderEveryTermForm() {
    List<String> places =
        List.of(
            "(lam x B)",
            "[B (con integer 1)]",
            "[(lam x x) B]",
            "(delay B)",
            "(force (delay B))",
            "(constr 0 (con integer 1) B)",
            "(case B (con integer 1))",
            "(case (con integer 0) B)",
            "(lam x (delay [(lam y (constr 1 (case (con integer 0) B))) x]))");
    for (String place : places) {
      UplcAst.Program late = program("1.1.0", place.replace("B", "(force (builtin dropList))"));
      assertNotNull(gateVerdict(late, PlutusLanguage.PLUTUS_V3, 10), place + " at 10");
      assertNotNull(flatVerdict(late, PlutusLanguage.PLUTUS_V3, 10), place + " at 10 (flat)");
      assertNull(gateVerdict(late, PlutusLanguage.PLUTUS_V3, 11), place + " at 11");
      assertNull(flatVerdict(late, PlutusLanguage.PLUTUS_V3, 11), place + " at 11 (flat)");

      UplcAst.Program old = program("1.1.0", place.replace("B", "(builtin addInteger)"));
      assertNull(gateVerdict(old, PlutusLanguage.PLUTUS_V3, 10), place + " addInteger at 10");
      assertNull(flatVerdict(old, PlutusLanguage.PLUTUS_V3, 10), place + " addInteger (flat)");
    }
  }

  /** (-) The gate refuses with the production exception class of the runner, not a decode error. */
  @Test
  void aRefusalIsAGateFailure() {
    UplcAst.Program p = program("1.0.0", "(builtin serialiseData)");
    assertThrows(
        NdcUplcCompare.GateFailure.class,
        () -> NdcUplcRunner.gate(p, PlutusLanguage.PLUTUS_V1, 10));
    NdcUplcRunner.gate(p, PlutusLanguage.PLUTUS_V1, 11);
  }

  // ── what counts as an availability refusal ──────────────────────────────

  /** (+) The two messages the gate mirrors are availability refusals. */
  @Test
  void theVersionAndBuiltinRefusalsAreAvailabilityRefusals() {
    String version =
        flatVerdict(program("999.0.0", "(con unit ())"), PlutusLanguage.PLUTUS_V3, HIGHEST_PV);
    assertNotNull(version);
    assertTrue(isAvailabilityRefusal(version), version);
    String builtin =
        flatVerdict(program("1.1.0", "(builtin serialiseData)"), PlutusLanguage.PLUTUS_V1, 10);
    assertNotNull(builtin);
    assertTrue(isAvailabilityRefusal(builtin), builtin);
  }

  /** (-) The decoder's bounds refusals are worded upstream's way and are not availability. */
  @Test
  void aBoundsRefusalIsNotAnAvailabilityRefusal() {
    String fields = " (con unit ())".repeat(UplcFlatDecoder.MAX_CONSTR_FIELDS + 1);
    UplcAst.Program wide = program("1.1.0", "(constr 0" + fields + ")");
    String flat = flatVerdict(wide, PlutusLanguage.PLUTUS_V3, CostModelFromFlat.VAN_ROSSEM_PV);
    assertNotNull(flat, "the decoder bounds a constr at the van Rossem protocol version");
    assertTrue(flat.contains("constr with"), flat);
    assertTrue(flat.contains("exceeds the maximum of"), flat);
    assertFalse(isAvailabilityRefusal(flat), flat);
    // The gate has no such bound, so it accepts; the report run must not call that a disagreement.
    assertNull(gateVerdict(wide, PlutusLanguage.PLUTUS_V3, CostModelFromFlat.VAN_ROSSEM_PV));
    assertEquals(
        INCONCLUSIVE,
        disagreement(wide, PlutusLanguage.PLUTUS_V3, CostModelFromFlat.VAN_ROSSEM_PV));
    // Below the bound's protocol version the same program decodes under the legacy rules, and the
    // gate agrees. (Under the 1.73 rules it is refused at every protocol version instead; the
    // grammar regression test pins that.)
    assertNull(disagreement(wide, PlutusLanguage.PLUTUS_V3, CostModelFromFlat.VAN_ROSSEM_PV - 1));
    // The constant-type bound is worded alike and is not matched either.
    assertFalse(
        isAvailabilityRefusal(
            "flat: constant type of size 33 exceeds the maximum type header size"));
  }

  /** (+) A real availability refusal is still compared: the gate must refuse it too. */
  @Test
  void anAvailabilityRefusalIsStillComparedWithTheGate() {
    UplcAst.Program p = program("1.1.0", "(builtin serialiseData)");
    assertNull(disagreement(p, PlutusLanguage.PLUTUS_V1, 10)); // both refuse
    assertNull(disagreement(p, PlutusLanguage.PLUTUS_V1, 11)); // both accept
  }

  // ── the runner's rows ───────────────────────────────────────────────────

  private static Vector vector(
      Path dir, String name, String program, String expected, PlutusLanguage language, int pv)
      throws IOException {
    Path p = dir.resolve(name + ".uplc");
    Files.writeString(p, program);
    Files.writeString(dir.resolve(name + ".uplc.expected"), expected);
    // The budget is not what these rows test; the evaluation dimension is read on its own.
    Files.writeString(dir.resolve(name + ".uplc.budget.expected"), "({cpu: 1\n| mem: 1})");
    return new Vector(name, name, "test", p, language, pv, false);
  }

  private static final String SERIALISE =
      "(program 1.0.0 [(builtin serialiseData) (con data (I 1))])";
  private static final String SERIALISED = "(program 1.0.0 (con bytestring #01))";

  /**
   * (+) serialiseData is PlutusV1-only from protocol version 11: at 10 the vector is an evaluation
   * failure, and the row passes when that is what it expects.
   */
  @Test
  void anUnavailableBuiltinIsAnEvaluationFailure(@TempDir Path dir) throws IOException {
    Row r =
        new NdcUplcRunner()
            .run(vector(dir, "u", SERIALISE, "evaluation failure", PlutusLanguage.PLUTUS_V1, 10));
    assertTrue(r.passed(), String.valueOf(r.error()));
    assertEquals("evaluation failure", r.evaluation().actual());
    assertNull(r.budget().passed());
  }

  /** (-) The same vector must not pass when a success is expected at the earlier version. */
  @Test
  void anUnavailableBuiltinIsNotASuccess(@TempDir Path dir) throws IOException {
    Row r =
        new NdcUplcRunner()
            .run(vector(dir, "n", SERIALISE, SERIALISED, PlutusLanguage.PLUTUS_V1, 10));
    assertFalse(r.passed());
    assertEquals(Boolean.FALSE, r.evaluation().passed());
    assertEquals("evaluation failure", r.evaluation().actual());
    assertTrue(r.error().contains("expected success, got evaluation failure"), r.error());
    assertTrue(r.error().contains("SERIALISE_DATA"), r.error());
  }

  /** (+) Available at a later protocol version: the same program succeeds with the right value. */
  @Test
  void aBuiltinAvailableAtALaterVersionSucceeds(@TempDir Path dir) throws IOException {
    Row r =
        new NdcUplcRunner()
            .run(vector(dir, "l", SERIALISE, SERIALISED, PlutusLanguage.PLUTUS_V1, 11));
    assertEquals(Boolean.TRUE, r.evaluation().passed(), String.valueOf(r.error()));
    assertEquals("success", r.evaluation().actual());
    Object actual = r.budget().actual();
    assertTrue(actual instanceof Map<?, ?> m && ((Long) m.get("cpu")) > 0, String.valueOf(actual));
  }

  /** (-) ...and an evaluation failure is not expected of it there. */
  @Test
  void aBuiltinAvailableAtALaterVersionIsNotAFailure(@TempDir Path dir) throws IOException {
    Row r =
        new NdcUplcRunner()
            .run(vector(dir, "m", SERIALISE, "evaluation failure", PlutusLanguage.PLUTUS_V1, 11));
    assertFalse(r.passed());
    assertEquals("success", r.evaluation().actual());
  }

  /** (+)(-) The same holds for a builtin that enters PlutusV3 at 11 and one that is already in. */
  @Test
  void theGateFollowsTheLanguageToo(@TempDir Path dir) throws IOException {
    String dropList =
        "(program 1.1.0 [(force (builtin dropList)) (con integer 1) (con (list integer) [1,2])])";
    Row at10 =
        new NdcUplcRunner()
            .run(vector(dir, "d10", dropList, "evaluation failure", PlutusLanguage.PLUTUS_V3, 10));
    assertTrue(at10.passed(), String.valueOf(at10.error()));
    Row at11 =
        new NdcUplcRunner()
            .run(
                vector(
                    dir,
                    "d11",
                    dropList,
                    "(program 1.1.0 (con (list integer) [2]))",
                    PlutusLanguage.PLUTUS_V3,
                    11));
    assertEquals(Boolean.TRUE, at11.evaluation().passed(), String.valueOf(at11.error()));
    // ripemd_160 is in PlutusV3 from protocol version 10, in PlutusV1 only from 11.
    String ripemd = "(program 1.1.0 [(builtin ripemd_160) (con bytestring #)])";
    Row v3 =
        new NdcUplcRunner()
            .run(
                vector(
                    dir,
                    "r3",
                    ripemd,
                    "(program 1.1.0 (con bytestring #9c1185a5c5e9fc54612808977ee8f548b2258d31))",
                    PlutusLanguage.PLUTUS_V3,
                    10));
    assertEquals(Boolean.TRUE, v3.evaluation().passed(), String.valueOf(v3.error()));
    Row v2 =
        new NdcUplcRunner()
            .run(
                vector(
                    dir,
                    "r2",
                    "(program 1.0.0 [(builtin ripemd_160) (con bytestring #)])",
                    "evaluation failure",
                    PlutusLanguage.PLUTUS_V2,
                    10));
    assertTrue(v2.passed(), String.valueOf(v2.error()));
  }
}
