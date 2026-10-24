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
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.CostModel.TextMeasureMode;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: through the real phase-2 path, a PlutusV3 script that appends two 40-character strings
 * costs 80 characters of {@code Text} memory under semantics variant C (protocol major 10) and 20
 * (bytes {@code quot} 4) under the legacy measure and under variant E (protocol major 11).
 *
 * <p>The mode is {@link TextMeasureMode#ENFORCE} (the rule on: the character measure decides) or
 * {@link TextMeasureMode#COUNT} (the rule off: the legacy measure decides and the redeemers the
 * character measure would have failed are counted in {@link
 * Phase2Validator.Result#textMeasureDisagreements()}). plutus {@code 48e9bf08f4} {@code
 * Default/Builtins.hs:1502-1582}, {@code ExMemoryUsage.hs:325-340}.
 */
final class Phase2ValidatorTextMeasureRuleTest {

  private static final long CPU = 10_000_000_000L;
  private static final long BIG_MEM = 10_000_000L;
  private static final String PROGRAM =
      "(program 1.0.0 (lam ctx [(lam x (con unit ())) [[(builtin appendString) (con string \""
          + "a".repeat(40)
          + "\")] (con string \""
          + "a".repeat(40)
          + "\")]]))";

  private static ProtocolParams deployed() {
    CostModels cm =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V2,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V3,
                // the flat vector carries coefficients only: C and E share its 350-leaf layout
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_C)));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  private static Phase2Validator.Result run(int pv, long declaredMem, TextMeasureMode mode) {
    WitnessSet.PlutusScript script = script(PROGRAM);
    return Phase2Validator.evaluateScripts(
        mintTx(script),
        mintWitnesses(script, declaredMem),
        deployed(),
        Map.of(),
        null,
        pv,
        null,
        mode);
  }

  /** The memory the legacy measure spends; the character measure spends exactly 60 more. */
  private static long legacyMem() {
    Phase2Validator.Result r = run(10, BIG_MEM, TextMeasureMode.COUNT);
    assertTrue(r.valid(), r.errors().toString());
    return r.budgetUsed().memory();
  }

  @Test
  void theCharacterMeasureSpendsSixtyMoreMemoryAtProtocol10() {
    long legacy = legacyMem();
    Phase2Validator.Result enforced = run(10, BIG_MEM, TextMeasureMode.ENFORCE);
    assertTrue(enforced.valid());
    assertEquals(legacy + 60, enforced.budgetUsed().memory(), "80 characters against 20");
    assertEquals(0, enforced.textMeasureDisagreements());
  }

  /** (+) Between the two costs: ENFORCE fails the script, COUNT passes it and counts it. */
  @Test
  void enforceFailsAndCountPassesAndCounts() {
    long between = legacyMem() + 30;
    Phase2Validator.Result enforced = run(10, between, TextMeasureMode.ENFORCE);
    assertFalse(enforced.valid(), "the character measure exhausts the declared memory");
    assertEquals(0, enforced.textMeasureDisagreements());

    Phase2Validator.Result counted = run(10, between, TextMeasureMode.COUNT);
    assertTrue(counted.valid(), "the legacy measure still passes it");
    assertEquals(1, counted.textMeasureDisagreements());
    assertEquals(legacyMem(), counted.budgetUsed().memory(), "COUNT charges the legacy measure");
  }

  /** (-) A budget that holds both measures is no disagreement. */
  @Test
  void aBudgetThatHoldsBothIsNoDisagreement() {
    Phase2Validator.Result counted = run(10, legacyMem() + 60, TextMeasureMode.COUNT);
    assertTrue(counted.valid());
    assertEquals(0, counted.textMeasureDisagreements());
  }

  /** (-) From protocol major 11 (variant E) both modes are the bytes measure. */
  @Test
  void atProtocol11TheModesAreIdentical() {
    long mem11 = run(11, BIG_MEM, TextMeasureMode.COUNT).budgetUsed().memory();
    assertEquals(legacyMem(), mem11, "variant E costs the bytes measure, as the legacy one did");
    Phase2Validator.Result enforced = run(11, mem11, TextMeasureMode.ENFORCE);
    Phase2Validator.Result counted = run(11, mem11, TextMeasureMode.COUNT);
    assertTrue(enforced.valid());
    assertTrue(counted.valid());
    assertEquals(0, counted.textMeasureDisagreements());
    assertEquals(enforced.budgetUsed(), counted.budgetUsed());
  }

  /** The rule's system property selects the mode of the overloads that do not take one. */
  @Test
  void theRulePropertySelectsTheDefaultMode() {
    String property = MonitoredRule.PLUTUS_TEXT_MEMORY.property();
    String prior = System.getProperty(property);
    long between = legacyMem() + 30;
    WitnessSet.PlutusScript script = script(PROGRAM);
    try {
      System.clearProperty(property);
      assertEquals(TextMeasureMode.COUNT, Phase2Validator.configuredTextMeasure());
      Phase2Validator.Result off =
          Phase2Validator.evaluateScripts(
              mintTx(script), mintWitnesses(script, between), deployed(), Map.of(), null, 10);
      assertTrue(off.valid());
      assertEquals(1, off.textMeasureDisagreements());

      System.setProperty(property, "true");
      assertEquals(TextMeasureMode.ENFORCE, Phase2Validator.configuredTextMeasure());
      Phase2Validator.Result on =
          Phase2Validator.evaluateScripts(
              mintTx(script), mintWitnesses(script, between), deployed(), Map.of(), null, 10);
      assertFalse(on.valid());
    } finally {
      if (prior == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, prior);
      }
    }
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static WitnessSet.PlutusScript script(String program) {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
    return new WitnessSet.PlutusScript(
        Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script, long mem) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, mem, CPU);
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
    Arrays.fill(b, (byte) value);
    return b;
  }
}
