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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect Q32 (b108): arming the replay's recurring enactment stored the governance-action lifetime
 * on the replay but never in its ledger, so a proposal tabled by a replayed transaction recorded no
 * deposit and neither expiry nor enactment ever returned it to its return account.
 *
 * <p>Rule: a proposal's deposit is returned to its return account when the action expires or is
 * enacted: {@code Conway/Rules/Epoch.hs:183-198} {@code returnProposalDeposits}, called at {@code
 * :333} for the removed (enacted and expired) proposals (cardano-ledger {@code a8202cd7f3}; lines
 * 186-201 and call at {@code :336} at conway-1.22.1.0). Expiry is {@code gasExpiresAfter <
 * reCurrentEpoch} ({@code Conway/Rules/Ratify.hs:357}), the lifetime being the {@code
 * govActionLifetime} parameter.
 */
final class Regression_b108_q32_proposal_deposits_are_registered_and_returned {

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";
  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /**
   * A payment that tables an InfoAction proposal (deposit 100,000,000), return account e1||0^28.
   */
  private static final String PAYMENT_WITH_PROPOSAL =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
          + "02 1a000186a0"
          + "14 81 84 1a05f5e100"
          + " 581d e100000000000000000000000000000000000000000000000000000000"
          + " 8106 826040";

  private static final Credential RETURN_ACCOUNT = Credential.keyHash(new byte[28]);

  private static GenesisStakingReplay replay(LedgerState ls) throws IOException {
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    ls.seedPots(new Pots(0L, 1_000_000_000_000L, 0L));
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ 50L,
        /* conwayProtocolMajor */ 9L);
    ls.seedRegisteredStake(List.of(RETURN_ACCOUNT));
    return replay;
  }

  private static Transaction proposalTx() {
    return ConwayTx.decodeBody(
        HexFormat.of().parseHex(PAYMENT_WITH_PROPOSAL.replace(" ", "")), false);
  }

  @Test
  void aReplayedProposalRecordsItsDeposit() throws IOException {
    LedgerState ls = new LedgerState();
    replay(ls);
    Transaction tx = proposalTx();
    ls.applyTransaction(tx);
    var recorded = ls.proposalDeposits().get(new GovActionId(tx.txId(), 0));
    assertEquals(100_000_000L, recorded.deposit());
    assertEquals(6L, recorded.expiresAfter(), "tabled in epoch 0, lifetime 6");
  }

  @Test
  void anExpiredProposalReturnsItsDepositToTheReturnAccount() throws IOException {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    ls.applyTransaction(proposalTx());
    replay.advanceEpochTo(PREVIEW.firstSlotOf(8L)); // completes epoch 7 > expiresAfter 6
    assertEquals(100_000_000L, ls.rewardBalanceOf(RETURN_ACCOUNT));
    assertTrue(ls.proposalDeposits().isEmpty());
  }

  @Test
  void anEnactedProposalReturnsItsDepositAtOnce() throws IOException {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    Transaction tx = proposalTx();
    ls.applyTransaction(tx);
    replay.settleEnacted(
        List.of(new GovActionId(tx.txId(), 0)), List.of(new GovAction.InfoAction()));
    assertEquals(100_000_000L, ls.rewardBalanceOf(RETURN_ACCOUNT));
    assertTrue(ls.proposalDeposits().isEmpty(), "returned once, no longer tracked for expiry");
  }

  @Test
  void aReplayWithoutProposalsReturnsNothing() throws IOException {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(8L));
    assertEquals(0L, ls.rewardBalanceOf(RETURN_ACCOUNT));
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_b108_q32_proposal_deposits_are_registered_and_returned.class.getResourceAsStream(
            path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
