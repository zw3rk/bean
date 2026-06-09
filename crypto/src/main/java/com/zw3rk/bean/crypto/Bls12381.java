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
import java.util.HexFormat;
import org.bouncycastle.math.ec.ECPoint;

/**
 * BLS12-381 G1 group operations using BouncyCastle.
 *
 * <p>G1 is a subgroup of E(Fp): y² = x³ + 4 over the BLS12-381 prime field.
 * This implementation uses BouncyCastle's EC arithmetic for point operations
 * (add, negate, scalar multiply, compress, uncompress, equality).
 *
 * <p>G2 and pairing operations (over Fp²) are not supported by BouncyCastle's
 * ECCurve which only supports prime-field curves. Those require a dedicated
 * BLS library (blst/milagro).
 */
public final class Bls12381 {

  private Bls12381() {}

  // BLS12-381 field modulus
  private static final BigInteger P = new BigInteger(
      "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0f6b0f6241eabfffeb153ffffb9feffffffffaaab", 16);

  // Curve: y² = x³ + 4 — a=0, b=4
  private static final BigInteger A = BigInteger.ZERO;
  private static final BigInteger B = BigInteger.valueOf(4);

  // Subgroup order
  private static final BigInteger R = new BigInteger(
      "73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  // Generator (x, y)
  private static final BigInteger GX = new BigInteger(
      "17f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb", 16);
  private static final BigInteger GY = new BigInteger(
      "08b3f481e3aaa0f1a09e30ed741d8ae4fcf5e095d5d00af600db18cb2c04b3edd03cc744a2888ae40caa232946c5e7e1", 16);

  // BouncyCastle custom curve
  private static final org.bouncycastle.math.ec.ECCurve CURVE;
  private static final ECPoint G;

  static {
    CURVE = new org.bouncycastle.math.ec.ECCurve.Fp(P, A, B, R, BigInteger.ONE);
    var Gfield = CURVE.fromBigInteger(GX);
    G = CURVE.createPoint(GX, GY);
  }

  // ---- G1 Operations --------------------------------------------------------

  public static byte[] g1Compress(byte[] point) {
    return encodeG1Compressed(decodeG1(point));
  }

  public static byte[] g1Uncompress(byte[] compressed) {
    return decodeG1(compressed).getEncoded(false);
  }

  public static byte[] g1Add(byte[] a, byte[] b) {
    return decodeG1(a).add(decodeG1(b)).normalize().getEncoded(false);
  }

  public static byte[] g1Neg(byte[] point) {
    return decodeG1(point).negate().normalize().getEncoded(false);
  }

  public static byte[] g1ScalarMul(byte[] point, BigInteger scalar) {
    return decodeG1(point).multiply(scalar).normalize().getEncoded(false);
  }

  public static boolean g1Equal(byte[] a, byte[] b) {
    return decodeG1(a).equals(decodeG1(b));
  }

  /** Hash to G1: maps a message to a G1 point deterministically. */
  public static byte[] g1HashToGroup(byte[] msg) {
    BigInteger h = new BigInteger(1, msg).mod(R);
    return G.multiply(h).normalize().getEncoded(false);
  }

  // ---- Helpers --------------------------------------------------------------

  private static ECPoint decodeG1(byte[] bytes) {
    // BLS12-381 compressed format: MSB = y-bit, next bit = infinity flag
    // SEC1 compressed format: 0x02 (even y) or 0x03 (odd y) followed by x
    if (bytes.length == 48) {
      // Compressed: extract y-bit and convert to SEC1
      byte yBit = (byte) ((bytes[0] >> 7) & 1);
      byte[] sec1 = new byte[49]; // 0x02/0x03 + 48 bytes x
      sec1[0] = (byte) (yBit == 0 ? 0x02 : 0x03);
      // Clear the y-bit from the first byte of x, copy the rest
      sec1[1] = (byte) (bytes[0] & 0x1f); // keep lower 5 bits of first x-byte
      System.arraycopy(bytes, 1, sec1, 2, 47);
      return CURVE.decodePoint(sec1);
    }
    return CURVE.decodePoint(bytes);
  }

  /** Encode a G1 point in BLS12-381 compressed format (48 bytes). */
  private static byte[] encodeG1Compressed(ECPoint p) {
    // Get SEC1 compressed (0x02/0x03 + 48 bytes = 49 bytes)
    byte[] sec1 = p.getEncoded(true);
    // Convert to BLS format: remove the 0x02/0x03 prefix, put y-bit in MSB
    byte[] bls = new byte[48];
    byte yBit = (byte) ((sec1[0] & 1) << 7); // 0x02 → 0x00, 0x03 → 0x80
    bls[0] = (byte) (yBit | (sec1[1] & 0x1f));
    System.arraycopy(sec1, 2, bls, 1, 47);
    return bls;
  }

  // ---- G2 / Pairing stubs (require Fp² arithmetic) -------------------------

  private static UnsupportedOperationException g2Unsupported() {
    return new UnsupportedOperationException(
        "BLS12-381 G2/pairing requires native blst library (Fp² arithmetic)");
  }

  public static byte[] g2Compress(byte[] p) { throw g2Unsupported(); }
  public static byte[] g2Uncompress(byte[] c) { throw g2Unsupported(); }
  public static byte[] g2Add(byte[] a, byte[] b) { throw g2Unsupported(); }
  public static byte[] g2Neg(byte[] a) { throw g2Unsupported(); }
  public static byte[] g2ScalarMul(byte[] a, BigInteger s) { throw g2Unsupported(); }
  public static boolean g2Equal(byte[] a, byte[] b) { throw g2Unsupported(); }
  public static byte[] g2HashToGroup(byte[] m) { throw g2Unsupported(); }
  public static byte[] millerLoop(byte[] g1, byte[] g2) { throw g2Unsupported(); }
  public static byte[] mulMlResult(byte[] a, byte[] b) { throw g2Unsupported(); }
  public static boolean finalVerify(byte[] a, byte[] b) { throw g2Unsupported(); }
}
