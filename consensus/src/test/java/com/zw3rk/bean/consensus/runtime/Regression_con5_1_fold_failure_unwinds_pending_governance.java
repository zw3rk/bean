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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect CON5-1: a {@link GovernanceTracker} fold that throws before {@code commitCheckpoint} must
 * leave no uncommitted pre-tick Endorser Block closure mutation behind, and a {@code rollbackTo}
 * onto the current point must unwind the open window instead of returning early.
 *
 * <p>Before the fix, folding a block whose EB closure tables a proposal and whose tick then throws
 * left the proposal tabled even after {@code CompositeBlockSink} compensated with {@code
 * rollbackTo(parent)}: the pending undo delta stayed applied and the early return ({@code
 * point.slot() >= currentPoint.slot()}) skipped it.
 */
final class Regression_con5_1_fold_failure_unwinds_pending_governance {

  /**
   * (−) The closure-folded proposal must not survive a fold whose tick throws — neither in the live
   * state nor after the compensating rollback to the parent.
   */
  @Test
  void aThrowingTickUnwindsTheClosureFoldedBeforeIt() {
    byte[] closure = parameterChangeBody(146);
    GovActionId id = new GovActionId(ConwayTx.txId(closure), 0);
    GovernanceTracker t = new GovernanceTracker();
    LedgerPoint parent = point(10);
    t.applyBlock(parent, conwayBlock());
    LedgerPoint block = point(20);

    RuntimeException boom = new RuntimeException("tick exploded");
    RuntimeException thrown =
        assertThrows(
            RuntimeException.class,
            () ->
                t.foldAtTick(
                    () -> {
                      throw boom;
                    },
                    () -> t.applyBlock(block, conwayBlock(), List.of(closure))));
    assertSame(boom, thrown, "the tick failure propagates unchanged");
    assertTrue(
        t.govState().tabledProposals().isEmpty(),
        "the closure-folded proposal must not survive the failed fold");

    // The CompositeBlockSink compensation path: rolling back onto the parent (the early-return
    // case) must also leave nothing behind, and the tracker must stay usable.
    t.rollbackTo(parent);
    assertTrue(
        t.govState().tabledProposals().isEmpty(),
        "rollbackTo(parent) must unwind the uncommitted window, not return early");
    t.applyBlock(block, conwayBlock(), List.of(closure));
    assertTrue(
        t.govState().tabledProposals().containsKey(id),
        "the tracker still folds the block after the unwind");
  }

  /** (+) The control: a clean fold commits, and a rollback below the block undoes it. */
  @Test
  void aCleanFoldCommitsAndARollbackBelowItUndoes() {
    byte[] closure = parameterChangeBody(146);
    GovActionId id = new GovActionId(ConwayTx.txId(closure), 0);
    GovernanceTracker t = new GovernanceTracker();
    LedgerPoint parent = point(10);
    t.applyBlock(parent, conwayBlock());
    LedgerPoint block = point(20);

    t.applyBlock(block, conwayBlock(), List.of(closure));
    assertTrue(t.govState().tabledProposals().containsKey(id), "a clean fold tables the proposal");

    t.rollbackTo(parent);
    assertTrue(t.govState().tabledProposals().isEmpty(), "a rollback below the block untables it");

    t.applyBlock(block, conwayBlock(), List.of(closure));
    assertTrue(
        t.govState().tabledProposals().containsKey(id), "re-folding the block tables it again");
  }

  // ---- fixtures (the Q15 closure shapes) ------------------------------------------------------

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code protocol_param_update = { 28: committeeMaxTermLength }}. */
  private static byte[] update(long maxTerm) {
    return new CborWriter().writeMapHeader(1).writeUInt(28).writeUInt(maxTerm).toByteArray();
  }

  /**
   * {@code transaction_body { 0: [], 1: [], 2: 0, 20: [proposal_procedure] }} with one {@code
   * parameter_change_action = [0, gov_action_id / nil, protocol_param_update, policy_hash / nil]}.
   */
  private static byte[] parameterChangeBody(long maxTerm) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(20)
            .writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(100L).writeBytes(rewardAccount);
    w.writeArrayHeader(4).writeUInt(0).writeNull().writeEncoded(update(maxTerm)).writeNull();
    w.writeArrayHeader(2).writeText("u").writeBytes(fill(32, 1));
    return w.toByteArray();
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
