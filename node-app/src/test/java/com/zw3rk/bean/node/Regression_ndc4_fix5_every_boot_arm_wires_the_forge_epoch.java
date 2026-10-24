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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (NDC-B20): the mempool's forge state carries the forging slot's epoch on EVERY boot arm.
 * The snapshot arms set the slot-to-epoch map in {@code buildSnapshotValidators}; the from-genesis
 * arm (the darwin-2 Leios producers) set none, so {@code forgeEpoch} read {@code -1} and the
 * forge's boundary withhold (NDC-B12/B18/B21) never fired there. The map is now wired where the
 * ledger tracker and the RATIFY monitor already share one schedule ({@code
 * StatefulValidationWiring}), and a producer with a committee seam and no map refuses to start.
 */
final class Regression_ndc4_fix5_every_boot_arm_wires_the_forge_epoch {

  private static final long EPOCH_LENGTH = 100L;
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(EPOCH_LENGTH);
  private static final long LATER_SLOT = 7 * EPOCH_LENGTH + 3;

  private static Mempool fullValidationMempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    return new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
  }

  /** A committee seam that is wired (not {@code UNWIRED}), over a constant committee. */
  private static CommitteeStateSource wiredCommittee() {
    return CommitteeStateSource.of(() -> ConstitutionalCommitteeState.EMPTY);
  }

  private static void arm(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledger,
      CommitteeStateSource committee,
      java.util.function.LongUnaryOperator epochOfSlot) {
    StatefulValidationWiring.armLedgerStateSources(
        producerMode,
        mempool,
        ledger,
        new GovernanceTracker(),
        null,
        new AtomicReference<>(),
        new AtomicReference<>(),
        committee,
        epochOfSlot);
  }

  /** (+) The wiring gives the forge state the forging slot's epoch, in the schedule handed in. */
  @Test
  void theWiringGivesTheForgeStateTheForgingSlotsEpoch() {
    Mempool mempool = fullValidationMempool();
    LedgerStateTracker ledger = new LedgerStateTracker();

    arm(true, mempool, ledger, wiredCommittee(), EPOCHS::epochOf);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(LATER_SLOT);
    assertEquals(EPOCHS.epochOf(LATER_SLOT), state.forgeEpoch());
    assertEquals(7L, state.forgeEpoch());
    // NDC-B22: the tracker is wired but unseeded (its epoch reads -1), so the forge state records
    // EPOCH_UNKNOWN, not the raw -1 — a wired source reporting no epoch is not "not applicable".
    assertEquals(
        Mempool.ForgeValidationState.EPOCH_UNKNOWN, state.ledgerEpoch(), "the tracker's own epoch");
  }

  /** (+) The overloads that predate the map still compile and leave the epoch unknown. */
  @Test
  void theOverloadWithoutAMapLeavesTheForgeEpochUnknown() {
    Mempool mempool = fullValidationMempool();

    StatefulValidationWiring.armLedgerStateSources(
        true,
        mempool,
        new LedgerStateTracker(),
        new GovernanceTracker(),
        null,
        new AtomicReference<>(),
        new AtomicReference<>(),
        CommitteeStateSource.UNWIRED);

    assertEquals(-1L, mempool.forgeValidationState(LATER_SLOT).forgeEpoch());
  }

  /**
   * (-) The guard: a full-validation producer with a committee seam and no slot-to-epoch map would
   * sign what a stock node refuses at a boundary, silently; it does not start.
   */
  @Test
  void aProducerWithACommitteeAndNoEpochMapRefusesToStart() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                arm(
                    true,
                    fullValidationMempool(),
                    new LedgerStateTracker(),
                    wiredCommittee(),
                    null));
    assertTrue(refused.getMessage().contains("slot-to-epoch schedule"), refused.getMessage());
  }

  /** (+) ...but not a follower, not a relaxed mempool, and not a node without a committee. */
  @Test
  void theGuardIsArmedOnlyForAFullValidationProducerWithACommittee() {
    assertDoesNotThrow(
        () -> arm(false, fullValidationMempool(), new LedgerStateTracker(), wiredCommittee(), null),
        "a follower");
    assertDoesNotThrow(
        () ->
            arm(
                true,
                fullValidationMempool(),
                new LedgerStateTracker(),
                CommitteeStateSource.UNWIRED,
                null),
        "no committee seam: NDC-B1 withholds nothing, so no map is required");
    assertDoesNotThrow(
        () ->
            arm(
                true,
                Mempool.witnessesValid(1 << 20),
                new LedgerStateTracker(),
                wiredCommittee(),
                null),
        "a relaxed mempool is not forge-safe and forges nothing");
  }

  /** (+) The entered-epoch source of a real committee seam rides on the forge state. */
  @Test
  void theCommitteeSeamsEnteredEpochRidesOnTheForgeState() {
    FullNodeMain.LiveCommittee live =
        new FullNodeMain.LiveCommittee(Map.of(), null, true).enteredEpochSeed(6L);
    CommitteeStateSource committee =
        CommitteeStateSource.of(new GovernanceTracker(), live, EPOCHS::epochOf);
    Mempool mempool = fullValidationMempool();

    arm(true, mempool, new LedgerStateTracker(), committee, EPOCHS::epochOf);

    assertEquals(6L, mempool.forgeValidationState(LATER_SLOT).ratifyEnteredEpoch());
    live.enteredEpoch(7L);
    assertEquals(7L, mempool.forgeValidationState(LATER_SLOT).ratifyEnteredEpoch());
  }

  /** (+) No monitor behind the seam: the entered epoch is not wired and reads {@code -1}. */
  @Test
  void aSeamWithoutAMonitorWiresNoEnteredEpoch() {
    Mempool mempool = fullValidationMempool();

    arm(true, mempool, new LedgerStateTracker(), wiredCommittee(), EPOCHS::epochOf);

    assertEquals(-1L, mempool.forgeValidationState(LATER_SLOT).ratifyEnteredEpoch());
  }
}
