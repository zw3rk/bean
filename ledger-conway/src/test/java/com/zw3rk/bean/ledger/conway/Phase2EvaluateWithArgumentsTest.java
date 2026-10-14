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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 steps E5 and L5 (J4): {@link Phase2Validator#evaluateWithArguments}, the entry Dijkstra
 * phase 2 runs one collected script through.
 *
 * <p><b>E5, a PlutusV4 script must end in unit.</b> cardano-ledger evaluates a PlutusV4 script
 * through {@code PV3.evaluateScriptRestricting} ({@code 505fa722} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:582-601}; the pin {@code
 * a8202cd7f3} the same lines), which hands plutus {@code PlutusV3} as the ledger language; plutus
 * 1.71.0.0's {@code processLogsAndErrors} ({@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Eval.hs:306-323}) fails any result but unit unless
 * the language is V1 or V2 ({@code InvalidReturnValue}). bean's shared result check ({@link
 * Phase2Validator#requireValidResult}, X54) keys on V1/V2 only, so V4 already requires unit; these
 * tests pin it for V4. The relays' {@code cardano-ledger-conway-1.22.1.0} runs no V4 script.
 *
 * <p><b>No variant-E fallback.</b> A missing cost model is the collect failure {@code NoCostModel}
 * ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:155} at {@code 505fa722},
 * {@code :159} at the pin), which Dijkstra phase 2 reports before running anything; the entry
 * refuses to cost a script without one.
 */
final class Phase2EvaluateWithArgumentsTest {

  private static final long BUDGET = 10_000_000L;
  private static final byte[] UNIT = {(byte) 0xd8, 0x79, (byte) 0x80};

  private static WitnessSet.PlutusScript script(
      WitnessSet.PlutusScript.Language language, String body) {
    String text = "(program 1.1.0 " + body + ")";
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(text)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  /** Deployed V1 to V4 cost models: the variant-E vectors, PlutusV4's 251 PlutusV3 names long. */
  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(
        CostModels.PLUTUS_V1,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V2,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, Arrays.copyOf(v3, 251));
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Phase2Validator.ScriptRun run(
      WitnessSet.PlutusScript script, ProtocolParams pparams) {
    return Phase2Validator.evaluateWithArguments(
        script, List.of(UNIT), BUDGET, BUDGET, pparams, 12, LeiosPrototype.W41);
  }

  /** (−) E5: a PlutusV4 script whose result is the integer 0 fails with InvalidReturnValue. */
  @Test
  void aPlutusV4ScriptThatDoesNotEndInUnitFails() {
    Phase2Validator.ScriptRun run =
        run(script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con integer 0))"), pparams());
    assertFalse(run.passed());
    assertTrue(run.error().startsWith("InvalidReturnValue"), run.error());
  }

