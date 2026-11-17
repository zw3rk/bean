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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Q8: the judge's ticked view of an epoch start must include the certified EB closure, because the
 * fold does. A certifying RB's closure is applied onto the UNTICKED parent state and only then is
 * the epoch ticked (ouroboros-consensus {@code 27fa649 Storage/LedgerDB/Forker.hs:650-661}: {@code
 * resolveAndApplyLeiosClosure ... ls}, then {@code tickThenApply ... extSt{ledgerState =
 * lcaStateAfterEB}}; the forge path does the same, {@code leios-prototype 7ff142d5c
 * NodeKernel/Forge.hs:820-845}, "parent + closure + tick"; the db-analyser notes "needs an unticked
 * state, so this runs before the tick", {@code 27fa649 DBAnalyser/Analysis.hs:821}). {@link
 * LedgerStateTracker#applyBlock} follows that order (WS92), but before Q8 {@link
 * LedgerStateTracker#tickedView} ran only {@code advanceEpochTo} on the closure-less parent: its
 * {@link TickedLedgerView.Request} had no closure, so a block judged against the view was judged
 * against a state that never saw the closure's effects.
 *
 * <p>When the view cannot resolve a fact only the real fold supplies (the forfeited collateral fee
 * of a phase-2-invalid closure entry, recorded by the UTxO sink once the block is adopted), it is
 * withheld and the judge abstains; it writes nothing to the monotone sigma census.
 *
 * <p>Fixture: the FS-J2 state, epoch 3, 100-slot epochs. The certified closure holds one
 * transaction that registers the stake credential {@code X}. The fold's own result (closure, then
 * the tick at slot 400) is the oracle; the view must show the same account.
 */
final class Regression_q8_ticked_view_carries_the_certified_closure {

