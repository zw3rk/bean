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
 * The <b>legacy, non-standard</b> HD derivation bean used before WALLET-2 / D4 was fixed — preserved
 * verbatim so wallets already created by an old bean build can still be reconstructed and spent
 * ({@link DerivationScheme#LEGACY_BESPOKE}). <b>Do not use for new wallets:</b> it is not the
 * CIP-1852 / BIP32-Ed25519 scheme and derives addresses no other Cardano wallet can reproduce.
 *
 * <p>Its bugs (all faithfully reproduced here): a 32-byte clamped key instead of a 64-byte extended
 * key {@code kL‖kR}; <em>big-endian</em> child indices; the parent public key derived by feeding the
 * clamped scalar back into RFC-8032 as if it were a seed ({@link Ed25519#derivePublicKey}), which
 * re-hashes it; a single HMAC whose left 32 bytes are re-clamped as the child key.
 *
 * <p>The 32-byte legacy key is carried in the low 32 bytes ({@code kL()}) of an {@link ExtendedKey};
 * {@code kR} is unused (zero). Signing/public keys go through standard {@link Ed25519}.
 */
final class LegacyBespokeDerivation {

  private LegacyBespokeDerivation() {}

  /** Legacy master from a 64-byte BIP-39 seed: key = clamp(seed[0..32]), chainCode = seed[32..64]. */
  static ExtendedKey fromSeed(byte[] seed) {
    if (seed.length < 64) {
      throw new IllegalArgumentException("seed must be at least 64 bytes");
    }
    byte[] k = new byte[32];
    System.arraycopy(seed, 0, k, 0, 32);
    clampScalar(k);
    byte[] chainCode = new byte[32];
    System.arraycopy(seed, 32, chainCode, 0, 32);
    return extended(k, chainCode);
  }

  /** Legacy raw-private-key import: 32-byte key as-is (no clamp), zero chain code. */
  static ExtendedKey fromRawKey(byte[] privateKey) {
    if (privateKey.length != 32) {
      throw new IllegalArgumentException("private key must be 32 bytes");
    }
    return extended(privateKey, new byte[32]);
  }

  /** Legacy hardened child: HMAC-SHA512(cc, 0x00 ‖ key(32) ‖ BE32(index|0x80000000)). */
  static ExtendedKey deriveHardened(ExtendedKey parent, long index) {
    if ((index & 0x80000000L) != 0) {
      throw new IllegalArgumentException("hardened index must not have the high bit set (raw value)");
    }
    byte[] data = new byte[1 + 32 + 4];
    data[0] = 0x00;
    System.arraycopy(parent.kL(), 0, data, 1, 32);
    writeU32BE(index | 0x80000000L, data, 33);
    return hmacAndClamp(parent.chainCode(), data);
  }

  /** Legacy non-hardened child: HMAC-SHA512(cc, pubKey(32) ‖ BE32(index)); pubKey re-hashes the key. */
  static ExtendedKey deriveNonHardened(ExtendedKey parent, long index) {
    if ((index & 0x80000000L) != 0) {
      throw new IllegalArgumentException("non-hardened index must not have the high bit set");
    }
    byte[] pubKey = Ed25519.derivePublicKey(parent.kL());
    byte[] data = new byte[32 + 4];
    System.arraycopy(pubKey, 0, data, 0, 32);
    writeU32BE(index, data, 32);
    return hmacAndClamp(parent.chainCode(), data);
  }

  /** Legacy public key: the (buggy) RFC-8032 re-hash of the clamped scalar. */
  static byte[] derivePublicKey(ExtendedKey key) {
    return Ed25519.derivePublicKey(key.kL());
  }

  /** Legacy signing: standard Ed25519 over the 32-byte key treated as a seed. */
  static byte[] sign(ExtendedKey key, byte[] message) {
    return Ed25519.sign(key.kL(), message);
  }

  // ---- internals -----------------------------------------------------------

  private static ExtendedKey hmacAndClamp(byte[] chainCode, byte[] data) {
    byte[] hmac = hmacSha512(chainCode, data);
    byte[] key = new byte[32];
    System.arraycopy(hmac, 0, key, 0, 32);
    clampScalar(key);
    byte[] newChainCode = new byte[32];
    System.arraycopy(hmac, 32, newChainCode, 0, 32);
    return extended(key, newChainCode);
  }

  /** Old clampScalar: clear low 3 bits of byte 0; clear high bit of byte 31; set bit 6. */
  private static void clampScalar(byte[] scalar) {
    scalar[0] &= (byte) 0xF8;
    scalar[31] &= (byte) 0x7F;
    scalar[31] |= (byte) 0x40;
  }

  /** Carry the legacy 32-byte key in the low half of a 64-byte {@link ExtendedKey} (kR unused). */
  private static ExtendedKey extended(byte[] key32, byte[] chainCode) {
    byte[] key64 = new byte[64];
    System.arraycopy(key32, 0, key64, 0, 32);
    return new ExtendedKey(key64, chainCode);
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
    out[offset] = (byte) (value >>> 24);
    out[offset + 1] = (byte) (value >>> 16);
    out[offset + 2] = (byte) (value >>> 8);
    out[offset + 3] = (byte) value;
  }
}
