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

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Preview epoch 1431 snapshot (Mithril immutable 28640, slot 123724741, 59 slots before the
 * boundary). Measured from that snapshot's CBOR:
 *
 * <ul>
 *   <li>{@code ssFee} = 1_631_259_031 (the reward update's fee input; {@code nesRu.deltaF})
 *   <li>{@code utxosFees} = 3_356_369_933 (ssFee plus 1_725_110_902 accrued so far in epoch 1431)
 * </ul>
 *
 * Koios preview, the two accounts the soak withdrew. {@code nesRu} on this snapshot matches both
 * (the boundary into 1432). The shortfalls are the <em>next</em> credits, which consume the fee
 * snapshot frozen at that boundary:
 *
 * <ul>
 *   <li>member {@code 8fab5f50…6b}, spendable epoch 1433: chain 5_110_310, bean held 5_108_859
 *       (short 1_451)
 *   <li>leader {@code bc636ae4…61}, spendable epoch 1433: chain 724_993_105, bean held 724_951_428
 *       (short 41_677)
 *   <li>same accounts, spendable epoch 1434: short 4 and 84
 * </ul>
 *
 * Upstream ({@code a8202cd7f3}, {@code IncrementalStake.hs:126}) subtracts {@code ssFee} from the
 * live pot. The remainder is this epoch's fees and is what the next SNAP freezes. Seeding the live
 * pot as {@code ssFee} leaves 0.
 */
class Regression_preview_e1431_live_fee_pot {

  /** Preview e1431 {@code ssFee} (also {@code nesRu} fee consumption). */
  private static final long SS_FEE = 1_631_259_031L;

  /** Preview e1431 {@code utxosFees}. */
  private static final long UTXOS_FEES = 3_356_369_933L;

  /** Fees of epoch 1431 already in the pot at the snapshot: {@code utxosFees - ssFee}. */
  private static final long EPOCH_1431_FEES_SO_FAR = 1_725_110_902L;

  @Test
  void nesRuDebitLeavesTheEpochFeesInTheLivePot() {
    LedgerState ledger = new LedgerState();
    ledger.seedPots(new Pots(7_140_658_249_469_212L, 7_557_050_391_050_692L, SS_FEE));
    ledger.seedLiveFeePot(UTXOS_FEES);

    assertEquals(SS_FEE, ledger.rewardFeeSnapshot(), "the reward update still consumes ssFee");
    assertEquals(UTXOS_FEES, ledger.pots().orElseThrow().fees(), "the live pot is utxosFees");

    ledger.applyRewardUpdate(new RewardsCalculator.Result(Map.of(), 0L, 0L, SS_FEE, Map.of()));

    assertEquals(
        EPOCH_1431_FEES_SO_FAR,
        ledger.pots().orElseThrow().fees(),
        "subtracting ssFee must leave the fees accrued since the last boundary");
  }
}
