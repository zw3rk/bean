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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (A-MED-18): a repeated reward account in the {@code withdrawals} map (tx body key 5)
 * must fail the Conway decode, not be summed.
 *
 * <p>Upstream's {@code Withdrawals} newtype derives {@code DecCBOR} from {@code Map RewardAccount
 * Coin} (cardano-ledger {@code Address.hs}), and {@code decodeMapByKey} selects {@code
 * decodeMapEnforceNoDuplicates} at decoder version ≥ 9 — Conway — whose loop does {@code fail
 * "Duplicate key detected in the Map"} on a key already present. So cardano-node <b>drops the
 * transaction at deserialization</b>. bean had no {@code seen} set (unlike {@code decodeInputs}),
 * so {@code {A: 10, A: 10}} decoded to two {@code Withdrawal} entries and a conserved total of 20:
 * bean admitted and re-diffused a transaction the network rejects, and every downstream consumer
 * (value conservation, the phase-2 {@code TxInfo} withdrawals map, the account-drain rule) saw the
 * account twice.
 *
 * <p>Pre-Conway the same field went through {@code decodeIsListByKey}, which builds the map without
 * failing, so the multi-era replay path must <em>collapse</em> the repeat rather than reject it —
 * the same era split {@code decodeInputs} makes for {@code set<transaction_input>}.
 */
final class Regression_duplicate_withdrawal_reward_account {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A body {@code {0: [], 1: [], 2: 0, 5: { account => coin, ... }}}. */
  private static byte[] bodyWithWithdrawals(byte[]... accountsInWireOrder) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0) // fee
            .writeUInt(5) // withdrawals
            .writeMapHeader(accountsInWireOrder.length);
    for (byte[] account : accountsInWireOrder) {
      w.writeBytes(account).writeUInt(10);
    }
    return w.toByteArray();
  }

  @Test
  void aRepeatedRewardAccountFailsTheConwayDecode() {
    byte[] account = filled(29, 0xE0);
    byte[] body = bodyWithWithdrawals(account, account);
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
    assertTrue(e.getMessage().contains("duplicate reward account"), e.getMessage());
  }

  @Test
  void twoDistinctRewardAccountsStillSumAndBothAreWitnessed() {
    Transaction tx = ConwayTx.decodeBody(bodyWithWithdrawals(filled(29, 0xE0), filled(29, 0xE1)));
    assertEquals(20, tx.withdrawals(), "distinct accounts still sum");
    assertEquals(2, tx.withdrawalEntries().size());
    assertEquals(
        2,
        tx.requiredKeyWitnesses().size(),
        "each key-credential reward account still requires its own signature (H-2)");
  }

  @Test
  void preConwayCollapsesARepeatedRewardAccount() {
    // Decoder version 2..8 used decodeIsListByKey, which never fails on a repeat, so a multi-era
    // replay must not reject a historical body — it counts the account once.
    byte[] account = filled(29, 0xE0);
    Transaction tx = ConwayTx.decodeBody(bodyWithWithdrawals(account, account), true);
    assertEquals(10, tx.withdrawals(), "the repeat collapses rather than doubling the total");
    assertEquals(1, tx.withdrawalEntries().size());
  }
}
