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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.BuiltinAvailability;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.PlcVersionAvailability;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step P0 (J4): the ledger chooses which plutus release's rules phase 2 follows from the
 * Leios prototype generation, and hands the decoder, the cost-model template selection and the CEK
 * machine the protocol version that release reads its tables at. No verdict and no budget changes.
 *
 * <p><b>The rule.</b> cardano-ledger hands its own major protocol version to plutus, unchanged, to
 * decode and to evaluate a script: {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577} ({@code
 * PV3.deserialiseScript (toMajorProtocolVersion pv)}, {@code PV3.evaluateScriptRestricting
 * (toMajorProtocolVersion pv)}, {@code P.mkTermToEvaluate P.PlutusV3 (toMajorProtocolVersion pv)};
 * V1 and V2 at {@code :526-537}, {@code :546-557}), the same at {@code :520-532} in the relays'
 * cardano-ledger-conway-1.22.1.0 tree, and the same at {@code d93c6546} (the live Leios testnet)
 * and {@code 505fa722} (rc-2026w41). What plutus then does at a protocol version is the release's:
 * the live testnet links plutus 1.68.0.0 ({@code 0768946c}), which has no row above {@code
 * vanRossemPV} (11) for PlutusV1-V3 and builds the machine from the protocol version alone ({@code
 * PlutusLedgerApi/Common/Eval.hs:127-134}); rc-2026w41 links 1.71.0.0 ({@code 261766ad}), which
 * adds {@code dijkstraPV} (12) rows and builds the machine from the protocol version and the
 * program's Plutus Core version ({@code Eval.hs:133-148}). So a PV-12 rule is selected by the
 * generation, never by the protocol version alone.
 */
final class Phase2PlutusRulesProfileTest {

  private static final long BUDGET = 10_000_000L;

  private static final List<UplcAst.Version> VERSIONS =
      List.of(
          UplcAst.Version.V1_0_0,
          UplcAst.Version.V1_1_0,
          new UplcAst.Version(1, 2, 0),
          new UplcAst.Version(2, 0, 0));

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /** The live testnet's generations follow 1.68; rc-2026w41 follows 1.71. */
  @Test
  void theRulesFollowTheGeneration() {
    assertEquals(PlutusRules.LEGACY_1_68, Phase2Validator.plutusRules(LeiosPrototype.NONE));
    assertEquals(PlutusRules.LEGACY_1_68, Phase2Validator.plutusRules(LeiosPrototype.W36));
    assertEquals(PlutusRules.DIJKSTRA_1_71, Phase2Validator.plutusRules(LeiosPrototype.W42));
  }

  /**
   * (−) The specification's P0 test: W36 at protocol version 12 selects exactly the cost-model
   * template, the Plutus Core version set and the builtin set of protocol version 11, for every
   * language — 1.68 has no PV-12 row for V1-V3.
   */
  @Test
  void w36AtProtocolVersion12SelectsTheTemplateVersionAndBuiltinSetsOf11() {
    PlutusRules rules = Phase2Validator.plutusRules(LeiosPrototype.W36);
    int pv = rules.protocolVersion(12);
    assertEquals(11, pv, "W36 reads the plutus tables at PV 11 when the ledger is at PV 12");
    for (PlutusLanguage language : PlutusLanguage.values()) {
      assertEquals(
          CostModelTemplate.forLanguageAndProtocol(language, 11),
          CostModelTemplate.forLanguageAndProtocol(language, pv),
          language + " template");
      for (UplcAst.Version version : VERSIONS) {
        assertEquals(
            PlcVersionAvailability.isAvailable(version, language, 11),
            PlcVersionAvailability.isAvailable(version, language, pv),
            language + " Plutus Core " + version);
      }
      for (UplcAst.BuiltinFunction builtin : UplcAst.BuiltinFunction.values()) {
        assertEquals(
            BuiltinAvailability.isAvailable(builtin, language, 11),
            BuiltinAvailability.isAvailable(builtin, language, pv),
            language + " builtin " + builtin);
      }
    }
  }

  /** W41 reads the tables at the ledger's protocol version, where 1.71's PV-12 rows will live. */
  @Test
  void w41ReadsTheTablesAtTheLedgersProtocolVersion() {
    assertEquals(12, Phase2Validator.plutusRules(LeiosPrototype.W42).protocolVersion(12));
  }

