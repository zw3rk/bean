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
package com.zw3rk.bean.crypto;

/**
 * Ed25519 signature verification (RFC 8032) via BouncyCastle (rule 10). Used to
 * check transaction vkey witnesses and operational-cert cold-key signatures.
 */
public final class Ed25519 {

  /** Public key length in bytes. */
  public static final int PUBLIC_KEY_SIZE = 32;

  /** Signature length in bytes. */
  public static final int SIGNATURE_SIZE = 64;

  /** Secret-key seed length in bytes. */
  public static final int SECRET_KEY_SIZE = 32;

  private Ed25519() {}

  /** Derive the 32-byte public key from a 32-byte secret-key seed. */
  public static byte[] derivePublicKey(byte[] secretKey) {
    java.util.Objects.requireNonNull(secretKey, "secretKey must not be null");
    if (secretKey.length != SECRET_KEY_SIZE) {
      throw new IllegalArgumentException("secret key must be " + SECRET_KEY_SIZE + " bytes");
    }
    byte[] publicKey = new byte[PUBLIC_KEY_SIZE];
    org.bouncycastle.math.ec.rfc8032.Ed25519.generatePublicKey(secretKey, 0, publicKey, 0);
    return publicKey;
  }

  /** Sign {@code message} with a 32-byte secret-key seed (used for tests and M3 forging). */
  public static byte[] sign(byte[] secretKey, byte[] message) {
    java.util.Objects.requireNonNull(secretKey, "secretKey must not be null");
    java.util.Objects.requireNonNull(message, "message must not be null");
    if (secretKey.length != SECRET_KEY_SIZE) {
      throw new IllegalArgumentException("secret key must be " + SECRET_KEY_SIZE + " bytes");
    }
    byte[] signature = new byte[SIGNATURE_SIZE];
    org.bouncycastle.math.ec.rfc8032.Ed25519.sign(
        secretKey, 0, message, 0, message.length, signature, 0);
    return signature;
  }

  /**
   * Verify {@code signature} of {@code message} under {@code publicKey}. Returns
   * false (rather than throwing) for malformed key/signature lengths or null inputs.
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) {
      return false;
    }
    if (publicKey.length != PUBLIC_KEY_SIZE || signature.length != SIGNATURE_SIZE) {
      return false;
    }
    return org.bouncycastle.math.ec.rfc8032.Ed25519.verify(
        signature, 0, publicKey, 0, message, 0, message.length);
  }

  /**
   * Verify with validation — throws on malformed inputs (matching PluC's
   * behavior where invalid crypto inputs cause evaluation failure).
   */
  public static boolean verifyOrThrow(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || publicKey.length != PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "Ed25519 public key must be " + PUBLIC_KEY_SIZE + " bytes, got "
              + (publicKey == null ? "null" : publicKey.length));
    }
    if (signature == null || signature.length != SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          "Ed25519 signature must be " + SIGNATURE_SIZE + " bytes, got "
              + (signature == null ? "null" : signature.length));
    }
    return verify(publicKey, message, signature);
  }
}
