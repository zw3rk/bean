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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.FixtureTxLevels;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * <b>The σ half of the Dijkstra {@code sub_transactions} fold</b> — {@link LedgerStateTracker}
 * folds every level's stake flow, certificates and donation, and takes the fee <b>once</b>, from
 * the parent.
 *
 * <p>This is the surface that matters most on a producer: σ drives the leadership threshold, so a
 * hole here is not a crash but a wrong VRF comparison, and the node cannot tell. Both states are
 * pinned:
 *
 * <ul>
 *   <li><b>RED</b> — with no level projection (the {@link TxLevelProjection#CONWAY} identity, which
 *       is what a node that never arms one folds with) the transaction is <em>contained</em>: the
 *       block still adopts, the drop is counted into the {@code SigmaFoldCensus}, and every
 *       σ-dependent decision — forging above all — stays quarantined. That is the 2026-09-16
 *       magic-164 posture, and it is deliberately still reachable.
 *   <li><b>GREEN</b> — with the levels reported, the census stays clean, forging is not vetoed, and
 *       each level's effects are in the stake state.
 * </ul>
 *
 * <p><b>Teeth:</b> delete the level loop and every GREEN case reverts to the RED one; sum the fee
 * across levels instead of taking the fee-bearing one and {@link #theFeeIsTakenOnceFromTheParent()}
 * fails; drop {@code accrueTreasuryDonation} from the loop and the donation case fails.
 */
final class LedgerStateTrackerSubTransactionFoldTest {

  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] PARENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x11, 0x71);
  private static final byte[] SUB_ADDRESS = DijkstraSubTxWire.baseAddress(0x12, 0x72);
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x13, 0x73);
  private static final Credential PARENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x71));
  private static final Credential SUB_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x72));
  private static final Credential SPENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x73));
  private static final long PARENT_FEE = 200_000L;

  // ---------------------------------------------------------------------------------------------
  // RED
  // ---------------------------------------------------------------------------------------------

  /**
   * Owner's ruling, 2026-10-13: a transaction that fails to decode refuses the whole block. With no
   * Dijkstra decoder in the process ({@link TxLevelProjection#CONWAY}) nothing reads the hierarchy,
   * so the block that carries it is refused and the state is left at its parent. (Until that ruling
   * the block was adopted, the transaction counted and forging vetoed.)
   */
  @Test
  void withoutALevelProjectionTheBlockThatCarriesAHierarchyIsRefused() {
    Fixture f = hierarchy();
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(TxLevelProjection.CONWAY);

    IllegalStateException refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, () -> tracker.applyBlock(point(100L), f.block()));

    assertTrue(refused.getMessage().contains("key 23"), refused.getMessage());
    assertEquals(
        Optional.empty(),
        tracker.trackerPoint().map(LedgerPoint::slot),
        "a refused block is not adopted — the tracker stays at its parent");
    assertEquals(0, tracker.sigmaFoldCensus().total(), "nothing was folded, so nothing is counted");
    assertTrue(tracker.sigmaDependentStateReady(), "σ is exact at the parent");
    assertEquals(
        2_000_000L,
        state.utxoStakeOf(SPENT_STAKE),
        "neither level's spend reached σ — the seeded stake is untouched");
    assertEquals(0L, state.utxoStakeOf(SUB_STAKE), "the sub level's output never reached σ");
    assertEquals(0L, state.pots().orElseThrow().fees(), "the fee never reached the pot");
  }

  // ---------------------------------------------------------------------------------------------
  // GREEN
  // ---------------------------------------------------------------------------------------------

  @Test
  void everyLevelIsFoldedAndTheCensusStaysClean() {
    Fixture f = hierarchy();
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(f.levels());

    tracker.applyBlock(point(100L), f.block());

    assertTrue(
        tracker.sigmaFoldCensus().clean(),
        "a key-23 block must fold with ZERO σ drops: " + tracker.sigmaFoldCensus().statusLine());
    assertTrue(tracker.sigmaDependentStateReady(), "and leadership must no longer be quarantined");
    assertEquals(
        0L,
        state.utxoStakeOf(SPENT_STAKE),
        "both levels' spends left the incremental stake (each seeded input is consumed)");
    assertEquals(2_000_000L, state.utxoStakeOf(PARENT_STAKE), "the parent's output is in σ");
    assertEquals(1_000_000L, state.utxoStakeOf(SUB_STAKE), "the SUB level's output is in σ too");
  }

  @Test
  void theFeeIsTakenOnceFromTheParent() {
    Fixture f = hierarchy();
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(f.levels());

    tracker.applyBlock(point(100L), f.block());

    assertEquals(
        PARENT_FEE,
        state.pots().orElseThrow().fees(),
        "exactly the parent's key-2 fee — a sub_transaction_body cannot carry one"
            + " (Shelley/Rules/Utxo.hs:602, updateUTxOStateNoFees)");
  }

  @Test
  void aSubLevelsCertificatesAreFolded() {
    byte[] subStakeKey = DijkstraSubTxWire.filled(28, 0xEE);
    byte[] subBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_INPUT, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(SUB_ADDRESS, 1_000_000)),
                4, DijkstraSubTxWire.stakeRegistrationCerts(subStakeKey, 2_000_000)));
    Fixture f = hierarchy(List.of(subBody));
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(f.levels());

    tracker.applyBlock(point(100L), f.block());

    assertTrue(tracker.sigmaFoldCensus().clean(), tracker.sigmaFoldCensus().statusLine());
    assertTrue(
        state.isRegistered(Credential.keyHash(subStakeKey)),
        "SUBCERTS apply — a sub level's stake registration reaches the delegation state"
            + " (Rules/SubLedger.hs:259)");
  }

  @Test
  void aSubLevelsTreasuryDonationIsAccrued() {
    byte[] subBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_INPUT, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(SUB_ADDRESS, 1_000_000)),
                22, uint(750_000)));
    Fixture f = hierarchy(List.of(subBody));
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(f.levels());

    tracker.applyBlock(point(100L), f.block());

    assertTrue(tracker.sigmaFoldCensus().clean(), tracker.sigmaFoldCensus().statusLine());
    assertEquals(
        750_000L,
        state.pendingTreasuryDonation(),
        "a sub level may carry treasury_donation and it must reach the pot"
            + " (Rules/SubUtxo.hs:276)");
  }

  /**
   * The Endorser-Block route. On magic-164 the key-23 payload arrived here first
   * (2026-09-16T19:04:35Z), two hours before it reached a ranking block, and it arrives as a
   * <b>standalone transaction</b> — a CBOR array, not a bare body map. The σ fold must recognise
   * the hierarchy inside that envelope without first handing the body to the Conway decoder that
   * refuses it, or this half stays blind to exactly the shape the UTxO sink now folds.
   */
  @Test
  void anEndorserBlockClosureEntryCarryingAHierarchyIsFoldedLevelByLevel() {
    Fixture f = hierarchy();
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(f.levels());
    byte[] standalone = DijkstraSubTxWire.tx3(f.parentBody(), DijkstraSubTxWire.emptyWitnessSet());

    tracker.applyBlock(
        point(100L),
        DijkstraSubTxWire.dijkstraRankingBlock(100L, List.of()),
        List.of(standalone));

    assertTrue(
        tracker.sigmaFoldCensus().clean(),
        "an EB-carried hierarchy must fold with ZERO σ drops: "
            + tracker.sigmaFoldCensus().statusLine());
    assertEquals(0L, state.utxoStakeOf(SPENT_STAKE), "both levels' spends left σ");
    assertEquals(1_000_000L, state.utxoStakeOf(SUB_STAKE), "the sub level's output is in σ");
    assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee is the parent's, once");
  }

  @Test
  void aRefusedHierarchyIsCountedAndQuarantinesForgingWithoutMutatingAnything() {
    Fixture f = hierarchy();
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return f.levels().isHierarchy(rawBody);
          }

          @Override
          public List<TxLevel> levelsOf(byte[] rawBody) {
            throw new IllegalStateException("withdrawal on a Dijkstra sub-transaction (#204)");
          }

          /** This era reads the hierarchy (it decodes); it only will not fold it. */
          @Override
          public void requireEraDecodes(
              byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {}
        });

    tracker.applyBlock(point(100L), f.block());

    assertEquals(1, tracker.sigmaFoldCensus().total(), "the refusal is counted");
    assertEquals(0, tracker.sigmaFoldCensus().partial(), "nothing was half-applied");
    assertFalse(tracker.sigmaDependentStateReady(), "and forging stays quarantined");
    assertEquals(2_000_000L, state.utxoStakeOf(SPENT_STAKE), "the state is untouched");
  }

  @Test
  void aBlockWithNoHierarchyFoldsIdenticallyWithAndWithoutAProjection() {
    byte[] plain =
        DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, PARENT_ADDRESS, 2_000_000, PARENT_FEE);
    byte[] block = DijkstraSubTxWire.dijkstraRankingBlock(100L, List.of(plain));
    Fixture f = hierarchy(); // a projection that knows about a DIFFERENT body

    LedgerState withIdentity = seeded();
    LedgerStateTracker a = new LedgerStateTracker(withIdentity);
    a.setTxLevelProjection(TxLevelProjection.CONWAY);
    a.applyBlock(point(100L), block);

    LedgerState withProjection = seeded();
    LedgerStateTracker b = new LedgerStateTracker(withProjection);
    b.setTxLevelProjection(f.levels());
    b.applyBlock(point(100L), block);

    assertEquals(
        withIdentity.utxoStakeOf(PARENT_STAKE),
        withProjection.utxoStakeOf(PARENT_STAKE),
        "a body with no key 23 must fold exactly as it always did");
    assertEquals(
        withIdentity.pots().orElseThrow().fees(), withProjection.pots().orElseThrow().fees());
    assertTrue(a.sigmaFoldCensus().clean());
    assertTrue(b.sigmaFoldCensus().clean());
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  private record Fixture(byte[] parentBody, FixtureTxLevels levels, byte[] block) {}

  /** The default hierarchy: one sub level spending its own input and creating its own output. */
  private static Fixture hierarchy() {
    return hierarchy(
        List.of(
            DijkstraSubTxWire.subTransactionBody(SUB_INPUT, 0, SUB_ADDRESS, 1_000_000)));
  }

  private static Fixture hierarchy(List<byte[]> subBodies) {
    Map<Integer, byte[]> conwayKeys =
        Map.of(
            0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, 2_000_000)),
            2, uint(PARENT_FEE));
    Map<Integer, byte[]> withSubs = new TreeMap<>(conwayKeys);
    withSubs.put(
        23,
        DijkstraSubTxWire.subTransactionSet(
            subBodies.stream().map(DijkstraSubTxWire::subTransaction).toList()));
    byte[] parentBody = DijkstraSubTxWire.body(withSubs);
    return new Fixture(
        parentBody,
        new FixtureTxLevels(
            new FixtureTxLevels.Hierarchy(
                parentBody, DijkstraSubTxWire.body(conwayKeys), subBodies)),
        DijkstraSubTxWire.dijkstraRankingBlock(100L, List.of(parentBody)));
  }

  /**
   * A state holding both levels' inputs as stake-bearing UTxO entries under one credential, plus a
   * zeroed fee pot. Both spends must therefore be observable as that credential's stake going to 0.
   */
  private static LedgerState seeded() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    state.seedUtxo(new Transaction.Input(SUB_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    return state;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, Blake2b.hash256(new byte[] {(byte) slot}));
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }
}
