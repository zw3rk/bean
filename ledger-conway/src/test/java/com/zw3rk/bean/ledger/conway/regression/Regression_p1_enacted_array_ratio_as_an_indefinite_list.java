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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * P1: a ratio the ledger accepted as tag 30 over an indefinite-length list is read as the same
 * value from the served protocol-parameter array an enacted update is copied into; a pair without
 * the tag stays refused.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}). The pool pledge influence, the expansion rate,
 * the treasury growth rate, the two prices and the reference script cost are bounded ratios ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:664-668, :678, :708}; {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295}). Below decoder version 12 the
 * decoder is {@code Plain.decodeRationalWithTag} then {@code boundRational} ({@code
 * BaseTypes.hs:396-403, :419-428}): {@code assertTag 30}, which fails when the next item is not a
 * tag or is another tag ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/ Plain.hs:161,
 * :180-188}), then {@code decodeCollectionWithLen decodeListLenOrIndef}, which takes the list in
 * either length form ({@code Plain.hs:162}), then exactly the two terms {@code [n, d]} ({@code
 * :163-167}). From decoder version 12 the pin reads {@code assertTag 30} and {@code decodeList},
 * again either length form ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}). So {@code
 * 30([_ 1, 2])} is one half at every version and {@code [1, 2]} is not a bounded ratio at any. The
 * ledger applies the whole update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}).
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0} has the {@code Plain} decoder at every decoder version
 * ({@code BaseTypes.hs:380-387, :389-393}; {@code Plain.hs:159-168, :180-188}; {@code
 * Enact.hs:89-91}).
 *
 * <p>bean copies an enacted update's value into the served array byte for byte ({@code
 * Enact.applyParameterChange}), so that array holds the list form the proposal used. Inputs are
 * hand-built CBOR.
 */
final class Regression_p1_enacted_array_ratio_as_an_indefinite_list {

  /** {@code 30([1, 2])}, the definite list. */
  private static final String HALF = "d81e 82 01 02";

  /** {@code 30([_ 1, 2])}: the same pair in an indefinite-length list. */
  private static final String HALF_INDEFINITE = "d81e 9f 01 02 ff";

  /** {@code 30([_ 1, 200])}. */
  private static final String ONE_IN_200_INDEFINITE = "d81e 9f 01 18c8 ff";

  /** {@code 30([_ 1, 4])}. */
  private static final String QUARTER_INDEFINITE = "d81e 9f 01 04 ff";

