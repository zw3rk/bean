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
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.List;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * Q8: the judge's ticked view of an epoch start must include the certified EB closure, because the
 * fold does. A certifying RB's closure is applied onto the UNTICKED parent state and only then is
 * the epoch ticked (ouroboros-consensus {@code 27fa649 Storage/LedgerDB/Forker.hs:650-661}: {@code
 * resolveAndApplyLeiosClosure ... ls}, then {@code tickThenApply ... extSt{ledgerState =
 * lcaStateAfterEB}}; the forge path does the same, {@code leios-prototype e6511527
 * NodeKernel/Forge.hs:829-841}; the db-analyser notes "needs an unticked state, so this runs before
 * the tick", {@code DBAnalyser/Analysis.hs:839}). {@link LedgerStateTracker#applyBlock} follows
 * that order (WS92, {@code LedgerStateTracker.java:747-777}), but {@link
 * LedgerStateTracker#tickedView} runs only {@code advanceEpochTo} on the closure-less parent: its
 * {@link TickedLedgerView.Request} has no closure, so a block judged against the view is judged
 * against a state that never saw the closure's effects.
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

  private static TickedLedgerView.Request request(long slot) {
    return new TickedLedgerView.Request(slot, false, List.of(X), List.of(X), List.of(), List.of());
  }

  /**
   * The view of {@code slot} the judge gets for a block that certifies {@code closure}. Today the
   * request cannot carry the closure, so it is not passed: this is the seam the fix changes.
   */
  private static TickedLedgerView judgedView(LedgerStateTracker t, long slot, List<byte[]> closure) {
    return t.tickedView(request(slot)).orElseThrow();
  }

  @Test
  @Disabled(
      "Q8 reproducer, RED until TickedLedgerView.Request carries the certified closure"
          + " (see TODO.md Q8); the fix commit enables it")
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
}
