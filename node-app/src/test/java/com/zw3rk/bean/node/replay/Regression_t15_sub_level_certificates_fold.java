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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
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
import org.junit.jupiter.api.Test;

/**
 * T15 at the fold sites: from {@code prototype-2026w36} on, the live σ fold ({@link
 * LedgerStateTracker}), the from-genesis replay ({@link MultiEraStakingReplay}) and the governance
 * fold ({@link GovernanceTracker}) apply a sub-transaction's certificates and governance, level by
 * level, through the real {@link DijkstraTxLevels}.
 *
 * <p>The rule, cardano-ledger {@code d93c6546} (the Leios testnet) and the pin {@code a8202cd7f3}:
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-467} (SUBLEDGERS first;
 * the parent's ENTITIES and GOV start from what it leaves, and the LEDGER result carries it),
 * {@code Rules/SubLedgers.hs:138-140}, {@code Rules/SubLedger.hs:261-301} (each sub level's
 * SUBCERTS and SUBGOV, under its own {@code txIdTxBody}). {@code cardano-ledger-conway-1.22.1.0}:
 * {@code Rules/Ledger.hs:421-424}, {@code Rules/SubLedger.hs:266-306}. The w35 ledger {@code
 * f3104f00} discards the sub levels' certificate state on a valid parent ({@code
 * Rules/Ledger.hs:390}, {@code :414}, {@code :455}), so a w35 hierarchy stays refused and counted
 * ({@code DijkstraSubTransactionStakingFoldTest}).
 *
 * <p>bean's level projection refused every hierarchy whose sub level carried a certificate or
 * governance, so σ dropped the whole transaction, and the governance fold read the parent alone.
 */
final class Regression_t15_sub_level_certificates_fold {

  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] PARENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x11, 0x71);
  private static final byte[] SUB_ADDRESS = DijkstraSubTxWire.baseAddress(0x12, 0x72);
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x13, 0x73);
  private static final Credential SUB_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x72));
  private static final byte[] SUB_CERT_KEY = DijkstraSubTxWire.filled(28, 0xEE);
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long GOV_DEPOSIT = 100_000L;
  private static final long SUB_OUT = 2_500_000L;
  private static final long PARENT_FEE = 200_000L;
  private static final long SLOT = 100L;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
  }

  /**
   * (+) The live fold and the boot replay both fold the sub level's registration, with no σ drop,
   * and agree.
   */
  @Test
  void bothStakeFoldsApplyAW36SubLevelsRegistration() {
    LeiosPrototype.arm(LeiosPrototype.W36);

    LedgerState live = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(live);
    tracker.setTxLevelProjection(DijkstraTxLevels.INSTANCE);
    tracker.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {1})), block());

    LedgerState boot = seeded();
    MultiEraStakingReplay.applyBlock(
        boot, block(), MultiEraStakingReplay.CommitteeAuthSink.IGNORE, DijkstraTxLevels.INSTANCE);

    for (LedgerState state : List.of(live, boot)) {
      assertTrue(state.sigmaFoldCensus().clean(), state.sigmaFoldCensus().statusLine());
      assertTrue(
          state.isRegistered(Credential.keyHash(SUB_CERT_KEY)),
          "the sub level's registration is in the stake state");
      assertEquals(SUB_OUT, state.utxoStakeOf(SUB_STAKE), "and the sub level's output with it");
      assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee is the parent's, once");
    }
  }

  /** (+) The governance fold tables the sub level's proposal under the SUB body's id. */
  @Test
  void theGovernanceFoldTablesAW36SubLevelsProposal() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);

    GovernanceTracker governance = new GovernanceTracker();
    governance.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {1})), block());

    assertTrue(
        governance
            .govState()
            .proposal(new Governance.GovActionId(Blake2b.hash256(subBody()), 0))
            .isPresent(),
        "the sub level's proposal must be tabled under its own id");
  }

  /** (−) Under w35 the governance fold still reads the refused hierarchy's parent alone. */
  @Test
  void theW35GovernanceFoldStillReadsTheParentAlone() {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);

    GovernanceTracker governance = new GovernanceTracker();
    governance.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {1})), block());

    assertFalse(
        governance
            .govState()
            .proposal(new Governance.GovActionId(Blake2b.hash256(subBody()), 0))
            .isPresent(),
        "w35 does not fold a sub level's governance");
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /**
   * Sub level: its own input and output, a stake registration and an info-action proposal. The
   * folds judge nothing, so the amounts need not balance.
   */
  private static byte[] subBody() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(SUB_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(SUB_ADDRESS, SUB_OUT)),
            4, DijkstraSubTxWire.stakeRegistrationCerts(SUB_CERT_KEY, KEY_DEPOSIT),
            20, infoProposals()));
  }

  /** One ranking block whose single transaction is a parent {@code {0,1,2,23}} over the sub. */
  private static byte[] block() {
    Map<Integer, byte[]> parent = new TreeMap<>();
    parent.put(0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0));
    parent.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, 2_000_000)));
    parent.put(2, new CborWriter().writeUInt(PARENT_FEE).toByteArray());
    parent.put(
        23,
        DijkstraSubTxWire.subTransactionSet(List.of(DijkstraSubTxWire.subTransaction(subBody()))));
    return DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of(DijkstraSubTxWire.body(parent)));
  }

  /** Key 20: one {@code info_action} returning its deposit to a testnet reward account. */
  private static byte[] infoProposals() {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(GOV_DEPOSIT)
        .writeBytes(DijkstraSubTxWire.rewardAddress(0x72))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(DijkstraSubTxWire.filled(32, 0x07))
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
