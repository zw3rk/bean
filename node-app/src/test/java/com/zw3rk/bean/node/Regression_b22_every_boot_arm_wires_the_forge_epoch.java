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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 (mirror of NDC-B20): the mempool's forge state carries the forging slot's epoch and the
 * ledger's epoch on EVERY boot arm, because the forge's empty-body rule compares them. The snapshot
 * arms set the slot-to-epoch map in {@code buildSnapshotValidators}; the from-genesis arm (the
 * darwin-2 Leios producers) set none, so {@code forgeEpoch} read {@code -1}. The map is now wired
 * where the ledger tracker and the RATIFY monitor already share one schedule ({@code
 * StatefulValidationWiring}, called from {@code LedgerStage}), and a full-validation producer
 * without a map refuses to start. Boot-level proof: {@code
 * B22FromGenesisForgeEpochBootHarnessTest}.
 */
final class Regression_b22_every_boot_arm_wires_the_forge_epoch {

  private static final long EPOCH_LENGTH = 100L;
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(EPOCH_LENGTH);
  private static final long LATER_SLOT = 7 * EPOCH_LENGTH + 3;

  private static Mempool fullValidationMempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    return new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
  }

  /** A tracker whose ledger is seeded at epoch 0, as a boot leaves it before the first fold. */
  private static LedgerStateTracker seededLedger() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EPOCHS);
  }

  private static void arm(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledger,
      java.util.function.LongUnaryOperator epochOfSlot) {
    StatefulValidationWiring.armLedgerStateSources(
        producerMode,
        mempool,
        ledger,
        new GovernanceTracker(),
        null,
        new AtomicReference<>(),
        new AtomicReference<>(),
        epochOfSlot);
  }

  /**
   * (+) The wiring gives the forge state the forging slot's epoch, in the schedule handed in, and
   * the ledger's epoch; a producer whose ledger is still at epoch 0 is, for a slot in epoch 7,
   * exactly the case the empty-body rule covers.
   */
  @Test
  void theWiringGivesTheForgeStateTheForgingSlotsEpochAndTheLedgersEpoch() {
    Mempool mempool = fullValidationMempool();
    LedgerStateTracker ledger = seededLedger();

    arm(true, mempool, ledger, EPOCHS::epochOf);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(LATER_SLOT);
    assertEquals(EPOCHS.epochOf(LATER_SLOT), state.forgeEpoch());
    assertEquals(7L, state.forgeEpoch());
    assertEquals(ledger.currentEpoch(), state.ledgerEpoch(), "the tracker's own epoch");
    assertEquals(0L, state.ledgerEpoch());
    assertTrue(
        Mempool.ledgerBoundaryAhead(state), "the rule is live right after the wiring (0 < 7)");
  }

  /**
   * (+) The legacy seven-argument form (a test entry point, see its Javadoc) leaves the forge epoch
   * unknown and does not throw; it still wires the ledger epoch.
   */
  @Test
  void theLegacyOverloadLeavesTheForgeEpochUnknownAndDoesNotThrow() {
    Mempool mempool = fullValidationMempool();

    assertDoesNotThrow(
        () ->
            StatefulValidationWiring.armLedgerStateSources(
                true,
                mempool,
                seededLedger(),
                new GovernanceTracker(),
                null,
                new AtomicReference<>(),
                new AtomicReference<>()));

    Mempool.ForgeValidationState state = mempool.forgeValidationState(LATER_SLOT);
    assertEquals(-1L, state.forgeEpoch());
    assertEquals(0L, state.ledgerEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(state), "an unknown epoch is not the boundary case");
  }

  /**
   * (-) The guard: a full-validation producer with no slot-to-epoch map would sign into the first
   * block of an epoch what a stock node refuses, silently; it does not start, and nothing is
   * published or armed first.
   */
  @Test
  void aFullValidationProducerWithoutAnEpochMapRefusesToStart() {
    Mempool mempool = fullValidationMempool();
    AtomicReference<LedgerStateTracker> treasury = new AtomicReference<>();
    AtomicReference<LedgerStateTracker> sigma = new AtomicReference<>();

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                StatefulValidationWiring.armLedgerStateSources(
                    true,
                    mempool,
                    new LedgerStateTracker(),
                    new GovernanceTracker(),
                    null,
                    treasury,
                    sigma,
                    (java.util.function.LongUnaryOperator) null));

    assertTrue(refused.getMessage().contains("slot-to-epoch schedule"), refused.getMessage());
    assertFalse(
        mempool.forgeValidationState().certStateRequired(), "the certificate rule is not armed");
    assertNull(treasury.get(), "the tracker is not published to the treasury holder");
    assertNull(sigma.get(), "nor to the σ census");
  }

  /** (+) ...but not a follower, and not a relaxed mempool (which forges nothing). */
  @Test
  void theGuardIsArmedOnlyForAFullValidationProducer() {
    assertDoesNotThrow(
        () -> arm(false, fullValidationMempool(), new LedgerStateTracker(), null), "a follower");
    assertDoesNotThrow(
        () -> arm(true, Mempool.witnessesValid(1 << 20), new LedgerStateTracker(), null),
        "a relaxed mempool is not forge-safe and forges nothing");
  }

  /** (+) The four-argument wire sets both sources; the three-argument one only the ledger epoch. */
  @Test
  void wireLedgerStateIntoMempoolSetsBothSources() {
    Mempool both = fullValidationMempool();
    LedgerStateTracker ledger = seededLedger();
    StatefulValidationWiring.wireLedgerStateIntoMempool(ledger, both, null, EPOCHS::epochOf);
    assertEquals(7L, both.forgeValidationState(LATER_SLOT).forgeEpoch());
    assertEquals(0L, both.forgeValidationState(LATER_SLOT).ledgerEpoch());

    Mempool ledgerOnly = fullValidationMempool();
    StatefulValidationWiring.wireLedgerStateIntoMempool(seededLedger(), ledgerOnly, null);
    assertEquals(-1L, ledgerOnly.forgeValidationState(LATER_SLOT).forgeEpoch());
    assertEquals(0L, ledgerOnly.forgeValidationState(LATER_SLOT).ledgerEpoch());
  }

  /**
   * (-) A tracker whose ledger was never seeded reports epoch {@code -1}. The source IS wired, so
   * the state carries {@code EPOCH_UNKNOWN} and the forge fails closed (owner decision 2026-10-19:
   * never fail open). Every boot arm seeds the tracker before the producer wiring runs.
   */
  @Test
  void anUnseededLedgerFailsClosed() {
    Mempool mempool = fullValidationMempool();
    arm(true, mempool, new LedgerStateTracker(), EPOCHS::epochOf);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(LATER_SLOT);
    assertEquals(7L, state.forgeEpoch());
    assertEquals(Mempool.ForgeValidationState.EPOCH_UNKNOWN, state.ledgerEpoch());
    assertTrue(Mempool.ledgerBoundaryAhead(state));
  }

  /**
   * (+) The identity the rule rests on: the schedule the boot hands the mempool ({@code govEpochs},
   * from {@link FullNodeMain#followEpochSchedule}) is the one the snapshot arm's {@code
   * buildSnapshotValidators} sets ({@code forNetwork}) and the one the ledger tracker folds with,
   * so the forge epoch and the ledger epoch are comparable on every arm.
   */
  @Test
  void theBootScheduleIsTheSchedulePerArm() throws Exception {
    assertEquals(
        EpochSchedule.forNetwork("mainnet"),
        FullNodeMain.followEpochSchedule(false, Optional.empty(), "mainnet"),
        "snapshot arm");
    try (InputStream in =
        Regression_b22_every_boot_arm_wires_the_forge_epoch.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      ShelleyGenesis genesis = ShelleyGenesis.parse(new String(in.readAllBytes()));
      assertEquals(
          EpochSchedule.fromGenesis(21_600L),
          FullNodeMain.followEpochSchedule(true, Optional.of(genesis), "leios"),
          "from-genesis arm (darwin-2 magic-164)");
    }
  }
}
