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
package com.zw3rk.bean.ledger.conway.regression;

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.account;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposalWithAnchor;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposing;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.withdrawing;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * RV3: during the Conway bootstrap phase only a bootstrap action may be proposed.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/}: {@code
 * checkBootstrapProposal} ({@code Rules/Gov.hs:435-443}) fails a proposal with {@code
 * DisallowedProposalDuringBootstrap} (GOV Sum 12) while {@code hardforkConwayBootstrapPhase} holds
 * ({@code Era.hs:257-258}: protocol major 9) and the action is not {@code isBootstrapAction}
 * ({@code Rules/Gov.hs:633-639}: {@code ParameterChange} of any update, {@code HardForkInitiation}
 * and {@code InfoAction}). {@code processProposal} runs it first ({@code Rules/Gov.hs:483-484}), so
 * it is the failure reported ahead of every other proposal test of the same proposal.
 *
 * <p>Bean modelled the error and its codec but never threw it, so a pv-9 node admitted, forged and
 * applied a TreasuryWithdrawals, UpdateCommittee, NoConfidence or NewConstitution proposal.
 */
final class Regression_rv3_disallowed_proposal_during_bootstrap {

  private static final int BOOTSTRAP = 9;
  private static final int POST_BOOTSTRAP = 10;

  /** The kinds {@code isBootstrapAction} refuses. */
  private static final Map<String, GovAction> DISALLOWED =
      Map.of(
          "TreasuryWithdrawals",
          withdrawing(Optional.empty(), account(0x31)),
          "UpdateCommittee",
          new GovAction.UpdateCommittee(Optional.empty()),
          "NoConfidence",
          new GovAction.NoConfidence(Optional.empty()),
          "NewConstitution",
          new GovAction.NewConstitution(
              Optional.empty(),
              Optional.empty(),
              Optional.of(
                  new com.zw3rk.bean.ledger.conway.Cert.Anchor("https://c.example", id(8)))));

  /** The kinds it allows. */
  private static final Map<String, GovAction> ALLOWED =
      Map.of(
          "InfoAction",
          new GovAction.InfoAction(),
          "ParameterChange",
          parameterChange(Optional.empty(), Optional.empty()),
          "HardForkInitiation",
          new GovAction.HardForkInitiation(
              Optional.empty(), new Governance.ProtocolVersion(10, 0)));

  private static Transaction proposingOne(int seed, GovAction action) {
    // Anchored, so the refusal's envelope carries the procedure (review N3-1).
    return proposing(seed, input(seed), proposalWithAnchor(account(0x60), action));
  }

  private static LedgerValidator block(int seed, int major) {
    LedgerValidator v = blockValidator(input(seed));
    v.setProtocolMajor(major);
    v.beginBlock();
    return v;
  }

  private static LedgerValidator admission(int seed, int major) {
    LedgerValidator v = admissionValidator(input(seed));
    v.setGovState(GovState.EMPTY);
    v.setEnactedGovView(
        new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, Optional.empty()));
    v.setProtocolMajor(major);
    return v;
  }

  private static void assertDisallowed(ValidationException refused, String name) {
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
        refused.structuredError().orElseThrow(() -> new AssertionError(name + ": " + refused)),
        name + ": " + refused.getMessage());
  }

  // ---- (-) pv 9 ----------------------------------------------------------------------------

  @Test
  void theBlockPathRefusesEveryNonBootstrapProposalAtMajorNine() {
    int[] seed = {1};
    DISALLOWED.forEach(
        (name, action) -> {
          Transaction tx = proposingOne(seed[0], action);
          LedgerValidator v = block(seed[0]++, BOOTSTRAP);
          assertDisallowed(
              assertThrows(
                  ValidationException.class, () -> v.applyBlockTransaction(inBlock(tx), 10), name),
              name);
        });
  }

  @Test
  void admissionRefusesEveryNonBootstrapProposalAtMajorNine() {
    int[] seed = {11};
    DISALLOWED.forEach(
        (name, action) -> {
          Transaction tx = proposingOne(seed[0], action);
          LedgerValidator v = admission(seed[0]++, BOOTSTRAP);
          assertDisallowed(
              assertThrows(ValidationException.class, () -> v.applyTransaction(tx, noWits()), name),
              name);
        });
  }

  /**
   * The mempool refuses it too. This transaction has no Plutus, so it skips the mempool's early GOV
   * read (NDC-12, Plutus transactions only) and is refused by full validation; the early read is
   * pinned by {@code Regression_rv3_mempool_early_gov_read_refuses_a_bootstrap_proposal}.
   */
  @Test
  void theMempoolRefusesANonBootstrapProposalAtMajorNine() {
    Mempool mempool = NdcGovFixtures.mempool(input(21));
    mempool.setEnactedGovViewSource(
        () ->
            new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, Optional.empty()));
    mempool.setProtocolMajor(BOOTSTRAP);
    Mempool.Result result =
        mempool.admit(
            MempoolTxs.signedOf(proposingOne(21, new GovAction.NoConfidence(Optional.empty())))
                .standalone());
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(
        rejected.reason().contains("DisallowedProposalDuringBootstrap"), rejected.toString());
  }

  /**
   * upstream runs the bootstrap test before every other proposal test, so a zero-sum treasury
   * withdrawal at pv 9 is reported as DisallowedProposalDuringBootstrap, not
   * ZeroTreasuryWithdrawals.
   */
  @Test
  void theBootstrapTestIsReportedAheadOfTheOtherProposalTests() {
    Transaction tx = proposingOne(31, withdrawing(Optional.empty()));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> block(31, BOOTSTRAP).applyBlockTransaction(inBlock(tx), 10));
    assertDisallowed(refused, "zero-sum TreasuryWithdrawals");
  }

  /** A disallowed proposal after an allowed one in the same transaction is still refused. */
  @Test
  void aDisallowedSecondProposalIsRefused() {
    Transaction tx =
        proposing(
            32,
            input(32),
            proposalWithAnchor(account(0x60), new GovAction.InfoAction()),
            proposalWithAnchor(account(0x60), new GovAction.NoConfidence(Optional.empty())));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> block(32, BOOTSTRAP).applyBlockTransaction(inBlock(tx), 10));
    assertDisallowed(refused, "second proposal");
  }

  // ---- (+) the allowed kinds at pv 9, and pv 10 ----------------------------------------------

  @Test
  void theBootstrapActionsAreAcceptedAtMajorNine() {
    int[] seed = {41};
    ALLOWED.forEach(
        (name, action) -> {
          Transaction tx = proposingOne(seed[0], action);
          LedgerValidator v = block(seed[0]++, BOOTSTRAP);
          assertDoesNotThrow(() -> v.applyBlockTransaction(inBlock(tx), 10), name);
        });
    Transaction info = proposingOne(51, new GovAction.InfoAction());
    assertDoesNotThrow(() -> admission(51, BOOTSTRAP).applyTransaction(info, noWits()));
  }

  @Test
  void majorTenIsUnaffected() {
    int[] seed = {61};
    DISALLOWED.forEach(
        (name, action) -> {
          Transaction tx = proposingOne(seed[0], action);
          LedgerValidator v = block(seed[0]++, POST_BOOTSTRAP);
          assertDoesNotThrow(() -> v.applyBlockTransaction(inBlock(tx), 10), name);
        });
  }
}
