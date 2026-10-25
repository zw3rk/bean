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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.math.ec.ECPoint;

/** BIP340 Schnorr signature verification using BouncyCastle EC + corrected tagged hash. */
public final class SchnorrBip340 {

  private SchnorrBip340() {}

  private static final org.bouncycastle.jce.spec.ECNamedCurveParameterSpec SPEC =
      ECNamedCurveTable.getParameterSpec("secp256k1");
  private static final org.bouncycastle.math.ec.ECCurve CURVE = SPEC.getCurve();
  private static final BigInteger P = CURVE.getField().getCharacteristic();
  private static final BigInteger N = SPEC.getN();
  private static final ECPoint G = SPEC.getG();

  /** SHA-256("BIP0340/challenge"), computed once: the tagged-hash prefix is message-independent. */
  private static final byte[] CHALLENGE_TAG_HASH =
      newSha256().digest("BIP0340/challenge".getBytes(StandardCharsets.UTF_8));

  private static final ThreadLocal<MessageDigest> SHA256 =
      ThreadLocal.withInitial(SchnorrBip340::newSha256);

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // JDK guarantees it
    }
  }

  /** Decode an x-only public key, decompressing with even y (0x02 prefix). */
  private static ECPoint decodeXOnlyPublicKey(byte[] publicKey) {
    byte[] cpk = new byte[33];
    cpk[0] = 0x02;
    System.arraycopy(publicKey, 0, cpk, 1, 32);
    return CURVE.decodePoint(cpk).normalize();
  }

  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null
        || publicKey.length != 32
        || message == null
        || signature == null
        || signature.length != 64) {
      return false;
    }
    BigInteger r = new BigInteger(1, signature, 0, 32);
    BigInteger s = new BigInteger(1, signature, 32, 32);
    if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) {
      return false;
    }
    try {
      ECPoint pk = decodeXOnlyPublicKey(publicKey);
      return verifyDecoded(pk, publicKey, message, signature, r, s);
    } catch (Exception e) {
      return false;
    }
  }

  public static boolean verifyOrThrow(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || publicKey.length != 32) {
      throw new IllegalArgumentException("Schnorr public key must be 32 bytes");
    }
    if (signature == null || signature.length != 64) {
      throw new IllegalArgumentException("Schnorr signature must be 64 bytes");
    }
    // Validate the public key is on the curve by attempting to decompress it — this throws on an
    // invalid point even if the message is null or a scalar is out of range.
    final ECPoint pk;
    try {
      pk = decodeXOnlyPublicKey(publicKey);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("invalid Schnorr public key", e);
    }
    return verifyDecoded(pk, publicKey, message, signature);
  }

  /**
   * Shared verification over an already-decoded public key. The range checks mirror {@link #verify}
   * so {@link #verifyOrThrow} keeps its exact semantics (false, not true, on an out-of-range scalar
   * with a valid key); the null-message guard preserves {@code verify}'s false on a null message.
   */
  private static boolean verifyDecoded(
      ECPoint pk, byte[] publicKey, byte[] message, byte[] signature) {
    if (message == null) {
      return false;
    }
    BigInteger r = new BigInteger(1, signature, 0, 32);
    BigInteger s = new BigInteger(1, signature, 32, 32);
    return verifyDecoded(pk, publicKey, message, signature, r, s);
  }

  private static boolean verifyDecoded(
      ECPoint pk, byte[] publicKey, byte[] message, byte[] signature, BigInteger r, BigInteger s) {
    if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) {
      return false;
    }
    // Challenge with CORRECT tagged hash: SHA256(SHA256(tag) || SHA256(tag) || r || pk || message).
    // The decoded point's x-coordinate equals the x-only input, so no re-encoding is needed.
    MessageDigest md = SHA256.get();
    md.reset();
    md.update(CHALLENGE_TAG_HASH);
    md.update(CHALLENGE_TAG_HASH);
    md.update(signature, 0, 32);
    md.update(publicKey, 0, 32);
    md.update(message, 0, message.length);
    BigInteger e = new BigInteger(1, md.digest()).mod(N);

    // R = sG - ePk = sG + (N-e)*Pk
    BigInteger negE = N.subtract(e);
    ECPoint R =
        org.bouncycastle.math.ec.ECAlgorithms.sumOfTwoMultiplies(G, s, pk, negE).normalize();
    if (R.isInfinity()) {
      return false;
    }

    // Check x(R) == r and even y (testBit(0) reads the parity without a division).
    BigInteger rxActual = R.getAffineXCoord().toBigInteger();
    boolean evenY = !R.getAffineYCoord().toBigInteger().testBit(0);
    return rxActual.equals(r) && evenY;
  }
}
