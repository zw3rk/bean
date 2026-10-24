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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * NDC-3 / NDC-4 (GOV): the pure checks of {@link GovStateChecks} that judge against the enacted or
 * accumulated state: vote expiry, prev-action chaining by lineage, treasury-withdrawal account
 * existence and the guardrails script hash. Upstream: cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs} ({@code :356-362}, {@code :420-426},
 * {@code :504-519}, {@code :564-566}) and {@code Governance/Proposals.hs:297-333}; the relays'
 * {@code cardano-ledger-conway-1.22.1.0} has the same text.
 *
 * <p>These sit beside {@code GovStateChecksTest}, whose cases for the earlier forms are untouched.
 */
final class GovStateChecksNdcTest {

  private static final byte[] TX = bytes(32, 0x11);
  private static final byte[] OTHER_TX = bytes(32, 0x22);

  private static byte[] bytes(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static GovActionId id(byte[] tx, int index) {
    return new GovActionId(tx, index);
  }

  private static Voter voter(Role role, int b) {
    return new Voter(role, bytes(28, b));
  }

  private static ProposalProcedure proposal(GovAction action) {
    return new ProposalProcedure(0, bytes(29, 0xE0), action);
  }

  private static GovAction.ParameterChange paramChange(Optional<GovActionId> prev) {
    return new GovAction.ParameterChange(prev, new byte[] {(byte) 0xa0}, Optional.empty());
  }

  // ---- votesOnExpiredActions ---------------------------------------------------------------

  @Test
  void aVoteIsOnAnExpiredActionOnlyPastItsLastEpoch() {
    GovActionId action = id(OTHER_TX, 0);
    TxGovernance gov =
        new TxGovernance(List.of(), Map.of(voter(Role.DREP_KEY, 1), Map.of(action, Vote.YES)));

    // (+) in the last epoch the vote still counts (curEpoch <= gasExpiresAfter), before it too.
    assertTrue(GovStateChecks.votesOnExpiredActions(gov, Map.of(action, 5L), 5).isEmpty());
    assertTrue(GovStateChecks.votesOnExpiredActions(gov, Map.of(action, 5L), 4).isEmpty());
    // (-) one epoch later the action is tabled but expired.
    List<GovStateChecks.ExpiredVote> expired =
        GovStateChecks.votesOnExpiredActions(gov, Map.of(action, 5L), 6);
    assertEquals(1, expired.size());
    assertEquals(action, expired.get(0).action());
    assertEquals(voter(Role.DREP_KEY, 1), expired.get(0).voter());
  }

  @Test
  void anActionWithoutARecordedExpiryIsNotJudged() {
    GovActionId action = id(OTHER_TX, 0);
    TxGovernance gov =
        new TxGovernance(List.of(), Map.of(voter(Role.POOL_KEY, 1), Map.of(action, Vote.NO)));
    assertTrue(GovStateChecks.votesOnExpiredActions(gov, Map.of(), 99).isEmpty());
    assertTrue(GovStateChecks.votesOnExpiredActions(gov, null, 99).isEmpty());
    assertTrue(
        GovStateChecks.votesOnExpiredActions(gov, Map.of(id(OTHER_TX, 9), 1L), 99).isEmpty());
  }

  // ---- invalidPrevActions ------------------------------------------------------------------

  private static final GovStateChecks.PrevRoots GENESIS = GovStateChecks.PrevRoots.GENESIS;

  private static Function<GovActionId, GovAction> tabled(Map<GovActionId, GovAction> actions) {
    return actions::get;
  }

  @Test
  void aParentMustBeTheRootOfItsOwnLineageOrATabledActionOfIt() {
    GovActionId constitution = id(OTHER_TX, 0);
    Map<GovActionId, GovAction> tabled =
        Map.of(constitution, new GovAction.NewConstitution(Optional.empty()));
    ProposalProcedure chained = proposal(paramChange(Optional.of(constitution)));

    // (-) 00149: the parent is tabled, but as a constitution: another lineage's forest.
    List<GovStateChecks.InvalidPrev> bad =
        GovStateChecks.invalidPrevActions(
            List.of(chained), Optional.of(GENESIS), tabled(tabled), TX);
    assertEquals(1, bad.size());
    assertEquals(0, bad.get(0).index());
    assertTrue(bad.get(0).detail().contains("another lineage"), bad.get(0).detail());

    // (+) the same parent for a proposal of its own lineage.
    assertTrue(
        GovStateChecks.invalidPrevActions(
                List.of(proposal(new GovAction.NewConstitution(Optional.of(constitution)))),
                Optional.of(GENESIS),
                tabled(tabled),
                TX)
            .isEmpty());
  }

  @Test
  void aParentThatIsNeitherRootNorTabledIsRefusedOnlyWhenTheRootsAreKnown() {
    ProposalProcedure orphan = proposal(paramChange(Optional.of(id(OTHER_TX, 7))));

    // (-) roots known: the parent is not the root and is in no forest.
    assertEquals(
        1,
        GovStateChecks.invalidPrevActions(
                List.of(orphan), Optional.of(GENESIS), tabled(Map.of()), TX)
            .size());
    // (+) roots unknown: a parent that is not tabled could be the root, so it is not judged.
    assertTrue(
        GovStateChecks.invalidPrevActions(List.of(orphan), Optional.empty(), tabled(Map.of()), TX)
            .isEmpty());
    // (+) the parent is the root.
    GovStateChecks.PrevRoots rooted =
        new GovStateChecks.PrevRoots(
            Optional.of(id(OTHER_TX, 7)), Optional.empty(), Optional.empty(), Optional.empty());
    assertTrue(
        GovStateChecks.invalidPrevActions(
                List.of(orphan), Optional.of(rooted), tabled(Map.of()), TX)
            .isEmpty());
    // (-) the genesis parent after a root was enacted (00150's shape).
    assertEquals(
        1,
        GovStateChecks.invalidPrevActions(
                List.of(proposal(paramChange(Optional.empty()))),
                Optional.of(rooted),
                tabled(Map.of()),
                TX)
            .size());
  }

  @Test
  void anEarlierProposalOfTheSameTransactionIsAParentButOnlyInItsOwnLineage() {
    GovActionId first = id(TX, 0);
    // (+) a later parameter change chains on the earlier one of the transaction.
    assertTrue(
        GovStateChecks.invalidPrevActions(
                List.of(
                    proposal(paramChange(Optional.empty())),
                    proposal(paramChange(Optional.of(first)))),
                Optional.of(GENESIS),
                tabled(Map.of()),
                TX)
            .isEmpty());
    // (-) a constitution on the earlier parameter change: the wrong lineage.
    List<GovStateChecks.InvalidPrev> bad =
        GovStateChecks.invalidPrevActions(
            List.of(
                proposal(paramChange(Optional.empty())),
                proposal(new GovAction.NewConstitution(Optional.of(first)))),
            Optional.of(GENESIS),
            tabled(Map.of()),
            TX);
    assertEquals(1, bad.size());
    assertEquals(1, bad.get(0).index());
    // (-) a proposal cannot be its own, or a later, parent.
    assertEquals(
        1,
        GovStateChecks.invalidPrevActions(
                List.of(proposal(paramChange(Optional.of(id(TX, 0))))),
                Optional.of(GENESIS),
                tabled(Map.of()),
                TX)
            .size());
  }

  @Test
  void noConfidenceAndUpdateCommitteeShareOneLineage() {
    GovActionId noConfidence = id(OTHER_TX, 0);
    Map<GovActionId, GovAction> tabled =
        Map.of(noConfidence, new GovAction.NoConfidence(Optional.empty()));
    assertTrue(
        GovStateChecks.invalidPrevActions(
                List.of(proposal(new GovAction.UpdateCommittee(Optional.of(noConfidence)))),
                Optional.of(GENESIS),
                tabled(tabled),
                TX)
            .isEmpty());
  }

  @Test
  void actionsWithoutAParentAreNeverRefused() {
    GovActionId anything = id(OTHER_TX, 0);
    Map<GovActionId, GovAction> tabled = Map.of(anything, new GovAction.InfoAction());
    assertTrue(
        GovStateChecks.invalidPrevActions(
                List.of(
                    proposal(new GovAction.InfoAction()),
                    proposal(
                        new GovAction.TreasuryWithdrawals(
                            List.of(bytes(29, 0xE0)), List.of(1L), 1L, Optional.empty()))),
                Optional.of(GENESIS),
                tabled(tabled),
                TX)
            .isEmpty());
  }

  @Test
  void aRefusedProposalIsNotAParentOfALaterOne() {
    // The first proposal fails; the fold stops there and reports it alone.
    List<GovStateChecks.InvalidPrev> bad =
        GovStateChecks.invalidPrevActions(
            List.of(
                proposal(paramChange(Optional.of(id(OTHER_TX, 5)))),
                proposal(paramChange(Optional.of(id(TX, 0))))),
            Optional.of(GENESIS),
            tabled(Map.of()),
            TX);
    assertEquals(1, bad.size());
    assertEquals(0, bad.get(0).index());
  }

  // ---- unregisteredTreasuryAccounts --------------------------------------------------------

  private static byte[] keyAccount(int b) {
    byte[] a = bytes(29, b);
    a[0] = (byte) 0xE1;
    return a;
  }

  private static byte[] scriptAccount(int b) {
    byte[] a = bytes(29, b);
    a[0] = (byte) 0xF1;
    return a;
  }

  private static GovAction.TreasuryWithdrawals withdrawing(byte[]... accounts) {
    return new GovAction.TreasuryWithdrawals(List.of(accounts), List.of(), 1L, Optional.empty());
  }

  @Test
  void onlyTheUnregisteredWithdrawalTargetsAreNamed() {
    CertState registered = CertState.EMPTY.registerStakeKey(Credential.keyHash(bytes(28, 0x30)), 0);

    // (-) one of two targets is missing: exactly that one.
    List<byte[]> missing =
        GovStateChecks.unregisteredTreasuryAccounts(
            withdrawing(keyAccount(0x30), keyAccount(0x31)), registered);
    assertEquals(1, missing.size());
    assertArrayEquals(keyAccount(0x31), missing.get(0));

    // (+) all registered.
    assertTrue(
        GovStateChecks.unregisteredTreasuryAccounts(withdrawing(keyAccount(0x30)), registered)
            .isEmpty());
    // No state: nothing is judged.
    assertTrue(
        GovStateChecks.unregisteredTreasuryAccounts(withdrawing(keyAccount(0x31)), null).isEmpty());
  }

  @Test
  void aKeyAccountIsNotTheScriptAccountOfTheSameHash() {
    CertState registered = CertState.EMPTY.registerStakeKey(Credential.keyHash(bytes(28, 0x30)), 0);
    List<byte[]> missing =
        GovStateChecks.unregisteredTreasuryAccounts(withdrawing(scriptAccount(0x30)), registered);
    assertEquals(1, missing.size(), "a credential is key or script, not a bare hash");
  }

  @Test
  void missingTargetsComeInUpstreamsMapKeyOrder() {
    // AccountAddress orders by network, then script before key, then hash.
    byte[] mainnetKey = keyAccount(0x40);
    byte[] testnetKey = bytes(29, 0x41);
    testnetKey[0] = (byte) 0xE0;
    byte[] testnetScript = bytes(29, 0x42);
    testnetScript[0] = (byte) 0xF0;
    byte[] testnetKeyLow = bytes(29, 0x10);
    testnetKeyLow[0] = (byte) 0xE0;

    List<byte[]> missing =
        GovStateChecks.unregisteredTreasuryAccounts(
            withdrawing(mainnetKey, testnetKey, testnetScript, testnetKeyLow), CertState.EMPTY);

    assertEquals(4, missing.size());
    assertArrayEquals(testnetScript, missing.get(0));
    assertArrayEquals(testnetKeyLow, missing.get(1));
    assertArrayEquals(testnetKey, missing.get(2));
    assertArrayEquals(mainnetKey, missing.get(3));
  }

  // ---- guardrailMismatch -------------------------------------------------------------------

  private static final byte[] SCRIPT_A = bytes(28, 0xA1);
  private static final byte[] SCRIPT_B = bytes(28, 0xB2);

  @Test
  void theGuardrailsHashMustEqualTheConstitutionsInAllFiveShapes() {
    GovAction none = paramChange(Optional.empty());
    GovAction withA =
        new GovAction.ParameterChange(
            Optional.empty(), new byte[] {(byte) 0xa0}, Optional.of(SCRIPT_A));

    // (-) 00191: a policy the constitution has no script for.
    ConwayApplyTxErr.InvalidGuardrailsScriptHash extra =
        GovStateChecks.guardrailMismatch(withA, Optional.empty()).orElseThrow();
    assertArrayEquals(SCRIPT_A, extra.provided());
    assertEquals(null, extra.expected());
    // (-) 00192: the policy omitted against a constitution that names one.
    ConwayApplyTxErr.InvalidGuardrailsScriptHash omitted =
        GovStateChecks.guardrailMismatch(none, Optional.of(SCRIPT_A)).orElseThrow();
    assertEquals(null, omitted.provided());
    assertArrayEquals(SCRIPT_A, omitted.expected());
    // (-) 00193: another script.
    ConwayApplyTxErr.InvalidGuardrailsScriptHash other =
        GovStateChecks.guardrailMismatch(withA, Optional.of(SCRIPT_B)).orElseThrow();
    assertArrayEquals(SCRIPT_A, other.provided());
    assertArrayEquals(SCRIPT_B, other.expected());

    // (+) equal: both absent, or the same script.
    assertTrue(GovStateChecks.guardrailMismatch(none, Optional.empty()).isEmpty());
    assertTrue(GovStateChecks.guardrailMismatch(withA, Optional.of(SCRIPT_A.clone())).isEmpty());
  }

  @Test
  void theTreasuryWithdrawalCarriesTheSamePolicyTest() {
    GovAction.TreasuryWithdrawals plain = withdrawing(keyAccount(1));
    GovAction.TreasuryWithdrawals policed =
        new GovAction.TreasuryWithdrawals(
            List.of(keyAccount(1)), List.of(1L), 1L, Optional.of(SCRIPT_A));
    // (-) 00194 and 00195.
    assertTrue(GovStateChecks.guardrailMismatch(policed, Optional.empty()).isPresent());
    assertTrue(GovStateChecks.guardrailMismatch(plain, Optional.of(SCRIPT_A)).isPresent());
    // (+)
    assertTrue(GovStateChecks.guardrailMismatch(policed, Optional.of(SCRIPT_A)).isEmpty());
  }

  @Test
  void theOtherActionsCarryNoPolicyToCheck() {
    assertTrue(
        GovStateChecks.guardrailMismatch(new GovAction.InfoAction(), Optional.of(SCRIPT_A))
            .isEmpty());
    assertTrue(
        GovStateChecks.guardrailMismatch(
                new GovAction.NewConstitution(Optional.empty()), Optional.of(SCRIPT_A))
            .isEmpty());
  }
}
