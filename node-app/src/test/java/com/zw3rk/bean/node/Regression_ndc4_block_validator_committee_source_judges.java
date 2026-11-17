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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * SOAK-WIRE (NDC-4 committee): the committee source the monitored soak now wires into its block
 * validator ({@code MonitoredRuleSoakMain}, from {@code ReplayGovernance.Wiring#committeeSource})
 * makes COMMITTEE_VOTERS judge on a followed block. Without a source the rule judges and counts
 * nothing, which is the vacuous {@code judged == 0} the soak used to report.
 *
 * <p>The soak itself needs a Mithril snapshot, so this drives the same {@link BlockValidator} seam
 * it feeds: a block with a committee vote, a known committee that does not authorise the voter.
 */
final class Regression_ndc4_block_validator_committee_source_judges {

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xA1), 0);
  private static final Credential MEMBER = Credential.keyHash(filled(28, 0x01));
  // RV1: a ring key, so the vote can carry its witness (Conway/UTxO.hs:182-195).
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));
  private static final long SLOT = 1_000;
  private static final byte[] HASH = filled(32, 0x77);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ConwayBlockBody blockWithACommitteeVote() {
    Governance.GovActionId action = new Governance.GovActionId(filled(32, 0x70), 0);
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        Map.of(
            new Governance.Voter(Governance.Role.CC_HOT_KEY, HOT.hash()),
            Map.of(action, Governance.Vote.YES));
    Transaction tx =
        new Transaction(
            filled(32, 0x5A),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(10_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(List.of(), votes));
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), MempoolTxs.voterSignatures(tx), filled(10, 0), null, true)));
  }

  private static BlockValidator validator(Supplier<ConstitutionalCommitteeState> committee) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(SPENT, UtxoEntry.ofCoin(10_000_000L));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setValidationCertStateSource((credentials, pools) -> CertState.EMPTY);
    v.setGovStateSource(() -> GovState.EMPTY);
    v.setEpochOfSlot(slot -> 5L);
    v.setEnactedProtocolMajor(() -> 10);
    v.setCommitteeSource(committee);
    return v;
  }

  /** (+) With the source wired the vote is judged, and counted as a divergence from the network. */
  @Test
  void aWiredCommitteeSourceJudgesTheCommitteeVoters() {
    ConstitutionalCommitteeState known =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(MEMBER, 500L));
    BlockValidator v = validator(() -> known);
    assertTrue(v.check(SLOT, HASH, blockWithACommitteeVote()), "count-only: the block is taken");
    assertEquals(1, v.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
  }

  /** (-) With no source, or an UNKNOWN one, nothing is judged: the soak's old judged == 0. */
  @Test
  void anUnwiredCommitteeJudgesNothing() {
    for (Supplier<ConstitutionalCommitteeState> none :
        Arrays.<Supplier<ConstitutionalCommitteeState>>asList(
            null, () -> ConstitutionalCommitteeState.UNKNOWN)) {
      BlockValidator v = validator(none);
      assertTrue(v.check(SLOT, HASH, blockWithACommitteeVote()));
      assertEquals(0, v.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
      assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    }
  }
}
