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
 * P1, at the accounting fold: the fold crosses the boundary that enacts a parameter change whose
 * ratios are written as tag 30 over an indefinite-length list, and stages the rates the ledger
 * read.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}): a bounded ratio is {@code assertTag 30} and then
 * a list in either length form of exactly two terms, at every decoder version: {@code
 * Plain.decodeRationalWithTag} below 12 ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403, :419-428}; {@code
 * decodeCollectionWithLen decodeListLenOrIndef}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}) and {@code
 * decodeIntegralRational} from 12 ({@code decodeList}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}). The ENACT
 * rule applies the update ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}). {@code
 * cardano-ledger-conway-1.22.1.0} has the {@code Plain} decoder at every decoder version ({@code
 * BaseTypes.hs:380-387, :389-393}; {@code Plain.hs:159-168}; {@code Enact.hs:89-91}).
 *
 * <p>The update values are hand-built CBOR; the fold is {@link EnactedUpdateFold}.
 */
final class Regression_p1_fold_enacts_a_ratio_as_an_indefinite_list {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /**
   * The failing half. {@code {8: 300, 9: 30([_ 1, 2]), 10: 30([_ 1, 200]), 11: 30([_ 1, 4]), 29:
   * 40}}. Before the fix the fold failed at the enacting boundary, reading those rates back from
   * the array the update had been copied into, and at every boundary after it.
   */
  @Test
  void theFoldStagesRewardRatiosWrittenAsIndefiniteLists() {
    EnactedUpdateFold fold = EnactedUpdateFold.throughBabbage();

    long entered =
        fold.enact(
            hex(
                "a5 08 19012c"
                    + " 09 d81e 9f 01 02 ff"
                    + " 0a d81e 9f 01 18c8 ff"
                    + " 0b d81e 9f 01 04 ff"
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
   * The valid neighbour: the update itself as an indefinite-length map whose ratios are definite
   * lists ({@code {_ 8: 300, 10: 30([1, 200]), 11: 30([1, 4]), 29: 40}}) is enacted and staged,
   * before and after. The pledge influence it does not set stays the genesis {@code 3 % 10}.
   */
  @Test
  void anIndefiniteUpdateMapOfDefiniteRatiosIsEnactedAsBefore() {
    EnactedUpdateFold fold = EnactedUpdateFold.throughBabbage();

    long entered = fold.enact(hex("bf 08 19012c 0a d81e 82 01 18c8 0b d81e 82 01 04 181d 1828 ff"));

    RewardParams staged = fold.ledger().stagedRewardParams().get(entered);
    assertEquals(Ratio.of(3, 10), staged.a0());
    assertEquals(Ratio.of(1, 200), staged.rho());
    assertEquals(Ratio.of(1, 4), staged.tau());
    assertEquals(300L, staged.nOpt());
    fold.apply(entered + 1);
    fold.apply(entered + 3);
  }
}