  /** (+) E5: the same script ending in unit passes, and spends a budget. */
  @Test
  void aPlutusV4ScriptThatEndsInUnitPasses() {
    Phase2Validator.ScriptRun run =
        run(script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))"), pparams());
    assertTrue(run.passed(), run.error());
    assertEquals("", run.error());
    assertTrue(run.budget().cpu() > 0 && run.budget().memory() > 0, run.budget().toString());
  }

  /**
   * (+) The result rule is the language's: under W41 V3 requires unit like V4, V1 and V2 take any
   * value.
   */
  @Test
  void theResultRuleIsTheLanguages() {
    String integer = "(lam ctx (con integer 0))";
    assertFalse(run(script(WitnessSet.PlutusScript.Language.V3, integer), pparams()).passed());
    String twoArguments = "(lam r (lam ctx (con integer 0)))";
    for (WitnessSet.PlutusScript.Language language :
        List.of(WitnessSet.PlutusScript.Language.V1, WitnessSet.PlutusScript.Language.V2)) {
      Phase2Validator.ScriptRun run =
          Phase2Validator.evaluateWithArguments(
              script(language, twoArguments),
              List.of(UNIT, UNIT),
              BUDGET,
              BUDGET,
              pparams(),
              12,
              LeiosPrototype.W41);
      assertTrue(run.passed(), language + ": " + run.error());
    }
  }

  /** (+) The declared execution units bound the run (restricting mode). */
  @Test
  void theRedeemersBudgetBindsTheRun() {
    Phase2Validator.ScriptRun run =
        Phase2Validator.evaluateWithArguments(
            script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))"),
            List.of(UNIT),
            1,
            1,
            pparams(),
            12,
            LeiosPrototype.W41);
    assertFalse(run.passed());
  }

  /** (−) No deployed cost model for the language: no variant-E fallback, the entry refuses. */
  @Test
  void aLanguageWithoutADeployedCostModelIsRefused() {
    ProtocolParams noV4 =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            new CostModels(
                Map.of(
                    CostModels.PLUTUS_V3,
                    pparams().costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow())));
    WitnessSet.PlutusScript v4 =
        script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))");
    assertFalse(Phase2Validator.hasCostModel(WitnessSet.PlutusScript.Language.V4, noV4));
    assertTrue(Phase2Validator.hasCostModel(WitnessSet.PlutusScript.Language.V3, noV4));
    assertThrows(IllegalStateException.class, () -> run(v4, noV4));
    assertThrows(IllegalStateException.class, () -> run(v4, null));
  }

  // ---- legacyArguments = ScriptContextBuilder.apply's arguments --------------------------------

  private static byte[] filled(int n, int v) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) v);
    return b;
  }

  /**
   * (+) {@link Phase2Validator#legacyArguments} are the arguments {@link
   * ScriptContextBuilder#apply} applies, in order, for a V1/V2 spend (datum, redeemer, context), a
   * V1/V2 mint (redeemer, context) and a V3 mint or spend (context), so Dijkstra phase 2 runs a
   * V1-V3 script exactly as the Conway path does.
   */
  @Test
  void legacyArgumentsAreTheBuildersArguments() {
    byte[] datum = {0x18, 0x2b};
    byte[] redeemerData = {0x07};
    Transaction.Input spent = new Transaction.Input(filled(32, 0x31), 0);
    byte[] policy = filled(28, 0x41);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(
            5_000_000,
            Credential.scriptHash(filled(28, 0x51)),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            // A datum hash, not an inline datum: a PlutusV1 context refuses an inline one.
            new Transaction.Output.OutputDatum(Blake2b.hash256(datum), null),
            0));
    Transaction tx =
        new Transaction(
            filled(32, 0x61),
            List.of(spent),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            new MultiAsset(Map.of(new AssetId(policy, new byte[] {'t'}), BigInteger.ONE)),
            List.of(),
            0,
            -1,
            List.of(),
            List.of());
    UplcAst.Program program =
        UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 (lam a (con unit ())))"));
    for (WitnessSet.PlutusScript.Language language :
        List.of(
            WitnessSet.PlutusScript.Language.V1,
            WitnessSet.PlutusScript.Language.V2,
            WitnessSet.PlutusScript.Language.V3)) {
      for (WitnessSet.Redeemer.Tag tag :
          List.of(WitnessSet.Redeemer.Tag.SPEND, WitnessSet.Redeemer.Tag.MINT)) {
        WitnessSet.Redeemer redeemer =
            new WitnessSet.Redeemer(tag, 0, null, redeemerData, BUDGET, BUDGET);
        WitnessSet ws =
            new WitnessSet(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(datum),
                List.of(redeemer));
        List<byte[]> arguments =
            Phase2Validator.legacyArguments(language, redeemer, tx, ws, utxo, null, 12);
        List<byte[]> applied =
            appliedData(
                ScriptContextBuilder.apply(program, language, redeemer, tx, ws, utxo, null, 12));
        String where = language + " " + tag;
        assertEquals(applied.size(), arguments.size(), where);
        for (int k = 0; k < applied.size(); k++) {
          assertArrayEquals(applied.get(k), arguments.get(k), where + " argument " + k);
        }
        int expected =
            language == WitnessSet.PlutusScript.Language.V3
                ? 1
                : tag == WitnessSet.Redeemer.Tag.SPEND ? 3 : 2;
        assertEquals(expected, arguments.size(), where);
        if (expected == 3) {
          assertArrayEquals(datum, arguments.getFirst(), where + " datum first");
        }
      }
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Validator.legacyArguments(
                WitnessSet.PlutusScript.Language.V4,
                new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, null, redeemerData, 1, 1),
                tx,
                new WitnessSet(List.of()),
                utxo,
                null,
                12));
  }

  /** The {@code Data} arguments of {@code ((term a) b) …}, outermost last. */
  private static List<byte[]> appliedData(UplcAst.Term term) {
    List<byte[]> out = new ArrayList<>();
    UplcAst.Term t = term;
    while (t instanceof UplcAst.Term.Apply apply) {
      UplcAst.Term.Constant constant = (UplcAst.Term.Constant) apply.argument();
      out.addFirst(((UplcAst.Const.DataValue) constant.value()).cbor());
      t = apply.function();
    }
    return out;
  }

  /** (+) The decoder sees a V4 script through PlutusV3's profile (the encoded program decodes). */
  @Test
  void aPlutusV4ScriptDecodesAsPlutusV3() {
    WitnessSet.PlutusScript v4 =
        script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))");
    byte[] flat = Phase2Validator.scriptFlat(v4.cbor(), v4.language());
    assertEquals(
        UplcAst.Version.V1_1_0,
        UplcFlatDecoder.decode(
                flat, PlutusLanguage.PLUTUS_V3, 12, Phase2Validator.plutusRules(LeiosPrototype.W41))
            .version());
  }
}
