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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.dijkstra.AccountBalanceIntervals;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Under {@code prototype-2026w36} the {@code account_balance_intervals} key is an {@code
 * AccountAddress}. cardano-ledger {@code Cardano/Ledger/Address.hs:938-952} ({@code
 * decodeAccountAddressT}, a8202cd7f3 and conway-1.22.1.0 at 931-945) takes exactly one header byte
 * that satisfies {@code headerIsAccountAddress} (:930-931, {@code h .&. 0b11101110 == 0b11100000},
 * so E0/E1/F0/F1), then a 28-byte hash, then {@code ensureBufIsConsumed}: 29 bytes in all.
 */
class Regression_b054_w36_account_key_is_an_account_address {

  private static byte[] filled(int n, int header) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) 0x11);
    if (n > 0) {
      b[0] = (byte) header;
    }
    return b;
  }

  private static AccountBalanceIntervals decode(byte[] key) {
    byte[] value =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(key)
            .writeArrayHeader(2)
            .writeUInt(1_000_000)
            .writeNull()
            .toByteArray();
    return AccountBalanceIntervals.decode(value, LeiosPrototype.W42);
  }

  /** P18: a key shorter or longer than header + hash28 is refused. */
  @Test
  void aKeyThatIsNot29BytesIsRefused() {
    assertThrows(IllegalStateException.class, () -> decode(filled(28, 0xE0)));
    assertThrows(IllegalStateException.class, () -> decode(filled(30, 0xE0)));
    assertThrows(IllegalStateException.class, () -> decode(filled(0, 0xE0)));
  }

  /** T13: a 29-byte key whose header is not an account-address header is refused. */
  @Test
  void aKeyWithANonAccountHeaderIsRefused() {
    assertThrows(IllegalStateException.class, () -> decode(filled(29, 0x60)));
    assertThrows(IllegalStateException.class, () -> decode(filled(29, 0x61)));
    assertThrows(IllegalStateException.class, () -> decode(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00)));
  }

  /** Neighbour: all four account-address headers with a 28-byte hash still decode. */
  @Test
  void everyAccountAddressHeaderStillDecodes() {
    for (int h : new int[] {0xE0, 0xE1, 0xF0, 0xF1}) {
      assertEquals(1, decode(filled(29, h)).entries().size(), "header " + Integer.toHexString(h));
    }
  }
}
