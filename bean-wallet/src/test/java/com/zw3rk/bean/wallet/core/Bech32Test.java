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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

final class Bech32Test {

  @Test
  void roundTrip() {
    byte[] data = new byte[29];
    for (int i = 0; i < 29; i++) {
      data[i] = (byte) i;
    }
    String encoded = Bech32.encode("addr_test", data);
    assertNotNull(encoded);
    Bech32.Bech32Data decoded = Bech32.decode(encoded);
    assertNotNull(decoded);
    assertEquals("addr_test", decoded.hrp());
    assertArrayEquals(data, decoded.data());
  }

  @Test
  void cip19AddressRoundTrip() {
    HdWallet wallet = HdWallet.fromMnemonic(Bip39.generate());
    byte[] pkHash = wallet.paymentKeyHash(0, 0, 0);
    String addr = AddressBuilder.buildEnterpriseAddress(pkHash, AddressBuilder.NETWORK_TESTNET);
    Bech32.Bech32Data decoded = Bech32.decode(addr);
    assertNotNull(decoded);
    assertEquals(29, decoded.data().length);
    assertEquals(0x60, decoded.data()[0] & 0xFF); // type 6 (0110) + network 0 (0000)
    assertArrayEquals(pkHash, java.util.Arrays.copyOfRange(decoded.data(), 1, 29));
  }

  @Test
  void invalidChecksum() {
    byte[] data = new byte[29];
    String valid = Bech32.encode("addr_test", data);
    String tampered = valid.substring(0, valid.length() - 1) + "q";
    assertNull(Bech32.decode(tampered));
  }
}
