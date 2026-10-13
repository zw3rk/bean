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

import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import org.junit.jupiter.api.Test;

/**
 * E3: a certificate of a transaction that carries sub-transactions must declare the deposit the
 * protocol charges, as it must in a transaction that carries none.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code reg_drep_cert}: {@code deposit == ppDRepDeposit ?! ConwayDRepIncorrectDeposit}
 *       ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:210-218});
 *   <li>{@code reg_cert} and {@code stake_reg_deleg_cert}: {@code checkDepositAgainstPParams},
 *       {@code deposit == ppKeyDeposit ?! DepositIncorrectDELEG} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:199-211}, applied at {@code :240}
 *       and {@code :297});
 *   <li>value conservation charges the parameter, never the declared coin: {@code
 *       getTotalDepositsTxCerts} counts {@code numKeys <×> ppKeyDeposit} and {@code numDReps <×>
 *       ppDRepDeposit}, and Dijkstra sums it over the top transaction and its sub-transactions
 *       ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:105-137}).
 * </ul>
 *
 * Dijkstra's top-level CERTS runs these rules for a transaction with sub-transactions exactly as
 * for one without ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs}). The
 * relays' {@code cardano-ledger-conway-1.22.1.0} has the same two certificate rules ({@code
 * Conway/Rules/GovCert.hs:199-207}, {@code Conway/Rules/Deleg.hs:192-204}).
 *
 * <p>bean's aggregate conservation charged the coin a certificate declared, and the path that
 * judges a hierarchy never ran the rule that makes that coin the protocol's.
 */
final class Regression_e3_hierarchy_charges_the_protocol_deposit {

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A {@code reg_drep_cert} of one lovelace on the parent: the hierarchy balances on it. */
  @Test
  void aParentDRepRegistrationOfOneLovelaceIsRefused() {
    byte[] tx = HierarchyCertificateFixtures.hierarchy(HierarchyCertificateFixtures.regDRep(1), -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("ConwayDRepIncorrectDeposit"), refused.getMessage());
  }

  /** (−) A {@code reg_cert} whose declared deposit is one lovelace. */
  @Test
  void aParentStakeRegistrationOfOneLovelaceIsRefused() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(HierarchyCertificateFixtures.regStake(1), -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("DepositIncorrectDELEG"), refused.getMessage());
  }

  /**
   * (−) Two registrations whose declared deposits are {@code 2^63} each: their sum is {@code 2^64},
   * which a 64-bit accumulator holds as 0, so the parent pays out all it spends.
   */
  @Test
  void twoDepositsThatSumToTwoToThe64AreRefused() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            0,
            HierarchyCertificateFixtures.regDRep(Long.MIN_VALUE),
            HierarchyCertificateFixtures.regStake(Long.MIN_VALUE));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("ConwayDRepIncorrectDeposit"), refused.getMessage());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The same hierarchy with the deposit the protocol charges, paid by the parent's input. */
  @Test
  void aParentDRepRegistrationOfTheProtocolDepositIsAccepted() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.regDRep(HierarchyCertificateFixtures.DREP_DEPOSIT),
            -HierarchyCertificateFixtures.DREP_DEPOSIT);
    assertDoesNotThrow(
        () -> HierarchyCertificateFixtures.validator().validate(DijkstraTx.decodeTransaction(tx)));
  }

  /** (+) And a stake registration that declares {@code keyDeposit}. */
  @Test
  void aParentStakeRegistrationOfTheKeyDepositIsAccepted() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            HierarchyCertificateFixtures.regStake(HierarchyCertificateFixtures.KEY_DEPOSIT),
            -HierarchyCertificateFixtures.KEY_DEPOSIT);
    assertDoesNotThrow(
        () -> HierarchyCertificateFixtures.validator().validate(DijkstraTx.decodeTransaction(tx)));
  }
}