  private static final RewardParams SIGMAS_OWN =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 150);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  /**
   * A served protocol-parameter array of {@code fields} fields (31 in Conway, 33 with the two
   * Dijkstra reference script sizes) whose ratio slots hold the given items: 9 the pool pledge
   * influence, 10 the expansion rate, 11 the treasury growth rate, 16 the two prices, 30 the
   * reference script cost. {@code n_opt} (8) is 500; every other slot is a value of its type.
   */
  private static byte[] served(
      int fields, String a0, String rho, String tau, String prices, String refCost) {
    CborWriter w = new CborWriter().writeArrayHeader(fields);
    for (int i = 0; i < fields; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500);
        case 9 -> w.writeEncoded(hex(a0));
        case 10 -> w.writeEncoded(hex(rho));
        case 11 -> w.writeEncoded(hex(tau));
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol version
        case 15 -> w.writeMapHeader(0); // cost models
        case 16 -> w.writeEncoded(hex(prices));
        case 17, 18 -> w.writeArrayHeader(2).writeUInt(1).writeUInt(2); // execution units
        case 30 -> w.writeEncoded(hex(refCost));
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static byte[] servedRewardRatios(String a0, String rho, String tau) {
    return served(31, a0, rho, tau, "82" + HALF + HALF, HALF);
  }

  /**
   * The failing half, the reward ratios. Before the fix the array reader took the two terms and
   * left the break of the list unread, so the ratio after it did not read: the accounting fold
   * could not stage the enacted rates and the enact sink kept the previous ones.
   */
  @Test
  void theRewardRatiosOfAnEnactedArrayAreReadFromIndefiniteLists() {
    RewardParams read =
        SnapshotLoader.rewardParamsFromArray(
            servedRewardRatios(HALF_INDEFINITE, ONE_IN_200_INDEFINITE, QUARTER_INDEFINITE));

    assertEquals(new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500), read);
  }

  /**
   * The failing half, the neighbouring ratios of the same array: the prices {@code [30([_ 1, 2]),
   * 30([_ 3, 1000])]} and the reference script cost {@code 30([_ 15, 1])}. In the Dijkstra array
   * the two fields after that cost are read in place.
   */
  @Test
  void thePricesAndTheReferenceScriptCostOfAnEnactedArrayAreReadFromIndefiniteLists() {
    ProtocolParams read =
        SnapshotLoader.protocolParamsFromArray(
            served(
                33,
                HALF,
                HALF,
                HALF,
                "82" + HALF_INDEFINITE + "d81e 9f 03 1903e8 ff",
                "d81e 9f 0f 01 ff"));

    assertEquals(Ratio.of(1, 2), read.priceMem());
    assertEquals(Ratio.of(3, 1000), read.priceSteps());
    assertEquals(Ratio.of(15, 1), read.minFeeRefScriptCostPerByte());
    assertEquals(1L, read.maxTxExUnitsMem(), "the field after the prices");
    assertEquals(31L, read.maxRefScriptSizePerBlock(), "the field after the reference script cost");
    assertEquals(32L, read.maxRefScriptSizePerTx(), "and the one after that");
  }

  /**
   * The valid neighbours, read the same before and after: every ratio in a definite list, and an
   * indefinite list in the one slot the earlier reader happened to stop at (the treasury growth
   * rate is the last item the reward reader takes, so its unread break harmed nothing).
   */
  @Test
  void aRatioInADefiniteListIsReadAsBefore() {
    assertEquals(
        new RewardParams(Ratio.of(1, 2), Ratio.of(1, 2), Ratio.of(1, 2), 500),
        SnapshotLoader.rewardParamsFromArray(servedRewardRatios(HALF, HALF, HALF)));
    assertEquals(
        new RewardParams(Ratio.of(1, 2), Ratio.of(1, 4), Ratio.of(1, 2), 500),
        SnapshotLoader.rewardParamsFromArray(servedRewardRatios(HALF, HALF, QUARTER_INDEFINITE)));
    ProtocolParams read =
        SnapshotLoader.protocolParamsFromArray(
            served(33, HALF, HALF, HALF, "82" + HALF + "d81e 82 03 1903e8", "d81e 82 0f 01"));
    assertEquals(Ratio.of(3, 1000), read.priceSteps());
    assertEquals(Ratio.of(15, 1), read.minFeeRefScriptCostPerByte());
    assertEquals(32L, read.maxRefScriptSizePerTx());
  }

  /**
   * What stays refused, before and after: a pair without tag 30 in either list form ({@code
   * assertTag 30}, {@code Plain.hs:161, :180-188}: the entry's tagless ratio is not one the ledger
   * accepts, so no enacted update holds it), and an indefinite list of one term or of three ({@code
   * DecoderErrorSizeMismatch "Rational" 2}, {@code Plain.hs:167}).
   */
  @Test
  void aPairWithoutTheTagOrAListOfAnotherLengthStaysRefused() {
    for (String refused :
        List.of("82 01 02", "9f 01 02 ff", "d81e 9f 01 ff", "d81e 9f 01 02 03 ff")) {
      assertThrows(
          RuntimeException.class,
          () -> SnapshotLoader.rewardParamsFromArray(servedRewardRatios(refused, HALF, HALF)),
          refused);
    }
  }

  /**
   * The same update on σ's own path, which reads the update map and not the array: {@code {8: 300,
   * 9: 30([_ 1, 2]), 10: 30([_ 1, 200]), 11: 30([_ 1, 4]), 29: 7}}. All three rates are read from
   * their indefinite lists, with the keys beside them.
   */
  @Test
  void theUpdateMapReaderReadsEveryRateFromAnIndefiniteList() {
    assertEquals(
        new EnactedParamUpdate(
            OptionalLong.of(300),
            Optional.of(Ratio.of(1, 2)),
            Optional.of(Ratio.of(1, 200)),
            Optional.of(Ratio.of(1, 4)),
            OptionalLong.of(7)),
        EnactedParamUpdate.decode(update()));
  }

  /**
   * σ applies that update whole: the three rates are staged for the epoch it is enacted for and the
   * lifetime the same map sets is adopted ({@code Enact.hs:89-91} applies every field of the
   * update).
   */
  @Test
  void sigmaAppliesAnEnactedUpdateOfIndefiniteRatiosWithTheKeysBesideThem() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(SIGMAS_OWN);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    s.beginBlock(point(1));
    s.applyEnactedParameterUpdates(5, List.of(update()));
    s.commitBlock();

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 300)),
        s.snapshot().stagedRewardParams());
    assertEquals(7L, s.govActionLifetime(), "the other key of the same update is applied");
  }

  /**
   * σ's reader refuses the tagless pair as the array reader does: {@code {9: [1, 2], 29: 7}} is not
   * an update the ledger decodes, and nothing of it is applied.
   */
  @Test
  void sigmaAppliesNothingOfAnUpdateWhoseRatioHasNoTag() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(SIGMAS_OWN);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    s.beginBlock(point(1));
    s.applyEnactedParameterUpdates(5, List.of(hex("a2 09 82 01 02 181d 07")));
    s.commitBlock();

    assertEquals(Map.of(), s.snapshot().stagedRewardParams());
    assertEquals(100L, s.govActionLifetime());
  }

  private static byte[] update() {
    return hex(
        "a5 08 19012c"
            + " 09"
            + HALF_INDEFINITE
            + " 0a"
            + ONE_IN_200_INDEFINITE
            + " 0b"
            + QUARTER_INDEFINITE
            + " 181d 07");
  }
}
