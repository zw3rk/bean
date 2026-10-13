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
 * P1, at the enact sink: {@link LedgerStateTracker#stageEnactedRewardParams} stages the reward
 * ratios of an enacted array when the update wrote them as tag 30 over an indefinite-length list; a
 * pair without the tag is still not staged.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}): a bounded ratio is {@code assertTag 30} and then
 * a list in either length form of exactly two terms, at every decoder version: {@code
 * Plain.decodeRationalWithTag} below 12 ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403, :419-428}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168, :180-188}) and {@code
 * decodeIntegralRational} from 12 ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}). The ENACT
 * rule applies the update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}). {@code
 * cardano-ledger-conway-1.22.1.0} has the {@code Plain} decoder at every decoder version ({@code
 * BaseTypes.hs:380-387, :389-393}; {@code Plain.hs:159-168, :180-188}; {@code Enact.hs:89-91}).
 *
 * <p>The array is hand-built CBOR: an enacted update's value is in it byte for byte.
 */
final class Regression_p1_enact_sink_stages_a_ratio_as_an_indefinite_list {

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
   * The failing half: {@code 30([_ 1, 2])}, {@code 30([_ 1, 200])} and {@code 30([_ 1, 4])}. Before
   * the fix the sink could not read past the first of them and σ kept the previous rates.
   */
  @Test
  void theSinkStagesRatiosWrittenAsIndefiniteLists() {
    LedgerState state = sigma();
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    tracker.stageEnactedRewardParams(5L, served("d81e9f0102ff", "d81e9f0118c8ff", "d81e9f0104ff"));

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500)),
        state.snapshot().stagedRewardParams());
  }

  /** The valid neighbour: the same rates in definite lists, staged before and after. */
  @Test
  void theSinkStagesRatiosInDefiniteListsAsBefore() {
    LedgerState state = sigma();
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

    tracker.stageEnactedRewardParams(5L, served("d81e820102", "d81e820118c8", "d81e820104"));

    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 200), Ratio.of(1, 4), Ratio.of(1, 2), 500)),
        state.snapshot().stagedRewardParams());
  }

  /**
   * What stays refused: a pair without tag 30, in either list form ({@code assertTag 30}, {@code
   * Plain.hs:161, :180-188}), is not staged, before and after, and σ keeps the rates it has.
   */
  @Test
  void theSinkStagesNothingForAPairWithoutTheTag() {
    for (String tagless : new String[] {"820102", "9f0102ff"}) {
      LedgerState state = sigma();
      LedgerStateTracker tracker =
          new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));

      tracker.stageEnactedRewardParams(5L, served(tagless, "d81e820118c8", "d81e820104"));

      assertEquals(Map.of(), state.snapshot().stagedRewardParams(), tagless);
    }
  }
}
