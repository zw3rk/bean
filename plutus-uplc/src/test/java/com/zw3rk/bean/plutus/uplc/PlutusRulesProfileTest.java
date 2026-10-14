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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step P0 (J4): the evaluator profile is plumbing only. Which plutus release's rules a
 * phase-2 evaluation follows ({@link PlutusRules}), and the protocol version and Plutus Core
 * version the CEK machine is given ({@link CekMachine.MachineParameters}), change no result and no
 * budget.
 *
 * <p><b>The rule.</b> The ledger hands its own major protocol version to plutus for decoding and
 * for evaluation: cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577} ({@code
 * PV3.deserialiseScript (toMajorProtocolVersion pv)}, {@code PV3.evaluateScriptRestricting
 * (toMajorProtocolVersion pv)}), the same at {@code :520-532} in the relays'
 * cardano-ledger-conway-1.22.1.0 tree. What plutus does with it depends on the release the node
 * links. plutus 1.71.0.0 ({@code 261766ad}) builds the machine from the protocol version <em>and
 * the program's Plutus Core version</em> ({@code PlutusLedgerApi/Common/Eval.hs:133-148}: {@code
 * toMachineParameters pv plcVersion}, {@code defaultCaserBuiltinFor pv plcVersion}); plutus
 * 1.68.0.0 ({@code 0768946c}) from the protocol version alone ({@code Eval.hs:127-134}: {@code
 * toMachineParameters pv}) and has no row above {@code vanRossemPV} (11) for PlutusV1-V3.
 */
final class PlutusRulesProfileTest {

  /** (−) 1.68 has no PV 12 row for V1-V3, so its tables are read at vanRossem from PV 12 on. */
  @Test
  void legacyRulesReadEveryTableAtVanRossemFromProtocolVersion12() {
    assertEquals(11, PlutusRules.LEGACY_1_68.protocolVersion(12));
    assertEquals(11, PlutusRules.LEGACY_1_68.protocolVersion(13));
    assertEquals(12, PlutusRules.DIJKSTRA_1_71.protocolVersion(12));
  }

  /** (+) Every Conway protocol version is read as itself, under either release. */
  @Test
  void everyConwayProtocolVersionIsReadAsItself() {
    for (int pv = 5; pv <= 11; pv++) {
      assertEquals(pv, PlutusRules.LEGACY_1_68.protocolVersion(pv), "1.68 at PV " + pv);
      assertEquals(pv, PlutusRules.DIJKSTRA_1_71.protocolVersion(pv), "1.71 at PV " + pv);
    }
  }

  /**
   * (−) The machine is given the protocol version plutus reads its tables at, never a ledger
   * protocol version the release has no row for: 1.68 at PV 12 is refused, so a caller cannot hand
   * the machine a PV-12 rule under the live testnet's release.
   */
  @Test
  void theMachineRefusesAProtocolVersionTheReleaseHasNoRowFor() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 12, UplcAst.Version.V1_1_0));
    assertDoesNotThrow(
        () ->
            new CekMachine.MachineParameters(PlutusRules.LEGACY_1_68, 11, UplcAst.Version.V1_1_0));
    assertDoesNotThrow(
        () ->
            new CekMachine.MachineParameters(
                PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0));
  }

  /**
   * (+) Passing the profile to the machine changes nothing: every program evaluates to the same
   * value with the same budget, or fails with the same error, as through the profile-less entry —
   * for each variant at the protocol version that selects it, under both releases.
   */
  @Test
  void theMachineParametersChangeNoResultAndNoBudget() {
    List<String> programs =
        List.of(
            "(program 1.1.0 (case (con bool True) (con integer 0) (con integer 1)))",
            "(program 1.1.0 (case (con unit ()) (con integer 42)))",
            "(program 1.1.0 (case (con integer 1) (con integer 7) (con integer 8)))",
            "(program 1.1.0 (case (constr 1 ) (con integer 0) (con integer 1)))",
            "(program 1.1.0 (case (con data (Constr 0 [])) (con integer 0)))",
            "(program 1.0.0 [(builtin divideInteger) (con integer 7) (con integer 2)])",
            "(program 1.0.0 [(builtin lengthOfByteString)"
                + " [(builtin consByteString) (con integer 300) (con bytestring #)]])",
            "(program 1.0.0 (error))");
    record Row(CostModelTemplate variant, PlutusLanguage language, int protocolMajor) {}
    List<Row> rows =
        List.of(
            new Row(CostModelTemplate.VARIANT_A, PlutusLanguage.PLUTUS_V2, 8),
            new Row(CostModelTemplate.VARIANT_B, PlutusLanguage.PLUTUS_V2, 10),
            new Row(CostModelTemplate.VARIANT_C, PlutusLanguage.PLUTUS_V3, 10),
            new Row(CostModelTemplate.VARIANT_D, PlutusLanguage.PLUTUS_V2, 11),
            new Row(CostModelTemplate.VARIANT_E, PlutusLanguage.PLUTUS_V3, 11),
            new Row(CostModelTemplate.VARIANT_E, PlutusLanguage.PLUTUS_V3, 12));
    for (String source : programs) {
      UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
      for (Row row : rows) {
        for (PlutusRules rules : PlutusRules.values()) {
          int pv = rules.protocolVersion(row.protocolMajor());
          CekMachine.MachineParameters parameters =
              new CekMachine.MachineParameters(rules, pv, program.version());
          String without =
              outcome(
                  () ->
                      CekMachine.evaluateWithinBudget(
                          program.term(), cost(row.language(), row.variant())));
          String with =
              outcome(
                  () ->
                      CekMachine.evaluateWithinBudget(
                          program.term(), cost(row.language(), row.variant()), parameters));
          assertEquals(without, with, () -> source + " under " + row + " / " + parameters);
        }
      }
    }
  }

  /** The value and budget of an evaluation, or the class and message of its failure. */
  private static String outcome(Supplier<CekMachine.EvalResult> evaluation) {
    try {
      CekMachine.EvalResult r = evaluation.get();
      return "ok " + r.value() + " " + r.budget();
    } catch (RuntimeException e) {
      return "fail " + e.getClass().getName() + " " + e.getMessage();
    }
  }

  private static CostModel cost(PlutusLanguage language, CostModelTemplate variant) {
    return new CostModel(
        CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, variant), variant),
        new ExBudget(10_000_000_000L, 10_000_000L),
        variant);
  }
}
