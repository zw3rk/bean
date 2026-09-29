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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS39. The decision log records from inside the LIVE trackers' folds. It serves only the settled
 * checkpointer, which is an optimisation: whatever it cannot record must cost the checkpoint (the
 * log taints, no further checkpoint is written), never the live fold. A throw there would roll back
 * σ's frame and fail a block the network accepted.
 */
final class Regression_ws39_decision_log_never_fails_the_live_fold {

  private static final LedgerPoint P = new LedgerPoint(10, new byte[32]);

  @Test
  void aDecisionItCannotRecordTaintsInsteadOfThrowingIntoTheFold() {
    RatifyDecisionLog log = new RatifyDecisionLog();
    List<GovActionId> withNull = Arrays.asList((GovActionId) null);
    BlockSink live = log.bracket(sink(() -> log.sigmaDepositReturns(P, 1L, withNull, List.of())));

    assertDoesNotThrow(() -> live.applyBlock(P, new byte[0]));
    assertTrue(log.taint().isPresent(), "the settled side is told it cannot vouch for parity");
  }

  @Test
  void aDecisionOutsideAnyBlockTaints() {
    RatifyDecisionLog log = new RatifyDecisionLog();
    assertFalse(log.taint().isPresent());

    assertDoesNotThrow(() -> log.govMajor(P, 10));
    assertTrue(log.taint().isPresent(), "a decision the log cannot place in a block");
  }

  private static BlockSink sink(Runnable onApply) {
    return new BlockSink() {
      @Override
      public void applyBlock(LedgerPoint point, byte[] rawBlock) {
        onApply.run();
      }

      @Override
      public void rollbackTo(LedgerPoint point) {}
    };
  }
}
