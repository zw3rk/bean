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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * P15: the two GOV vote rules that depend on more than the action's type.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/}:
 *
 * <ul>
 *   <li>{@code checkVotersAreValid} fails a vote with {@code DisallowedVoters} unless the voter's
 *       role may vote on the action ({@code Rules/Gov.hs:364-376}). For a stake pool that is {@code
 *       isStakePoolVotingAllowed} ({@code Governance/Internal.hs:350-358}), and on a {@code
 *       ParameterChange} {@code votingStakePoolThresholdInternal} answers {@code NoVotingAllowed}
 *       unless the update touches a {@code SecurityGroup} parameter ({@code paramChangeThreshold},
 *       {@code Governance/Internal.hs:387-406}; the groups are the {@code PPGroups} tags of {@code
 *       ConwayPParams}, {@code PParams.hs:645-709}).
 *   <li>{@code checkBootstrapVotes} fails a vote with {@code DisallowedVotesDuringBootstrap} while
 *       {@code hardforkConwayBootstrapPhase} holds (protocol major 9, {@code Era.hs:257-258}): a
 *       DRep may vote on {@code InfoAction} only, every other voter on a bootstrap action only
 *       ({@code ParameterChange}, {@code HardForkInitiation}, {@code InfoAction}; {@code
 *       Rules/Gov.hs:378-391, 633-639}).
 * </ul>
 *
 * <p>bean let a stake pool vote on every {@code ParameterChange} and never read the protocol major.
 */
