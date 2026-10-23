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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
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
  private static final byte[] COLLATERAL_VKEY = filled(32, 0x41);
  private static final byte[] COLLATERAL_SIG = filled(64, 0x42);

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
        new Transaction.Collateral(List.of(COLLATERAL), null, 0, false),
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
        List.of(new WitnessSet.VkeyWitness(COLLATERAL_VKEY, COLLATERAL_SIG)),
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
        new UtxoEntry(
            5_000_000, Credential.keyHash(Blake2b.hash224(COLLATERAL_VKEY)), MultiAsset.EMPTY));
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

  /**
   * (X67-LEIOS, W4-S304-3) {@link ForecastHorizon.EraParams#LEIOS} and {@link
   * SlotTime#forNetwork(String)} for {@code "leios"} match {@code leios-164-shelley-genesis.json}
   * ({@code epochLength = 21600}, {@code securityParam = 108}, {@code activeSlotsCoeff = 0.05} ->
   * {@code 3k/f = 6480}, {@code systemStart = 2026-10-18T00:00:00Z = 1_792_281_600_000L}). The
   * 2026-09-07 start {@code 1_788_739_200_000L} is the abandoned chain.
   */
  @Test
  void leiosGenesisParametersAndSystemStartMatchMagic164Genesis() {
    ForecastHorizon.EraParams leios = ForecastHorizon.EraParams.LEIOS;
    assertEquals(21_600L, leios.epochSize());
    assertEquals(6_480L, leios.safeFromTip());
    assertEquals(
        leios, ForecastHorizon.EraParams.fromSecurityParam(0L, 0L, 21_600L, 108L, Ratio.of(1, 20)));
    assertEquals(leios, SlotTime.forNetwork("leios").eraParams());
    // 2026-10-18T00:00:00Z
    assertEquals(1_792_281_600_000L, SlotTime.forNetwork("leios").systemStartMs());
    assertEquals(1_792_281_601_000L, SlotTime.forNetwork("leios").posixMillis(1));

    // At slot 1,000 (1,001 + 6,480 = 7,481 <= 21,600): horizon is epoch 1 (21,600).
    assertEquals(21_600L, ForecastHorizon.unscheduled(leios, OptionalLong.of(1_000L)).endSlot());
    assertEquals(
        21_600L, SlotTime.forNetwork("leios", OptionalLong.of(1_000L)).horizon().endSlot());

    // At slot 16,000 (16,001 + 6,480 = 22,481 > 21,600): horizon advances to epoch 2 (43,200).
    assertEquals(43_200L, ForecastHorizon.unscheduled(leios, OptionalLong.of(16_000L)).endSlot());
    assertEquals(
        43_200L, SlotTime.forNetwork("leios", OptionalLong.of(16_000L)).horizon().endSlot());
  }

  /**
   * (X67-TESTS, X67-STALE, W4-S304-1) End-to-end through {@link
   * LedgerValidator#applyBlockTransaction(ConwayBlockBody.BlockTransaction, long)} wired with
   * {@code SlotTime.forNetwork("mainnet")} and {@code
   * -Dcardano.bean.pastHorizon.blockEnforce=true}:
   *
   * <ul>
   *   <li>At mainnet block slot {@code 199,220,360} (epoch 658, {@code inEpoch = 327,560 >=
   *       302,400}, horizon {@code 199,756,800}), {@code invalidHereafter = 199,756,799} is
   *       accepted while {@code 199,756,800} (mainnet census vector {@code d011a8e0…}) is refused
   *       with {@code CollectErrors [BadTranslation (TimeTranslationPastHorizon …)]} on both {@code
   *       is_valid = true} and {@code is_valid = false}, without consuming spent or collateral
   *       inputs.
   *   <li>A lower bound {@code invalidBefore = 199,756,800} at an explicit horizon of {@code
   *       199,756,800} is likewise refused with {@code TimeTranslationPastHorizon}.
   *   <li>Across epochs on the same {@link LedgerValidator} instance ({@code X67-STALE}), the
   *       horizon advances automatically with the block slot: at slot {@code 4,492,800} (horizon
   *       {@code 4,924,800}), {@code invalidHereafter = 4,924,800} is rejected, and once the block
   *       slot advances to {@code 4,800,000} (horizon {@code 5,356,800}) the same transaction is
   *       accepted.
   * </ul>
   */
  @Test
  void mainnetBlockPathEnforcesWhenPropertySetAndAdvancesHorizonAcrossEpochs() {
    String prop = "cardano.bean.pastHorizon.blockEnforce";
    String prev = System.getProperty(prop);
    System.setProperty(prop, "true");
    try {
      WitnessSet.PlutusScript script = alwaysSucceeds(WitnessSet.PlutusScript.Language.V3);
      WitnessSet ws = witnesses(script);
      long blockSlot = 199_220_360L;
      long horizonEnd = 199_756_800L;

      // (1) Both is_valid = true and is_valid = false at invalidHereafter = 199,756,800 are
      // refused in phase 1 with BadTranslation([8, [7, text]]).
      for (boolean isValid : new boolean[] {true, false}) {
        Map<Transaction.Input, UtxoEntry> utxo = utxo(script);
        LedgerValidator validator =
            new LedgerValidator(utxo, pparams(), -1, SlotTime.forNetwork("mainnet"));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(PROTOCOL_MAJOR);

        Transaction pastTx = tx(OptionalLong.of(blockSlot), OptionalLong.of(horizonEnd));
        ConwayBlockBody.BlockTransaction pastBlockTx =
            new ConwayBlockBody.BlockTransaction(
                pastTx, new byte[0], ws, new byte[0], null, isValid);
        ValidationException refused =
            assertThrows(
                ValidationException.class,
                () -> validator.applyBlockTransaction(pastBlockTx, blockSlot),
                "is_valid=" + isValid + " must fail TimeTranslationPastHorizon");
        assertTrue(
            refused
                .getMessage()
                .contains("CollectErrors [BadTranslation (TimeTranslationPastHorizon"),
            refused.getMessage());
        ConwayApplyTxErr.BadTranslation bt =
            assertInstanceOf(
                ConwayApplyTxErr.BadTranslation.class, refused.structuredError().orElseThrow());
        assertTrue(HexFormat.of().formatHex(bt.contextError()).startsWith("82088207"));
        assertTrue(utxo.containsKey(SPENT), "SPENT must remain unspent");
        assertTrue(utxo.containsKey(COLLATERAL), "COLLATERAL must remain unspent");
      }

      // (2) Valid neighbour invalidHereafter = 199,756,799 is accepted and spends SPENT.
      {
        Map<Transaction.Input, UtxoEntry> utxo = utxo(script);
        LedgerValidator validator =
            new LedgerValidator(utxo, pparams(), -1, SlotTime.forNetwork("mainnet"));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(PROTOCOL_MAJOR);

        Transaction validTx = tx(OptionalLong.of(blockSlot), OptionalLong.of(horizonEnd - 1L));
        ConwayBlockBody.BlockTransaction validBlockTx =
            new ConwayBlockBody.BlockTransaction(validTx, new byte[0], ws, new byte[0], null, true);
        assertDoesNotThrow(() -> validator.applyBlockTransaction(validBlockTx, blockSlot));
        assertFalse(utxo.containsKey(SPENT), "SPENT must be consumed on valid neighbour");
      }

      // (3) Lower bound invalidBefore = 199,756,800 against an explicit horizon of 199,756,800 is
      // also refused with TimeTranslationPastHorizon.
      {
        Map<Transaction.Input, UtxoEntry> utxo = utxo(script);
        LedgerValidator validator =
            new LedgerValidator(utxo, pparams(), -1, SlotTime.forNetwork("mainnet"));
        validator.setForecastHorizon(ForecastHorizon.ofEndSlot(horizonEnd));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(PROTOCOL_MAJOR);

        Transaction lowerPastTx = tx(OptionalLong.of(horizonEnd), OptionalLong.empty());
        ConwayBlockBody.BlockTransaction lowerPastBlockTx =
            new ConwayBlockBody.BlockTransaction(
                lowerPastTx, new byte[0], ws, new byte[0], null, true);
        ValidationException refused =
            assertThrows(
                ValidationException.class,
                () -> validator.applyBlockTransaction(lowerPastBlockTx, horizonEnd));
        assertTrue(
            refused
                .getMessage()
                .contains("CollectErrors [BadTranslation (TimeTranslationPastHorizon"),
            refused.getMessage());
      }

      // (4) Multi-epoch progression on the same LedgerValidator instance (X67-STALE):
      // At slot 4,492,800 (epoch 208 start, horizon 4,924,800), invalidHereafter = 4,924,800 fails;
      // at slot 4,800,000 (horizon 5,356,800) on the same validator, invalidHereafter = 4,924,800
      // succeeds.
      {
        Map<Transaction.Input, UtxoEntry> utxo = utxo(script);
        LedgerValidator validator =
            new LedgerValidator(utxo, pparams(), -1, SlotTime.forNetwork("mainnet"));
        validator.setScriptPlanEnforce(true);
        validator.setVkeyWitnessesPreVerified(true);
        validator.setProtocolMajor(PROTOCOL_MAJOR);

        Transaction epoch209BoundTx = tx(OptionalLong.of(4_492_800L), OptionalLong.of(4_924_800L));
        ConwayBlockBody.BlockTransaction blockTx =
            new ConwayBlockBody.BlockTransaction(
                epoch209BoundTx, new byte[0], ws, new byte[0], null, true);

        ValidationException earlyRefused =
            assertThrows(
                ValidationException.class,
                () -> validator.applyBlockTransaction(blockTx, 4_492_800L));
        assertTrue(
            earlyRefused
                .getMessage()
                .contains("CollectErrors [BadTranslation (TimeTranslationPastHorizon"),
            earlyRefused.getMessage());
        assertTrue(utxo.containsKey(SPENT));

        assertDoesNotThrow(() -> validator.applyBlockTransaction(blockTx, 4_800_000L));
        assertFalse(utxo.containsKey(SPENT));
      }
    } finally {
      if (prev == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, prev);
      }
    }
  }

  /**
   * (X67-HF, W4-S304-1, W4-S304-5) Verify:
   *
   * <ul>
   *   <li>3-arg {@link ForecastHorizon#forBlockApplication(ForecastHorizon.EraParams, OptionalLong,
   *       OptionalLong)} and {@link ForecastHorizon#forMempool(ForecastHorizon.EraParams,
   *       OptionalLong, OptionalLong)} switch between {@code TransitionUnknown} and {@code
   *       TransitionKnown} horizons.
   *   <li>{@link ForecastHorizon#forSlot(ForecastHorizon.EraParams, long, boolean)} and {@link
   *       SlotTime#forValidationAtSlot(long, boolean)} extend the horizon across the {@code
   *       epochSize - 2 * safeFromTip} stability window when {@code allowPendingHardForkWindow} is
   *       {@code true}.
   *   <li>When {@link LedgerValidator#PAST_HORIZON_BLOCK_ENFORCE_PROP} is not set and no explicit
   *       horizon is wired, {@link
   *       LedgerValidator#applyBlockTransaction(ConwayBlockBody.BlockTransaction, long)} counts the
   *       past-horizon validity interval in {@link LedgerValidator#pastHorizonMonitoredCount()}
   *       without rejecting the block.
   * </ul>
   */
  @Test
  void defaultBlockPathCountsWithoutRejectingAndScheduledHardForkHelpersMatchConsensus() {
    ForecastHorizon.EraParams mainnet = ForecastHorizon.EraParams.MAINNET;
    // Unscheduled vs scheduled 3-arg helpers:
    assertEquals(
        4_924_800L,
        ForecastHorizon.forBlockApplication(
                mainnet, OptionalLong.of(4_492_800L), OptionalLong.empty())
            .endSlot());
    assertEquals(
        5_356_800L,
        ForecastHorizon.forBlockApplication(
                mainnet, OptionalLong.of(4_492_800L), OptionalLong.of(209L))
            .endSlot());
    assertEquals(
        4_924_800L,
        ForecastHorizon.forMempool(mainnet, OptionalLong.of(4_492_800L), OptionalLong.empty())
            .endSlot());
    assertEquals(
        5_356_800L,
        ForecastHorizon.forMempool(mainnet, OptionalLong.of(4_492_800L), OptionalLong.of(209L))
            .endSlot());

    // Stability threshold in epoch 208 (start 4,492,800): epochSize - 2 * safeFromTip = 172,800 ->
    // slot 4,665,600.
    assertEquals(4_924_800L, ForecastHorizon.forSlot(mainnet, 4_665_599L, true).endSlot());
    assertEquals(5_356_800L, ForecastHorizon.forSlot(mainnet, 4_665_600L, true).endSlot());
    assertEquals(4_924_800L, ForecastHorizon.forSlot(mainnet, 4_665_600L, false).endSlot());
    assertEquals(
        5_356_800L,
        SlotTime.forNetwork("mainnet").forValidationAtSlot(4_665_600L, true).horizon().endSlot());

    // Default block path (PAST_HORIZON_BLOCK_ENFORCE_PROP unset, no explicit horizon):
    // increments pastHorizonMonitoredCount() in O(1) without rejecting the block.
    String prev = System.getProperty(LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP);
    System.clearProperty(LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP);
    try {
      LedgerValidator.resetPastHorizonMonitoredCountForTest();
      assertEquals(0L, LedgerValidator.pastHorizonMonitoredCount());

      WitnessSet.PlutusScript script = alwaysSucceeds(WitnessSet.PlutusScript.Language.V3);
      Map<Transaction.Input, UtxoEntry> utxo = utxo(script);
      LedgerValidator validator =
          new LedgerValidator(utxo, pparams(), -1, SlotTime.forNetwork("mainnet"));
      validator.setScriptPlanEnforce(true);
      validator.setVkeyWitnessesPreVerified(true);
      validator.setProtocolMajor(PROTOCOL_MAJOR);

      long blockSlot = 199_220_360L;
      long horizonEnd = 199_756_800L;
      Transaction pastTx = tx(OptionalLong.of(blockSlot), OptionalLong.of(horizonEnd));
      ConwayBlockBody.BlockTransaction pastBlockTx =
          new ConwayBlockBody.BlockTransaction(
              pastTx, new byte[0], witnesses(script), new byte[0], null, true);

      assertDoesNotThrow(() -> validator.applyBlockTransaction(pastBlockTx, blockSlot));
      assertEquals(1L, LedgerValidator.pastHorizonMonitoredCount());
      assertFalse(utxo.containsKey(SPENT));
    } finally {
      if (prev != null) {
        System.setProperty(LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP, prev);
      }
    }
  }

  /**
   * (X67-UNWIRED, W4-X-2, W4-S304-2) {@link Mempool#admit(byte[])} and {@link
   * LedgerDryRun#validate(LedgerDryRun.Request)} derive {@link ForecastHorizon#forMempool} from
   * {@code currentSlot} / {@code validationSlot} when wired with a network {@link SlotTime} /
   * {@link LedgerDryRun.SlotClock} carrying no explicit horizon, rejecting {@code invalidHereafter
   * == endSlot} with {@code TimeTranslationPastHorizon} and admitting {@code endSlot - 1} (and
   * admitting {@code endSlot} once {@code currentSlot} advances across the safe-zone threshold).
   */
  @Test
  void mempoolAndLedgerDryRunDeriveHorizonFromCurrentAndValidationSlot() {
    WitnessSet.PlutusScript script = alwaysSucceeds(WitnessSet.PlutusScript.Language.V3);
    byte[] seed = filled(32, 0x31);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] keyHash = Blake2b.hash224(vkey);
    Map<Transaction.Input, UtxoEntry> baseUtxo = new HashMap<>();
    baseUtxo.put(
        SPENT,
        new UtxoEntry(2_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    baseUtxo.put(
        COLLATERAL, new UtxoEntry(5_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    // Preview at slot 10,000 -> horizon endSlot = 86,400.
    long bound = 86_400L;
    byte[] validTxCbor = signedPlutusSpendTxCbor(script, seed, vkey, 100L, bound - 1L);
    byte[] pastTxCbor = signedPlutusSpendTxCbor(script, seed, vkey, 100L, bound);

    Mempool mempool = new Mempool(new HashMap<>(baseUtxo), pparams(), -1, 1_000_000L);
    mempool.setFullValidation(
        new HashMap<>(baseUtxo), pparams(), -1, SlotTime.forNetwork("preview"));
    mempool.setCurrentSlot(10_000L);

    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, mempool.admit(pastTxCbor));
    ConwayApplyTxErr.BadTranslation bt =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class, rejected.structured().orElseThrow());
    assertTrue(HexFormat.of().formatHex(bt.contextError()).startsWith("82088207"));

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(validTxCbor));

    // Advance currentSlot to 60,480 (nextTip 60,481 + 25,920 = 86,401 -> horizon 172,800):
    // pastTxCbor (invalidHereafter = 86,400) is now within the horizon and admitted.
    Mempool advancedPool = new Mempool(new HashMap<>(baseUtxo), pparams(), -1, 1_000_000L);
    advancedPool.setFullValidation(
        new HashMap<>(baseUtxo), pparams(), -1, SlotTime.forNetwork("preview"));
    advancedPool.setCurrentSlot(60_480L);
    assertInstanceOf(Mempool.Accepted.class, advancedPool.admit(pastTxCbor));

    // LedgerDryRun with preview SlotClock and validationSlot = 10,000:
    LedgerDryRun.SlotClock previewClock =
        new LedgerDryRun.SlotClock(
            1_666_656_000_000L, 0L, SlotTime.BYRON_SLOT_MS, SlotTime.SHELLEY_SLOT_MS);
    LedgerDryRun.InputResolver resolver =
        in -> {
          UtxoEntry e = baseUtxo.get(new Transaction.Input(in.transactionId(), in.index()));
          if (e == null) {
            return Optional.empty();
          }
          byte[] addr = new byte[29];
          addr[0] = (byte) (e.paymentCredential().isScript() ? 0x71 : 0x61);
          System.arraycopy(e.paymentCredential().hash(), 0, addr, 1, 28);
          return Optional.of(
              new CborWriter()
                  .writeMapHeader(2)
                  .writeUInt(0)
                  .writeBytes(addr)
                  .writeUInt(1)
                  .writeUInt(e.coin())
                  .toByteArray());
        };

    LedgerDryRun.Outcome dryRunPast =
        LedgerDryRun.validate(
            new LedgerDryRun.Request(
                pastTxCbor,
                resolver,
                null,
                -1,
                previewClock,
                OptionalLong.of(10_000L),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
    assertFalse(dryRunPast.accepted());
    assertEquals(LedgerDryRun.Rejection.PHASE_ONE, dryRunPast.rejection());
    assertTrue(dryRunPast.reason().contains("TimeTranslationPastHorizon"));

    LedgerDryRun.Outcome dryRunValid =
        LedgerDryRun.validate(
            new LedgerDryRun.Request(
                validTxCbor,
                resolver,
                null,
                -1,
                previewClock,
                OptionalLong.of(10_000L),
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
    assertTrue(dryRunValid.accepted(), () -> String.valueOf(dryRunValid.reason()));
  }

  /**
   * (W4-C303-17) {@link HardForkApplyTxErrCodec#conwayContextError(ValidationException,
   * Transaction, byte[])} reads the typed {@link ValidationException#scriptLanguage()} and {@link
   * ValidationException#contextError()} fields directly without fragile message substring matching
   * or throwing on malformed detail strings.
   */
  @Test
  void typedContextErrorAndLanguagePreventV1V2FeatureMisclassification() {
    Transaction txWithDonation = tx(OptionalLong.empty(), OptionalLong.empty(), 500L);
    byte[] rawBodyWithDonation =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SPENT.txId())
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(100_000)
            .writeUInt(22)
            .writeUInt(500)
            .toByteArray();

    // PlutusV3 ByronTxOutInContext with arbitrary exception text (no "for the PlutusV3 script"
    // substring) still encodes [8, [0, [0, [txId, 0]]]] rather than V1/V2's [14, 500].
    ScriptContextBuilder.ContextError byronErr =
        new ScriptContextBuilder.ContextError(
            ScriptContextBuilder.ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT,
            "ByronTxOutInContext",
            "TxOutFromInput",
            SPENT,
            -1,
            null,
            0);
    ValidationException v3Ex =
        new ValidationException(
            "custom message without language tag", WitnessSet.PlutusScript.Language.V3, byronErr);
    ConwayApplyTxErr.BadTranslation btByron =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class,
            HardForkApplyTxErrCodec.conwayContextError(v3Ex, txWithDonation, rawBodyWithDonation)
                .orElseThrow());
    byte[] expectedByron =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(SPENT.txId())
            .writeUInt(0)
            .toByteArray();
    assertArrayEquals(expectedByron, btByron.contextError());

    // Typed RedeemerPointerPointsToNothing on PlutusV3 encodes [8, [2, [2, 3]]].
    ScriptContextBuilder.ContextError ptrErr =
        ScriptContextBuilder.ContextError.redeemerPointerPointsToNothing(
            WitnessSet.Redeemer.Tag.CERT, 3);
    ValidationException ptrEx =
        new ValidationException("pointer error", WitnessSet.PlutusScript.Language.V3, ptrErr);
    ConwayApplyTxErr.BadTranslation btPtr =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class,
            HardForkApplyTxErrCodec.conwayContextError(ptrEx, txWithDonation, rawBodyWithDonation)
                .orElseThrow());
    byte[] expectedPtr =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeUInt(3)
            .toByteArray();
    assertArrayEquals(expectedPtr, btPtr.contextError());

    // Legacy string fallback does not throw on malformed hex/index in TxOutFromInput.
    assertDoesNotThrow(
        () ->
            assertTrue(
                HardForkApplyTxErrCodec.conwayContextError(
                        "CollectErrors [BadTranslation (ByronTxOutInContext: TxOutFromInput"
                            + " zzz#notanint)] for the PlutusV3 script",
                        txWithDonation,
                        rawBodyWithDonation)
                    .isEmpty()));
  }

  private static byte[] signedPlutusSpendTxCbor(
      WitnessSet.PlutusScript script,
      byte[] seed,
      byte[] vkey,
      long invalidBefore,
      long invalidHereafter) {
    byte[] rawWitnessForHash =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(REDEEMER)
            .writeArrayHeader(2)
            .writeUInt(BUDGET)
            .writeUInt(BUDGET)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(
                rawWitnessForHash,
                Set.of(WitnessSet.PlutusScript.Language.V3),
                pparams().costModels(),
                PROTOCOL_MAJOR)
            .orElseThrow();
    byte[] outAddr = new byte[57];
    outAddr[0] = 0x01;
    Arrays.fill(outAddr, 1, 57, (byte) 0xCC);
    byte[] bodyBytes =
        new CborWriter()
            .writeMapHeader(7)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SPENT.txId())
            .writeUInt(SPENT.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outAddr)
            .writeUInt(1)
            .writeUInt(1_900_000L)
            .writeUInt(2)
            .writeUInt(100_000L)
            .writeUInt(3)
            .writeUInt(invalidHereafter)
            .writeUInt(8)
            .writeUInt(invalidBefore)
            .writeUInt(11)
            .writeBytes(sdh)
            .writeUInt(13)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(COLLATERAL.txId())
            .writeUInt(COLLATERAL.index())
            .toByteArray();
    byte[] txId = Blake2b.hash256(bodyBytes);
    byte[] sig = Ed25519.sign(seed, txId);
    byte[] witnessBytes =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(sig)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(REDEEMER)
            .writeArrayHeader(2)
            .writeUInt(BUDGET)
            .writeUInt(BUDGET)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(witnessBytes)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
