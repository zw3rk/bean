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

import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * V1: before Conway, a withdrawals map that names one reward account twice keeps the last coin.
 *
 * <p><b>The rule</b>, cardano-ledger {@code a8202cd7f3}: {@code Withdrawals} derives {@code
 * DecCBOR} from {@code Map AccountAddress Coin} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:980-982}), read by {@code decodeMapByKey}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:800-820}): from
 * decoder version 9 a repeated key fails the decode; from 2 to 8 it is {@code Map.fromList <$>
 * decodeCollection}, the pairs in wire order ({@code decodeCollectionWithLen}, {@code :762-768}),
 * and {@code Map.fromList} keeps the last value of a repeated key. The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Address.hs:973-975}; {@code
 * Decoder.hs:775-795, :737-743}).
 *
 * <p>Before the fix a pre-Conway body kept the first coin of a repeated account, so value
 * conservation and the reward debit used another amount than the network. Hand-built inputs.
 */
final class Regression_v1_pre_conway_repeated_withdrawal_keeps_the_last_coin {

  private static final byte[] ACCOUNT = filled(29, 0xE0);
  private static final byte[] OTHER_ACCOUNT = cat((byte) 0xE0, filled(28, 0x77));

  private static byte[] cat(byte header, byte[] hash) {
    byte[] account = new byte[1 + hash.length];
    account[0] = header;
    System.arraycopy(hash, 0, account, 1, hash.length);
    return account;
  }

  /** A body {@code {0: [], 1: [], 2: 0, 5: {account => coin, ...}}}, the pairs in wire order. */
  private static byte[] bodyWithWithdrawals(Object... accountCoinPairs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(5)
            .writeMapHeader(accountCoinPairs.length / 2);
    for (int i = 0; i < accountCoinPairs.length; i += 2) {
      w.writeBytes((byte[]) accountCoinPairs[i]).writeUInt((Long) accountCoinPairs[i + 1]);
    }
    return w.toByteArray();
  }

  @Test
  void aRepeatedAccountKeepsTheLastCoinBeforeConway() {
    Transaction tx = ConwayTx.decodeBody(bodyWithWithdrawals(ACCOUNT, 10L, ACCOUNT, 7L), true);
    assertEquals(7, tx.withdrawals(), "Map.fromList keeps the last value");
    List<Transaction.Withdrawal> entries = tx.withdrawalEntries();
    assertEquals(1, entries.size());
    assertArrayEquals(ACCOUNT, entries.get(0).rewardAccount());
    assertEquals(7, entries.get(0).coin());
    assertEquals(1, tx.requiredKeyWitnesses().size(), "the account is witnessed once");

    Transaction three =
        ConwayTx.decodeBody(
            bodyWithWithdrawals(ACCOUNT, 10L, OTHER_ACCOUNT, 3L, ACCOUNT, 20L, ACCOUNT, 5L), true);
    assertEquals(8, three.withdrawals(), "the last of three coins, plus the other account");
    assertEquals(2, three.withdrawalEntries().size());
    assertEquals(5, coinOf(three, ACCOUNT));
    assertEquals(3, coinOf(three, OTHER_ACCOUNT));
  }

  /** The valid neighbours: equal coins still collapse; Conway still refuses the repeat. */
  @Test
  void equalCoinsCollapseAndConwayStillRefusesTheRepeat() {
    Transaction same = ConwayTx.decodeBody(bodyWithWithdrawals(ACCOUNT, 10L, ACCOUNT, 10L), true);
    assertEquals(10, same.withdrawals());
    assertEquals(1, same.withdrawalEntries().size());

    Transaction distinct =
        ConwayTx.decodeBody(bodyWithWithdrawals(ACCOUNT, 10L, OTHER_ACCOUNT, 7L), true);
    assertEquals(17, distinct.withdrawals());
    assertEquals(2, distinct.withdrawalEntries().size());

    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(bodyWithWithdrawals(ACCOUNT, 10L, ACCOUNT, 7L)));
  }

  private static long coinOf(Transaction tx, byte[] account) {
    return tx.withdrawalEntries().stream()
        .filter(w -> java.util.Arrays.equals(w.rewardAccount(), account))
        .findFirst()
        .orElseThrow()
        .coin();
  }
}
