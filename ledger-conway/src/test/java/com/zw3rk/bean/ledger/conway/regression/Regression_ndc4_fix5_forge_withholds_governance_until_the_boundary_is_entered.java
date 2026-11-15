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
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.STATE_EPOCH;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.ccVote;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.drepVote;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.hotKeyCertificate;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.infoProposal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.packed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.parameterChangeProposal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.payment;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.poolVote;
import static com.zw3rk.bean.ledger.conway.regression.Ndc5BoundaryFixture.seated;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (NDC-B20, NDC-B21, R3, R7): the forge withholds EVERY boundary-sensitive governance
 * transaction (votes of every voter kind, proposals, committee certificates) while the RATIFY
 * boundary work of the forging slot's epoch is not known to be done.
 *
 * <p>RATIFY (sink 7) runs after the ledger tracker (sink SIGMA) crossed the boundary, and removes
 * the enacted and expired actions, moves the prev-action roots and replaces the committee
 * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Epoch.hs:319-348, 423-427}). Between the
 * two, and in a forge before any block of the new epoch, the governance state the forge reads is
 * the previous epoch's, while a stock node judges the block against the state after the boundary
 * ({@code Gov.hs:592, 604-608}: {@code InvalidPrevGovActionId}, {@code GovActionsDoNotExist},
 * {@code VotersDoNotExist}). Before fix5 only committee-reading transactions were withheld, and
 * only when the ledger epoch was behind the forge epoch.
 */
final class Regression_ndc4_fix5_forge_withholds_governance_until_the_boundary_is_entered {

  private static final long FORGE_EPOCH = STATE_EPOCH + 1;

  /** The six boundary-sensitive transactions, one per kind, each on its own input. */
  private static List<Transaction> boundarySensitive() {
    return List.of(
        drepVote(0x01, input(0x01)),
        poolVote(0x02, input(0x02)),
        ccVote(0x03, input(0x03)),
        infoProposal(0x04, input(0x04)),
        parameterChangeProposal(0x05, input(0x05)),
        hotKeyCertificate(0x06, input(0x06)));
  }

