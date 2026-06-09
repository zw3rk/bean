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

/**
 * Constructs Cardano Shelley addresses from key hashes per CIP-0019.
 *
 * <p>Address structure:
 * <pre>
 *   1 byte header: type (4 bits) | network tag (4 bits)
 *   variable-length payload depending on type
 * </pre>
 *
 * Supported address types:
 * <ul>
 *   <li>0 — base: payment key hash + stake key hash delegation</li>
 *   <li>6 — enterprise: payment key hash only (no delegation)</li>
 *   <li>14 — stake/reward: stake key hash (no payment)</li>
 * </ul>
 */
public final class AddressBuilder {

  private AddressBuilder() {}

  /** Address type constants. */
  private static final int TYPE_BASE = 0;
  private static final int TYPE_ENTERPRISE = 6;
  private static final int TYPE_STAKE = 14;

  /** Network tags. */
  public static final int NETWORK_MAINNET = 0x1;
  public static final int NETWORK_TESTNET = 0x0;

  /** Bech32 human-readable prefixes. */
  private static final String PREFIX_ADDR_MAINNET = "addr";
  private static final String PREFIX_ADDR_TESTNET = "addr_test";
  private static final String PREFIX_STAKE_MAINNET = "stake";
  private static final String PREFIX_STAKE_TESTNET = "stake_test";

  /**
   * Build a base address (type 0) with payment and stake delegation.
   *
   * @param paymentKeyHash Blake2b-224 hash of the payment verification key (28 bytes)
   * @param stakeKeyHash Blake2b-224 hash of the stake verification key (28 bytes)
   * @param networkTag 0x1 for mainnet, 0x0 for testnet
   */
  public static String buildBaseAddress(
      byte[] paymentKeyHash, byte[] stakeKeyHash, int networkTag) {
    if (paymentKeyHash.length != 28) {
      throw new IllegalArgumentException("payment key hash must be 28 bytes (Blake2b-224)");
    }
    if (stakeKeyHash.length != 28) {
      throw new IllegalArgumentException("stake key hash must be 28 bytes (Blake2b-224)");
    }
    byte header = (byte) ((TYPE_BASE << 4) | (networkTag & 0xF));
    byte[] payload = new byte[1 + 28 + 28];
    payload[0] = header;
    System.arraycopy(paymentKeyHash, 0, payload, 1, 28);
    System.arraycopy(stakeKeyHash, 0, payload, 29, 28);
    return Bech32.encode(
        networkTag == NETWORK_MAINNET ? PREFIX_ADDR_MAINNET : PREFIX_ADDR_TESTNET,
        payload);
  }

  /**
   * Build an enterprise address (type 6) — payment key hash only, no delegation.
   */
  public static String buildEnterpriseAddress(byte[] paymentKeyHash, int networkTag) {
    if (paymentKeyHash.length != 28) {
      throw new IllegalArgumentException("payment key hash must be 28 bytes (Blake2b-224)");
    }
    byte header = (byte) ((TYPE_ENTERPRISE << 4) | (networkTag & 0xF));
    byte[] payload = new byte[1 + 28];
    payload[0] = header;
    System.arraycopy(paymentKeyHash, 0, payload, 1, 28);
    return Bech32.encode(
        networkTag == NETWORK_MAINNET ? PREFIX_ADDR_MAINNET : PREFIX_ADDR_TESTNET,
        payload);
  }

  /**
   * Build a stake/reward address (type 14).
   */
  public static String buildStakeAddress(byte[] stakeKeyHash, int networkTag) {
    if (stakeKeyHash.length != 28) {
      throw new IllegalArgumentException("stake key hash must be 28 bytes (Blake2b-224)");
    }
    byte header = (byte) ((TYPE_STAKE << 4) | (networkTag & 0xF));
    byte[] payload = new byte[1 + 28];
    payload[0] = header;
    System.arraycopy(stakeKeyHash, 0, payload, 1, 28);
    return Bech32.encode(
        networkTag == NETWORK_MAINNET ? PREFIX_STAKE_MAINNET : PREFIX_STAKE_TESTNET,
        payload);
  }
}
