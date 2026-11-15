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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for CON10-3: {@code GenesisStakingReplay.runEnactment} never removed anything from the
 * live governance tracker — enacted/expired/sibling-removed proposals stayed tabled (and could be
 * ratified again) — and {@code settleEnacted} returned deposits only for the enacted ids, leaving
 * the deposits of expired or sibling-removed proposals locked.
 *
 * <p>(+) a live proposal survives the boundary untouched. (-) an expired proposal is pruned from
 * the tracker and the tabling maps, and its deposit is returned to the return account.
 */
final class Regression_con10_3_replay_prunes_enacted_and_settles_removed_deposits {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  /**
   * A payment that tables an InfoAction proposal (deposit 100,000,000), return account e1||0^28 (as
   * in the q32 deposit test).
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

  private record Harness(
      GenesisStakingReplay replay, LedgerState ls, GovernanceTracker gov, GovActionId id) {}

  private static byte[] proposalBody() {
    return HexFormat.of().parseHex(PAYMENT_WITH_PROPOSAL.replace(" ", ""));
  }

  /** Table an InfoAction at epoch 0 (deposit 100M, lifetime 6 ⇒ expiry epoch 6). */
  private static Harness harness() throws Exception {
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, PREVIEW);
    replay.seedGenesis();
    ls.seedPots(new Pots(0L, 1_000_000_000_000L, 0L));
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ 50L,
        /* conwayProtocolMajor */ 9L);
    ls.seedRegisteredStake(List.of(RETURN_ACCOUNT));
    byte[] body = proposalBody();
    ls.applyTransaction(ConwayTx.decodeBody(body, false));
    gov.applyTxBody(body);
    GovActionId id = new GovActionId(ConwayTx.txId(body), 0);
    assertTrue(gov.govState().tabledProposals().containsKey(id), "proposal tabled in the tracker");
    recordProposalTabling(replay, 0L);
    assertEquals(0L, replay.tablingEpochs().get(id), "tabled in epoch 0");
    return new Harness(replay, ls, gov, id);
  }

  private static void recordProposalTabling(GenesisStakingReplay replay, long slot)
      throws Exception {
    Method m = GenesisStakingReplay.class.getDeclaredMethod("recordProposalTabling", long.class);
    m.setAccessible(true);
    m.invoke(replay, slot);
  }

  private static void runEnactment(GenesisStakingReplay replay, long epoch) throws Exception {
    Method m = GenesisStakingReplay.class.getDeclaredMethod("runEnactment", long.class);
    m.setAccessible(true);
    m.invoke(replay, epoch);
  }

  @Test
  void liveProposalSurvivesTheBoundary() throws Exception {
    Harness h = harness();
    runEnactment(h.replay(), 3L); // expiry 6 > reCurrentEpoch 2: still live, no votes either way
    assertTrue(
        h.gov().govState().tabledProposals().containsKey(h.id()), "live proposal stays tabled");
    assertTrue(
        h.replay().tablingEpochs().containsKey(h.id()), "live proposal keeps its tabling epoch");
    assertTrue(
        h.ls().proposalDeposits().containsKey(h.id()), "live proposal keeps its deposit tracked");
    assertEquals(
        0L, h.ls().rewardBalanceOf(RETURN_ACCOUNT), "no return while the proposal is live");
  }

  @Test
  void expiredProposalIsPrunedAndItsDepositReturned() throws Exception {
    Harness h = harness();
    runEnactment(h.replay(), 8L); // expiry 6 < reCurrentEpoch 7: expired, enacted nothing
    assertFalse(
        h.gov().govState().tabledProposals().containsKey(h.id()),
        "an expired proposal must leave the live tracker");
    assertFalse(
        h.replay().tablingEpochs().containsKey(h.id()),
        "an expired proposal must leave the tabling map");
    assertFalse(
        h.ls().proposalDeposits().containsKey(h.id()),
        "an expired proposal must no longer hold its deposit");
    assertEquals(
        100_000_000L,
        h.ls().rewardBalanceOf(RETURN_ACCOUNT),
        "an expired proposal's deposit returns to its return account");
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_con10_3_replay_prunes_enacted_and_settles_removed_deposits.class
            .getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
