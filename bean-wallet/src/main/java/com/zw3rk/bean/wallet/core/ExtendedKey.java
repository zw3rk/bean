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
 * A BIP32-Ed25519 extended key: a 64-byte extended private key {@code kL‖kR} plus a 32-byte chain
 * code. This is the real scheme's key shape — <em>not</em> a 32-byte RFC-8032 seed:
 *
 * <ul>
 *   <li>{@code kL} (bytes 0..32) is the clamped/derived Ed25519 scalar; the public key is
 *       {@code A = [kL]·B} (see {@link Bip32Ed25519#derivePublicKey}).
 *   <li>{@code kR} (bytes 32..64) is the nonce seed ("prefix") used when signing.
 *   <li>{@code chainCode} feeds child derivation.
 * </ul>
 *
 * The key material cannot be reconstructed as {@code SHA-512(seed)} of any 32-byte seed, which is
 * exactly why standard Ed25519 (BouncyCastle) cannot sign with it — see {@link Bip32Ed25519}.
 */
public record ExtendedKey(byte[] key, byte[] chainCode) {

  /** Extended private-key length (kL‖kR). */
  public static final int KEY_SIZE = 64;

  /** Chain-code length. */
  public static final int CHAIN_CODE_SIZE = 32;

  public ExtendedKey {
    if (key.length != KEY_SIZE || chainCode.length != CHAIN_CODE_SIZE) {
      throw new IllegalArgumentException(
          "extended key must be " + KEY_SIZE + " bytes (kL‖kR) and chainCode " + CHAIN_CODE_SIZE);
    }
    key = key.clone();
    chainCode = chainCode.clone();
  }

  /** The full 64-byte extended private key {@code kL‖kR} (a defensive copy). */
  public byte[] key() {
    return key.clone();
  }

  /** The 32-byte left half {@code kL} — the Ed25519 scalar (a defensive copy). */
  public byte[] kL() {
    return Arrays.copyOfRange(key, 0, 32);
  }

  /** The 32-byte right half {@code kR} — the signing nonce seed (a defensive copy). */
  public byte[] kR() {
    return Arrays.copyOfRange(key, 32, 64);
  }

  public byte[] chainCode() {
    return chainCode.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ExtendedKey ek
        && Arrays.equals(key, ek.key)
        && Arrays.equals(chainCode, ek.chainCode);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(key) + Arrays.hashCode(chainCode);
  }
}
