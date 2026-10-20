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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 on node-1 (monitor posture, {@code BEAN_ENFORCE_VALIDATION=0}): the boot guard in {@code
 * StatefulValidationWiring.armLedgerStateSources} is gated on the <em>mempool's</em> full
 * validation, which the snapshot arm turns on (live UTxO + pparams) whatever the enforce posture
 * is; the posture only picks whether the block and header monitors reject. So a node-1 style
 * producer without the slot-to-epoch map, or without the ledger-state tracker that carries the
 * ledger epoch, refuses to start; and a relaxed mempool is not forge-safe, so the supplier signs
 * an empty body there whatever the epochs are (it never fails open). Boot-level proof of the same
 * shape: {@link B22Node1ShapeBootHarnessTest}.
 */
final class Regression_b22_node1_guard_covers_monitor_posture {

  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(100L);

  /** The mempool the snapshot arm leaves: full validation over a live view, pparams set. */
  private static Mempool armedMempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled(), "armed, as the snapshot arm leaves it");
    return mempool;
  }

  private static LedgerStateTracker seededLedger() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EPOCHS);
  }

  private static void arm(
      Mempool mempool,
      LedgerStateTracker ledger,
      java.util.function.LongUnaryOperator epochOfSlot) {
    StatefulValidationWiring.armLedgerStateSources(
        true,
        mempool,
        ledger,
        new GovernanceTracker(),
        null,
        new AtomicReference<>(),
        new AtomicReference<>(),
        epochOfSlot);
  }

  /** (-) No map: the producer does not start. */
  @Test
  void aNode1StyleProducerWithoutTheEpochMapRefusesToStart() {
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> arm(armedMempool(), seededLedger(), null));
    assertTrue(refused.getMessage().contains("slot-to-epoch schedule"), refused.getMessage());
  }

  /** (-) No tracker, so no ledger-epoch source: the producer does not start. */
  @Test
  void aNode1StyleProducerWithoutTheLedgerStateTrackerRefusesToStart() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> arm(armedMempool(), null, EPOCHS::epochOf));
    assertTrue(refused.getMessage().contains("ledger state"), refused.getMessage());
  }

  /** (+) Both present: it starts, and both sources are wired into the forge state. */
  @Test
  void aNode1StyleProducerWithBothStartsAndBothSourcesAreWired() {
    Mempool mempool = armedMempool();
    assertDoesNotThrow(() -> arm(mempool, seededLedger(), EPOCHS::epochOf));
    Mempool.ForgeValidationState state = mempool.forgeValidationState(7 * 100L + 3);
    assertTrue(state.forgeEpoch() == 7L && state.ledgerEpoch() == 0L, state.toString());
    assertTrue(Mempool.ledgerBoundaryAhead(state));
    assertFalse(Mempool.ledgerBoundaryAhead(mempool.forgeValidationState(5)), "same epoch");
  }

  /**
   * (+) A mempool that is not full-validation backed is not forge-safe: it is the case the guard
   * does not cover, because the producer signs no transaction from it (the supplier returns an
   * empty body when {@code isFullValidationEnabled} is false), so there is nothing to fail open.
   */
  @Test
  void aRelaxedMempoolIsNotForgeSafeSoTheGuardNeedNotCoverIt() {
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    assertFalse(relaxed.isFullValidationEnabled());
    assertDoesNotThrow(() -> arm(relaxed, new LedgerStateTracker(), null));
  }
}
