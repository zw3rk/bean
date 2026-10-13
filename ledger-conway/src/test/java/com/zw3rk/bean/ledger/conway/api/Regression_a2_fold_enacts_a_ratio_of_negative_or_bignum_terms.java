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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.HexFormat;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A2, at the accounting fold: the fold crosses the boundary that enacts a parameter change whose
 * ratios are written with negative terms or bignums, and stages the rates the ledger read.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}): below decoder version 12 a bounded ratio is
 * {@code Plain.decodeRationalWithTag} then {@code boundRational} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403, :419-428}); its terms are
 * {@code decodeInteger} and its value is {@code n % d} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}), so {@code 30([-1, -2])}
 * and a pair of bignums are the reduced non-negative ratio, which {@code boundRational} keeps when
 * its terms are within {@code Word64} and it lies in the interval of its type ({@code
 * BaseTypes.hs:349-361, :366-379}). The ENACT rule applies the update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}) and the reward update of a
 * later epoch pays from the parameters then in force ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:121-125}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder at every decoder version ({@code
 * BaseTypes.hs:380-387, :389-393, :333-345}; {@code Plain.hs:159-168}; {@code Enact.hs:89-91}).
 *
 * <p>The update values are hand-built CBOR; the fold is {@link EnactedUpdateFold}. Its translated
 * Conway array has 30 fields, one short of the length from which the prices are read, so the prices
 * of an enacted array are covered at the reader ({@code
 * Regression_a2_enacted_array_ratio_of_negative_or_bignum_terms}).
 */
final class Regression_a2_fold_enacts_a_ratio_of_negative_or_bignum_terms {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /**
   * The failing half, the reward ratios. {@code {8: 300, 9: 30([-1, -2]), 10: 30([2(h'01'),
   * 2(h'c8')]), 11: 30([3(h'00'), 3(h'03')]), 29: 40}}: pledge influence {@code 1 % 2}, expansion
   * rate {@code 1 % 200}, treasury growth rate {@code (-1) % (-4) = 1 % 4}. Before the fix the fold
   * failed at the enacting boundary, reading those rates back from the array the update had been
   * copied into, and at every boundary after it.
   */
  @Test
  void theFoldStagesRewardRatiosWrittenWithNegativeTermsOrBignums() {
    EnactedUpdateFold fold = EnactedUpdateFold.throughBabbage();

    long entered =
        fold.enact(
            hex(
                "a5 08 19012c"
                    + " 09 d81e 82 20 21"
                    + " 0a d81e 82 c24101 c241c8"
                    + " 0b d81e 82 c34100 c34103"
                    + " 181d 1828"));

    RewardParams staged = fold.ledger().stagedRewardParams().get(entered);
    assertEquals(Ratio.of(1, 2), staged.a0(), "pledge influence, in force from the epoch entered");
    assertEquals(Ratio.of(1, 200), staged.rho(), "expansion rate");
    assertEquals(Ratio.of(1, 4), staged.tau(), "treasury growth rate");
    assertEquals(300L, staged.nOpt(), "and the unsigned key of the same update");
    assertEquals(OptionalLong.of(300L), fold.provider.protocol().orElseThrow().optimalPoolCount());

    // The boundaries after it read the same array again, and the reward update pays from it.
    fold.apply(entered + 1);
    fold.apply(entered + 3);
    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(fold.identity, fold.provider.checkpoint());
    assertEquals(fold.provider.protocol(), restored.protocol(), "and a checkpoint restores");
  }

  /**
   * The valid neighbour: the same update in the canonical spelling ({@code 30([1, 2])}, {@code
   * 30([1, 200])}, {@code 30([1, 4])}) is enacted and staged, before and after.
   */
  @Test
  void theSameUpdateOfUnsignedTermsIsEnactedAsBefore() {
    EnactedUpdateFold fold = EnactedUpdateFold.throughBabbage();

    long entered =
        fold.enact(
            hex(
                "a5 08 19012c"
                    + " 09 d81e 82 01 02"
                    + " 0a d81e 82 01 18c8"
                    + " 0b d81e 82 01 04"
                    + " 181d 1828"));

    RewardParams staged = fold.ledger().stagedRewardParams().get(entered);
    assertEquals(Ratio.of(1, 2), staged.a0());
    assertEquals(Ratio.of(1, 200), staged.rho());
    assertEquals(Ratio.of(1, 4), staged.tau());
    assertEquals(300L, staged.nOpt());
    assertEquals(OptionalLong.of(300L), fold.provider.protocol().orElseThrow().optimalPoolCount());
    fold.apply(entered + 1);
    fold.apply(entered + 3);
  }
}
