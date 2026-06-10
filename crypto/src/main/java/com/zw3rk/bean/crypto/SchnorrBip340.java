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
import java.security.MessageDigest;
import java.util.Arrays;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.math.ec.ECCurve;
import org.bouncycastle.math.ec.ECPoint;

/**
 * BIP340 Schnorr signature verification for secp256k1.
 *
 * <p>Implements the BIP340 specification:
 * <ul>
 *   <li>Public key: 32-byte x-only coordinate
 *   <li>Signature: 64 bytes (r ‖ s)
 *   <li>Message: 32-byte hash
 * </ul>
 *
 * <p>Uses BouncyCastle for the underlying secp256k1 curve arithmetic.
 */
public final class SchnorrBip340 {

  private SchnorrBip340() {}

  private static final ECCurve CURVE;
  private static final BigInteger P;
  private static final BigInteger N;
  private static final ECPoint G;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    CURVE = spec.getCurve();
    P = CURVE.getField().getCharacteristic();
    N = spec.getN();
    G = spec.getG();
  }

  /**
   * Verify a BIP340 Schnorr signature.
   *
   * @param publicKey 32-byte x-only public key
   * @param message   32-byte message hash
   * @param signature 64-byte signature (r ‖ s)
   * @return true if valid
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) return false;
    if (publicKey.length != 32 || message.length != 32 || signature.length != 64) {
      return false;
    }

    try {
      // Parse r and s
      byte[] rBytes = Arrays.copyOfRange(signature, 0, 32);
      byte[] sBytes = Arrays.copyOfRange(signature, 32, 64);

      BigInteger r = new BigInteger(1, rBytes);
      BigInteger s = new BigInteger(1, sBytes);

      if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) return false;

      // Parse public key: lift x to a point on the curve
      BigInteger x = new BigInteger(1, publicKey);
      ECPoint Pk = liftX(x);
      if (Pk == null) return false;

      // If the y-coordinate is odd, negate to get the even variant (BIP340)
      if (!Pk.getYCoord().toBigInteger().mod(BigInteger.TWO).equals(BigInteger.ZERO)) {
        Pk = Pk.negate();
      }

      // Compute the challenge: e = tagged_hash("BIP0340/challenge", r ‖ Pk_x ‖ m)
      byte[] challengeInput = new byte[32 + 32 + 32];
      System.arraycopy(rBytes, 0, challengeInput, 0, 32);
      byte[] pkX = ensure32Bytes(Pk.getXCoord().toBigInteger().toByteArray());
      System.arraycopy(pkX, 0, challengeInput, 32, 32);
      System.arraycopy(message, 0, challengeInput, 64, 32);
      BigInteger e = new BigInteger(1, taggedHash("BIP0340/challenge", challengeInput)).mod(N);

      // Verify: s·G = R + e·Pk
      ECPoint sG = G.multiply(s);
      ECPoint ePk = Pk.multiply(e);
      ECPoint R = rBytesToPoint(rBytes);
      if (R == null) return false;

      ECPoint left = sG;
      ECPoint right = R.add(ePk);

      return left.equals(right);
    } catch (Exception e) {
      return false;
    }
  }

  /** Lifts an x-coordinate to a valid point on the curve. */
  private static ECPoint liftX(BigInteger x) {
    // y² = x³ + 7 (mod p)
    BigInteger x3 = x.pow(3).mod(P);
    BigInteger y2 = x3.add(BigInteger.valueOf(7)).mod(P);
    BigInteger y = y2.modPow(P.add(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);

    // Verify y² mod p
    if (!y.pow(2).mod(P).equals(y2)) return null;

    return CURVE.createPoint(x, y);
  }

  /** Reconstruct a point from the r-component of a signature. */
  private static ECPoint rBytesToPoint(byte[] rBytes) {
    BigInteger rx = new BigInteger(1, rBytes);
    if (rx.compareTo(P) >= 0) return null;
    return liftX(rx);
  }

  /** BIP340 tagged hash: SHA-256(tag ‖ tag ‖ message). */
  private static byte[] taggedHash(String tag, byte[] message) {
    try {
      byte[] tagBytes = tag.getBytes("UTF-8");
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update(tagBytes);
      md.update(tagBytes);
      md.update(message);
      return md.digest();
    } catch (Exception e) {
      throw new RuntimeException("SHA-256 not available", e);
    }
  }

  private static byte[] ensure32Bytes(byte[] b) {
    if (b.length == 32) return b;
    byte[] out = new byte[32];
    int offset = Math.max(0, 32 - b.length);
    int srcOffset = Math.max(0, b.length - 32);
    System.arraycopy(b, srcOffset, out, offset, Math.min(b.length, 32));
    return out;
  }
}
