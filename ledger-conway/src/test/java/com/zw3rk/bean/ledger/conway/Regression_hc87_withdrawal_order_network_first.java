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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC87: the ledger's {@code Map AccountAddress} order — the V3 {@code txInfoWdrl} order and the
 * REWARD redeemer-pointer order — compares the network FIRST ({@code AccountAddress} derives {@code
 * Ord} over {@code (aaNetworkId, aaId)}, {@code Testnet < Mainnet}; cardano-ledger {@code
 * a8202cd7f3} {@code Address.hs:182-186}, {@code BaseTypes.hs:885-888}), then the credential
 * (script before key). Latent behind {@code WrongNetworkWithdrawal}; pinned at the comparator.
 *
 * <p>(-) Before the fix a mainnet script account sorted before a testnet key account. (+) Within
 * one network the script-first credential order is unchanged.
 */
final class Regression_hc87_withdrawal_order_network_first {

  private static byte[] account(int header, int fill) {
    byte[] account = new byte[29];
    Arrays.fill(account, (byte) fill);
    account[0] = (byte) header;
    return account;
  }

  private static Transaction withdrawing(List<Transaction.Withdrawal> withdrawals) {
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1L,
        List.of(),
        withdrawals);
  }

  @Test
  void theNetworkIsComparedBeforeTheCredential() {
    byte[] mainnetScript = account(0xF1, 0x01);
    byte[] testnetKey = account(0xE0, 0x02);
    List<Credential> order =
        ScriptContextBuilder.sortedWithdrawalCredentials(
            withdrawing(
                List.of(
                    new Transaction.Withdrawal(mainnetScript, 1L),
                    new Transaction.Withdrawal(testnetKey, 2L))));
    assertEquals(
        List.of(
            new Credential(false, Arrays.copyOfRange(testnetKey, 1, 29)),
            new Credential(true, Arrays.copyOfRange(mainnetScript, 1, 29))),
        order);
  }

  @Test
  void withinOneNetworkScriptsStillComeFirst() {
    byte[] key = account(0xE1, 0x01);
    byte[] script = account(0xF1, 0x02);
    List<Credential> order =
        ScriptContextBuilder.sortedWithdrawalCredentials(
            withdrawing(
                List.of(
                    new Transaction.Withdrawal(key, 1L), new Transaction.Withdrawal(script, 2L))));
    assertEquals(
        List.of(
            new Credential(true, Arrays.copyOfRange(script, 1, 29)),
            new Credential(false, Arrays.copyOfRange(key, 1, 29))),
        order);
  }
}