  private static Mempool holding(ConstitutionalCommitteeState committee) {
    Transaction.Input[] inputs = new Transaction.Input[0x10];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = input(i);
    }
    Mempool mempool = Ndc5BoundaryFixture.mempool(committee, inputs);
    mempool.add(held(payment(0x0f, input(0x0f)))); // publishes the forge sources
    return mempool;
  }

  private static int packedCount(Mempool mempool, long slot, List<Transaction> txs) {
    return packed(mempool, txs.stream().map(Ndc5BoundaryFixture::held).toList(), slot).size();
  }

  /**
   * (+) The six fixtures are valid together with the RATIFY epoch entered: nothing else drops them.
   */
  @Test
  void allSixKindsArePackedOnceTheBoundaryIsEntered() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> FORGE_EPOCH);

    assertEquals(6, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
    assertEquals(0, mempool.registrationRefusals().boundaryWithheld());
  }

  /**
   * (-) B21: the ledger crossed (SIGMA) and RATIFY has not entered the forging epoch: all six are
   * withheld, and counted.
   */
  @Test
  void allSixKindsAreWithheldInTheWindowBetweenTheLedgerAndRatify() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);

    assertEquals(0, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
    assertEquals(6, mempool.registrationRefusals().boundaryWithheld());
  }

  /**
   * (-) B20: RATIFY is behind and the ledger source is not wired at all (the from-genesis arm
   * before fix5 had neither): the entered epoch alone withholds.
   */
  @Test
  void theEnteredEpochAloneWithholds() {
    Mempool mempool = holding(seated());
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);

    assertEquals(0, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
  }

  /** (+) A payment and a plain DRep-free transaction ride along in the same list. */
  @Test
  void aTransactionThatReadsNoBoundaryStateIsKeptNextToTheWithheldOnes() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);
    Transaction pay = payment(0x20, input(0x08));

    List<Transaction> mixed = new java.util.ArrayList<>(boundarySensitive());
    mixed.add(pay);
    List<Mempool.Tx> kept =
        packed(mempool, mixed.stream().map(Ndc5BoundaryFixture::held).toList(), NEXT_EPOCH_SLOT);

    assertEquals(1, kept.size());
    assertEquals(
        // HC29: the held tx's id is the hash of its body.
        java.util.HexFormat.of().formatHex(MempoolTxs.txId(pay)),
        java.util.HexFormat.of().formatHex(kept.get(0).transaction().txId()));
  }

  /**
   * (+) The inert legacy case the review describes (NDC-B20): a mempool with NO epoch map reads the
   * forging slot's epoch as unknown and withholds nothing, whatever the entered epoch says. This is
   * what the from-genesis arm was before the map was wired; it is the control of the test above.
   */
  @Test
  void aMempoolWithoutAnEpochMapWithholdsNothing() {
    Transaction.Input[] inputs = new Transaction.Input[0x10];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = input(i);
    }
    Mempool mempool = Ndc5BoundaryFixture.mempool(seated(), inputs);
    mempool.setEpochOfSlot(null);
    mempool.add(held(payment(0x0f, input(0x0f))));
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);

    assertEquals(-1L, mempool.forgeValidationState(NEXT_EPOCH_SLOT).forgeEpoch());
    assertEquals(6, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
  }

  /** (+) Same epoch, no boundary: no entered source, ledger at the forge epoch: all packed. */
  @Test
  void withoutAnEnteredSourceAndWithTheLedgerInTheForgeEpochNothingIsWithheld() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);

    assertEquals(-1L, mempool.forgeValidationState(NEXT_EPOCH_SLOT).ratifyEnteredEpoch());
    assertEquals(6, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
  }

  /** (+) A forge inside the epoch the monitor entered is not a boundary forge. */
  @Test
  void aForgeInTheEnteredEpochWithholdsNothing() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);

    assertEquals(6, packedCount(mempool, STATE_EPOCH * 100 + 1, boundarySensitive()));
  }

  /**
   * (-) R3: RATIFY finishes while the forge builds its state. The entered epoch is read BEFORE the
   * governance state, so the first read (the old epoch) decides: the governance state may be the
   * unpruned one.
   */
  @Test
  void theFirstReadOfTheEnteredEpochDecides() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    AtomicInteger calls = new AtomicInteger();
    mempool.setRatifyEnteredEpochSource(
        () -> calls.getAndIncrement() == 0 ? STATE_EPOCH : FORGE_EPOCH);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(STATE_EPOCH, state.ratifyEnteredEpoch());
    assertEquals(
        0,
        Mempool.retainForgeable(
                List.of(),
                boundarySensitive().stream().map(Ndc5BoundaryFixture::held).toList(),
                null,
                state)
            .size());
  }

  /**
   * (-) R7: the ledger rolled back under the forge. The state read said the forging epoch was
   * reached; the clock re-read after the certificate snapshot says it no longer is.
   */
  @Test
  void aLedgerRolledBackUnderTheForgeWithholds() {
    Mempool mempool = holding(seated());
    AtomicInteger calls = new AtomicInteger();
    mempool.setLedgerEpochSource(() -> calls.getAndIncrement() == 0 ? FORGE_EPOCH : STATE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> FORGE_EPOCH);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(FORGE_EPOCH, state.ledgerEpoch());
    assertNotNull(state.boundaryClock());
    assertEquals(
        0,
        Mempool.retainForgeable(
                List.of(),
                boundarySensitive().stream().map(Ndc5BoundaryFixture::held).toList(),
                null,
                state)
            .size());
  }

  /** (-) R7, the same for the RATIFY entered epoch. */
  @Test
  void aRatifyRolledBackUnderTheForgeWithholds() {
    Mempool mempool = holding(seated());
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    AtomicInteger calls = new AtomicInteger();
    mempool.setRatifyEnteredEpochSource(
        () -> calls.getAndIncrement() == 0 ? FORGE_EPOCH : STATE_EPOCH);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(FORGE_EPOCH, state.ratifyEnteredEpoch());
    assertEquals(
        0,
        Mempool.retainForgeable(
                List.of(),
                boundarySensitive().stream().map(Ndc5BoundaryFixture::held).toList(),
                null,
                state)
            .size());
  }

  /** (+) NDC-B1: an unwired committee claims nothing, and nothing is withheld for the boundary. */
  @Test
  void anUnwiredCommitteeWithholdsNothingAcrossTheBoundary() {
    Mempool mempool = holding(ConstitutionalCommitteeState.UNKNOWN);
    // The ledger has entered the forging epoch: NDC-B22's backstop in retainForgeable drops
    // everything while the ledger is behind, whatever the committee; that case belongs to the
    // B22 tests. Here only the RATIFY window is open, which an unwired committee does not wait
    // for.
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);
    mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);

    // The committee-reading kinds are not judged under UNKNOWN; the other four are not withheld.
    assertEquals(6, packedCount(mempool, NEXT_EPOCH_SLOT, boundarySensitive()));
    assertEquals(0, mempool.registrationRefusals().boundaryWithheld());
  }

  /**
   * (-) The widening of the fix4 postures: under BOUNDARY_PENDING and under FALLBACK a DRep vote
   * and a proposal are withheld (fix4 withheld committee transactions only); a payment is packed.
   */
  @Test
  void theFix4PosturesWithholdTheWholeGovernanceSet() {
    for (ConstitutionalCommitteeState posture :
        List.of(
            ConstitutionalCommitteeState.BOUNDARY_PENDING, ConstitutionalCommitteeState.FALLBACK)) {
      Mempool mempool = holding(posture);
      mempool.setLedgerEpochSource(() -> STATE_EPOCH);
      mempool.setRatifyEnteredEpochSource(() -> STATE_EPOCH);
      long slot = STATE_EPOCH * 100 + 1; // same epoch as the state: only the posture withholds

      assertEquals(0, packedCount(mempool, slot, boundarySensitive()), posture.posture().name());
      assertEquals(
          1,
          packedCount(mempool, slot, List.of(payment(0x30, input(0x09)))),
          posture.posture().name());
      assertEquals(6, mempool.registrationRefusals().boundaryWithheld());
    }
  }

  /** (+) {@code under} and {@code inForgeEpoch} carry the entered epoch and the clock. */
  @Test
  void theDerivedStatesCarryTheEnteredEpochAndTheClock() {
    Mempool mempool = holding(seated());
    AtomicLong entered = new AtomicLong(STATE_EPOCH);
    mempool.setRatifyEnteredEpochSource(entered::get);
    mempool.setLedgerEpochSource(() -> FORGE_EPOCH);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    Mempool.ForgeValidationState under = state.under(new ProtocolParams(0, 0), 11);

    assertEquals(STATE_EPOCH, under.ratifyEnteredEpoch());
    assertEquals(state.boundaryClock(), under.boundaryClock());
    assertEquals(STATE_EPOCH, mempool.forgeValidationState().ratifyEnteredEpoch());
    assertEquals(FORGE_EPOCH, under.forgeEpoch());
  }

  /** (+) Not wired: the state carries -1 and no clock, as before fix5. */
  @Test
  void anUnwiredMempoolCarriesNoEnteredEpochAndNoClock() {
    Mempool mempool = holding(seated());

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(-1L, state.ratifyEnteredEpoch());
    assertNull(state.boundaryClock());
  }
}
