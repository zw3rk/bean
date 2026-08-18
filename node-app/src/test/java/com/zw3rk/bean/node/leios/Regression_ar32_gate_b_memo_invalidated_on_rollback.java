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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.EbFoldingBlockSink;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-32 — a memoised Gate B verdict must not survive a rollback past the point it was
 * computed at.
 *
 * <p>The memo is keyed by EB hash alone, so nothing in the key ties a verdict to the UTxO base it
 * was computed against, and the only eviction was slot age. A rollback-and-re-advance re-presenting
 * the same EB was therefore served the pre-reorg answer — harmless under MONITOR (the shipped
 * default), a park-bypass under ENFORCE on a net with documented equal-height races.
 */
final class Regression_ar32_gate_b_memo_invalidated_on_rollback {

  @Test
  void theValidatorInterfaceCarriesARollbackSignal() {
    // The hook has to exist on the INTERFACE, because that is what EbFoldingBlockSink holds — and a
    // stateless validator must be unaffected by it, which is why it defaults to a no-op.
    EbFoldingBlockSink.ClosureValidator stateless =
        EbFoldingBlockSink.ClosureValidator.ACCEPT_ALL;
    stateless.rollbackTo(100L); // must not throw: nothing memoised, nothing to drop
  }

  @Test
  void aRolledBackVerdictIsDroppedWhileAnOlderOneSurvives() {
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(() -> null, LeiosEbValidatingGate.Mode.MONITOR);

    gate.memoiseForTest("eb-old", 100L);
    gate.memoiseForTest("eb-new", 300L);
    assertEquals(2, gate.memoSizeForTest(), "precondition: both verdicts memoised");

    gate.rollbackTo(200L);

    assertEquals(
        1,
        gate.memoSizeForTest(),
        "the verdict computed above the rollback point was against a base that no longer exists and"
            + " must be dropped");
    assertEquals(
        true, gate.memoContainsForTest("eb-old"), "a verdict below the rollback point still holds");
  }
}
