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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
  private static final long DEPOSIT = 700_000L;
  private static final long REWARD_BALANCE = 1_000_000L;
  private static final long OUTPUT_COIN = 2_000_000L;

  @BeforeEach
  @AfterEach
  void disarm() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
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
   * The magic-164 quarantine: a single-level body with a Dijkstra-only key and no key 23. The Conway
   * decoder refuses it, {@code ConwayBlockBody} keeps the raw parts, and the production tracker
   * (the same {@code applyBlock} {@link FromGenesisCertStateReplay} drives) must fold it. Under
   * prototype-2026w36 the key-25 coin is credited to the registered reward account, the fee is taken
   * once, and the census stays clean so forging is not vetoed. Keys 24, 26 and 27 take the same
   * route; their deferred balance-bound is not a reason to drop the body.
   */
  @Test
  void aSingleLevelDijkstraBodyFoldsAndTheDirectDepositIsCredited() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);

    byte[] depositBody = directDepositBody();
    assertFalse(
        DijkstraTxLevels.INSTANCE.isHierarchy(depositBody), "key 25 alone is not a hierarchy");
    assertTrue(DijkstraTxLevels.INSTANCE.foldsAsLevels(depositBody));

    LedgerState state = seeded();
    state.seedRegisteredStake(List.of(PARENT_STAKE));
    state.seedRewards(Map.of(PARENT_STAKE, REWARD_BALANCE));
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.applyBlock(
        point(),
        DijkstraSubTxWire.dijkstraRankingBlock(
            SLOT,
            List.of(
                depositBody,
                bodyWithExtraKey(24, topLevelGuards()),
                bodyWithExtraKey(26, rewardInterval()),
                bodyWithExtraKey(27, rewardInterval()))));

    assertTrue(
        tracker.sigmaDependentStateReady(),
        "a key 24-27 body must not quarantine forging: " + state.sigmaFoldCensus().statusLine());
    assertEquals(0, state.sigmaFoldCensus().total(), state.sigmaFoldCensus().statusLine());
    assertEquals(REWARD_BALANCE + DEPOSIT, state.rewardBalanceOf(PARENT_STAKE));
    assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee is taken once");
    assertEquals(OUTPUT_COIN, state.utxoStakeOf(PARENT_STAKE), "the output stake is folded");
  }

  /**
   * magic-164's remaining quarantine: one adopted ranking-block transaction whose body Conway can
   * read and whose witness carries redeemer tag 6. darwin-2 is armed prototype-2026w36. The Conway
   * decoder still refuses to type tag 6 before W41. The production tracker — the same {@code
   * applyBlock} {@link com.zw3rk.bean.node.FromGenesisCertStateReplay} drives — must fold the
   * body anyway, so the σ census stays clean and forging is not quarantined.
   */
  @Test
  void aW36GuardingRedeemerFoldsAndDoesNotQuarantineForging() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);

    byte[] body = conwayBody();
    byte[] witness = guardingRedeemerWitness();
    IllegalStateException refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witness, 12));
    assertTrue(refused.getMessage().contains("unknown redeemer tag 6"), refused.getMessage());
    assertFalse(DijkstraTxLevels.INSTANCE.isHierarchy(body));
    assertFalse(DijkstraTxLevels.INSTANCE.foldsAsLevels(body));
    assertTrue(
        DijkstraTxLevels.INSTANCE.claimsRawParts(body, witness),
        "W36 claims the tag-6 witness so the body folds");

    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.applyBlock(
        point(),
        DijkstraSubTxWire.dijkstraRankingBlock(
            SLOT,
            DijkstraSubTxWire.ISSUER_VKEY,
            List.of(body),
            List.of(witness),
            List.of()));

    assertTrue(
        tracker.sigmaDependentStateReady(),
        "a tag-6 body on W36 must not quarantine forging: " + state.sigmaFoldCensus().statusLine());
    assertEquals(0, state.sigmaFoldCensus().total(), state.sigmaFoldCensus().statusLine());
    assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee was folded, not dropped");
    assertEquals(OUTPUT_COIN, state.utxoStakeOf(PARENT_STAKE), "the output stake was folded");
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

  /** A Conway body {0, 1, 2}. The tag-6 novelty is in the witness, not here. */
  private static byte[] conwayBody() {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, OUTPUT_COIN)));
    fields.put(2, new CborWriter().writeUInt(PARENT_FEE).toByteArray());
    return DijkstraSubTxWire.body(fields);
  }

  /** Witness-set key 5: one redeemer whose tag is 6 (Dijkstra guarding). */
  private static byte[] guardingRedeemerWitness() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1_000)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  /** A single-level body {0, 1, 2, 25} — direct deposit, no {@code sub_transactions}. */
  private static byte[] directDepositBody() {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, OUTPUT_COIN)));
    fields.put(2, new CborWriter().writeUInt(PARENT_FEE).toByteArray());
    fields.put(
        25,
        DijkstraSubTxWire.withdrawals(DijkstraSubTxWire.rewardAddress(0x71), DEPOSIT));
    return DijkstraSubTxWire.body(fields);
  }

  /** {0: [], 1: [], 2: 0, key: value} for a Dijkstra-only key the Conway decoder refuses. */
  private static byte[] bodyWithExtraKey(int key, byte[] value) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(key)
        .writeEncoded(value)
        .toByteArray();
  }

  /** Key 24: one key-hash credential mapped to nil. */
  private static byte[] topLevelGuards() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(DijkstraSubTxWire.stakeKeyHash(0x24))
        .writeNull()
        .toByteArray();
  }

  /** Keys 26 and 27 under w36: one reward account mapped to a lower-bounded interval. */
  private static byte[] rewardInterval() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeBytes(DijkstraSubTxWire.rewardAddress(0x71))
        .writeArrayHeader(2)
        .writeUInt(1_000_000)
        .writeNull()
        .toByteArray();
  }

  private static LedgerState seeded() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    state.seedUtxo(new Transaction.Input(SUB_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    return state;
  }
}
