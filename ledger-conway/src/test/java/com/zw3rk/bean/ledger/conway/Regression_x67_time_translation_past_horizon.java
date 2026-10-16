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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X67: Plutus V1, V2 and V3 script-context translation translates validity-interval slot bounds to
 * POSIX time against the consensus {@code Summary} horizon ({@code transValidityInterval} → {@code
 * slotToPOSIXTime} → {@code epochInfoSlotToUTCTime}, cardano-ledger {@code a8202cd7f3} {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:283-305}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:826-850}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:164-171}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code Alonzo/Plutus/TxInfo.hs:221-243}, {@code
 * Conway/TxInfo.hs:785-809}).
 *
 * <p>A slot {@code s} is within the horizon iff {@code 0 <= s < endSlot}, where {@code endSlot} is
 * {@code boundSlot end} of the final {@code EraSummary} ({@code
 * Ouroboros/Consensus/HardFork/History/Qry.hs:403-407} pin, {@code :375-379} relays):
 *
 * <ul>
 *   <li>Under an unscheduled hard fork ({@code TransitionUnknown ledgerTip}), {@code
 *       reconstructSummary} / {@code summarize} takes {@code next ledgerTip} ({@code 0} for {@code
 *       Origin}, {@code tipSlot + 1} for {@code NotOrigin tipSlot}), clamps below at {@code
 *       eraStartSlot}, adds {@code safeFromTip = ceiling(3k/f)}, and rounds <b>up</b> to an epoch
 *       boundary via {@code slotToEpochBound} ({@code
 *       Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:258-270, 291-305} pin, {@code
 *       :260-272, 293-307} relays; {@code Ouroboros/Consensus/HardFork/History/Summary.hs:152-172}
 *       pin, {@code :139-156} relays).
 *   <li>Under a scheduled / confirmed hard fork ({@code TransitionKnown transitionEpoch}), the
 *       current era is capped at {@code transitionEpoch}; if a successor era exists in {@code
 *       Shape}, the horizon extends by that successor era's {@code safeFromTip} rounded up to a
 *       successor-era epoch boundary, else it ends at {@code transitionEpoch} ({@code
 *       Infra.hs:212-257} pin, {@code :214-259} relays).
 * </ul>
 *
 * <p>Any bound {@code s >= endSlot} fails context translation with {@code
 * TimeTranslationPastHorizon} (Alonzo tag 7, wrapped in Babbage tag 8 in {@code
 * ConwayContextError}: wire {@code [8, [7, text]]}), which script collection reports as {@code
 * CollectErrors [BadTranslation …]} on both {@code is_valid = true} and {@code is_valid = false}
 * arms ({@code Babbage/Rules/Utxos.hs:143, 206} pin, {@code :181-193, 251-267} relays), refusing
 * the transaction in phase 1 before any script runs and without taking collateral.
 */
final class Regression_x67_time_translation_past_horizon {

