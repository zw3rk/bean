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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18: the committee the COMMITTEE_CERTS / COMMITTEE_VOTERS block rules judge against is the
 * committee of the block's PARENT state, not whatever the live source says when the leg is judged.
 *
 * <ul>
 *   <li>a leg that starts in an epoch the state has not entered is judged against no committee (the
 *       boundary enacts and prunes the committee before its first block), counted as abstained;
 *   <li>a captured MONITOR hand-off judges against the committee at the captured parent point;
 *   <li>a point the committee view does not retain is not judged, never judged against the live
 *       committee;
 *   <li>a divergence carries the slot of its block.
 * </ul>
 */
final class Regression_ndc4_b18_committee_is_pinned_to_the_parent_state {

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xA1), 0);
  private static final Credential MEMBER = Credential.keyHash(filled(28, 0x01));
  // RV1: a ring key, so the vote can carry its witness (Conway/UTxO.hs:182-195).
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));
  private static final long SLOT = 1_000;
  private static final byte[] HASH = filled(32, 0x77);

  /** MEMBER is seated and has authorised HOT. */
  private static final ConstitutionalCommitteeState AUTHORISED =
      ConstitutionalCommitteeState.of(Map.of(MEMBER, Optional.of(HOT)), Map.of(MEMBER, 500L));

  /** MEMBER is seated and has authorised nobody: a vote by HOT is a VotersDoNotExist. */
  private static final ConstitutionalCommitteeState NOT_AUTHORISED =
      ConstitutionalCommitteeState.of(Map.of(), Map.of(MEMBER, 500L));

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

  /** A ledger whose state is in {@code stateEpoch}; the block's slot is in epoch 5. */
  private static TickedLedgerView.Source ledgerInEpoch(long stateEpoch) {
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return stateEpoch;
      }

      @Override
      public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
        return Optional.empty(); // the transition cannot be shown: the leg abstains
      }

      @Override
      public Set<String> poolsChangedAtBoundary(long epoch) {
        return Set.of();
      }
    };
  }

  private static BlockValidator validator(
      ConstitutionalCommitteeState live,
      Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(10_000_000L));
    BlockValidator v = new BlockValidator(utxo, null, -1, true);
    v.setValidationCertStateSource((credentials, pools) -> CertState.EMPTY);
    v.setGovStateSource(() -> GovState.EMPTY);
    v.setEpochOfSlot(slot -> 5L);
    v.setEnactedProtocolMajor(() -> 10);
    v.setCommitteeSource(() -> live);
    v.setCommitteeAtPoint(atPoint);
    return v;
  }

  // ---- the epoch boundary ----------------------------------------------------------------------

  /**
   * (-) The state is in epoch 4, the block in epoch 5: the boundary between them can enact an
   * UpdateCommittee and prunes the hot keys, and neither is shown. The live committee does not
   * authorise HOT, so judging against it would count a divergence the network does not have; the
   * rule abstains instead, and says so.
   */
  @Test
  void aLegPastTheEpochBoundaryIsNotJudgedAgainstTheStatesCommittee() {
    BlockValidator v = validator(NOT_AUTHORISED, null);
    v.setTickedLedger(ledgerInEpoch(4));

    assertTrue(v.check(SLOT, HASH, blockWithACommitteeVote()), "count-only: the block is taken");

    assertEquals(0, v.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(1, v.boundaryAbstained(), "the committee vote is counted as left out");
  }

  /** (+) The same block in the state's own epoch is judged, counted, and attributed to its slot. */
  @Test
  void aLegInTheStatesEpochIsJudgedAndTheDivergenceCarriesItsSlot() {
    BlockValidator v = validator(NOT_AUTHORISED, null);
    v.setTickedLedger(ledgerInEpoch(5));

    assertTrue(v.check(SLOT, HASH, blockWithACommitteeVote()));

    assertEquals(1, v.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(0, v.boundaryAbstained());
    List<String> details = v.monitoredDivergenceDetails(MonitoredRule.COMMITTEE_VOTERS);
    assertTrue(details.get(0).startsWith("slot " + SLOT + ": "), details.toString());
  }

  // ---- a captured MONITOR hand-off -------------------------------------------------------------

  /**
   * (+) A hand-off captured at a parent point judges against the committee AT that point: the live
   * source has since moved on (HOT is not authorised any more), the parent's committee authorises
   * it, so the vote agrees with the network.
   */
  @Test
  void aCapturedHandOffJudgesAgainstTheCommitteeAtItsParent() {
    LedgerPoint parent = new LedgerPoint(900, filled(32, 0x66));
    BlockValidator live = validator(NOT_AUTHORISED, p -> Optional.of(AUTHORISED));

    BlockValidator pinned = live.captureParentFork(parent);

    assertTrue(pinned.check(SLOT, HASH, blockWithACommitteeVote()));
    assertEquals(1, pinned.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(0, pinned.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
  }

  /** (-) ...and the committee at the parent that does not authorise HOT counts the divergence. */
  @Test
  void aCapturedHandOffCountsAgainstTheCommitteeAtItsParentEvenIfTheLiveOneAgrees() {
    LedgerPoint parent = new LedgerPoint(900, filled(32, 0x66));
    BlockValidator live = validator(AUTHORISED, p -> Optional.of(NOT_AUTHORISED));

    BlockValidator pinned = live.captureParentFork(parent);

    assertTrue(pinned.check(SLOT, HASH, blockWithACommitteeVote()));
    assertEquals(1, pinned.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
  }

  /**
   * (-) A parent point the committee view does not retain: the rule is not judged. It is never
   * judged against the live committee, which is another point's.
   */
  @Test
  void aParentPointThatIsNotRetainedIsNotJudgedAgainstTheLiveCommittee() {
    LedgerPoint parent = new LedgerPoint(900, filled(32, 0x66));
    BlockValidator live = validator(NOT_AUTHORISED, p -> Optional.empty());

    BlockValidator pinned = live.captureParentFork(parent);

    assertTrue(pinned.check(SLOT, HASH, blockWithACommitteeVote()));
    assertEquals(0, pinned.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(0, pinned.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    assertFalse(pinned.committeeAt(parent).known());
  }
}
