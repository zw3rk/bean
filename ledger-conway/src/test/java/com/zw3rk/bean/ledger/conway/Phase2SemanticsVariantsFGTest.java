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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step E3 (J4): the phase-2 cost model a script is evaluated under carries plutus 1.71's
 * post-Dijkstra semantics variant (F for PlutusV1/V2, G for PlutusV3 and PlutusV4) only under the
 * generation that links plutus 1.71 (W41); every live network keeps D and E.
 *
 * <p><b>The rule.</b> cardano-ledger hands plutus its own major protocol version ({@code
 * a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577} for
 * V3, {@code :526-537} V1, {@code :546-557} V2; {@code :520-532} in the relays'
 * cardano-ledger-conway-1.22.1.0 tree), and evaluates PlutusV4 with PlutusV3's evaluation context
 * ({@code 505fa722} {@code Language.hs:582-601}, {@code Plutus/CostModels.hs:289}). plutus 1.71.0.0
 * ({@code 261766ad}) selects the variant from it: {@code
 * PlutusLedgerApi/V1/EvaluationContext.hs:58-63} (V1, V2: F from {@code dijkstraPV}), {@code
 * V3/EvaluationContext.hs:51-57} (G); plutus 1.68.0.0 ({@code 0768946c}, the live Leios testnet)
 * has no row above 11. Under G every {@code CByteString} argument is bounded to 65,536 bytes
 * ({@code PlutusCore/Default/Builtins.hs:2813-2820}, {@code Universe.hs:931-941}).
 */
final class Phase2SemanticsVariantsFGTest {

  private static final ExBudget HUGE = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
  private static final long CPU = 10_000_000_000L;
  private static final long MEM = 10_000_000L;
  private static final HexFormat HEX = HexFormat.of();

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static ProtocolParams deployed() {
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    CostModels cm =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V2,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V3,
                v3,
                CostModels.PLUTUS_V4,
                v3));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  private static String variant(Language language, LeiosPrototype generation, int ledgerMajor) {
    int pv = Phase2Validator.plutusRules(generation).protocolVersion(ledgerMajor);
    return Phase2Validator.costModelFor(language, deployed(), HUGE, pv).semanticsVariant().name();
  }

  /**
   * (−) At ledger protocol version 12, W41 costs PlutusV1/V2 under F and PlutusV3/V4 under G; the
   * live generations W35 and W36 keep D and E.
   */
  @Test
  void onlyW41SelectsFAndGAtProtocolVersion12() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      boolean w41 = generation.atLeast(LeiosPrototype.W41);
      String v12 = w41 ? "VARIANT_F" : "VARIANT_D";
      String v34 = w41 ? "VARIANT_G" : "VARIANT_E";
      assertEquals(v12, variant(Language.V1, generation, 12), generation + " V1");
      assertEquals(v12, variant(Language.V2, generation, 12), generation + " V2");
      assertEquals(v34, variant(Language.V3, generation, 12), generation + " V3");
      assertEquals(v34, variant(Language.V4, generation, 12), generation + " V4");
    }
  }

  /** (+) At a Conway protocol version every generation keeps its variant. */
  @Test
  void everyGenerationKeepsDAndEAtProtocolVersion11() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      assertEquals("VARIANT_D", variant(Language.V1, generation, 11), generation + " V1");
      assertEquals("VARIANT_D", variant(Language.V2, generation, 11), generation + " V2");
      assertEquals("VARIANT_E", variant(Language.V3, generation, 11), generation + " V3");
    }
  }

  /** A PlutusV3 validator that hashes {@code length} bytes and ends in unit. */
  private static String hashing(int length) {
    return "(program 1.0.0 (lam ctx [(lam x (con unit ())) [(builtin sha2_256) (con bytestring #"
        + HEX.formatHex(filled(length, 'a'))
        + ")]]))";
  }

  /**
   * (−) The cost model W41's phase 2 builds for a PlutusV3 script at ledger protocol version 12,
   * with the machine parameters it passes, fails {@code sha2_256} of 65,537 bytes and accepts
   * 65,536; the cost model W36 builds accepts both.
   */
  @Test
  void underW41AV3ScriptFailsOnABytestringAbove65536() {
    for (LeiosPrototype generation : List.of(LeiosPrototype.W36, LeiosPrototype.W41)) {
      PlutusRules rules = Phase2Validator.plutusRules(generation);
      int pv = rules.protocolVersion(12);
      CostModel at = Phase2Validator.costModelFor(Language.V3, deployed(), HUGE, pv);
      CostModel above = Phase2Validator.costModelFor(Language.V3, deployed(), HUGE, pv);
      UplcAst.Program atBound = UplcParser.toDeBruijn(UplcParser.parse(hashing(65_536)));
      UplcAst.Program aboveBound = UplcParser.toDeBruijn(UplcParser.parse(hashing(65_537)));
      UplcAst.Term ctx = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
      assertDoesNotThrow(
          () ->
              CekMachine.evaluateWithinBudget(
                  new UplcAst.Term.Apply(atBound.term(), ctx),
                  at,
                  new CekMachine.MachineParameters(rules, pv, atBound.version())),
          generation + " 65,536");
      if (generation.atLeast(LeiosPrototype.W41)) {
        CekMachine.CekException e =
            assertThrows(
                CekMachine.CekException.class,
                () ->
                    CekMachine.evaluateWithinBudget(
                        new UplcAst.Term.Apply(aboveBound.term(), ctx),
                        above,
                        new CekMachine.MachineParameters(rules, pv, aboveBound.version())),
                generation + " 65,537");
        assertTrue(e.getMessage().contains("ByteString overflow"), e.getMessage());
      } else {
        assertDoesNotThrow(
            () ->
                CekMachine.evaluateWithinBudget(
                    new UplcAst.Term.Apply(aboveBound.term(), ctx),
                    above,
                    new CekMachine.MachineParameters(rules, pv, aboveBound.version())),
            generation + " 65,537");
      }
    }
  }

  /**
   * (+) Through the real phase-2 path, unarmed and with W36 armed, at ledger protocol version 11
   * and 12, a PlutusV3 mint validator hashing 65,537 bytes still passes.
   */
  @Test
  void onTheLiveNetworksAV3ScriptHashing65537BytesStillPasses() {
    WitnessSet.PlutusScript script = script(hashing(65_537));
    for (boolean armW36 : new boolean[] {false, true}) {
      LeiosPrototype.resetForTesting();
      if (armW36) {
        LeiosPrototype.arm(LeiosPrototype.W36);
      }
      for (int pv : new int[] {11, 12}) {
        Phase2Validator.Result r =
            Phase2Validator.evaluateScripts(
                mintTx(script), mintWitnesses(script), deployed(), Map.of(), null, pv);
        String where = "armW36=" + armW36 + " PV " + pv;
        assertTrue(r.valid(), () -> where + ": " + r.errors());
        assertTrue(
            Phase2Validator.logicallyValidCounting(
                mintTx(script), mintWitnesses(script), deployed(), Map.of(), null, pv),
            where + " counting");
      }
    }
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static WitnessSet.PlutusScript script(String program) {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
    return new WitnessSet.PlutusScript(
        Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, MEM, CPU);
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(redeemer));
  }

  private static Transaction mintTx(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'p'}), BigInteger.ONE));
    return new Transaction(
        filled(32, 0x53),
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

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }
}
