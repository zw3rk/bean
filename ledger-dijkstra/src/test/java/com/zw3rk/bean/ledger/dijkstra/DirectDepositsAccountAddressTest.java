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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Every {@code direct_deposits} key must be a well-formed account address. Upstream: {@code
 * DirectDeposits = Map AccountAddress Coin} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
 * Address.hs:991} at a8202cd7f3), keys decoded by {@code fromCborAccountAddress} ({@code :913-916})
 * via {@code decodeAccountAddressT} ({@code :942-953}): header {@code 0b111x000y} ({@code
 * headerIsAccountAddress}, {@code :930-932}), 28-byte hash, buffer fully consumed.
 */
class DirectDepositsAccountAddressTest {

  private static byte[] account(int length, int header) {
    byte[] a = new byte[length];
    Arrays.fill(a, (byte) 0x11);
    if (length > 0) {
      a[0] = (byte) header;
    }
    return a;
  }

  private static byte[] deposits(byte[] key) {
    return new CborWriter().writeMapHeader(1).writeBytes(key).writeUInt(1_000_000).toByteArray();
  }

  @Test
  void emptyKeyIsRejected() {
    assertThrows(IllegalStateException.class, () -> DirectDeposits.decode(deposits(new byte[0])));
  }

  @Test
  void shortKeyWithMatchingNibbleIsRejected() {
    assertThrows(
        IllegalStateException.class, () -> DirectDeposits.decode(deposits(account(28, 0xE0))));
  }

  @Test
  void longKeyWithMatchingNibbleIsRejected() {
    assertThrows(
        IllegalStateException.class, () -> DirectDeposits.decode(deposits(account(30, 0xE0))));
  }

  @Test
  void twentyNineBytesWithNonAccountHeaderIsRejected() {
    // 0x00 is a payment-address header, 0xE2 has a reserved bit set.
    assertThrows(
        IllegalStateException.class, () -> DirectDeposits.decode(deposits(account(29, 0x00))));
    assertThrows(
        IllegalStateException.class, () -> DirectDeposits.decode(deposits(account(29, 0xE2))));
  }

  @Test
  void allFourValidAccountHeadersStillDecode() {
    for (int header : new int[] {0xE0, 0xE1, 0xF0, 0xF1}) {
      DirectDeposits dd = DirectDeposits.decode(deposits(account(29, header)));
      assertEquals(1, dd.entries().size());
      assertEquals(header & 0x0F, dd.entries().get(0).networkId());
    }
  }
}
