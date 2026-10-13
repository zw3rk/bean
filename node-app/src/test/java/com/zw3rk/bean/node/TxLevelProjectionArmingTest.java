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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>The wiring pin for the Dijkstra level projection.</b> {@code
 * TxLevelProjection.arm(DijkstraTxLevels.INSTANCE)} is a single line in the composition root, and
 * before this test nothing asserted it: deleting it left the whole tree green while the node
 * silently reverted to the contained-drop posture — every {@code sub_transactions} hierarchy
 * counted into the σ census instead of folded, and forging quarantined, with no failing test
 * anywhere to say why.
 *
 * <p>Two halves, because either alone is weak. The <b>behaviour</b> half shows what the armed value
 * buys ({@code LedgerStateTracker} with no explicit projection folds a hierarchy when armed and
 * drops it when not), and the <b>boot-step</b> half drives the step the composition root runs to
 * supply it ({@link BootConfigStage#armTransactionLevelProjection}), whose position in the boot
 * order the boot-harness pins. {@code consensus} may not depend on {@code
 * ledger-dijkstra} (both ADR-0009 layer 4), so {@code node-app} is the only module that can hold
 * both halves at once.
 */
final class TxLevelProjectionArmingTest {

  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] PARENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x11, 0x71);
  private static final byte[] SUB_ADDRESS = DijkstraSubTxWire.baseAddress(0x12, 0x72);
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x13, 0x73);
  private static final Credential PARENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x71));
  private static final Credential SUB_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x72));
  private static final long PARENT_FEE = 200_000L;
  private static final long SLOT = 100L;

  @BeforeEach
  @AfterEach
  void disarm() {
    TxLevelProjection.resetForTesting();
  }

  /** (−) Unarmed, the process-wide projection is the inert Conway identity. */
  @Test
  void withoutTheArmingABlockThatCarriesAHierarchyIsRefused() {
    assertSame(
        TxLevelProjection.CONWAY,
        TxLevelProjection.active(),
        "the unarmed default is the inert identity");

    LedgerState state = seeded();
    // No setTxLevelProjection: this is the production shape, which reads the armed value.
    // Owner's ruling, 2026-10-13: with no Dijkstra decoder armed nothing reads the hierarchy, so
    // the block that carries it is refused (until then it was adopted, the transaction counted).
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    IllegalStateException refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, () -> tracker.applyBlock(point(), block()));

    org.junit.jupiter.api.Assertions.assertTrue(
        refused.getMessage().contains("key 23"), refused.getMessage());
    org.junit.jupiter.api.Assertions.assertTrue(
        tracker.trackerPoint().isEmpty(), "the block is not adopted");
    assertEquals(0, state.sigmaFoldCensus().total(), "nothing was folded, nothing is counted");
    assertEquals(0L, state.utxoStakeOf(SUB_STAKE), "no level reached σ");
  }

  /** (+) Armed exactly as {@code FullNodeMain} arms it, the same fold succeeds. */
  @Test
  void theArmingIsWhatMakesTheProductionFoldFoldAHierarchy() {
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    assertSame(DijkstraTxLevels.INSTANCE, TxLevelProjection.active());

    LedgerState state = seeded();
    new LedgerStateTracker(state).applyBlock(point(), block());

    assertTrue(
        state.sigmaFoldCensus().clean(),
        "an armed node folds the hierarchy: " + state.sigmaFoldCensus().statusLine());
    assertEquals(2_000_000L, state.utxoStakeOf(PARENT_STAKE), "the parent's output is in σ");
    assertEquals(1_000_000L, state.utxoStakeOf(SUB_STAKE), "the sub level's output is in σ");
    assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee is the parent's, once");
  }

  /**
   * The boot step actually arms it. {@link BootConfigStage#armTransactionLevelProjection} is the
   * step {@code FullNodeMain.run} executes in its first stage; empty it and this fails — which is
   * the whole point: the two tests above pass with or without it, because they arm the value
   * themselves. That the step runs before the first fold site is built is pinned by {@code
   * BootStageOrderBootHarnessTest}, which boots the real node and reads the armed projection when
   * the ledger-state stage begins.
   */
  @Test
  void fullNodeMainArmsTheDijkstraLevelProjectionBeforeAnythingFolds() {
    assertSame(TxLevelProjection.CONWAY, TxLevelProjection.active(), "unarmed before the step");

    BootConfigStage.armTransactionLevelProjection();

    assertSame(
        DijkstraTxLevels.INSTANCE,
        TxLevelProjection.active(),
        "the boot must arm the Dijkstra level projection — without it every sub_transactions"
            + " hierarchy is contained rather than folded, σ carries a counted hole, and forging"
            + " stays quarantined");
    LedgerState state = seeded();
    new LedgerStateTracker(state).applyBlock(point(), block());
    assertTrue(
        state.sigmaFoldCensus().clean(),
        "after the boot step the production-shaped fold folds the hierarchy: "
            + state.sigmaFoldCensus().statusLine());
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures — the UTxO-only shape magic-164 carries (parent {0,1,2,23} over a sub {0,1})
  // ---------------------------------------------------------------------------------------------

  private static LedgerPoint point() {
    return new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {7}));
  }

  private static byte[] block() {
    byte[] subBody = DijkstraSubTxWire.subTransactionBody(SUB_INPUT, 0, SUB_ADDRESS, 1_000_000);
    Map<Integer, byte[]> parent = new TreeMap<>();
    parent.put(0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0));
    parent.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, 2_000_000)));
    parent.put(2, new CborWriter().writeUInt(PARENT_FEE).toByteArray());
    parent.put(
        23,
        DijkstraSubTxWire.subTransactionSet(List.of(DijkstraSubTxWire.subTransaction(subBody))));
    return DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of(DijkstraSubTxWire.body(parent)));
  }

  private static LedgerState seeded() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    state.seedUtxo(new Transaction.Input(SUB_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    return state;
  }
}
