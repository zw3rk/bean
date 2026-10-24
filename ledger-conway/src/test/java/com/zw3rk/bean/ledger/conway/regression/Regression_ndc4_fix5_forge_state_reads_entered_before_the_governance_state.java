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

import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.NEXT_EPOCH_SLOT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.payment;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.seated;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (R3): the forge reads the RATIFY entered epoch FIRST, then the governance state, then
 * the ledger epoch. RATIFY prunes the proposal set and only then publishes the epoch, so a
 * governance state read after the prune pairs with an entered epoch at least as new, and one read
 * before it pairs with an older value the forge detects. The ledger epoch stays last (NDC-B18 fix4
 * m1): the snapshot it describes is at least that new.
 */
final class Regression_ndc4_fix5_forge_state_reads_entered_before_the_governance_state {

  /** (+/-) The order of the three reads is entered, governance, ledger. */
  @Test
  void theEnteredEpochIsReadBeforeTheGovernanceStateAndTheLedgerEpochLast() {
    Mempool mempool = Ndc5BoundaryFixture.mempool(seated(), input(1));
    List<String> reads = new ArrayList<>();
    mempool.setGovStateSource(
        () -> {
          reads.add("gov");
          return Ndc4CommitteeFixture.gov();
        });
    mempool.setRatifyEnteredEpochSource(
        () -> {
          reads.add("entered");
          return 5L;
        });
    mempool.setLedgerEpochSource(
        () -> {
          reads.add("ledger");
          return 5L;
        });
    mempool.add(held(payment(1, input(1))));
    reads.clear();

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);

    assertEquals(5L, state.ratifyEnteredEpoch());
    assertEquals(List.of("entered", "gov", "ledger"), reads);
  }
}
