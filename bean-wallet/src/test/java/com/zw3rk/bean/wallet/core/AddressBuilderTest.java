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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for {@link AddressBuilder#decodeStakeKeyHash} — the {@code rewards} CLI verb's
 * bech32-stake-address-to-credential step, the inverse of {@link AddressBuilder#buildStakeAddress}.
 */
final class AddressBuilderTest {

  private static byte[] hash28(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void roundTripsThroughBuildStakeAddress() {
    byte[] hash = hash28(0x71);
    String bech32 = AddressBuilder.buildStakeAddress(hash, AddressBuilder.NETWORK_TESTNET);
    byte[] payload = Bech32.decode(bech32).data();

    assertArrayEquals(hash, AddressBuilder.decodeStakeKeyHash(payload));
  }

  @Test
  void roundTripsOnMainnetToo() {
    byte[] hash = hash28(0x03);
    String bech32 = AddressBuilder.buildStakeAddress(hash, AddressBuilder.NETWORK_MAINNET);
    byte[] payload = Bech32.decode(bech32).data();

    assertArrayEquals(hash, AddressBuilder.decodeStakeKeyHash(payload));
  }

  @Test
  void rejectsAnEnterpriseAddressPayload() {
    byte[] payload = new byte[29];
    payload[0] = 0x60; // type 6 (enterprise), not 14 (stake)
    assertThrows(IllegalArgumentException.class, () -> AddressBuilder.decodeStakeKeyHash(payload));
  }

  @Test
  void rejectsAWrongLengthPayload() {
    assertThrows(
        IllegalArgumentException.class, () -> AddressBuilder.decodeStakeKeyHash(new byte[10]));
  }

  @Test
  void rejectsNull() {
    assertThrows(IllegalArgumentException.class, () -> AddressBuilder.decodeStakeKeyHash(null));
  }
}