  /** (+) Every Conway protocol version is its own plutus protocol version in every generation. */
  @Test
  void everyConwayProtocolVersionIsItsOwnPlutusProtocolVersion() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      for (int pv = 5; pv <= 11; pv++) {
        assertEquals(
            pv, Phase2Validator.plutusRules(generation).protocolVersion(pv), generation + " " + pv);
      }
    }
  }

  /**
   * (+) Through the real phase-2 path, under the default generation and under an armed W36, a
   * script judged at ledger protocol version 12 gets the verdict and the budget it gets at 11: a V3
   * {@code case} on a builtin constant (the caser) and a V2 {@code divideInteger} (the V1/V2
   * template), each against a deployed cost model, and a V3 script without one.
   */
  @Test
  void aPhase2VerdictAndBudgetAtProtocolVersion12EqualThoseAt11() {
    ProtocolParams deployed = deployedV2AndV3();
    List<WitnessSet.PlutusScript> scripts =
        List.of(
            script(
                WitnessSet.PlutusScript.Language.V3,
                "(program 1.1.0 (lam ctx (case (con bool True) (con unit ()) (con unit ()))))"),
            script(
                WitnessSet.PlutusScript.Language.V2,
                "(program 1.0.0 (lam r (lam ctx"
                    + " [(builtin divideInteger) (con integer 7) (con integer 2)])))"),
            script(
                WitnessSet.PlutusScript.Language.V3,
                "(program 1.0.0 (lam ctx [(lam x (con unit ())) (con integer 3)]))"));
    for (boolean armW36 : new boolean[] {false, true}) {
      LeiosPrototype.resetForTesting();
      if (armW36) {
        LeiosPrototype.arm(LeiosPrototype.W36);
      }
      for (WitnessSet.PlutusScript script : scripts) {
        for (ProtocolParams pparams : new ProtocolParams[] {deployed, null}) {
          Phase2Validator.Result at11 = evaluateMint(script, pparams, 11);
          Phase2Validator.Result at12 = evaluateMint(script, pparams, 12);
          String where = script.language() + " armW36=" + armW36 + " deployed=" + (pparams != null);
          assertTrue(at11.valid(), () -> where + " passes at PV 11: " + at11.errors());
          assertEquals(at11.valid(), at12.valid(), where + " verdict");
          assertEquals(at11.budgetUsed(), at12.budgetUsed(), where + " budget");
          assertTrue(logicallyValid(script, pparams, 12), where + " counting verdict at PV 12");
        }
      }
    }
  }

  /** (+) The PV-11 gate of the caser is unchanged: below vanRossem the same V3 script fails. */
  @Test
  void theCaserStillFailsBeforeVanRossem() {
    WitnessSet.PlutusScript script =
        script(
            WitnessSet.PlutusScript.Language.V3,
            "(program 1.1.0 (lam ctx (case (con bool True) (con unit ()) (con unit ()))))");
    Phase2Validator.Result r = evaluateMint(script, deployedV2AndV3(), 10);
    assertFalse(r.valid(), "case on a builtin constant is unavailable at PV 10");
    assertTrue(
        r.errors().stream().anyMatch(e -> e.contains("not supported in protocol version")),
        () -> r.errors().toString());
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static ProtocolParams deployedV2AndV3() {
    CostModels cm =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V2,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V3,
                CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3)));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  private static WitnessSet.PlutusScript script(
      WitnessSet.PlutusScript.Language language, String program) {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  /** The script as the only witness of a one-policy mint, with one MINT redeemer. */
  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script) {
    List<WitnessSet.PlutusScript> mine = List.of(script);
    List<WitnessSet.PlutusScript> none = List.of();
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, BUDGET, BUDGET);
    return new WitnessSet(
        List.of(),
        List.of(),
        script.language() == WitnessSet.PlutusScript.Language.V1 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V3 ? mine : none,
        List.of(),
        List.of(redeemer));
  }

  private static Transaction mintTx(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'p'}), BigInteger.ONE));
    return new Transaction(
        filled(32, 0x50),
        List.of(),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        mint,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static Phase2Validator.Result evaluateMint(
      WitnessSet.PlutusScript script, ProtocolParams pparams, int protocolMajor) {
    return Phase2Validator.evaluateScripts(
        mintTx(script), mintWitnesses(script), pparams, Map.of(), null, protocolMajor);
  }

  private static boolean logicallyValid(
      WitnessSet.PlutusScript script, ProtocolParams pparams, int protocolMajor) {
    return Phase2Validator.logicallyValidCounting(
        mintTx(script), mintWitnesses(script), pparams, Map.of(), null, protocolMajor);
  }

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }
}