  private static final long BUDGET = 10_000_000L;
  private static final int PROTOCOL_MAJOR = 10;
  private static final byte[] REDEEMER = {0x07};
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xAA), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0xBB), 0);

  private static final List<WitnessSet.PlutusScript.Language> LANGUAGES =
      List.of(
          WitnessSet.PlutusScript.Language.V1,
          WitnessSet.PlutusScript.Language.V2,
          WitnessSet.PlutusScript.Language.V3);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet.PlutusScript alwaysSucceeds(WitnessSet.PlutusScript.Language language) {
    String body =
        language == WitnessSet.PlutusScript.Language.V3
            ? "(program 1.1.0 (lam ctx (con unit ())))"
            : "(program 1.0.0 (lam d (lam r (lam ctx (con unit ())))))";
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(body)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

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

  private static Transaction tx(OptionalLong invalidBefore, OptionalLong invalidHereafter) {
    return tx(invalidBefore, invalidHereafter, 0L);
  }

  private static Transaction tx(
      OptionalLong invalidBefore, OptionalLong invalidHereafter, long donation) {
    byte[] address = new byte[57];
    address[0] = 0x01; // mainnet base address
    Arrays.fill(address, 1, 57, (byte) 0xCC);
    return new Transaction(
        filled(32, 0x01),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(1_900_000))),
        100_000,
        0,
        donation,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, -1),
        List.of(),
        new Transaction.ValidityInterval(invalidBefore, invalidHereafter),
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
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
    Map<Transaction.Input, UtxoEntry> map = new HashMap<>();
    map.put(
        SPENT,
        new UtxoEntry(2_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    map.put(
        COLLATERAL,
        new UtxoEntry(5_000_000, Credential.keyHash(filled(28, 0x11)), MultiAsset.EMPTY));
    return map;
  }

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

  /**
   * (+) Exact consensus {@code slotToEpochBound} arithmetic for unscheduled and scheduled horizons,
   * and block-application ({@code parentSlot}) vs mempool ({@code tipSlot}) horizon derivation.
   */
  @Test
  void forecastHorizonFollowsConsensusSummaryExactRounding() {
    // Preview / Leios era parameters: startSlot=0, startEpoch=0, epochSize=86,400,
    // safeFromTip=25,920.
    ForecastHorizon.EraParams preview = ForecastHorizon.EraParams.PREVIEW;
    assertEquals(
        25_920L,
        ForecastHorizon.EraParams.fromSecurityParam(0, 0, 86_400, 432, Ratio.of(1, 20))
            .safeFromTip());
    assertEquals(
        129_600L,
        ForecastHorizon.EraParams.fromSecurityParam(4_492_800, 208, 432_000, 2160, Ratio.of(1, 20))
            .safeFromTip());

    // At Origin: nextTip = 0, hiSlot = 25,920 -> rounds up to epoch 1 (endSlot = 86,400).
    ForecastHorizon origin = ForecastHorizon.unscheduled(preview, OptionalLong.empty());
    assertEquals(86_400L, origin.endSlot());
    assertEquals(OptionalLong.of(1L), origin.endEpoch());

    // Exact stability-window threshold in epoch 0: 86,400 - 25,920 = 60,480.
    // At tipSlot = 60,479: nextTip = 60,480, hiSlot = 86,400 (inEpoch == 0) -> stays at epoch 1
    // (86,400).
    ForecastHorizon beforeCross =
        ForecastHorizon.forBlockApplication(preview, OptionalLong.of(60_479L));
    assertEquals(86_400L, beforeCross.endSlot());
    assertEquals(OptionalLong.of(1L), beforeCross.endEpoch());

    // At tipSlot = 60,480: nextTip = 60,481, hiSlot = 86,401 (inEpoch == 1) -> rounds up to epoch 2
    // (172,800).
    ForecastHorizon afterCross = ForecastHorizon.forMempool(preview, OptionalLong.of(60_480L));
    assertEquals(172_800L, afterCross.endSlot());
    assertEquals(OptionalLong.of(2L), afterCross.endEpoch());

    // Scheduled hard fork at epoch 10 with a next era in Shape:
    // currentEndSlot = 864,000; nextEra hiSlot = 864,000 + 25,920 -> rounds up to epoch 11
    // (950,400).
    ForecastHorizon scheduled = ForecastHorizon.scheduled(preview, 10L);
    assertEquals(950_400L, scheduled.endSlot());
    assertEquals(OptionalLong.of(11L), scheduled.endEpoch());

    // Scheduled terminal hard fork at epoch 10 (no next era in Shape): capped at currentEndSlot =
    // 864,000.
    ForecastHorizon terminal = ForecastHorizon.scheduledTerminal(preview, 10L);
    assertEquals(864_000L, terminal.endSlot());
    assertEquals(OptionalLong.of(10L), terminal.endEpoch());
  }

  /**
   * (+/−) Unscheduled safe-zone horizon boundary: {@code endSlot - 1} (valid neighbour) passes and
   * {@code endSlot} (just past) fails with {@code TimeTranslationPastHorizon}, on both {@code
   * invalidHereafter} and {@code invalidBefore}, across Plutus V1, V2, and V3.
   */
  @Test
  void unscheduledSafeZoneBoundaryOnUpperAndLowerAcrossV1V2V3() {
    // At tipSlot = 10,000 on preview (epochSize=86,400, safeFromTip=25,920):
    // nextTip = 10,001, hiSlot = 35,921 -> endEpoch = 1, endSlot = 86,400.
    SlotTime slotTime = SlotTime.forNetwork("preview", OptionalLong.of(10_000L));
    long bound = slotTime.horizon().endSlot();
    assertEquals(86_400L, bound);

    for (WitnessSet.PlutusScript.Language lang : LANGUAGES) {
      WitnessSet.PlutusScript script = alwaysSucceeds(lang);

      // (+) Upper bound at bound - 1 passes.
      byte[] okUpper =
          ScriptContextBuilder.buildContext(
              lang,
              spendRedeemer(),
              tx(OptionalLong.of(100L), OptionalLong.of(bound - 1L)),
              witnesses(script),
              utxo(script),
              slotTime,
              PROTOCOL_MAJOR);
      assertTrue(okUpper.length > 0, lang.toString());

      // (−) Upper bound at bound fails with TimeTranslationPastHorizon.
      ScriptContextBuilder.ContextError errUpper =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.buildContext(
                      lang,
                      spendRedeemer(),
                      tx(OptionalLong.of(100L), OptionalLong.of(bound)),
                      witnesses(script),
                      utxo(script),
                      slotTime,
                      PROTOCOL_MAJOR),
              lang.toString());
      assertEquals(
          ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON,
          errUpper.reason(),
          lang.toString());
      assertTrue(
          errUpper.getMessage().startsWith("TimeTranslationPastHorizon"), errUpper.getMessage());

      // (+) Lower bound at bound - 1 passes.
      byte[] okLower =
          ScriptContextBuilder.buildContext(
              lang,
              spendRedeemer(),
              tx(OptionalLong.of(bound - 1L), OptionalLong.empty()),
              witnesses(script),
              utxo(script),
              slotTime,
              PROTOCOL_MAJOR);
      assertTrue(okLower.length > 0, lang.toString());

      // (−) Lower bound at bound fails with TimeTranslationPastHorizon.
      ScriptContextBuilder.ContextError errLower =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.buildContext(
                      lang,
                      spendRedeemer(),
                      tx(OptionalLong.of(bound), OptionalLong.empty()),
                      witnesses(script),
                      utxo(script),
                      slotTime,
                      PROTOCOL_MAJOR),
              lang.toString());
      assertEquals(
          ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON,
          errLower.reason(),
          lang.toString());
    }
  }

  /**
   * (+/−) Scheduled hard-fork horizon boundary (both with a successor era and terminal) at {@code
   * bound - 1} vs {@code bound} across V1, V2, and V3.
   */
  @Test
  void scheduledHardForkHorizonBoundaryAcrossV1V2V3() {
    ForecastHorizon scheduled = ForecastHorizon.scheduled(ForecastHorizon.EraParams.PREVIEW, 5L);
    ForecastHorizon terminal =
        ForecastHorizon.scheduledTerminal(ForecastHorizon.EraParams.PREVIEW, 5L);
    assertEquals(5L * 86_400L + 86_400L, scheduled.endSlot());
    assertEquals(5L * 86_400L, terminal.endSlot());

    for (ForecastHorizon horizon : List.of(scheduled, terminal)) {
      SlotTime slotTime = SlotTime.forNetwork("preview").withHorizon(horizon);
      long bound = horizon.endSlot();
      for (WitnessSet.PlutusScript.Language lang : LANGUAGES) {
        WitnessSet.PlutusScript script = alwaysSucceeds(lang);
        assertDoesNotThrow(
            () ->
                ScriptContextBuilder.buildContext(
                    lang,
                    spendRedeemer(),
                    tx(OptionalLong.of(bound - 1L), OptionalLong.of(bound - 1L)),
                    witnesses(script),
                    utxo(script),
                    slotTime,
                    PROTOCOL_MAJOR),
            lang + " / " + horizon);
        ScriptContextBuilder.ContextError e =
            assertThrows(
                ScriptContextBuilder.ContextError.class,
                () ->
                    ScriptContextBuilder.buildContext(
                        lang,
                        spendRedeemer(),
                        tx(OptionalLong.of(bound - 1L), OptionalLong.of(bound)),
                        witnesses(script),
                        utxo(script),
                        slotTime,
                        PROTOCOL_MAJOR),
                lang + " / " + horizon);
        assertEquals(
            ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON, e.reason());
      }
    }
  }

  /**
   * (−) Upstream check ordering in {@code toPlutusTxInfo}: for V1/V2, {@code
   * guardConwayFeaturesForPlutusV1V2} runs first, then {@code transValidityInterval} ({@code
   * TimeTranslationPastHorizon}), then {@code inputs} ({@code TranslationLogicMissingInput}); for
   * V3, {@code transValidityInterval} runs first before {@code inputs}.
   */
  @Test
  void validityIntervalPrecedesInputsAndFollowsConwayGuard() {
    SlotTime slotTime = SlotTime.forNetwork("preview", OptionalLong.of(0L));
    long past = slotTime.horizon().endSlot();

    // Missing input (empty UTxO) + past-horizon validity interval -> TimeTranslationPastHorizon
    // wins
    // across V1, V2, V3.
    for (WitnessSet.PlutusScript.Language lang : LANGUAGES) {
      WitnessSet.PlutusScript script = alwaysSucceeds(lang);
      ScriptContextBuilder.ContextError e =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.buildContext(
                      lang,
                      spendRedeemer(),
                      tx(OptionalLong.empty(), OptionalLong.of(past)),
                      witnesses(script),
                      Map.of(),
                      slotTime,
                      PROTOCOL_MAJOR),
              lang.toString());
      assertEquals(
          ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON,
          e.reason(),
          lang.toString());
    }

    // Conway donation + past-horizon validity interval on V1/V2 ->
    // TreasuryDonationFieldNotSupported
    // wins; on V3 -> TimeTranslationPastHorizon wins.
    for (WitnessSet.PlutusScript.Language lang : LANGUAGES) {
      WitnessSet.PlutusScript script = alwaysSucceeds(lang);
      ScriptContextBuilder.ContextError e =
          assertThrows(
              ScriptContextBuilder.ContextError.class,
              () ->
                  ScriptContextBuilder.buildContext(
                      lang,
                      spendRedeemer(),
                      tx(OptionalLong.empty(), OptionalLong.of(past), 500L),
                      witnesses(script),
                      utxo(script),
                      slotTime,
                      PROTOCOL_MAJOR),
              lang.toString());
      assertEquals(
          lang == WitnessSet.PlutusScript.Language.V3
              ? ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON
              : ScriptContextBuilder.ContextError.Reason.TREASURY_DONATION_FIELD_NOT_SUPPORTED,
          e.reason(),
          lang.toString());
    }
  }

  /**
   * (−) On the enforcing path ({@code plan != null}) {@link Phase2Validator#evaluateScripts}
   * refuses the transaction in phase 1 with {@code CollectErrors [BadTranslation
   * (TimeTranslationPastHorizon …)]} and structured {@link ConwayApplyTxErr.BadTranslation} wire
   * {@code [8, [7, text]]} across V1, V2, and V3; on the monitor path ({@code plan == null}) the
   * redeemer fails without running the script.
   */
  @Test
  void enforcingPathRefusesInPhase1AndMonitorPathMarksRedeemerFailed() {
    SlotTime slotTime = SlotTime.forNetwork("preview", OptionalLong.of(0L));
    long bound = slotTime.horizon().endSlot();

    for (WitnessSet.PlutusScript.Language lang : LANGUAGES) {
      WitnessSet.PlutusScript script = alwaysSucceeds(lang);
      Transaction validNeighbour = tx(OptionalLong.of(0L), OptionalLong.of(bound - 1L));
      Transaction pastHorizon = tx(OptionalLong.of(0L), OptionalLong.of(bound));

      // (+) Bound - 1 succeeds on the enforcing path.
      Phase2Validator.Result ok =
          Phase2Validator.evaluateScripts(
              validNeighbour,
              witnesses(script),
              pparams(),
              utxo(script),
              slotTime,
              PROTOCOL_MAJOR,
              plan(script));
      assertTrue(ok.valid(), lang + ": " + ok.errors());

      // (−) Bound throws phase-1 ValidationException with structured BadTranslation([8, [7,
      // text]]).
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  Phase2Validator.evaluateScripts(
                      pastHorizon,
                      witnesses(script),
                      pparams(),
                      utxo(script),
                      slotTime,
                      PROTOCOL_MAJOR,
                      plan(script)),
              lang.toString());
      assertTrue(refused.getMessage().contains("TimeTranslationPastHorizon"), refused.getMessage());
      ConwayApplyTxErr.BadTranslation bt =
          assertInstanceOf(
              ConwayApplyTxErr.BadTranslation.class,
              refused.structuredError().orElseThrow(),
              lang.toString());
      // ConwayContextError [8, [7, text]] starts with 0x82 0x08 0x82 0x07.
      assertTrue(
          HexFormat.of().formatHex(bt.contextError()).startsWith("82088207"),
          HexFormat.of().formatHex(bt.contextError()));

      // (−) Monitor path (plan == null) marks the redeemer failed with TimeTranslationPastHorizon.
      Phase2Validator.Result monitored =
          Phase2Validator.evaluateScripts(
              pastHorizon,
              witnesses(script),
              pparams(),
              utxo(script),
              slotTime,
              PROTOCOL_MAJOR,
              null);
      assertFalse(monitored.valid(), lang.toString());
      assertTrue(
          String.join("; ", monitored.errors()).contains("TimeTranslationPastHorizon"),
          monitored.errors().toString());
    }
  }
}
