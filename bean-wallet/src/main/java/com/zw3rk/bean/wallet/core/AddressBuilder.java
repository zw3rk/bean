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

import java.util.Arrays;

/**
 * Constructs Cardano Shelley addresses from key hashes per CIP-0019.
 *
 * <p>Address structure:
 *
 * <pre>
 *   1 byte header: type (4 bits) | network tag (4 bits)
 *   variable-length payload depending on type
 * </pre>
 *
 * Supported address types:
 *
 * <ul>
 *   <li>0 — base: payment key hash + stake key hash delegation
 *   <li>6 — enterprise: payment key hash only (no delegation)
 *   <li>14 — stake/reward: stake key hash (no payment)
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
        networkTag == NETWORK_MAINNET ? PREFIX_ADDR_MAINNET : PREFIX_ADDR_TESTNET, payload);
  }

  /** Build an enterprise address (type 6) — payment key hash only, no delegation. */
  public static String buildEnterpriseAddress(byte[] paymentKeyHash, int networkTag) {
    if (paymentKeyHash.length != 28) {
      throw new IllegalArgumentException("payment key hash must be 28 bytes (Blake2b-224)");
    }
    byte header = (byte) ((TYPE_ENTERPRISE << 4) | (networkTag & 0xF));
    byte[] payload = new byte[1 + 28];
    payload[0] = header;
    System.arraycopy(paymentKeyHash, 0, payload, 1, 28);
    return Bech32.encode(
        networkTag == NETWORK_MAINNET ? PREFIX_ADDR_MAINNET : PREFIX_ADDR_TESTNET, payload);
  }

  /** Build a stake/reward address (type 14). */
  public static String buildStakeAddress(byte[] stakeKeyHash, int networkTag) {
    if (stakeKeyHash.length != 28) {
      throw new IllegalArgumentException("stake key hash must be 28 bytes (Blake2b-224)");
    }
    byte header = (byte) ((TYPE_STAKE << 4) | (networkTag & 0xF));
    byte[] payload = new byte[1 + 28];
    payload[0] = header;
    System.arraycopy(stakeKeyHash, 0, payload, 1, 28);
    return Bech32.encode(
        networkTag == NETWORK_MAINNET ? PREFIX_STAKE_MAINNET : PREFIX_STAKE_TESTNET, payload);
  }

  /**
   * Extract the 28-byte stake key hash (the credential) from a decoded stake/reward address payload
   * (CIP-0019 type 14 — {@code stake}/{@code stake_test} bech32; the inverse of {@link
   * #buildStakeAddress}). Used by the {@code rewards} CLI verb to turn a {@code --stake-addr} into
   * the credential the {@code GetFilteredDelegationsAndRewardAccounts} query needs.
   *
   * <p>Only the key-hash form (type 14) is supported — a script-hash reward address (type 15) or
   * any non-stake address throws, naming the type found, rather than silently truncating garbage.
   *
   * @param addressPayload the raw (Bech32-decoded) address bytes, header byte included
   */
  public static byte[] decodeStakeKeyHash(byte[] addressPayload) {
    if (addressPayload == null || addressPayload.length != 29) {
      throw new IllegalArgumentException(
          "not a stake/reward address: expected a 29-byte payload, got "
              + (addressPayload == null ? "null" : addressPayload.length + " bytes"));
    }
    int type = (addressPayload[0] >> 4) & 0xF;
    if (type != TYPE_STAKE) {
      throw new IllegalArgumentException(
          "not a stake/reward address (CIP-19 type "
              + type
              + ", expected 14 — a key-hash stake"
              + " credential)");
    }
    return Arrays.copyOfRange(addressPayload, 1, 29);
  }
}
