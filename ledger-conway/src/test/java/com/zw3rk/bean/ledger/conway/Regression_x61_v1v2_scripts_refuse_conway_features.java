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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X61: a PlutusV1 or PlutusV2 script cannot run in a transaction that carries a Conway-only body
 * field. cardano-ledger's {@code guardConwayFeaturesForPlutusV1V2} ({@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:368-397}; the same text at {@code
 * cardano-ledger-conway-1.22.1.0} {@code :352-381}) is the first step of the V1 and V2 {@code
 * toPlutusTxInfo} ({@code :423, :467}; relays {@code :405, :442}), before the validity interval and
 * the inputs are translated. In this order it refuses {@code voting_procedures} ({@code
 * VotingProceduresFieldNotSupported}, Conway context error 12), {@code proposal_procedures} ({@code
 * ProposalProceduresFieldNotSupported}, 13), a non-zero {@code treasury_donation} ({@code
 * TreasuryDonationFieldNotSupported}, 14) and a declared {@code current_treasury_value} ({@code
 * CurrentTreasuryFieldNotSupported}, 11) ({@code :247-264}). The refusal is a context error, which
 * script collection reports as {@code CollectErrors [BadTranslation …]}: the UTXOS rule fails on
 * both {@code is_valid} arms ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143, :206}; relays {@code :181-193,
 * :251-267}), so the whole transaction is refused and no collateral is taken. A PlutusV3 context
 * carries all four fields and is not guarded.
 */
final class Regression_x61_v1v2_scripts_refuse_conway_features {

