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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A2, at the enact sink: {@link LedgerStateTracker#stageEnactedRewardParams} stages the reward
 * ratios of an enacted array when the update wrote them with negative terms or bignums.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}): below decoder version 12 a bounded ratio is
 * {@code Plain.decodeRationalWithTag} then {@code boundRational} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403, :419-428}); its terms are
 * {@code decodeInteger} and its value is {@code n % d} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}), so {@code 30([-1, -2])}
 * and a pair of bignums are the reduced non-negative ratio, kept when its terms are within {@code
 * Word64} and it lies in the interval of its type ({@code BaseTypes.hs:349-361, :366-379}). The
 * ENACT rule applies the update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder at every decoder version ({@code
 * BaseTypes.hs:380-387, :389-393, :333-345}; {@code Plain.hs:159-168}; {@code Enact.hs:89-91}).
 *
 * <p>The array is hand-built CBOR: an enacted update's value is in it byte for byte.
 */
final class Regression_a2_enact_sink_stages_a_ratio_of_negative_or_bignum_terms {

  private static final RewardParams BOOT =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);

  /**
   * A served Conway protocol-parameter array of 31 fields with {@code n_opt} 500 and the given
   * items in slots 9 (pool pledge influence), 10 (expansion rate) and 11 (treasury growth rate).
   */
  private static byte[] served(String a0, String rho, String tau) {
    HexFormat hex = HexFormat.of();
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500);
        case 9 -> w.writeEncoded(hex.parseHex(a0));
        case 10 -> w.writeEncoded(hex.parseHex(rho));
        case 11 -> w.writeEncoded(hex.parseHex(tau));
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static LedgerState sigma() {
    LedgerState state = new LedgerState();
    state.seedRewardParams(BOOT);
    return state;
  }

  /**
   * The failing half. {@code 30([-1, -2])} is {@code 1 % 2}, {@code 30([2(h'01'), 2(h'c8')])} is
   * {@code 1 % 200} and {@code 30([3(h'00'), 3(h'03')])} is {@code (-1) % (-4) = 1 % 4}. Before the
   * fix the sink could not read them and σ kept the previous rates.
   */
  @Test
  void theSinkStagesRatiosWrittenWithNegativeTermsOrBignums() {
    LedgerState state = sigma();
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    tracker.stageEnactedRewardParams(
        5L, served("d81e822021", "d81e82c24101c241c8", "d81e82c34100c34103"));

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500)),
        state.snapshot().stagedRewardParams());
  }

  /** The valid neighbour: the same rates in the canonical spelling, staged before and after. */
  @Test
  void theSinkStagesRatiosOfUnsignedTermsAsBefore() {
    LedgerState state = sigma();
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    tracker.stageEnactedRewardParams(5L, served("d81e820102", "d81e820118c8", "d81e820104"));

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500)),
        state.snapshot().stagedRewardParams());
  }

  /**
   * The bound that stays: a rate below zero ({@code 30([-1, 2])}; {@code boundRational} gives
   * {@code Nothing}, {@code BaseTypes.hs:355}) is not staged, before and after, and σ keeps the
   * rates it has.
   */
  @Test
  void theSinkStagesNothingForARatioBelowZero() {
    LedgerState state = sigma();
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    tracker.stageEnactedRewardParams(5L, served("d81e820102", "d81e822002", "d81e820104"));

    assertEquals(Map.of(), state.snapshot().stagedRewardParams());
  }
}
