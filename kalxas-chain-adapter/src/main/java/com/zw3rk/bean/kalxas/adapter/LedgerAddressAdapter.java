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

import com.zw3rk.bean.kalxas.model.Credential;
import java.util.Objects;

/**
 * Extracts Kalxas-owned credentials directly from neutral CIP-19 address bytes.
 *
 * <p>This adapter deliberately accepts no ledger implementation type. A {@code null} result means
 * the address shape has no credential of the requested kind.
 */
public final class LedgerAddressAdapter {

  private static final int BYRON_HEADER_BIT = 0x80;
  private static final int NOT_BASE_BIT = 0x40;
  private static final int STAKE_SCRIPT_BIT = 0x20;
  private static final int PAYMENT_SCRIPT_BIT = 0x10;
  private static final int BASE_ADDRESS_LENGTH = 57;

  private LedgerAddressAdapter() {}

  /** Return the Shelley payment credential, or {@code null} for Byron/malformed bytes. */
  public static Credential paymentCredentialOf(byte[] address) {
    Objects.requireNonNull(address, "address");
    if (address.length < 29 || (address[0] & BYRON_HEADER_BIT) != 0) {
      return null;
    }
    byte[] hash = new byte[28];
    System.arraycopy(address, 1, hash, 0, hash.length);
    return new Credential((address[0] & PAYMENT_SCRIPT_BIT) != 0, hash);
  }

  /** Return the inline stake credential of a base address, or {@code null} for other shapes. */
  public static Credential stakeCredentialOf(byte[] address) {
    Objects.requireNonNull(address, "address");
    if (address.length < BASE_ADDRESS_LENGTH
        || (address[0] & (BYRON_HEADER_BIT | NOT_BASE_BIT)) != 0) {
      return null;
    }
    byte[] hash = new byte[28];
    System.arraycopy(address, 29, hash, 0, hash.length);
    return new Credential((address[0] & STAKE_SCRIPT_BIT) != 0, hash);
  }
}
