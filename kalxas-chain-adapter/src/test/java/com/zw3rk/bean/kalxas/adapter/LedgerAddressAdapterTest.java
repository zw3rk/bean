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
package com.zw3rk.bean.kalxas.adapter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.Credential;
import org.junit.jupiter.api.Test;

/** Contract vectors for extracting Kalxas credentials directly from neutral CIP-19 bytes. */
final class LedgerAddressAdapterTest {

  @Test
  void extractsPaymentAndStakeCredentialsFromBaseAddresses() {
    byte[] address = baseAddress(0x31, 0x41, 0x51);

    Credential payment = LedgerAddressAdapter.paymentCredentialOf(address);
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);

    assertTrue(payment.isScript());
    assertArrayEquals(filled(28, 0x41), payment.hash());
    assertTrue(stake.isScript());
    assertArrayEquals(filled(28, 0x51), stake.hash());
  }

  @Test
  void preservesKeyCredentialBitsAndSnapshotsAddressBytes() {
    byte[] address = baseAddress(0x01, 0x21, 0x22);

    Credential payment = LedgerAddressAdapter.paymentCredentialOf(address);
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
    address[1] = 0;
    address[29] = 0;

    assertFalse(payment.isScript());
    assertArrayEquals(filled(28, 0x21), payment.hash());
    assertFalse(stake.isScript());
    assertArrayEquals(filled(28, 0x22), stake.hash());
  }

  @Test
  void rejectsByronMalformedAndNonBaseStakeShapes() {
    assertNull(LedgerAddressAdapter.paymentCredentialOf(new byte[28]));
    assertNull(LedgerAddressAdapter.stakeCredentialOf(new byte[56]));

    byte[] byron = baseAddress(0x81, 0x11, 0x12);
    assertNull(LedgerAddressAdapter.paymentCredentialOf(byron));
    assertNull(LedgerAddressAdapter.stakeCredentialOf(byron));

    byte[] enterprise = baseAddress(0x61, 0x11, 0x12);
    assertTrue(LedgerAddressAdapter.paymentCredentialOf(enterprise) != null);
    assertNull(LedgerAddressAdapter.stakeCredentialOf(enterprise));
  }

  private static byte[] baseAddress(int header, int payment, int stake) {
    byte[] address = new byte[57];
    address[0] = (byte) header;
    System.arraycopy(filled(28, payment), 0, address, 1, 28);
    System.arraycopy(filled(28, stake), 0, address, 29, 28);
    return address;
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
