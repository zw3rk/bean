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

import com.zw3rk.bean.crypto.Ed25519;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * BIP32-Ed25519 hierarchical deterministic key derivation (Icarus sequential scheme).
 *
 * <p>Cardano uses BIP32-Ed25519, not standard BIP-32. Key differences:
 * <ul>
 *   <li>Ed25519 scalar clamping per the BIP32-Ed25519 spec (clear low 3 bits,
 *       clear high bit, set second-highest bit)</li>
 *   <li>Hardened derivation (for purpose/coin_type/account): HMAC-SHA512(chainCode, 0x00 || privateKey || index_BE4)</li>
 *   <li>Non-hardened derivation (for role/index): HMAC-SHA512(chainCode, publicKey || index_BE4)</li>
 *   <li>Left 32 bytes of HMAC → new private key scalar, right 32 bytes → new chain code</li>
 * </ul>
 *
 * References:
 * - BIP32-Ed25519: https://input-output-hk.github.io/adrestia/static/Ed25519_BIP.pdf
 * - CIP-0003: Icarus sequential scheme
 */
public final class Bip32Ed25519 {

  private Bip32Ed25519() {}

  /**
   * Derive the master extended key from a 64-byte seed (from BIP-39).
   * Left 32 bytes → private key (clamped), right 32 bytes → chain code.
   */
  public static ExtendedKey fromSeed(byte[] seed) {
    if (seed.length < 64) {
      throw new IllegalArgumentException("seed must be at least 64 bytes");
    }
    byte[] key = new byte[32];
    System.arraycopy(seed, 0, key, 0, 32);
    clampScalar(key);
    byte[] chainCode = new byte[32];
    System.arraycopy(seed, 32, chainCode, 0, 32);
    return new ExtendedKey(key, chainCode);
  }

  /**
   * Derive a hardened child key. Used for purpose, coin_type, and account levels
   * (derivation path components ending with ').
   */
  public static ExtendedKey deriveHardened(ExtendedKey parent, long index) {
    if ((index & 0x80000000L) != 0) {
      throw new IllegalArgumentException("hardened index must not have the high bit set (raw value)");
    }
    byte[] data = new byte[1 + 32 + 4];
    data[0] = 0x00;
    System.arraycopy(parent.key(), 0, data, 1, 32);
    writeU32BE(index | 0x80000000L, data, 33);
    return hmacSha512AndClamp(parent.chainCode(), data);
  }

  /**
   * Derive a non-hardened child key. Used for role and index levels
   * (derivation path components without ').
   */
  public static ExtendedKey deriveNonHardened(ExtendedKey parent, long index) {
    if ((index & 0x80000000L) != 0) {
      throw new IllegalArgumentException("non-hardened index must not have the high bit set");
    }
    byte[] pubKey = Ed25519.derivePublicKey(parent.key());
    byte[] data = new byte[32 + 4];
    System.arraycopy(pubKey, 0, data, 0, 32);
    writeU32BE(index, data, 32);
    return hmacSha512AndClamp(parent.chainCode(), data);
  }

  /**
   * HMAC-SHA512 the data with the chain code as the key, then clamp the left 32 bytes
   * as the new Ed25519 scalar and use the right 32 bytes as the new chain code.
   */
  private static ExtendedKey hmacSha512AndClamp(byte[] chainCode, byte[] data) {
    byte[] hmac = hmacSha512(chainCode, data);
    byte[] key = new byte[32];
    System.arraycopy(hmac, 0, key, 0, 32);
    clampScalar(key);
    byte[] newChainCode = new byte[32];
    System.arraycopy(hmac, 32, newChainCode, 0, 32);
    return new ExtendedKey(key, newChainCode);
  }

  /**
   * Clamp an Ed25519 scalar per BIP32-Ed25519:
   * - Clear the lowest 3 bits of the first byte
   * - Clear the highest bit of the last byte
   * - Set the second-highest bit of the last byte
   */
  static void clampScalar(byte[] scalar) {
    scalar[0] &= 0xF8;
    scalar[31] &= 0x7F;
    scalar[31] |= 0x40;
  }

  private static byte[] hmacSha512(byte[] key, byte[] data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA512");
      mac.init(new SecretKeySpec(key, "HmacSHA512"));
      return mac.doFinal(data);
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException("HMAC-SHA512 not available", e);
    }
  }

  private static void writeU32BE(long value, byte[] out, int offset) {
    out[offset]     = (byte) (value >>> 24);
    out[offset + 1] = (byte) (value >>> 16);
    out[offset + 2] = (byte) (value >>> 8);
    out[offset + 3] = (byte) value;
  }
}