  private static final long BUDGET = 10_000_000L;
  private static final int PROTOCOL_MAJOR = 10;
  private static final byte[] REDEEMER = {0x07};
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xAA), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A script that takes any arguments its language passes and ends in unit. */
  private static WitnessSet.PlutusScript alwaysSucceeds(WitnessSet.PlutusScript.Language language) {
    String body =
        language == WitnessSet.PlutusScript.Language.V3
            ? "(program 1.1.0 (lam ctx (con unit ())))"
            : "(program 1.0.0 (lam d (lam r (lam ctx (con unit ())))))";
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(body)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  /** Deployed V1 to V3 cost models. */
  private static ProtocolParams pparams() {
    Map<Integer, long[]> models = new HashMap<>();
    models.put(
        CostModels.PLUTUS_V1,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V2,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V3,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E));
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  /** Which Conway-only body fields the transaction carries. */
  private record Features(
      boolean votes, boolean proposals, long donation, long currentTreasuryValue) {
    static final Features NONE = new Features(false, false, 0, -1);
    static final Features ALL = new Features(true, true, 5, 1_000);
  }

  /**
   * One input {@link #SPENT}, locked by {@code script}; one output; fee 100; validity [10, 20); the
   * Conway-only fields {@code features} names.
   */
  private static Transaction tx(Features features) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        features.votes()
            ? Map.of(
                new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x33)),
                Map.of(new Governance.GovActionId(filled(32, 0xBB), 0), Governance.Vote.YES))
            : Map.of();
    List<Governance.ProposalProcedure> proposals =
        features.proposals()
            ? List.of(
                new Governance.ProposalProcedure(
                    500, filled(29, 0xE1), new Governance.GovAction.InfoAction()))
            : List.of();
    byte[] address = new byte[57];
    Arrays.fill(address, 1, 57, (byte) 0xCC);
    return new Transaction(
        filled(32, 0x01),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(1_000))),
        100,
        0,
        features.donation(),
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.of(10), OptionalLong.of(20)),
        MultiAsset.EMPTY,
        List.of(),
        -1,
        features.currentTreasuryValue(),
        List.of(),
        List.of(),
        List.of(),
        features.votes() || features.proposals(),
        new Governance.TxGovernance(proposals, votes));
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
        script.language() == WitnessSet.PlutusScript.Language.V1 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V3 ? mine : none,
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

  private static byte[] context(WitnessSet.PlutusScript.Language language, Features features) {
    WitnessSet.PlutusScript script = alwaysSucceeds(language);
    return ScriptContextBuilder.buildContext(
        language,
        spendRedeemer(),
        tx(features),
        witnesses(script),
        utxo(script),
        null,
        PROTOCOL_MAJOR);
  }

  private static String refusal(WitnessSet.PlutusScript.Language language, Features features) {
    ScriptContextBuilder.ContextError e =
        assertThrows(ScriptContextBuilder.ContextError.class, () -> context(language, features));
    assertTrue(e.getMessage().startsWith(e.reason().upstreamName()), e.getMessage());
    return e.reason().upstreamName();
  }

  private static final List<WitnessSet.PlutusScript.Language> LEGACY =
      List.of(WitnessSet.PlutusScript.Language.V1, WitnessSet.PlutusScript.Language.V2);

  /** (−) Each Conway-only field alone refuses a PlutusV1 and a PlutusV2 context. */
  @Test
  void eachConwayOnlyFieldRefusesAPlutusV1OrV2Context() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      assertEquals(
          "VotingProceduresFieldNotSupported",
          refusal(language, new Features(true, false, 0, -1)),
          language.toString());
      assertEquals(
          "ProposalProceduresFieldNotSupported",
          refusal(language, new Features(false, true, 0, -1)),
          language.toString());
      assertEquals(
          "TreasuryDonationFieldNotSupported",
          refusal(language, new Features(false, false, 1, -1)),
          language.toString());
      // A declared current_treasury_value refuses whatever its value, zero included (SJust).
      assertEquals(
          "CurrentTreasuryFieldNotSupported",
          refusal(language, new Features(false, false, 0, 0)),
          language.toString());
      // A donation of 2^64-1 is the u64 wire value; it is not zero.
      assertEquals(
          "TreasuryDonationFieldNotSupported",
          refusal(language, new Features(false, false, -1L, -1)),
          language.toString());
    }
  }

  /** (−) Upstream checks votes, then proposals, then the donation, then the current treasury. */
  @Test
  void theFieldsAreCheckedInUpstreamsOrder() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      assertEquals("VotingProceduresFieldNotSupported", refusal(language, Features.ALL));
      assertEquals(
          "ProposalProceduresFieldNotSupported",
          refusal(language, new Features(false, true, 5, 1_000)));
      assertEquals(
          "TreasuryDonationFieldNotSupported",
          refusal(language, new Features(false, false, 5, 1_000)));
    }
  }

  /** (−) The guard is the first step of the TxInfo: it wins over a missing input. */
  @Test
  void theGuardPrecedesTheInputTranslation() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      WitnessSet.PlutusScript script = alwaysSucceeds(language);
      ScriptContextBuilder.ContextError e =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.buildContext(
                      language,
                      spendRedeemer(),
                      tx(new Features(true, false, 0, -1)),
                      witnesses(script),
                      Map.of(),
                      null,
                      PROTOCOL_MAJOR));
      assertEquals("VotingProceduresFieldNotSupported", e.reason().upstreamName());
    }
  }

  /**
   * (−) On the enforcing path (an authoritative purpose plan) the refusal is phase 1: the
   * transaction is refused before any script runs, whatever its {@code is_valid}, rather than
   * reported as a failing script (which an {@code is_valid = false} transaction would answer with
   * its collateral).
   */
  @Test
  void onTheEnforcingPathTheTransactionIsRefused() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      WitnessSet.PlutusScript script = alwaysSucceeds(language);
      ValidationException e =
          assertThrows(
              ValidationException.class,
              () ->
                  Phase2Validator.evaluateScripts(
                      tx(new Features(false, false, 7, -1)),
                      witnesses(script),
                      pparams(),
                      utxo(script),
                      null,
                      PROTOCOL_MAJOR,
                      plan(script)));
      assertTrue(e.getMessage().contains("TreasuryDonationFieldNotSupported"), e.getMessage());
    }
  }

  /** (−) On the monitor path (no plan) the script is not run: its redeemer fails. */
  @Test
  void onTheMonitorPathTheScriptIsNotRun() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      WitnessSet.PlutusScript script = alwaysSucceeds(language);
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(
              tx(new Features(false, true, 0, -1)),
              witnesses(script),
              pparams(),
              utxo(script),
              null,
              PROTOCOL_MAJOR,
              null);
      assertFalse(r.valid(), language.toString());
      assertTrue(
          String.join("; ", r.errors()).contains("ProposalProceduresFieldNotSupported"),
          r.errors().toString());
    }
  }

  /**
   * (−) The arguments Dijkstra phase 2 collects for a V1/V2 script fail with the context error,
   * which it reports as {@code BadTranslation} of {@code ConwayContextError} (Dijkstra context
   * error 16).
   */
  @Test
  void theLegacyArgumentsOfDijkstraPhase2CarryTheContextError() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      WitnessSet.PlutusScript script = alwaysSucceeds(language);
      ScriptContextBuilder.ContextError e =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  Phase2Validator.legacyArguments(
                      language,
                      spendRedeemer(),
                      tx(new Features(false, false, 0, 42)),
                      witnesses(script),
                      utxo(script),
                      null,
                      12));
      assertEquals("CurrentTreasuryFieldNotSupported", e.reason().upstreamName());
    }
  }

  /** (+) A PlutusV3 context carries all four fields: no guard. */
  @Test
  void aPlutusV3ContextCarriesEveryConwayOnlyField() {
    assertTrue(context(WitnessSet.PlutusScript.Language.V3, Features.ALL).length > 0);
    WitnessSet.PlutusScript script = alwaysSucceeds(WitnessSet.PlutusScript.Language.V3);
    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            tx(Features.ALL),
            witnesses(script),
            pparams(),
            utxo(script),
            null,
            PROTOCOL_MAJOR,
            plan(script));
    assertTrue(r.valid(), r.errors().toString());
  }

  /**
   * (+) A PlutusV1 or V2 script in a transaction with none of them, a zero donation and no declared
   * treasury, builds its context and runs on both paths.
   */
  @Test
  void aPlutusV1OrV2ScriptWithoutConwayOnlyFieldsRuns() {
    for (WitnessSet.PlutusScript.Language language : LEGACY) {
      assertTrue(context(language, Features.NONE).length > 0, language.toString());
      WitnessSet.PlutusScript script = alwaysSucceeds(language);
      for (ScriptPurposePlan.Plan plan : Arrays.asList(plan(script), null)) {
        Phase2Validator.Result r =
            Phase2Validator.evaluateScripts(
                tx(Features.NONE),
                witnesses(script),
                pparams(),
                utxo(script),
                null,
                PROTOCOL_MAJOR,
                plan);
        assertTrue(r.valid(), language + ": " + r.errors());
        assertTrue(r.budgetUsed().cpu() > 0, language.toString());
      }
    }
  }
}
