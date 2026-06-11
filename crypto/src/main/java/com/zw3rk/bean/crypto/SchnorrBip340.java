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
import org.bouncycastle.math.ec.ECPoint;

/**
 * BIP340 Schnorr signature verification using BouncyCastle EC + corrected tagged hash.
 */
public final class SchnorrBip340 {

  private SchnorrBip340() {}

  private static final org.bouncycastle.jce.spec.ECNamedCurveParameterSpec SPEC =
      ECNamedCurveTable.getParameterSpec("secp256k1");
  private static final org.bouncycastle.math.ec.ECCurve CURVE = SPEC.getCurve();
  private static final BigInteger P = CURVE.getField().getCharacteristic();
  private static final BigInteger N = SPEC.getN();
  private static final ECPoint G = SPEC.getG();

  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) return false;
    if (publicKey.length != 32 || signature.length != 64) return false;

    byte[] rBytes = Arrays.copyOfRange(signature, 0, 32);
    byte[] sBytes = Arrays.copyOfRange(signature, 32, 64);
    BigInteger r = new BigInteger(1, rBytes);
    BigInteger s = new BigInteger(1, sBytes);
    if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) return false;

    try {
      // Public key: x-only, decompress with even y (0x02 prefix)
      byte[] cpk = new byte[33]; cpk[0] = 0x02; System.arraycopy(publicKey, 0, cpk, 1, 32);
      ECPoint Pk = CURVE.decodePoint(cpk).normalize();

      // Challenge with CORRECT tagged hash: SHA256(SHA256(tag) || SHA256(tag) || data)
      byte[] ci = new byte[32 + 32 + message.length];
      System.arraycopy(rBytes, 0, ci, 0, 32);
      byte[] pkX = ensure32(Pk.getAffineXCoord().toBigInteger().toByteArray());
      System.arraycopy(pkX, 0, ci, 32, 32);
      System.arraycopy(message, 0, ci, 64, message.length);
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] tagBytes = "BIP0340/challenge".getBytes("UTF-8");
      byte[] tagHash = md.digest(tagBytes);
      md.reset();
      md.update(tagHash); md.update(tagHash); md.update(ci);
      BigInteger e = new BigInteger(1, md.digest()).mod(N);

      // R = sG - ePk = sG + (N-e)*Pk
      BigInteger negE = N.subtract(e);
      ECPoint R = org.bouncycastle.math.ec.ECAlgorithms.sumOfTwoMultiplies(G, s, Pk, negE).normalize();
      if (R.isInfinity()) return false;

      // Check x(R) == r and even y
      BigInteger rxActual = R.getAffineXCoord().toBigInteger();
      boolean evenY = R.getAffineYCoord().toBigInteger().mod(BigInteger.TWO).equals(BigInteger.ZERO);
      return rxActual.equals(r) && evenY;
    } catch (Exception ex) {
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
    // Validate public key is on the curve by attempting to decompress it
    try {
      byte[] cpk = new byte[33]; cpk[0] = 0x02; System.arraycopy(publicKey, 0, cpk, 1, 32);
      CURVE.decodePoint(cpk);
    } catch (Exception e) {
      throw new IllegalArgumentException("Schnorr public key is not a valid point", e);
    }
    return verify(publicKey, message, signature);
  }

  private static byte[] ensure32(byte[] b) {
    if (b.length == 32) return b;
    byte[] out = new byte[32];
    int offset = Math.max(0, 32 - b.length), src = Math.max(0, b.length - 32);
    System.arraycopy(b, src, out, offset, Math.min(b.length, 32));
    return out;
  }
}
