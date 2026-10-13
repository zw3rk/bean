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

import static com.zw3rk.bean.node.RcaRatifyFixtures.ADA;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_A;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_B;
import static com.zw3rk.bean.node.RcaRatifyFixtures.EPOCH;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_DREP_KEY;
import static com.zw3rk.bean.node.Ws39SettledFixtures.credential;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.nio.file.Path;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The DRep expiries and the dormant-epoch counter are part of the ledger state a rollback restores:
 * upstream keeps them in the certificate state's {@code VState} (cardano-ledger {@code a8202cd7f3},
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:266-338} moves them per
 * transaction, {@code Rules/Epoch.hs:345} at a boundary), and a rollback puts the whole state from
 * before the block back. In bean they are folded by the governance tracker, so every change must be
 * in the undo record of the block that made it: the block's own votes, proposals and DRep
 * certificates, and the dormant epoch counted at the tick of the block that opens an epoch.
 *
 * <p>The node is the from-genesis one of the reward-drift analysis ({@code dRepActivity = 2},
 * protocol version 10), followed through the production composite.
 */
final class Regression_b003_drep_expiry_is_in_the_block_undo_record {

  private static final Credential A = Credential.keyHash(DREP_A);
  private static final Credential B = Credential.keyHash(DREP_B);
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);

  private static LedgerPoint point(long epoch, long n) {
    return new LedgerPoint(epoch * EPOCH + 5 + n, Ws39SettledFixtures.hashFor(n));
  }

  private static void apply(Ws56GenesisChainFixtures.Node node, LedgerPoint at, byte[]... txs) {
    node.sink().applyBlock(at, Ws58ChainFixtures.block(txs));
  }

  /** {@code update_drep} for {@code drep}: {@code (18, drep_credential, nil)}. */
  private static byte[] updateDRepTx(byte[] drep) {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(18);
    return credential(w, drep).writeNull().toByteArray();
  }

  private static DRepActivity activity(GovernanceTracker gov) {
    return gov.govState().drepActivity();
  }

  @Test
  void aRollbackRestoresTheExpiriesAndTheDormantCounterOfEveryBlock(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    GovernanceTracker gov = node.wiring().governanceTracker();
    assertTrue(activity(gov).tracked(), "a chain that starts in Conway is tracked from its start");

    LedgerPoint b1 = point(0, 1);
    LedgerPoint b2 = point(1, 2);
    LedgerPoint b3 = point(2, 3);
    LedgerPoint b4 = point(2, 4);

    apply(node, b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    DRepActivity at1 = activity(gov);
    assertEquals(DRepActivity.of(Map.of(A, 2L, B, 2L), 0), at1, "registered in 0: expiry 0 + 2");

    apply(node, b2); // nothing is tabled: the boundary into 1 is dormant
    DRepActivity at2 = activity(gov);
    assertEquals(1, at2.numDormantEpochs(), "Epoch.hs:345, counted at the tick of this block");

    apply(node, b3); // the boundary into 2 is dormant too
    DRepActivity at3 = activity(gov);
    assertEquals(DRepActivity.of(Map.of(A, 2L, B, 2L), 2), at3);

    // A proposal adds the two dormant epochs to every expiry and resets the counter; A's vote then
    // sets 2 + 2 - 0, and B's update_drep the same.
    apply(
        node,
        b4,
        WITHDRAW,
        RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW),
        updateDRepTx(DREP_B));
    DRepActivity at4 = activity(gov);
    assertEquals(DRepActivity.of(Map.of(A, 4L, B, 4L), 0), at4, "Certs.hs:317-338, :287-300");
    byte[] bytesAt4 = GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState());

    // One block back: the proposal's bump, the vote and the update are undone together.
    node.sink().rollbackTo(b3);
    assertEquals(at3, activity(gov), "the state from before b4, counter 2 again");

    // Across two ticks, down to the block that registered the DReps.
    node.sink().rollbackTo(b1);
    assertEquals(at1, activity(gov), "both dormant epochs are taken back with their blocks");

    // The same blocks again give the same state, to the byte.
    apply(node, b2);
    assertEquals(at2, activity(gov));
    apply(node, b3);
    apply(
        node,
        b4,
        WITHDRAW,
        RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW),
        updateDRepTx(DREP_B));
    assertEquals(at4, activity(gov));
    assertEquals(
        java.util.HexFormat.of().formatHex(bytesAt4),
        java.util.HexFormat.of()
            .formatHex(GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState())),
        "a rollback and a refold leave the governance checkpoint bytes unchanged");
  }

  /** Another branch after the rollback folds its own expiries, not the abandoned branch's. */
  @Test
  void anotherBranchAfterARollbackFoldsItsOwnExpiries(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerPoint b1 = point(0, 1);
    apply(node, b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    apply(node, point(1, 2)); // dormant: counter 1
    apply(node, point(2, 3)); // dormant: counter 2
    assertEquals(2, activity(gov).numDormantEpochs());

    node.sink().rollbackTo(b1);
    // On this branch the first block of epoch 1 tables a proposal: the boundary into 1 was still
    // dormant (EPOCH runs before the block), so the proposal adds 1 to both expiries.
    apply(node, point(1, 12), RcaRatifyFixtures.infoTx());
    assertEquals(DRepActivity.of(Map.of(A, 3L, B, 3L), 0), activity(gov));
    assertEquals(OptionalLong.of(3L), activity(gov).expiryOf(B));
  }

  /** The valid neighbour: a rollback inside an epoch with no DRep activity changes nothing. */
  @Test
  void aRollbackOverBlocksWithoutDRepActivityLeavesTheStateAlone(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerPoint b1 = point(0, 1);
    apply(node, b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    DRepActivity at1 = activity(gov);
    apply(node, point(0, 2));
    apply(node, point(0, 3));
    assertEquals(at1, activity(gov));
    node.sink().rollbackTo(b1);
    assertEquals(at1, activity(gov));
  }
}
