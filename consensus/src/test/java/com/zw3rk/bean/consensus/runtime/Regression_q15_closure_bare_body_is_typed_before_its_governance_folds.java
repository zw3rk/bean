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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect Q15, the inlet that was still open: an Endorser Block closure entry that is a bare {@code
 * transaction_body} map reached the governance fold without the typed reader every other path to it
 * goes through, so a {@code ParameterChange} whose {@code committeeMaxTermLength} (update key 28)
 * is no {@code EpochInterval} was tabled with its raw update. Enacted, that value is the bound
 * {@code validCommitteeTerm} adds to the current epoch.
 *
 * <p>The rule: {@code committeeMaxTermLength} is an {@code EpochInterval} (cardano-ledger {@code
 * a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:751}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code PParams.hs:749}), a {@code Word32} read with {@code
 * decodeWord32} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:669} at the pin, {@code
 * :571} at the relays), so the Haskell node refuses 2<sup>32</sup> while it decodes the
 * transaction, in a block and in a closure alike. Bean types an update in {@code TxPartGrammar} /
 * {@code PParamUpdateGrammar}; a closure entry that is a standalone transaction goes through it at
 * decoder version 12 ({@code TxEnvelope.read}), and the bare body now does too. A body the reader
 * refuses is counted as a dropped transaction, like any closure entry the fold cannot read.
 */
final class Regression_q15_closure_bare_body_is_typed_before_its_governance_folds {

  private static final long WORD32_MAX = 0xFFFF_FFFFL;
  private static final long TWO_TO_THE_32 = 1L << 32;

  private static final int COMMITTEE_MAX_TERM_LENGTH = 28; // the update key

  /** A closure entry that is a bare body: {@code ParameterChange {28: 2^32}} is not tabled. */
  @Test
  void aBareClosureBodyWhoseMaxTermIsNoEpochIntervalIsNotTabled() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock(), List.of(parameterChangeBody(TWO_TO_THE_32)));

    assertTrue(
        t.govState().tabledProposals().isEmpty(),
        "the update no Haskell decoder reads is not tabled from a closure entry either");
    assertEquals(1, t.droppedTxCount(), "the refused entry is a counted hole, not a silent skip");
    assertTrue(t.lastDropReason().startsWith("EB tx body"), t.lastDropReason());
  }

  /** The same for the other end of the range the raw reader let through. */
  @Test
  void aBareClosureBodyWithTheLargestSignedMaxTermIsNotTabled() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock(), List.of(parameterChangeBody(Long.MAX_VALUE)));
    assertTrue(t.govState().tabledProposals().isEmpty());
    assertEquals(1, t.droppedTxCount());
  }

  /** The valid neighbour: the largest {@code EpochInterval} is tabled, its update verbatim. */
  @Test
  void aBareClosureBodyWithAWord32MaxTermIsTabledAsBefore() {
    byte[] body = parameterChangeBody(WORD32_MAX);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock(), List.of(body));

    assertEquals(0, t.droppedTxCount());
    ProposalProcedure tabled =
        t.govState().tabledProposals().get(new GovActionId(ConwayTx.txId(body), 0));
    GovAction.ParameterChange change =
        assertInstanceOf(GovAction.ParameterChange.class, tabled.action());
    assertArrayEquals(update(WORD32_MAX), change.protocolParamUpdate());
  }

  /** The valid neighbour: the other entries of a closure are folded around a refused one. */
  @Test
  void theOtherEntriesOfTheClosureAreStillFolded() {
    byte[] good = parameterChangeBody(146);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(
        point(10),
        conwayBlock(),
        List.of(parameterChangeBody(TWO_TO_THE_32), good, standalone(parameterChangeBody(73))));
    assertEquals(1, t.droppedTxCount());
    assertEquals(2, t.govState().tabledCount(), "the bare body and the standalone transaction");
    assertTrue(t.govState().tabledProposals().containsKey(new GovActionId(ConwayTx.txId(good), 0)));
  }

  /**
   * The standalone-transaction form of a closure entry was typed before this fix and still is: the
   * two forms of one entry now get the same answer.
   */
  @Test
  void theStandaloneTransactionFormIsRefusedAsBefore() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock(), List.of(standalone(parameterChangeBody(TWO_TO_THE_32))));
    assertTrue(t.govState().tabledProposals().isEmpty());
    assertEquals(1, t.droppedTxCount());
  }

  // ---- fixtures --------------------------------------------------------------------------------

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
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(COMMITTEE_MAX_TERM_LENGTH)
        .writeUInt(maxTerm)
        .toByteArray();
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

  /** The Dijkstra standalone transaction {@code [body, witness_set, auxiliary_data / nil]}. */
  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeNull()
        .toByteArray();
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
