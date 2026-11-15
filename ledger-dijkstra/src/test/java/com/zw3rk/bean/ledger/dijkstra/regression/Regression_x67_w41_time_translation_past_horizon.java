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
package com.zw3rk.bean.ledger.dijkstra.regression;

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
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.plutus.PlutusV4Data;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TopTxInfoBuilder;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * X67 (Dijkstra / Plutus V4 arm): {@link V4TxInfoBuilder}, {@link V4TopTxInfoBuilder} and {@link
 * DijkstraPhase2} translate validity-interval slot bounds against the consensus {@link
 * ForecastHorizon} ({@code transValidityInterval} / {@code transTopTxValidityInterval} → {@code
 * slotToPOSIXTime}, cardano-ledger {@code a8202cd7f3} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:330, 397, 447, 617}; {@code 505fa722}
 * {@code :587, 745-756, 841-900}).
 *
 * <ul>
 *   <li>A top-level validity bound at {@code endSlot - 1} passes; at {@code endSlot} it fails with
 *       {@link V4TxInfoBuilder.ContextError.Reason#TIME_TRANSLATION_PAST_HORIZON} (Dijkstra context
 *       error tag 16, {@code ConwayContextError}) on both {@code invalidHereafter} and {@code
 *       invalidBefore}.
 *   <li>A sub-transaction's validity bound at {@code endSlot - 1} passes; at {@code endSlot} it
 *       fails under {@link V4TopTxInfoBuilder#topTxInfo} with {@link
 *       V4TxInfoBuilder.ContextError.Reason#SUB_TX_CONTEXT_ERROR} (tag 17) wrapping the
 *       sub-transaction's {@code TimeTranslationPastHorizon}.
 * </ul>
 */
final class Regression_x67_w41_time_translation_past_horizon {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code alwaysSucceedsNoDatum SPlutusV4} ({@code Examples.hs:102-105}). */
  private static final String ALWAYS_SUCCEEDS_V4 =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  private static final WitnessSet.PlutusScript SUCCEEDS_V4 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(ALWAYS_SUCCEEDS_V4));

  private static final byte[] KH_K = filled(28, 0x11);
  private static final byte[] KH_B = filled(28, 0x12);
  private static final byte[] TXID_1 = filled(32, 0xa1);
  private static final byte[] REDEEMER = {0x00};
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V1, new long[166]);
    models.put(CostModels.PLUTUS_V2, new long[175]);
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int ix = 0; ix < 2; ix++) {
      utxo.put(
          new Transaction.Input(TXID_1, ix),
          new UtxoEntry(
              5_000_000,
              Credential.keyHash(KH_K),
              null,
              MultiAsset.EMPTY,
              null,
              null,
              null,
              null,
              0));
    }
    return utxo;
  }

  private static byte[] encoded(java.util.function.Consumer<CborWriter> write) {
    CborWriter w = new CborWriter();
    write.accept(w);
    return w.toByteArray();
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] inputs(int ix) {
    return encoded(
        w ->
            w.writeTag(258)
                .writeArrayHeader(1)
                .writeArrayHeader(2)
                .writeBytes(TXID_1)
                .writeUInt(ix));
  }

  private static byte[] outputs() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KH_B, 0, address, 1, 28);
    return encoded(
        w ->
            w.writeArrayHeader(1)
                .writeMapHeader(2)
                .writeUInt(0)
                .writeBytes(address)
                .writeUInt(1)
                .writeUInt(1_000_000));
  }

  private static byte[] guards(Object... scriptAndHash) {
    return encoded(
        w -> {
          w.writeTag(258).writeArrayHeader(scriptAndHash.length / 2);
          for (int k = 0; k < scriptAndHash.length; k += 2) {
            w.writeArrayHeader(2)
                .writeUInt((Boolean) scriptAndHash[k] ? 1 : 0)
                .writeBytes((byte[]) scriptAndHash[k + 1]);
          }
        });
  }

  private static byte[] redeemers(int tag, int index) {
    return encoded(
        w ->
            w.writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(tag)
                .writeUInt(index)
                .writeArrayHeader(2)
                .writeEncoded(REDEEMER)
                .writeArrayHeader(2)
                .writeUInt(MEM)
                .writeUInt(STEPS));
  }

  private static byte[] scripts(WitnessSet.PlutusScript script) {
    return encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()));
  }

  private static byte[] witnessSet(int tag, int index, WitnessSet.PlutusScript script) {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(5, redeemers(tag, index));
    int key =
        switch (script.language()) {
          case V1 -> 3;
          case V2 -> 6;
          case V3 -> 7;
          case V4 -> 8;
        };
    f.put(key, scripts(script));
    return map(f);
  }

  private static byte[] bodyBytes(
      int inputIx,
      OptionalLong invalidBefore,
      OptionalLong invalidHereafter,
      byte[] guardField,
      List<byte[]> subTransactions) {
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(inputIx));
    body.put(1, outputs());
    if (inputIx == 0) {
      body.put(2, encoded(w -> w.writeUInt(200_000)));
    }
    invalidHereafter.ifPresent(s -> body.put(3, encoded(w -> w.writeUInt(s))));
    invalidBefore.ifPresent(s -> body.put(8, encoded(w -> w.writeUInt(s))));
    if (guardField != null) {
      body.put(14, guardField);
    }
    if (!subTransactions.isEmpty()) {
      body.put(
          23,
          encoded(
              w -> {
                w.writeTag(258).writeArrayHeader(subTransactions.size());
                subTransactions.forEach(w::writeEncoded);
              }));
    }
    return map(body);
  }

  private static V4TxInfoBuilder.Level level(
      OptionalLong invalidBefore, OptionalLong invalidHereafter, OptionalLong subTxIx) {
    if (subTxIx.isEmpty()) {
      byte[] raw =
          bodyBytes(
              0,
              invalidBefore,
              invalidHereafter,
              guards(true, SUCCEEDS_V4.scriptHash()),
              List.of());
      DijkstraTransaction decoded = DijkstraTx.decodeBody(raw, LeiosPrototype.W42);
      return new V4TxInfoBuilder.Level(decoded, List.of(), List.of(), OptionalLong.empty());
    }
    byte[] subTxRecord =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(bodyBytes(1, invalidBefore, invalidHereafter, null, List.of()))
                    .writeMapHeader(0)
                    .writeNull());
    byte[] wrapperTop =
        bodyBytes(0, OptionalLong.empty(), OptionalLong.empty(), null, List.of(subTxRecord));
    DijkstraTransaction subBody =
        DijkstraTx.decodeBody(wrapperTop, LeiosPrototype.W42)
            .subTransactionsDecoded()
            .orElseThrow()
            .getFirst()
            .body();
    return new V4TxInfoBuilder.Level(subBody, List.of(), List.of(), subTxIx);
  }

  /**
   * (+/−) {@link V4TxInfoBuilder#txInfo}: unscheduled safe-zone and scheduled hard-fork horizons at
   * {@code bound - 1} (passes) and {@code bound} (fails with {@code TimeTranslationPastHorizon},
   * tag 16) on both {@code invalidHereafter} and {@code invalidBefore}, and precedes missing-input
   * translation.
   */
  @Test
  void v4TxInfoChecksUnscheduledAndScheduledHorizonBoundsFirst() {
    assertEquals(21_600L, ForecastHorizon.EraParams.LEIOS.epochSize());
    assertEquals(6_480L, ForecastHorizon.EraParams.LEIOS.safeFromTip());
    assertEquals(ForecastHorizon.EraParams.LEIOS, SlotTime.forNetwork("leios").eraParams());
    // 2026-10-18T00:00:00Z. The 2026-09-07 start 1_788_739_200_000L is the abandoned chain.
    assertEquals(1_792_281_600_000L, SlotTime.forNetwork("leios").systemStartMs());
    assertEquals(1_792_281_601_000L, SlotTime.forNetwork("leios").posixMillis(1));

    ForecastHorizon unscheduled =
        ForecastHorizon.unscheduled(ForecastHorizon.EraParams.LEIOS, OptionalLong.of(1_000L));
    ForecastHorizon unscheduledPastWindow =
        ForecastHorizon.unscheduled(ForecastHorizon.EraParams.LEIOS, OptionalLong.of(16_000L));
    ForecastHorizon scheduled = ForecastHorizon.scheduled(ForecastHorizon.EraParams.LEIOS, 3L);
    assertEquals(21_600L, unscheduled.endSlot());
    assertEquals(43_200L, unscheduledPastWindow.endSlot());
    assertEquals(4L * 21_600L, scheduled.endSlot());

    for (ForecastHorizon horizon : List.of(unscheduled, unscheduledPastWindow, scheduled)) {
      SlotTime slotTime = SlotTime.forNetwork("leios").withHorizon(horizon);
      long bound = horizon.endSlot();

      // (+) Bound - 1 on both lower and upper passes.
      assertDoesNotThrow(
          () ->
              V4TxInfoBuilder.txInfo(
                  level(
                      OptionalLong.of(bound - 1L),
                      OptionalLong.of(bound - 1L),
                      OptionalLong.empty()),
                  utxo(),
                  slotTime,
                  Map.of()));

      // (−) Upper bound == bound fails with TimeTranslationPastHorizon (tag 16).
      V4TxInfoBuilder.ContextError errUpper =
          assertThrows(
              V4TxInfoBuilder.ContextError.class,
              () ->
                  V4TxInfoBuilder.txInfo(
                      level(OptionalLong.of(0L), OptionalLong.of(bound), OptionalLong.empty()),
                      utxo(),
                      slotTime,
                      Map.of()));
      assertEquals(
          V4TxInfoBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON, errUpper.reason());
      assertEquals(16, errUpper.reason().dijkstraTag());

      // (−) Lower bound == bound fails with TimeTranslationPastHorizon (tag 16), even when UTxO is
      // empty (precedes input translation).
      V4TxInfoBuilder.ContextError errLower =
          assertThrows(
              V4TxInfoBuilder.ContextError.class,
              () ->
                  V4TxInfoBuilder.txInfo(
                      level(OptionalLong.of(bound), OptionalLong.empty(), OptionalLong.empty()),
                      Map.of(),
                      slotTime,
                      Map.of()));
      assertEquals(
          V4TxInfoBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON, errLower.reason());
    }
  }

  /**
   * (+/−) {@link V4TopTxInfoBuilder#topTxInfo} and {@link DijkstraPhase2#evaluate}: a
   * sub-transaction whose validity bound is at {@code bound - 1} passes; at {@code bound} it fails
   * with {@code SubTxContextError} (tag 17) wrapping {@code TimeTranslationPastHorizon}.
   */
  @Test
  void subTransactionPastHorizonFailsTopTxInfoAndDijkstraPhase2WithTag17() {
    SlotTime slotTime = SlotTime.forNetwork("leios", OptionalLong.of(5_000L));
    long bound = slotTime.horizon().endSlot();
    assertEquals(21_600L, bound);

    V4TxInfoBuilder.Level top =
        level(OptionalLong.of(100L), OptionalLong.of(bound - 1L), OptionalLong.empty());
    PlutusV4Data.TxInfo topInfo = V4TxInfoBuilder.txInfo(top, utxo(), slotTime, Map.of());
    V4TopTxInfoBuilder.LevelInfo topLevelInfo = new V4TopTxInfoBuilder.LevelInfo(top, Map.of());

    // (+) Sub-transaction at bound - 1 passes.
    V4TxInfoBuilder.Level validSub =
        level(OptionalLong.of(bound - 1L), OptionalLong.of(bound - 1L), OptionalLong.of(0L));
    assertDoesNotThrow(
        () ->
            V4TopTxInfoBuilder.topTxInfo(
                topLevelInfo,
                topInfo,
                List.of(new V4TopTxInfoBuilder.LevelInfo(validSub, Map.of())),
                utxo(),
                slotTime,
                SUCCEEDS_V4.scriptHash()));

    // (−) Sub-transaction with upper bound == bound fails with SubTxContextError (tag 17) wrapping
    // TimeTranslationPastHorizon.
    V4TxInfoBuilder.Level pastUpperSub =
        level(OptionalLong.of(100L), OptionalLong.of(bound), OptionalLong.of(0L));
    V4TxInfoBuilder.ContextError subErrUpper =
        assertThrows(
            V4TxInfoBuilder.ContextError.class,
            () ->
                V4TopTxInfoBuilder.topTxInfo(
                    topLevelInfo,
                    topInfo,
                    List.of(new V4TopTxInfoBuilder.LevelInfo(pastUpperSub, Map.of())),
                    utxo(),
                    slotTime,
                    SUCCEEDS_V4.scriptHash()));
    assertEquals(V4TxInfoBuilder.ContextError.Reason.SUB_TX_CONTEXT_ERROR, subErrUpper.reason());
    assertEquals(17, subErrUpper.reason().dijkstraTag());
    assertArrayEquals(pastUpperSub.body().txId(), subErrUpper.subTxId().orElseThrow());
    assertEquals(
        V4TxInfoBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON,
        subErrUpper.subTxError().orElseThrow().reason());

    // (−) Sub-transaction with lower bound == bound also fails with SubTxContextError (tag 17).
    V4TxInfoBuilder.Level pastLowerSub =
        level(OptionalLong.of(bound), OptionalLong.empty(), OptionalLong.of(0L));
    V4TxInfoBuilder.ContextError subErrLower =
        assertThrows(
            V4TxInfoBuilder.ContextError.class,
            () ->
                V4TopTxInfoBuilder.topTxInfo(
                    topLevelInfo,
                    topInfo,
                    List.of(new V4TopTxInfoBuilder.LevelInfo(pastLowerSub, Map.of())),
                    utxo(),
                    slotTime,
                    SUCCEEDS_V4.scriptHash()));
    assertEquals(V4TxInfoBuilder.ContextError.Reason.SUB_TX_CONTEXT_ERROR, subErrLower.reason());
    assertEquals(
        V4TxInfoBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON,
        subErrLower.subTxError().orElseThrow().reason());

    // End-to-end through DijkstraPhase2.evaluate:
    // (1) Top-level V4 guard with sub-tx at bound - 1 collects and passes.
    byte[] validSubTxBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            1,
                            OptionalLong.of(bound - 1L),
                            OptionalLong.of(bound - 1L),
                            null,
                            List.of()))
                    .writeMapHeader(0)
                    .writeNull());
    byte[] validTopBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            0,
                            OptionalLong.of(100L),
                            OptionalLong.of(bound - 1L),
                            guards(true, SUCCEEDS_V4.scriptHash()),
                            List.of(validSubTxBytes)))
                    .writeEncoded(witnessSet(6, 0, SUCCEEDS_V4))
                    .writeNull());
    DijkstraPhase2.Result okResult =
        DijkstraPhase2.evaluate(
            DijkstraTx.decodeTransaction(validTopBytes, LeiosPrototype.W42),
            utxo(),
            pparams(),
            slotTime,
            12);
    assertTrue(okResult.collected(), () -> okResult.collectErrors().toString());
    assertTrue(okResult.valid());

    // (2) Top-level V4 guard with sub-tx at bound fails collection with tag 17 (SubTxContextError).
    byte[] pastSubTxBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            1, OptionalLong.of(100L), OptionalLong.of(bound), null, List.of()))
                    .writeMapHeader(0)
                    .writeNull());
    byte[] pastSubTopBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            0,
                            OptionalLong.of(100L),
                            OptionalLong.of(bound - 1L),
                            guards(true, SUCCEEDS_V4.scriptHash()),
                            List.of(pastSubTxBytes)))
                    .writeEncoded(witnessSet(6, 0, SUCCEEDS_V4))
                    .writeNull());
    DijkstraPhase2.Result subRefused =
        DijkstraPhase2.evaluate(
            DijkstraTx.decodeTransaction(pastSubTopBytes, LeiosPrototype.W42),
            utxo(),
            pparams(),
            slotTime,
            12);
    assertFalse(subRefused.collected());
    assertEquals(1, subRefused.collectErrors().size());
    assertEquals(
        DijkstraPhase2.CollectFailure.BAD_TRANSLATION,
        subRefused.collectErrors().getFirst().failure());
    assertEquals(OptionalInt.of(17), subRefused.collectErrors().getFirst().contextErrorTag());
    assertTrue(
        subRefused.collectErrors().getFirst().detail().contains("TimeTranslationPastHorizon"),
        subRefused.collectErrors().getFirst().toString());

    // (3) Top-level V4 guard with its own validity bound at bound fails collection with tag 16.
    byte[] pastTopBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            0,
                            OptionalLong.of(100L),
                            OptionalLong.of(bound),
                            guards(true, SUCCEEDS_V4.scriptHash()),
                            List.of()))
                    .writeEncoded(witnessSet(6, 0, SUCCEEDS_V4))
                    .writeNull());
    DijkstraPhase2.Result topRefused =
        DijkstraPhase2.evaluate(
            DijkstraTx.decodeTransaction(pastTopBytes, LeiosPrototype.W42),
            utxo(),
            pparams(),
            slotTime,
            12);
    assertFalse(topRefused.collected());
    assertEquals(1, topRefused.collectErrors().size());
    assertEquals(OptionalInt.of(16), topRefused.collectErrors().getFirst().contextErrorTag());
    assertTrue(
        topRefused.collectErrors().getFirst().detail().startsWith("TimeTranslationPastHorizon"),
        topRefused.collectErrors().getFirst().toString());

    // (4) Block-level is_valid = false transaction with past-horizon validity bound also fails
    // script collection (collected = false, BAD_TRANSLATION tag 16).
    DijkstraTx.DecodedTransaction decodedValid =
        DijkstraTx.decodeTransaction(pastTopBytes, LeiosPrototype.W42);
    DijkstraTx.DecodedTransaction decodedInvalid =
        new DijkstraTx.DecodedTransaction(
            decodedValid.body(),
            decodedValid.witnessSet(),
            decodedValid.rawBody(),
            decodedValid.rawWitnessSet(),
            decodedValid.rawAuxiliaryData(),
            false);
    assertFalse(decodedInvalid.valid());
    DijkstraPhase2.Result invalidRefused =
        DijkstraPhase2.evaluate(decodedInvalid, utxo(), pparams(), slotTime, 12);
    assertFalse(invalidRefused.collected());
    assertEquals(1, invalidRefused.collectErrors().size());
    assertEquals(
        DijkstraPhase2.CollectFailure.BAD_TRANSLATION,
        invalidRefused.collectErrors().getFirst().failure());
    assertEquals(OptionalInt.of(16), invalidRefused.collectErrors().getFirst().contextErrorTag());
    assertTrue(
        invalidRefused.collectErrors().getFirst().detail().startsWith("TimeTranslationPastHorizon"),
        invalidRefused.collectErrors().getFirst().toString());
  }

  /**
   * HC86 (-): a top-level V4 guard whose own validity bound AND whose sub-transaction's bound are
   * both past the horizon. Upstream forces the level's {@code TxInfo} in {@code
   * mkPlutusWithContext} before {@code toPlutusV4Args} reaches the {@code ScriptInfo}'s {@code
   * TopTxInfo} (cardano-ledger {@code 505fa722} {@code Alonzo/Plutus/TxInfo.hs:115-117}, {@code
   * Dijkstra/TxInfo.hs:942-948}), so the top level's tag 16 is reported; bean judged the
   * sub-transactions first and reported tag 17.
   */
  @Test
  void topLevelTxInfoErrorPrecedesTheSubTransactionsOne() {
    SlotTime slotTime = SlotTime.forNetwork("leios", OptionalLong.of(5_000L));
    long bound = slotTime.horizon().endSlot();
    byte[] pastSubTxBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            1, OptionalLong.of(100L), OptionalLong.of(bound), null, List.of()))
                    .writeMapHeader(0)
                    .writeNull());
    byte[] bothPastBytes =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(
                        bodyBytes(
                            0,
                            OptionalLong.of(100L),
                            OptionalLong.of(bound),
                            guards(true, SUCCEEDS_V4.scriptHash()),
                            List.of(pastSubTxBytes)))
                    .writeEncoded(witnessSet(6, 0, SUCCEEDS_V4))
                    .writeNull());
    DijkstraPhase2.Result refused =
        DijkstraPhase2.evaluate(
            DijkstraTx.decodeTransaction(bothPastBytes, LeiosPrototype.W42),
            utxo(),
            pparams(),
            slotTime,
            12);
    assertFalse(refused.collected());
    assertEquals(1, refused.collectErrors().size());
    assertEquals(OptionalInt.of(16), refused.collectErrors().getFirst().contextErrorTag());
    assertTrue(
        refused.collectErrors().getFirst().detail().startsWith("TimeTranslationPastHorizon"),
        refused.collectErrors().getFirst().toString());
  }

  /**
   * (X67-UNWIRED, W4-X-2, W4-S304-2) {@link Mempool#admit(byte[])} with {@link DijkstraTxAdmission}
   * derives {@link ForecastHorizon#forMempool} from {@code currentSlot} when wired with {@code
   * SlotTime.forNetwork("leios")} (carrying no explicit horizon), rejecting a Plutus V4 guarded
   * transaction at {@code invalidHereafter == endSlot} with {@code BadTranslation([16, [8, [8, [7,
   * text]]]])} and admitting {@code endSlot - 1} (and admitting {@code endSlot} once {@code
   * currentSlot} advances across the safe-zone threshold).
   */
  @Test
  void dijkstraMempoolAdmitDerivesHorizonFromCurrentSlot() {
    byte[] seed = filled(32, 0x21);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] keyHash = Blake2b.hash224(vkey);
    Map<Transaction.Input, UtxoEntry> baseUtxo = new HashMap<>();
    baseUtxo.put(
        new Transaction.Input(TXID_1, 0),
        new UtxoEntry(
            5_000_000L,
            Credential.keyHash(keyHash),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            null,
            0));

    // At currentSlot = 5,000 on leios (epochSize=21,600, safeFromTip=6,480):
    // nextTip = 5,001, hiSlot = 11,481 -> horizon endSlot = 21,600.
    long bound = 21_600L;
    byte[] validTxCbor = signedW42GuardTx(seed, vkey, 100L, bound - 1L);
    byte[] pastTxCbor = signedW42GuardTx(seed, vkey, 100L, bound);

    TxLevelProjection.resetForTesting();
    try {
      TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
      Mempool mempool = new Mempool(new HashMap<>(baseUtxo), pparams(), -1, 1_000_000L);
      mempool.setDijkstraTip(() -> true);
      mempool.setTxAdmissionSeam(DijkstraTxAdmission.of(LeiosPrototype.W42));
      mempool.setFullValidation(
          new HashMap<>(baseUtxo), pparams(), -1, SlotTime.forNetwork("leios"));
      mempool.setCurrentSlot(5_000L);

      Mempool.Rejected rejected =
          assertInstanceOf(Mempool.Rejected.class, mempool.admit(pastTxCbor));
      ConwayApplyTxErr.BadTranslation bt =
          assertInstanceOf(
              ConwayApplyTxErr.BadTranslation.class, rejected.structured().orElseThrow());
      String expectedDetail =
          ForecastHorizon.forMempool(ForecastHorizon.EraParams.LEIOS, OptionalLong.of(5_000L))
              .pastHorizonDetail(bound);
      byte[] expectedWire =
          encoded(
              w ->
                  w.writeArrayHeader(2)
                      .writeUInt(16)
                      .writeArrayHeader(2)
                      .writeUInt(8)
                      .writeArrayHeader(2)
                      .writeUInt(8)
                      .writeArrayHeader(2)
                      .writeUInt(7)
                      .writeText(expectedDetail));
      assertArrayEquals(expectedWire, bt.contextError());

      assertInstanceOf(Mempool.Accepted.class, mempool.admit(validTxCbor));

      // Advance currentSlot to 16,000 (nextTip 16,001 + 6,480 = 22,481 -> horizon 43,200):
      // pastTxCbor (invalidHereafter = 21,600) is now within the horizon and admitted.
      Mempool advancedPool = new Mempool(new HashMap<>(baseUtxo), pparams(), -1, 1_000_000L);
      advancedPool.setDijkstraTip(() -> true);
      advancedPool.setTxAdmissionSeam(DijkstraTxAdmission.of(LeiosPrototype.W42));
      advancedPool.setFullValidation(
          new HashMap<>(baseUtxo), pparams(), -1, SlotTime.forNetwork("leios"));
      advancedPool.setCurrentSlot(16_000L);
      assertInstanceOf(Mempool.Accepted.class, advancedPool.admit(pastTxCbor));
    } finally {
      TxLevelProjection.resetForTesting();
    }
  }

  private static byte[] signedW42GuardTx(
      byte[] seed, byte[] vkey, long invalidBefore, long invalidHereafter) {
    byte[] redeemersCbor = redeemers(6, 0);
    Map<WitnessSet.PlutusScript.Language, long[]> views =
        new EnumMap<>(WitnessSet.PlutusScript.Language.class);
    views.put(
        WitnessSet.PlutusScript.Language.V4,
        pparams().costModels().forLanguage(CostModels.PLUTUS_V4).orElseThrow());
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(redeemersCbor, null, ScriptIntegrity.languageViews(views))
            .orElseThrow();
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    System.arraycopy(KH_B, 0, outAddr, 1, 28);
    Map<Integer, byte[]> body = new HashMap<>();
    body.put(0, inputs(0));
    body.put(
        1,
        encoded(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(outAddr)
                    .writeUInt(1)
                    .writeUInt(4_800_000L)));
    body.put(2, encoded(w -> w.writeUInt(200_000L)));
    body.put(3, encoded(w -> w.writeUInt(invalidHereafter)));
    body.put(8, encoded(w -> w.writeUInt(invalidBefore)));
    body.put(11, encoded(w -> w.writeBytes(sdh)));
    body.put(13, inputs(0));
    body.put(14, guards(true, SUCCEEDS_V4.scriptHash()));
    byte[] rawBody = map(body);
    byte[] txId = Blake2b.hash256(rawBody);
    byte[] sig = Ed25519.sign(seed, txId);
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(
        0,
        encoded(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(vkey)
                    .writeBytes(sig)));
    ws.put(5, redeemersCbor);
    ws.put(8, scripts(SUCCEEDS_V4));
    return encoded(
        w -> w.writeArrayHeader(3).writeEncoded(rawBody).writeEncoded(map(ws)).writeNull());
  }
}
