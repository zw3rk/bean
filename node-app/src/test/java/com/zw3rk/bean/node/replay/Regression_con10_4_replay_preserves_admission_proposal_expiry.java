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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for CON10-4: {@code GenesisStakingReplay.expiresAfter} added the <em>current</em>
 * {@code govActionLifetime} on every query, so an enacted {@code ParameterChange} to the lifetime
 * retroactively moved the expiry of every already-tabled proposal. The expiry is now frozen at
 * tabling time (the ledger's tracked deposit expiry wins first, then the recorded tabling-time
 * expiry, then the legacy tabling-epoch-plus-argument fallback).
 *
 * <p>(+) the admission lifetime answers while it is still current, and unknown ids expire at 0. (-)
 * a later lifetime no longer moves an admitted proposal's expiry.
 */
final class Regression_con10_4_replay_preserves_admission_proposal_expiry {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  /** The q32 InfoAction-tabling body (deposit 100M), folded into the tracker only (no deposit). */
  private static final String PAYMENT_WITH_PROPOSAL =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
          + "02 1a000186a0"
          + "14 81 84 1a05f5e100"
          + " 581d e100000000000000000000000000000000000000000000000000000000"
          + " 8106 826040";

  // A minimal served-pparams array (the GenesisStakingReplayTest seed) for the lifetime change.
  private static final byte[] PPARAMS = HexFormat.of().parseHex("8D000000000000000000000000820A00");

  private record Harness(GenesisStakingReplay replay, GovActionId id) {}

  private static Harness harness() throws Exception {
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, PREVIEW);
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ 50L,
        /* conwayProtocolMajor */ 9L);
    byte[] body = HexFormat.of().parseHex(PAYMENT_WITH_PROPOSAL.replace(" ", ""));
    gov.applyTxBody(body); // tracker-only: no ledger deposit, so the recorded expiry decides
    GovActionId id = new GovActionId(ConwayTx.txId(body), 0);
    recordProposalTabling(replay, 0L); // epoch 0 under the admission lifetime 6
    return new Harness(replay, id);
  }

  private static void recordProposalTabling(GenesisStakingReplay replay, long slot)
      throws Exception {
    Method m = GenesisStakingReplay.class.getDeclaredMethod("recordProposalTabling", long.class);
    m.setAccessible(true);
    m.invoke(replay, slot);
  }

  @Test
  void admissionLifetimeAnswersWhileCurrent() throws Exception {
    Harness h = harness();
    assertEquals(
        6L,
        h.replay().expiresAfter(h.id(), 6L),
        "tabled in epoch 0 under lifetime 6 ⇒ expires after epoch 6");
    assertEquals(
        0L,
        h.replay().expiresAfter(new GovActionId(new byte[32], 99), 6L),
        "an unknown proposal id has no expiry");
  }

  @Test
  void laterLifetimeDoesNotMoveAnAdmittedProposal() throws Exception {
    Harness h = harness();
    assertEquals(
        6L,
        h.replay().expiresAfter(h.id(), 999L),
        "the query argument must not move an admitted proposal's expiry");
    // Enact a lifetime change to 30 and re-record: first-seen wins, the admission expiry stays.
    h.replay().enableRatify(PPARAMS, Map.of(), Ratio.ZERO, 30L, 0L);
    recordProposalTabling(h.replay(), 0L);
    assertEquals(
        6L,
        h.replay().expiresAfter(h.id(), 30L),
        "a later govActionLifetime leaves admitted proposals at their admission expiry");
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_con10_4_replay_preserves_admission_proposal_expiry.class.getResourceAsStream(
            path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
