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

import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import com.zw3rk.bean.ledger.conway.PreConwayStateFixture;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;

/**
 * Test fixture: the accounting provider's pre-Conway fold of a network that names its genesis keys,
 * and the fold of an update those keys' delegates signed. The api-package half of {@link
 * PreConwayStateFixture}, with the same genesis keys and delegates.
 *
 * <p>The fold does not read the genesis keys yet (defect T6): the tests name them here so that they
 * keep folding the same updates once it judges an update by them.
 */
final class PreConwayFoldFixture {

  private PreConwayFoldFixture() {}

  /** {@link LedgerAccountingPreConwayState#seed} for a network whose genesis keys are these. */
  static LedgerAccountingPreConwayState seed(
      byte[] shelleyArray,
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      LedgerAccountingPreConwayState.EpochSchedule epochSchedule,
      String... genesisKeys) {
    if (genesisKeys.length > PreConwayStateFixture.MAX_GENESIS_KEYS) {
      throw new IllegalArgumentException("too many genesis keys");
    }
    return LedgerAccountingPreConwayState.seed(
        shelleyArray,
        securityParam,
        activeSlotCoeff,
        updateQuorum,
        alonzoParams,
        conwayParams,
        epochSchedule);
  }

  /**
   * {@link LedgerAccountingPreConwayState#collect} of {@code update}, as the update of a
   * transaction every delegate of the fixture signed.
   */
  static void collect(
      LedgerAccountingPreConwayState fold, Update update, long blockSlot, long currentEpoch) {
    fold.collect(update, blockSlot, currentEpoch);
  }
}
