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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * ZD137: {@code ProposalCantFollow.prevAction} is a {@code StrictMaybe} that is {@code null} when
 * the hard-fork initiation names no previous action, which is reachable. The record exposes the
 * absence through {@link LedgerApplyTxErrorDecoder.ProposalCantFollow#previousAction()} so a
 * consumer need not null-check a plain component.
 */
final class Regression_zd137_proposal_cant_follow_prev_action {

  @Test
  void noPreviousActionIsAnEmptyOptionalNotANullDereference() {
    LedgerApplyTxErrorDecoder.ProposalCantFollow none =
        new LedgerApplyTxErrorDecoder.ProposalCantFollow(null, 11, 0, 10, 0);
    assertTrue(none.previousAction().isEmpty());
  }

  @Test
  void aPreviousActionIsPresent() {
    LedgerTransactionProjection.Input prev =
        new LedgerTransactionProjection.Input(new byte[32], 3);
    LedgerApplyTxErrorDecoder.ProposalCantFollow some =
        new LedgerApplyTxErrorDecoder.ProposalCantFollow(prev, 11, 0, 10, 0);
    assertEquals(3, some.previousAction().orElseThrow().index());
  }
}
