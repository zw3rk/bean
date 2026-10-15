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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X60: a Plutus script whose language has no deployed cost model fails script collection with
 * {@code NoCostModel}; it is not evaluated under a default cost model.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:159}
 *
 * <pre>{@code
 * costModel <- maybe (Left (NoCostModel lang)) Right $ Map.lookup lang $ costModelsValid costModels
 * }</pre>
 *
 * and the UTXOS rule fails on the collection error on both {@code is_valid} arms ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143, :206}, {@code CollectErrors},
 * Conway UTXOS tag 1, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:120}), so
 * the transaction is refused before any script runs. cardano-ledger-conway-1.22.1.0 has the same
 * rule ({@code Alonzo/Plutus/Evaluate.hs:165, :188}; {@code Babbage/Rules/Utxos.hs:181-193,
 * :251-267}; {@code Conway/Rules/Utxos.hs:139}). {@code NoCostModel} is {@code CollectError} tag 2
 * ({@code Alonzo/Plutus/Evaluate.hs:105} at the relays).
 *
 * <p>Bean cannot tell "the network deploys no cost models" from "bean was given none" (a {@code
 * null} or empty map), and keeps its default for the second, as the script-integrity check does
 * ({@link LedgerValidator#scriptIntegrityMismatch}). A map that deploys other languages but not the
 * script's is the network's answer, and that is the case judged here. Hand-built.
 */
final class Regression_x60_a_language_without_a_cost_model_fails_collection {

  private static final long BUDGET = 10_000_000L;
  private static final int PROTOCOL_MAJOR = 10;
  private static final byte[] REDEEMER = {0x07};
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xAA), 0);

  private static final WitnessSet.PlutusScript.Language V1 = WitnessSet.PlutusScript.Language.V1;
  private static final WitnessSet.PlutusScript.Language V3 = WitnessSet.PlutusScript.Language.V3;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A script that takes any arguments its language passes and ends in unit. */
  private static WitnessSet.PlutusScript alwaysSucceeds(WitnessSet.PlutusScript.Language language) {
    String body =
        language == V3
            ? "(program 1.1.0 (lam ctx (con unit ())))"
            : "(program 1.0.0 (lam d (lam r (lam ctx (con unit ())))))";
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(body)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static long[] vector(int language) {
    return switch (language) {
      case CostModels.PLUTUS_V1 ->
          CostModelFromFlat.flatten(
              PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_B);
      case CostModels.PLUTUS_V2 ->
          CostModelFromFlat.flatten(
              PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_B);
      default ->
          CostModelFromFlat.flatten(
              PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    };
  }

  /** Protocol parameters deploying the cost models of exactly {@code languages}. */
  private static ProtocolParams deploying(int... languages) {
    Map<Integer, long[]> models = new HashMap<>();
    for (int language : languages) {
      models.put(language, vector(language));
    }
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Transaction tx() {
    return new Transaction(
        filled(32, 0x01),
        List.of(SPENT),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1_000))),
        100);
  }

  private static WitnessSet.Redeemer spendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, null, REDEEMER, BUDGET, BUDGET);
  }

  private static WitnessSet witnesses(WitnessSet.PlutusScript script) {
    List<WitnessSet.PlutusScript> none = List.of();
    List<WitnessSet.PlutusScript> mine = List.of(script);
    return new WitnessSet(
        List.of(),
        List.of(),
        script.language() == V1 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? mine : none,
        script.language() == V3 ? mine : none,
        List.of(),
        List.of(spendRedeemer()));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(WitnessSet.PlutusScript script) {
    return Map.of(
        SPENT, new UtxoEntry(2_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
  }

  /** The script-purpose plan the enforcing paths evaluate from: one spend of {@code script}. */
  private static ScriptPurposePlan.Plan plan(WitnessSet.PlutusScript script) {
    ScriptPurposePlan.Provider provider =
        new ScriptPurposePlan.Provider(
            ScriptPurposePlan.ProviderSource.WITNESS, script, null, script.scriptHash());
    return new ScriptPurposePlan.Plan(
        List.of(
            new ScriptPurposePlan.Purpose(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                script.scriptHash(),
                provider,
                spendRedeemer(),
                null)));
  }

  private static Phase2Validator.Result evaluate(
      WitnessSet.PlutusScript script, ProtocolParams pparams, ScriptPurposePlan.Plan plan) {
    return Phase2Validator.evaluateScripts(
        tx(), witnesses(script), pparams, utxo(script), null, PROTOCOL_MAJOR, plan);
  }

  // ---- (-) the script's language has no deployed cost model ----

  /** (−) The enforcing path refuses the transaction before any script runs. */
  @Test
  void onTheEnforcingPathTheTransactionIsRefused() {
    WitnessSet.PlutusScript v3 = alwaysSucceeds(V3);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> evaluate(v3, deploying(CostModels.PLUTUS_V1, CostModels.PLUTUS_V2), plan(v3)));
    assertTrue(e.getMessage().contains("NoCostModel"), e.getMessage());
    ConwayApplyTxErr.MissingCostModels err =
        assertInstanceOf(
            ConwayApplyTxErr.MissingCostModels.class,
            e.structuredError().orElseThrow(),
            e.getMessage());
    assertEquals(List.of(CostModels.PLUTUS_V3), err.languages());

    WitnessSet.PlutusScript v1 = alwaysSucceeds(V1);
    ValidationException legacy =
        assertThrows(
            ValidationException.class,
            () -> evaluate(v1, deploying(CostModels.PLUTUS_V2, CostModels.PLUTUS_V3), plan(v1)));
    assertEquals(
        List.of(CostModels.PLUTUS_V1),
        ((ConwayApplyTxErr.MissingCostModels) legacy.structuredError().orElseThrow()).languages(),
        legacy.getMessage());
  }

  /** (−) The monitor path (no plan) does not run the script: its redeemer fails. */
  @Test
  void onTheMonitorPathTheScriptIsNotRun() {
    WitnessSet.PlutusScript v3 = alwaysSucceeds(V3);
    Phase2Validator.Result r = evaluate(v3, deploying(CostModels.PLUTUS_V1), null);
    assertFalse(r.valid(), r.errors().toString());
    assertTrue(r.failedRedeemers().get(0), r.errors().toString());
    assertTrue(String.join("; ", r.errors()).contains("NoCostModel"), r.errors().toString());
  }

  /** (−) The counting verdict does not run it either. */
  @Test
  void theCountingVerdictIsInvalid() {
    WitnessSet.PlutusScript v3 = alwaysSucceeds(V3);
    assertFalse(
        Phase2Validator.logicallyValidCounting(
            tx(),
            witnesses(v3),
            deploying(CostModels.PLUTUS_V1, CostModels.PLUTUS_V2),
            utxo(v3),
            null,
            PROTOCOL_MAJOR));
  }

  /** (−) No default template stands in for the missing model. */
  @Test
  void noTemplateStandsInForTheMissingModel() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                Phase2Validator.costModelFor(
                    V3, deploying(CostModels.PLUTUS_V1), null, PROTOCOL_MAJOR));
    assertTrue(e.getMessage().contains("NoCostModel"), e.getMessage());
  }

  // ---- (+) the valid neighbours ----

  /** (+) With its language's model deployed, the same script runs and passes on both paths. */
  @Test
  void withItsModelDeployedTheScriptRuns() {
    for (WitnessSet.PlutusScript script : List.of(alwaysSucceeds(V1), alwaysSucceeds(V3))) {
      ProtocolParams pparams =
          deploying(CostModels.PLUTUS_V1, CostModels.PLUTUS_V2, CostModels.PLUTUS_V3);
      for (ScriptPurposePlan.Plan plan : Arrays.asList(plan(script), null)) {
        Phase2Validator.Result r = evaluate(script, pparams, plan);
        assertTrue(r.valid(), script.language() + ": " + r.errors());
        assertTrue(r.budgetUsed().cpu() > 0, script.language().toString());
      }
      assertTrue(
          Phase2Validator.logicallyValidCounting(
              tx(), witnesses(script), pparams, utxo(script), null, PROTOCOL_MAJOR));
    }
  }

  /** (+) Only the script's own language matters: a V3 script runs when V3 alone is deployed. */
  @Test
  void onlyTheScriptsOwnLanguageMatters() {
    WitnessSet.PlutusScript v3 = alwaysSucceeds(V3);
    for (ScriptPurposePlan.Plan plan : Arrays.asList(plan(v3), null)) {
      Phase2Validator.Result r = evaluate(v3, deploying(CostModels.PLUTUS_V3), plan);
      assertTrue(r.valid(), r.errors().toString());
    }
  }

  /**
   * (+) Bean holding no cost models at all (no parameters, or an empty map) is not the network
   * deploying none: the script is still evaluated, as before.
   */
  @Test
  void withoutAnyKnownCostModelTheScriptIsStillEvaluated() {
    WitnessSet.PlutusScript v3 = alwaysSucceeds(V3);
    for (ProtocolParams pparams : Arrays.asList(null, deploying())) {
      for (ScriptPurposePlan.Plan plan : Arrays.asList(plan(v3), null)) {
        Phase2Validator.Result r = evaluate(v3, pparams, plan);
        assertTrue(r.valid(), r.errors().toString());
      }
    }
  }
}
