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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Wave 1 audit, batch C2, count-first gates (OWNER 2026-12-06: GATED_DEFAULT_OFF).
 *
 * <p>CN12: a vote may name only an action of the parent state or one proposed by the same or an
 * EARLIER transaction of the block ({@code Conway/Rules/Gov.hs:592}); counted under {@link
 * MonitoredRule#GOV_VOTE_ORDER}, refused only when that default-off rule is enforced.
 *
 * <p>CN25: {@link MonitoredRule#BLOCK_BODY_SIZE} stays out of the default-enforced set (its
 * behavioural tests live in {@code Regression_d_bsize_block_body_size_is_monitored}).
 */
final class Regression_cn12_cn25_count_first_gates {

  @AfterEach
  void clearProperties() {
    System.clearProperty(MonitoredRule.GOV_VOTE_ORDER.property());
    System.clearProperty(MonitoredRule.BLOCK_BODY_SIZE.property());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Governance.Voter DREP =
      new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x09));

  private static final long COIN = 1_000_000L;

  /** A distinct input per transaction, funded in {@link #validator()}. */
  private static Transaction.Input spend(byte[] txId) {
    return new Transaction.Input(filled(32, 0x70 + (txId[0] & 0x0F)), 0);
  }

  private static Transaction govTx(
      byte[] txId,
      List<Governance.ProposalProcedure> proposals,
      Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes) {
    return new Transaction(
        txId,
        List.of(spend(txId)),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10),
                Transaction.Value.ada(COIN))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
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
        new Governance.TxGovernance(proposals, votes));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), MempoolTxs.voterSignatures(tx), filled(10, 0), null, valid);
  }

  private static final Governance.ProposalProcedure INFO =
      new Governance.ProposalProcedure(0, filled(29, 0xE0), new Governance.GovAction.InfoAction());

  private static final Governance.GovActionId PARENT_ACTION =
      new Governance.GovActionId(filled(32, 0x01), 0);

  private static BlockValidator validator() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spend(PROPOSER_ID), UtxoEntry.ofCoin(COIN));
    live.put(spend(VOTER_ID), UtxoEntry.ofCoin(COIN));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setGovStateSource(
        () ->
            GovState.seeded(
                Map.of(
                    PARENT_ACTION,
                    new Governance.ProposalProcedure(
                        0, filled(29, 0xE0), new Governance.GovAction.InfoAction())),
                Map.of()));
    return v;
  }

  private static final byte[] PROPOSER_ID = filled(32, 0x0B);
  private static final byte[] VOTER_ID = filled(32, 0x0A);

  private static Transaction proposer() {
    return govTx(PROPOSER_ID, List.of(INFO), Map.of());
  }

  private static Transaction voterOnProposer() {
    return govTx(
        VOTER_ID,
        List.of(),
        Map.of(DREP, Map.of(new Governance.GovActionId(PROPOSER_ID, 0), Governance.Vote.YES)));
  }

  /** (-) CN12: txA votes on txB's proposal and precedes it; upstream refuses txA. */
  @Test
  void aVoteOnAProposalOfALaterTransactionIsADivergence() {
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(voterOnProposer(), true), blockTx(proposer(), true)));
    List<String> out = validator().governanceDivergences(body);
    assertEquals(1, out.size(), out.toString());
    assertTrue(out.get(0).contains("GovActionsDoNotExist"), out.get(0));
  }

  /** (+) CN12: the proposal precedes the vote in the block, or sits in the parent state. */
  @Test
  void aVoteOnAnEarlierProposalOrAParentActionAgrees() {
    ConwayBlockBody earlier =
        new ConwayBlockBody(List.of(blockTx(proposer(), true), blockTx(voterOnProposer(), true)));
    assertEquals(List.of(), validator().governanceDivergences(earlier));

    Transaction onParent =
        govTx(VOTER_ID, List.of(), Map.of(DREP, Map.of(PARENT_ACTION, Governance.Vote.YES)));
    assertEquals(
        List.of(),
        validator().governanceDivergences(new ConwayBlockBody(List.of(blockTx(onParent, true)))));

    // a proposal and a vote on it inside ONE transaction (proposals are processed first)
    Transaction same =
        govTx(
            PROPOSER_ID,
            List.of(INFO),
            Map.of(DREP, Map.of(new Governance.GovActionId(PROPOSER_ID, 0), Governance.Vote.YES)));
    assertEquals(
        List.of(),
        validator().governanceDivergences(new ConwayBlockBody(List.of(blockTx(same, true)))));
  }

  /** (-) CN12: a proposal of an is_valid=false transaction never applies, so a vote on it fails. */
  @Test
  void aProposalOfAnInvalidTransactionDoesNotCount() {
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(proposer(), false), blockTx(voterOnProposer(), true)));
    assertEquals(1, validator().governanceDivergences(body).size());
  }

  /** Regression CN12: default-off. Counted, logged, block accepted; the flag refuses it. */
  @Test
  void cn12CountedByDefaultRefusedOnlyWhenTheFlagIsOn() {
    assertFalse(MonitoredRule.GOV_VOTE_ORDER.enforcementConfigured(), "default-off");
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(voterOnProposer(), true), blockTx(proposer(), true)));

    BlockValidator off = validator();
    assertTrue(off.check(10, body), "flag off: the block is accepted");
    assertEquals(1, off.monitoredDivergenceCount(MonitoredRule.GOV_VOTE_ORDER));
    assertEquals(1, off.monitoredJudged(MonitoredRule.GOV_VOTE_ORDER));

    System.setProperty(MonitoredRule.GOV_VOTE_ORDER.property(), "true");
    BlockValidator on = validator();
    ValidationException refused = assertThrows(ValidationException.class, () -> on.check(10, body));
    assertTrue(refused.getMessage().contains("GOV_VOTE_ORDER"), refused.getMessage());
    assertEquals(1, on.monitoredDivergenceCount(MonitoredRule.GOV_VOTE_ORDER));

    // flag on, a conforming order: still accepted
    ConwayBlockBody good =
        new ConwayBlockBody(List.of(blockTx(proposer(), true), blockTx(voterOnProposer(), true)));
    assertTrue(validator().check(10, good));
  }

  /** Regression CN25: BLOCK_BODY_SIZE is count-only by default; only its property enforces it. */
  @Test
  void cn25BlockBodySizeIsNotEnforcedByDefault() {
    assertFalse(MonitoredRule.BLOCK_BODY_SIZE.enforcementConfigured());
    System.setProperty(MonitoredRule.BLOCK_BODY_SIZE.property(), "true");
    assertTrue(MonitoredRule.BLOCK_BODY_SIZE.enforcementConfigured());
  }

}
