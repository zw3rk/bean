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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X39: during the Conway bootstrap phase (protocol major 9) a governance proposal whose
 * deposit-return account is not registered is not refused.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: GOV wraps the return-account test in {@code
 * unless (hardforkConwayBootstrapPhase $ pp ^. ppProtocolVersionL)} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-508}), and {@code
 * hardforkConwayBootstrapPhase pv = pvMajor pv == 9} ({@code Conway/Era.hs:257-258}). The relays'
 * {@code cardano-ledger-conway-1.22.1.0} has the same gate ({@code Gov.hs:515-519}). From major 10
 * {@code ProposalReturnAccountDoesNotExist} binds.
 *
 * <p>bean ran the test at every major, so a proposal of the bootstrap phase that returned its
 * deposit to an account nobody had registered was refused here and accepted by the network.
 */
final class Regression_x39_bootstrap_phase_skips_proposal_return_account {

  private static final int TESTNET = 0;
  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;
  private static final long GOV_ACTION_DEPOSIT = 3_000_000L;

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);

  /** A testnet key account whose credential the validator's {@link CertState} does not hold. */
  private static byte[] unregisteredAccount() {
    byte[] account = filled(29, 0x44);
    account[0] = (byte) 0xE0;
    return account;
  }

  /** A testnet key account whose credential is registered. */
  private static byte[] registeredAccount() {
    byte[] account = filled(29, 0x33);
    account[0] = (byte) 0xE0;
    return account;
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (+) At major 9 an unregistered return account is accepted, at admission and in a block. */
  @Test
  void theBootstrapPhaseDoesNotAskForTheReturnAccount() {
    LedgerValidator admitting = validator(9);
    assertDoesNotThrow(
        () -> admitting.applyTransaction(tx(unregisteredAccount()), new WitnessSet(List.of())));
    assertFalse(admitting.contains(SPENT), "the proposal is admitted");

    LedgerValidator followed = validator(9);
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(unregisteredAccount()), SLOT));
    assertFalse(followed.contains(SPENT), "the proposal is applied");
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (−) From major 10 the same proposal is refused, and nothing is spent. */
  @Test
  void afterTheBootstrapPhaseAnUnregisteredReturnAccountIsRefused() {
    for (int major : new int[] {10, 11}) {
      LedgerValidator admitting = validator(major);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  admitting.applyTransaction(tx(unregisteredAccount()), new WitnessSet(List.of())));
      assertTrue(
          refused.getMessage().contains("ProposalReturnAccountDoesNotExist"), refused.getMessage());
      assertTrue(admitting.contains(SPENT), "major " + major);

      LedgerValidator followed = validator(major);
      assertThrows(
          ValidationException.class,
          () -> followed.applyBlockTransaction(blockTx(unregisteredAccount()), SLOT),
          "major " + major);
      assertTrue(followed.contains(SPENT), "major " + major);
    }
  }

  /** (+) A registered return account is accepted at every major. */
  @Test
  void aRegisteredReturnAccountIsAcceptedAtEveryMajor() {
    for (int major : new int[] {9, 10, 11}) {
      LedgerValidator admitting = validator(major);
      assertDoesNotThrow(
          () -> admitting.applyTransaction(tx(registeredAccount()), new WitnessSet(List.of())),
          "major " + major);
    }
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /**
   * A testnet validator at protocol {@code major} whose state registers {@link #registeredAccount}.
   */
  private static LedgerValidator validator(int major) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                GOV_ACTION_DEPOSIT,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18),
            TESTNET);
    validator.setCertState(
        CertState.EMPTY.registerStakeKey(Credential.keyHash(filled(28, 0x33)), 2_000_000L));
    validator.setEpochOfSlot(slot -> slot / 86_400);
    validator.setProtocolMajor(major);
    return validator;
  }

  /** A balanced transaction tabling one info action whose deposit returns to {@code account}. */
  private static Transaction tx(byte[] account) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) (0x60 | TESTNET);
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(
            new Transaction.Output(address, Transaction.Value.ada(FUNDED - GOV_ACTION_DEPOSIT))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0),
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
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    GOV_ACTION_DEPOSIT, account, new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(byte[] account) {
    return new ConwayBlockBody.BlockTransaction(
        tx(account), filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
