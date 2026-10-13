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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import org.junit.jupiter.api.Test;

/**
 * N9: a deregistration on a transaction that carries sub-transactions refunds the deposit the
 * registration recorded and no more, as it does on a transaction that carries none.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code unreg_cert}: {@code checkInvalidRefund} compares the declared refund with {@code
 *       accountState ^. depositAccountStateL} and fails {@code RefundIncorrectDELEG} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:245-259}, applied at {@code
 *       :268});
 *   <li>{@code unreg_drep_cert}: the refund must equal {@code drepState ^. drepDepositL}, else
 *       {@code ConwayDRepIncorrectRefund} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242}), which Dijkstra's
 *       GOVCERT runs unchanged ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
 *       GovCert.hs:116}, as {@code DijkstraDRepIncorrectRefund});
 *   <li>the consumed side counts the recorded deposit, never the declared coin ({@code
 *       getConsumedDijkstraValue}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 *       UTxO.hs:78-103}).
 * </ul>
 *
 * The relays' {@code cardano-ledger-conway-1.22.1.0} has the same two certificate rules ({@code
 * Conway/Rules/Deleg.hs:245-259}, {@code Conway/Rules/GovCert.hs:237-245}).
 *
 * <p>bean's aggregate conservation counted the declared refund as consumed, and the path that
 * judges a hierarchy never compared it with a recorded deposit or with the parameter that bounds
 * one. A parent could therefore declare any refund and pay it out.
 */
final class Regression_n9_hierarchy_refund_is_the_recorded_deposit {

  private static final long INFLATED = 1_000_000_000_000_000L;

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) An {@code unreg_cert} on the parent that refunds far more than any key deposit. */
  @Test
  void aParentStakeDeregistrationCannotRefundMoreThanTheKeyDeposit() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregStake(INFLATED), INFLATED);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("RefundIncorrectDELEG"), refused.getMessage());
  }

  /** (−) An {@code unreg_drep_cert} on the parent that refunds more than any DRep deposit. */
  @Test
  void aParentDRepDeregistrationCannotRefundMoreThanTheDRepDeposit() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregDRep(INFLATED), INFLATED);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("ConwayDRepIncorrectRefund"), refused.getMessage());
  }

  /**
   * (−) With the deposit on record the refund must equal it: one lovelace more is refused although
   * it is below the parameter.
   */
  @Test
  void aRefundAboveTheRecordedDepositIsRefused() {
    long recorded = HierarchyCertificateFixtures.KEY_DEPOSIT - 500_000;
    DijkstraLedgerValidator validator = HierarchyCertificateFixtures.validator();
    validator.setCertState(
        CertState.EMPTY.registerStakeKey(HierarchyCertificateFixtures.credential(), recorded));
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregStake(recorded + 1), recorded + 1);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("RefundIncorrectDELEG"), refused.getMessage());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A refund of the deposit on record is accepted. */
  @Test
  void aRefundOfTheRecordedDepositIsAccepted() {
    long recorded = HierarchyCertificateFixtures.KEY_DEPOSIT - 500_000;
    DijkstraLedgerValidator validator = HierarchyCertificateFixtures.validator();
    validator.setCertState(
        CertState.EMPTY.registerStakeKey(HierarchyCertificateFixtures.credential(), recorded));
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregStake(recorded), recorded);
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  /**
   * (+) With no deposit on record a refund up to the parameter is accepted: a missing record is no
   * reason to refuse a deregistration the chain may hold.
   */
  @Test
  void aRefundOfTheParameterIsAcceptedWhenNoDepositIsOnRecord() {
    byte[] stake =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregStake(HierarchyCertificateFixtures.KEY_DEPOSIT),
            HierarchyCertificateFixtures.KEY_DEPOSIT);
    assertDoesNotThrow(
        () ->
            HierarchyCertificateFixtures.validator().validate(DijkstraTx.decodeTransaction(stake)));
    byte[] drep =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.unregDRep(HierarchyCertificateFixtures.DREP_DEPOSIT),
            HierarchyCertificateFixtures.DREP_DEPOSIT);
    assertDoesNotThrow(
        () ->
            HierarchyCertificateFixtures.validator().validate(DijkstraTx.decodeTransaction(drep)));
  }
}
