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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class WithdrawalConservationOverflowTest {
  @Test
  void unsignedWithdrawalsCannotWrapToBalanceOnInvalidArm() {
    byte[] seed1 = new byte[32];
    byte[] seed2 = new byte[32];
    seed2[0] = 1;
    byte[] key1 = Ed25519.derivePublicKey(seed1);
    byte[] key2 = Ed25519.derivePublicKey(seed2);
    Transaction.Input spent = new Transaction.Input(new byte[32], 0);
    Transaction.Input collateral = new Transaction.Input(new byte[32], 1);
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spent.txId())
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(100)
            .writeUInt(5)
            .writeMapHeader(2)
            .writeBytes(rewardAccount(key1))
            .writeUInt(1L << 63)
            .writeBytes(rewardAccount(key2))
            .writeUInt(1L << 63)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral.txId())
            .writeUInt(1)
            .toByteArray();
    ConwayTx.DecodedTransaction decoded =
        ConwayTx.decodeTransaction(
            new CborWriter()
                .writeArrayHeader(4)
                .writeEncoded(body)
                .writeMapHeader(0)
                .writeBool(false)
                .writeNull()
                .toByteArray());
    Transaction tx = decoded.body();
    assertFalse(decoded.valid());
    assertEquals(2, tx.withdrawalEntries().size());
    assertEquals(0, tx.withdrawals(), "legacy aggregate wraps, but conservation must not");
    WitnessSet witnesses =
        new WitnessSet(
            List.of(
                new WitnessSet.VkeyWitness(key1, Ed25519.sign(seed1, tx.txId())),
                new WitnessSet.VkeyWitness(key2, Ed25519.sign(seed2, tx.txId()))));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(100));
    utxo.put(collateral, UtxoEntry.ofCoin(100));
    LedgerValidator validator =
        new LedgerValidator(utxo, new ProtocolParams(0, 0).withDepositsPresent());
    validator.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, body, witnesses, new byte[0], null, decoded.valid());
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(blockTx));
    assertTrue(rejected.getMessage().contains("value not conserved"), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("18446744073709551716"), rejected.getMessage());
    assertEquals(2, utxo.size(), "rejection must preserve regular inputs and collateral");
    // The ordinary (declared-deposit) conservation path must use the same exact sum.
    assertThrows(ValidationException.class, () -> validator.requireValueConservation(tx));
  }

  private static byte[] rewardAccount(byte[] key) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xe0;
    System.arraycopy(Blake2b.hash224(key), 0, account, 1, 28);
    return account;
  }
}
