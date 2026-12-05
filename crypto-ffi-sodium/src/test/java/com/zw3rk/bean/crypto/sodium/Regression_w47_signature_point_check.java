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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link BlsVote#isSignaturePoint} ({@link Bls12381#g1IsSubgroupPoint}): exactly cardano-base's
 * {@code blsUncompress} for a G1 signature (c1e1ed8d7, the revision rc-2026w46 and rc-2026w47 pin):
 * {@code blst_p1_uncompress} succeeds and {@code blst_p1_affine_in_g1} holds. The identity is a
 * point of the subgroup there, so it is accepted here too.
 */
final class Regression_w47_signature_point_check {

  /** The BLS12-381 base field modulus. */
  static final BigInteger P =
      new BigInteger(
          "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0"
              + "f6b0f6241eabfffeb153ffffb9feffffffffaaab",
          16);

  /** Compressed encoding of x (flag set, not infinity, sign bit clear). */
  static byte[] compressedX(BigInteger x) {
    byte[] raw = x.toByteArray();
    byte[] out = new byte[48];
    int n = Math.min(raw.length, 48);
    System.arraycopy(raw, raw.length - n, out, 48 - n, n);
    out[0] |= (byte) 0x80;
    return out;
  }

  /** The first x from {@code from} for which {@code x^3 + 4} is (not) a square mod p. */
  static BigInteger firstX(long from, boolean onCurve) {
    BigInteger half = P.subtract(BigInteger.ONE).shiftRight(1);
    for (BigInteger x = BigInteger.valueOf(from); ; x = x.add(BigInteger.ONE)) {
      BigInteger rhs = x.pow(3).add(BigInteger.valueOf(4)).mod(P);
      boolean square = rhs.signum() == 0 || rhs.modPow(half, P).equals(BigInteger.ONE);
      if (square == onCurve) {
        return x;
      }
    }
  }

  private static byte[] realSignature(int seed) {
    byte[] pool = new byte[28];
    pool[0] = (byte) seed;
    pool[27] = 0x42;
    byte[] message = new byte[34];
    message[0] = 0x58;
    message[1] = 0x20;
    message[2] = (byte) seed;
    return BlsVote.signDemoVote(BlsVote.demoVoteSecretKeyFromPoolId(pool), message);
  }

  @Test
  void aRealSignatureIsAPoint() {
    for (int i = 0; i < 16; i++) {
      byte[] sig = realSignature(i);
      assertTrue((sig[0] & 0x80) != 0, "blst compresses with the flag set");
      assertTrue(BlsVote.isSignaturePoint(sig), "signature " + i);
    }
  }

  @Test
  void anOffCurveValueWithTheFlagSetIsNotAPoint() {
    byte[] offCurve = compressedX(firstX(1, false));
    assertTrue((offCurve[0] & 0x80) != 0);
    assertFalse(BlsVote.isSignaturePoint(offCurve));
  }

  @Test
  void anOnCurvePointOutsideTheSubgroupIsNotAPoint() {
    // A random point of E(Fp) lies in the order-r subgroup with probability 1/h (h ~ 2^126).
    byte[] onCurve = compressedX(firstX(1, true));
    assertFalse(BlsVote.isSignaturePoint(onCurve));
  }

  @Test
  void theIdentityIsAPointAsUpstreamDecodesIt() {
    byte[] identity = new byte[48];
    identity[0] = (byte) 0xC0; // compressed + infinity
    assertTrue(BlsVote.isSignaturePoint(identity));
  }

  @Test
  void aFlagClearValueOrAWrongLengthIsNotAPoint() {
    byte[] sig = realSignature(1).clone();
    sig[0] &= 0x7F;
    assertFalse(BlsVote.isSignaturePoint(sig));
    assertFalse(BlsVote.isSignaturePoint(new byte[47]));
    assertFalse(BlsVote.isSignaturePoint(new byte[96]));
    assertFalse(BlsVote.isSignaturePoint(null));
  }
}