final class Regression_p15_disallowed_governance_votes {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {31: 500000000}}: drepDeposit, {@code GovGroup}/{@code NoStakePoolGroup}. */
  private static final byte[] DREP_DEPOSIT_ONLY = HEX.parseHex("a1181f1a1dcd6500");

  /** {@code {0: 44}}: txFeePerByte, {@code EconomicGroup}/{@code SecurityGroup}. */
  private static final byte[] MIN_FEE_A = HEX.parseHex("a100182c");

  /** {@code {31: 500000000, 30: 100000000000}}: drepDeposit and govActionDeposit (security). */
  private static final byte[] DREP_AND_GOV_ACTION_DEPOSIT =
      HEX.parseHex("a2181f1a1dcd6500181e1b000000174876e800");

  private static final Governance.GovActionId ACTION =
      new Governance.GovActionId(filled(32, 0x09), 0);

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);

  private static final Governance.Voter SPO =
      new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
  private static final Governance.Voter DREP =
      new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0xCC));
  private static final Governance.Voter DREP_SCRIPT =
      new Governance.Voter(Governance.Role.DREP_SCRIPT, filled(28, 0xCD));
  private static final Governance.Voter COMMITTEE =
      new Governance.Voter(Governance.Role.CC_HOT_KEY, MempoolTxs.keyHash(0xBB));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Governance.GovAction parameterChange(byte[] update) {
    return new Governance.GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static Governance.GovAction noConfidence() {
    return new Governance.GovAction.NoConfidence(Optional.empty());
  }

  private static Governance.GovAction hardFork() {
    return new Governance.GovAction.HardForkInitiation(
        Optional.empty(), new Governance.ProtocolVersion(10, 0));
  }

  /** A balanced transaction casting one vote by {@code voter} on {@link #ACTION}. */
  private static Transaction voteBy(Governance.Voter voter) {
    return new Transaction(
        Blake2b.hash256(new byte[] {15}),
        List.of(SPENT),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1000))),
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
        new Governance.TxGovernance(List.of(), Map.of(voter, Map.of(ACTION, Governance.Vote.YES))));
  }

  /** A validator over one spendable input that resolves {@link #ACTION} to {@code action}. */
  private static LedgerValidator validator(Governance.GovAction action, int protocolMajor) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1000));
    LedgerValidator validator =
        new LedgerValidator(
            utxo, null, -1, id -> id.equals(ACTION) ? Optional.of(action) : Optional.empty());
    validator.setProtocolMajor(protocolMajor);
    return validator;
  }

  /** The two paths a transaction is applied through: a followed block and mempool admission. */
  private static List<Consumer<LedgerValidator>> bothPaths(Transaction tx) {
    return List.of(
        validator ->
            validator.applyBlockTransaction(
                new ConwayBlockBody.BlockTransaction(
                    tx, filled(50, 0), MempoolTxs.voterSignatures(tx), filled(20, 0), null, true)),
        validator -> validator.applyTransaction(tx, MempoolTxs.voterSignatures(tx)));
  }

  private static void refused(
      Governance.Voter voter, Governance.GovAction action, int protocolMajor, String rule) {
    for (Consumer<LedgerValidator> apply : bothPaths(voteBy(voter))) {
      LedgerValidator validator = validator(action, protocolMajor);
      ValidationException refusal =
          assertThrows(ValidationException.class, () -> apply.accept(validator));
      assertTrue(refusal.getMessage().contains("(" + rule + ")"), refusal.getMessage());
      assertTrue(validator.contains(SPENT), "a refused vote spends nothing");
    }
  }

  private static void accepted(
      Governance.Voter voter, Governance.GovAction action, int protocolMajor) {
    for (Consumer<LedgerValidator> apply : bothPaths(voteBy(voter))) {
      LedgerValidator validator = validator(action, protocolMajor);
      apply.accept(validator);
      assertFalse(validator.contains(SPENT), "an allowed vote is applied");
    }
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A stake pool may not vote on a parameter change that touches no security parameter. */
  @Test
  void aPoolVoteOnANonSecurityParameterChangeIsRefused() {
    refused(SPO, parameterChange(DREP_DEPOSIT_ONLY), 11, "DisallowedVoters");
    refused(SPO, parameterChange(DREP_DEPOSIT_ONLY), 10, "DisallowedVoters");
  }

  /** The refusal carries the wire failure, {@code DisallowedVoters [(voter, govActionId)]}. */
  @Test
  void theRefusedPoolVoteIsReportedAsDisallowedVoters() {
    LedgerValidator validator = validator(parameterChange(DREP_DEPOSIT_ONLY), 11);
    ValidationException refusal =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(voteBy(SPO), new WitnessSet(List.of())));
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedVoters.class, refusal.structuredError().orElseThrow());
  }

  /** (−) During the bootstrap phase a DRep may vote on an info action only. */
  @Test
  void aDRepVoteOnANonInfoActionIsRefusedDuringBootstrap() {
    refused(DREP, noConfidence(), 9, "DisallowedVotesDuringBootstrap");
    refused(DREP, hardFork(), 9, "DisallowedVotesDuringBootstrap");
    refused(DREP_SCRIPT, parameterChange(MIN_FEE_A), 9, "DisallowedVotesDuringBootstrap");
  }

  /** (−) During the bootstrap phase no other voter may vote on a non-bootstrap action. */
  @Test
  void aVoteOnANonBootstrapActionIsRefusedDuringBootstrap() {
    refused(SPO, noConfidence(), 9, "DisallowedVotesDuringBootstrap");
    refused(
        COMMITTEE,
        new Governance.GovAction.NewConstitution(Optional.empty()),
        9,
        "DisallowedVotesDuringBootstrap");
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A stake pool votes on a parameter change that touches a security parameter. */
  @Test
  void aPoolVoteOnASecurityParameterChangeIsAccepted() {
    accepted(SPO, parameterChange(MIN_FEE_A), 11);
    accepted(SPO, parameterChange(DREP_AND_GOV_ACTION_DEPOSIT), 11);
    accepted(SPO, parameterChange(MIN_FEE_A), 9); // a bootstrap action, and a security one
  }

  /** (+) The pool's other allowed actions, and the committee and DRep on a parameter change. */
  @Test
  void theOtherAllowedVotesStayAccepted() {
    accepted(SPO, hardFork(), 11);
    accepted(SPO, noConfidence(), 11);
    accepted(SPO, new Governance.GovAction.InfoAction(), 11);
    accepted(COMMITTEE, parameterChange(DREP_DEPOSIT_ONLY), 11);
    accepted(DREP, parameterChange(DREP_DEPOSIT_ONLY), 11);
  }

  /** (+) Outside the bootstrap phase a DRep votes on every action; inside it, on an info action. */
  @Test
  void theBootstrapRuleBindsAtProtocolMajorNineOnly() {
    accepted(DREP, noConfidence(), 10);
    accepted(DREP, noConfidence(), 11);
    accepted(SPO, noConfidence(), 10);
    accepted(DREP, new Governance.GovAction.InfoAction(), 9);
    accepted(SPO, hardFork(), 9);
    accepted(COMMITTEE, parameterChange(DREP_DEPOSIT_ONLY), 9);
  }
}