  private static final Credential X = Credential.keyHash(filled(28, 0x58));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** A bare transaction body: no inputs, no outputs, fee 0, one legacy stake registration of X. */
  private static byte[] closureTxRegisteringX() {
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0).writeArrayHeader(0); // inputs
    w.writeUInt(1).writeArrayHeader(0); // outputs
    w.writeUInt(2).writeUInt(0); // fee
    w.writeUInt(4).writeArrayHeader(1); // certificates
    w.writeArrayHeader(2).writeUInt(0); // stake_registration
    w.writeArrayHeader(2).writeUInt(0).writeBytes(X.hash()); // key-hash credential
    return w.toByteArray();
  }

  private static TickedLedgerView.Request request(long slot, List<byte[]> closure) {
    return new TickedLedgerView.Request(
        slot, false, List.of(X), List.of(X), List.of(), List.of(), closure);
  }

  /** The view of {@code slot} the judge gets for a block that certifies {@code closure}. */
  private static TickedLedgerView judgedView(
      LedgerStateTracker t, long slot, List<byte[]> closure) {
    return t.tickedView(request(slot, closure)).orElseThrow();
  }

  @Test
  void theViewOfAnEpochStartShowsTheCertifiedClosureTheFoldApplies() {
    List<byte[]> closure = List.of(closureTxRegisteringX());

    // Oracle: the fold's order, closure onto the unticked parent, then the tick (WS92).
    LedgerStateTracker folded =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());
    assertFalse(folded.ledgerState().isRegistered(X), "fixture: X starts unregistered");
    for (byte[] body : closure) {
      folded.applyTxBody(body);
    }
    folded.advanceEpochTo(400);
    assertTrue(folded.ledgerState().isRegistered(X), "oracle: the closure registered X");

    LedgerStateTracker judged =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());
    TickedLedgerView view = judgedView(judged, 400, closure);

    assertEquals(
        folded.ledgerState().isRegistered(X),
        view.accounts().isRegistered(X),
        "the judge's view of the epoch start must hold the account the certified closure"
            + " registered, as the fold does");
    assertEquals(
        folded.ledgerState().isRegistered(X),
        view.certState().isStakeRegistered(X),
        "and so must its certificate state");
  }

  /**
   * (+ control) A non-Leios epoch start, no closure: the view is what the fold's own transition
   * leaves (the independent oracle, as in FS-J2), for every account, pool and the treasury.
   */
  @Test
  void anEpochStartWithoutAClosureIsUnchanged() {
    LedgerStateTracker viewed =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());
    LedgerStateTracker folded =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());

    List<Credential> asked =
        List.of(
            X,
            Credential.keyHash(filled(28, 0x4B)),
            Credential.keyHash(filled(28, 0x52)),
            Credential.keyHash(filled(28, 0x55)),
            Credential.keyHash(filled(28, 0x50)));
    TickedLedgerView view =
        viewed
            .tickedView(
                new TickedLedgerView.Request(
                    400, false, asked, asked, List.of(), List.of(), List.of()))
            .orElseThrow();
    folded.advanceEpochTo(400); // the fold of a block with no closure: tick only

    com.zw3rk.bean.ledger.conway.LedgerState after = folded.ledgerState();
    for (Credential c : asked) {
      assertEquals(after.isRegistered(c), view.accounts().isRegistered(c), "registered " + c);
      assertEquals(after.rewardBalanceOf(c), view.accounts().balanceOf(c), "balance " + c);
    }
    assertEquals(after.pots().orElseThrow().treasury(), view.treasury().getAsLong());
    assertFalse(view.accounts().isRegistered(X), "nothing registered X");
    assertFalse(view.certState().isStakeRegistered(X));
  }

  /** (+) Taking a view with a closure leaves the tracker exactly as it was: it is undone whole. */
  @Test
  void aViewWithAClosureLeavesTheTrackerAsItWas() {
    LedgerStateTracker t =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());
    byte[] before = Regression_fs_j2_ticked_view_is_the_folds_own_transition.checkpoint(t);

    TickedLedgerView view = judgedView(t, 400, List.of(closureTxRegisteringX()));

    assertTrue(view.accounts().isRegistered(X));
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        before, Regression_fs_j2_ticked_view_is_the_folds_own_transition.checkpoint(t));
    assertFalse(t.ledgerState().isRegistered(X), "X is not registered on the live state");
    assertEquals(3, t.currentEpoch());
  }

  /**
   * (-) A closure entry the view cannot fold is not a σ drop: the census is monotone and
   * quarantines the node, and the real fold reports the entry itself.
   */
  @Test
  void aClosureEntryTheViewCannotFoldCountsNoDrop() {
    LedgerStateTracker t =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());

    judgedView(t, 400, List.of(new byte[] {(byte) 0xFF, 0x00, 0x01}));

    assertTrue(t.sigmaFoldCensus().clean(), "the view recorded no drop and no partial fold");
  }

  @AfterEach
  void restoreGeneration() {
    LeiosPrototype.resetForTesting();
  }

  /** A W42 {@code block_transaction} [body, witness_set, nil, false] with one collateral input. */
  private static byte[] w42InvalidEntryWithCollateral() {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(filled(32, 0x11));
    body.writeUInt(0);
    body.writeUInt(1).writeArrayHeader(0); // outputs
    body.writeUInt(2).writeUInt(0); // fee
    body.writeUInt(13).writeArrayHeader(1).writeArrayHeader(2).writeBytes(filled(32, 0x22));
    body.writeUInt(0);
    CborWriter entry = new CborWriter().writeArrayHeader(4);
    entry.writeEncoded(body.toByteArray());
    entry.writeMapHeader(0); // empty witness set
    entry.writeNull(); // auxiliary data
    entry.writeBool(false); // is_valid
    return entry.toByteArray();
  }

  /**
   * (-, W42) A certified closure holding a phase-2-invalid entry: its forfeited collateral fee is
   * recorded by the UTxO sink only once the certifying block is adopted, so the judge's view
   * cannot resolve it. It must neither quarantine σ (the census is monotone and not journalled; the
   * view is undone whole) nor guess the fee: the view is withheld and the judge abstains.
   */
  @Test
  void aW42ClosureWithAnInvalidEntryDoesNotQuarantineSigmaAndWithholdsTheView() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerStateTracker t =
        Regression_fs_j2_ticked_view_is_the_folds_own_transition.tracker(
            Regression_fs_j2_ticked_view_is_the_folds_own_transition.state());
    t.rollbackTo(new LedgerPoint(399, filled(32, 0x99))); // a live tracker has a parent point
    assertTrue(t.sigmaFoldCensus().clean(), "fixture: clean census");
    byte[] before = Regression_fs_j2_ticked_view_is_the_folds_own_transition.checkpoint(t);

    Optional<TickedLedgerView> view =
        t.tickedView(request(400, List.of(w42InvalidEntryWithCollateral())));

    assertTrue(t.sigmaFoldCensus().clean(), "taking a view must not quarantine sigma");
    assertEquals(Optional.empty(), view, "the fee is unknown before adoption: no view");
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        before, Regression_fs_j2_ticked_view_is_the_folds_own_transition.checkpoint(t));
    assertEquals(3, t.currentEpoch());
  }
}
