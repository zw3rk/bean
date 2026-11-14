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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L3 (HC8 sibling): a held transaction whose level carries {@code account_balance_intervals} (keys
 * 26/27) reads reward-account state a block can change, so R1's incremental re-check must not take
 * the no-op fast path past it ({@code accountRelevantHeld}). {@code isAccountRelevant} listed
 * withdrawals, deposits, certificates and governance, never intervals.
 *
 * <p>(-) Before the fix a level whose only account read is an interval was not account-relevant.
 * (+) A transaction with no account read at all still is not.
 */
final class Regression_l3_interval_tx_is_account_relevant {

  private static final byte[] EMPTY_BODY = {(byte) 0xa0}; // {} — no key 26/27 on the wire

  private static Transaction tx(List<Credential> accountReads) {
    Transaction base = new Transaction(new byte[32], List.of(), List.of(), 0L);
    return new Transaction(
        base.txId(),
        base.inputs(),
        base.outputs(),
        base.fee(),
        base.withdrawals(),
        base.donation(),
        base.certificates(),
        base.collateral(),
        base.requiredSigners(),
        base.validityInterval(),
        base.mint(),
        base.referenceInputs(),
        base.networkId(),
        base.currentTreasuryValue(),
        base.requiredKeyWitnesses(),
        base.withdrawalEntries(),
        base.requiredScriptWitnesses(),
        base.hasGovernanceActions(),
        base.governance(),
        base.currentTreasuryValuePresent(),
        base.directDeposits(),
        accountReads);
  }

  private static Mempool.Tx held(Transaction t) {
    return new Mempool.Tx(
        t,
        new WitnessSet(List.of()),
        EMPTY_BODY,
        null,
        null,
        null,
        true,
        100,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        List.of(TxLevelProjection.TxLevel.of(t, EMPTY_BODY)));
  }

  @Test
  void anIntervalReadIsAccountRelevant() {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) 0x07);
    assertTrue(Mempool.isAccountRelevant(held(tx(List.of(new Credential(false, hash))))));
  }

  @Test
  void aTransactionWithNoAccountReadIsNot() {
    assertFalse(Mempool.isAccountRelevant(held(tx(List.of()))));
  }
}
