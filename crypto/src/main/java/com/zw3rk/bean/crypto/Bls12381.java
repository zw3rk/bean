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
import java.util.Arrays;
import java.util.HexFormat;
import org.bouncycastle.math.ec.ECCurve;
import org.bouncycastle.math.ec.ECPoint;

/**
 * BLS12-381 G1 and G2 group operations.
 *
 * <p>G1: subgroup of E(Fp): y² = x³ + 4 — uses BouncyCastle ECCurve.
 * <p>G2: subgroup of E'(Fp²): y² = x³ + 4 — uses pure Java Fp² arithmetic.
 *
 * <p>Pairing operations (miller loop, final exponentiation) are not yet
 * implemented — they require the full Ate pairing over Fp¹².
 */
public final class Bls12381 {

  private Bls12381() {}

  // ---- BLS12-381 parameters -------------------------------------------------

  static final BigInteger P = new BigInteger(
      "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0f6b0f6241eabfffeb153ffffb9feffffffffaaab", 16);
  static final BigInteger A = BigInteger.ZERO;
  static final BigInteger B = BigInteger.valueOf(4);
  static final BigInteger R = new BigInteger(
      "73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  // G1 generator (x, y) over Fp
  static final BigInteger G1X = new BigInteger(
      "17f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb", 16);
  static final BigInteger G1Y = new BigInteger(
      "08b3f481e3aaa0f1a09e30ed741d8ae4fcf5e095d5d00af600db18cb2c04b3edd03cc744a2888ae40caa232946c5e7e1", 16);

  // G2 generator (x, y) over Fp² — standard generator from the spec
  static final Fp2 G2XFp2 = new Fp2(
      new BigInteger("024aa2b2f08f0a91260805272dc51051c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8", 16),
      new BigInteger("13e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049334cf11213945d57e5ac7d055d042b7e", 16));
  static final Fp2 G2YFp2 = new Fp2(
      new BigInteger("0ce5d527727d6e118cc9cdc6da2e351aadfd9baa8cbdd3a76d429a695160d12c923ac9cc3baca289e193548608b82801", 16),
      new BigInteger("0606c4a02ea734cc32acd2b02bc28b99cb3e287e85a763af267492ab572e99ab3f370d275cec1da1aaa9075ff05f79be", 16));

  // ---- G1: BouncyCastle ECCurve ---------------------------------------------

  static final ECCurve CURVE;
  static final ECPoint G1;

  static {
    CURVE = new org.bouncycastle.math.ec.ECCurve.Fp(P, A, B, R, BigInteger.ONE);
    G1 = CURVE.createPoint(G1X, G1Y);
  }

  public static byte[] g1Compress(byte[] point) { return encodeG1Compressed(decodeG1(point)); }
  public static byte[] g1Uncompress(byte[] c) { return decodeG1(c).getEncoded(false); }
  public static byte[] g1Add(byte[] a, byte[] b) { return decodeG1(a).add(decodeG1(b)).normalize().getEncoded(false); }
  public static byte[] g1Neg(byte[] a) { return decodeG1(a).negate().normalize().getEncoded(false); }
  public static byte[] g1ScalarMul(byte[] a, BigInteger s) { return decodeG1(a).multiply(s).normalize().getEncoded(false); }
  public static boolean g1Equal(byte[] a, byte[] b) { return decodeG1(a).equals(decodeG1(b)); }
  public static byte[] g1HashToGroup(byte[] m) { BigInteger h = new BigInteger(1, m).mod(R); return G1.multiply(h).normalize().getEncoded(false); }

  private static ECPoint decodeG1(byte[] bytes) {
    if (bytes.length == 48) {
      byte yBit = (byte) ((bytes[0] >> 7) & 1);
      byte[] sec1 = new byte[49];
      sec1[0] = (byte) (yBit == 0 ? 0x02 : 0x03);
      sec1[1] = (byte) (bytes[0] & 0x1f);
      System.arraycopy(bytes, 1, sec1, 2, 47);
      return CURVE.decodePoint(sec1);
    }
    return CURVE.decodePoint(bytes);
  }
  private static byte[] encodeG1Compressed(ECPoint p) {
    byte[] sec1 = p.getEncoded(true);
    byte[] bls = new byte[48];
    byte yBit = (byte) ((sec1[0] & 1) << 7);
    bls[0] = (byte) (yBit | (sec1[1] & 0x1f));
    System.arraycopy(sec1, 2, bls, 1, 47);
    return bls;
  }

  // ---- Fp² arithmetic -------------------------------------------------------

  /** A field element in Fp² = Fp[u]/(u² + 1). Represented as a + b·u. */
  static final class Fp2 {
    final BigInteger a, b; // a + b·u

    Fp2(BigInteger a, BigInteger b) { this.a = a.mod(P); this.b = b.mod(P); }
    static Fp2 zero() { return new Fp2(BigInteger.ZERO, BigInteger.ZERO); }
    static Fp2 one() { return new Fp2(BigInteger.ONE, BigInteger.ZERO); }

    Fp2 add(Fp2 o) { return new Fp2(a.add(o.a), b.add(o.b)); }
    Fp2 negate() { return new Fp2(a.negate(), b.negate()); }
    Fp2 subtract(Fp2 o) { return new Fp2(a.subtract(o.a), b.subtract(o.b)); }
    Fp2 multiply(Fp2 o) {
      // (a + bu)(c + du) = (ac - bd) + (ad + bc)u   [since u² = -1]
      BigInteger ac = a.multiply(o.a);
      BigInteger bd = b.multiply(o.b);
      BigInteger ad = a.multiply(o.b);
      BigInteger bc = b.multiply(o.a);
      return new Fp2(ac.subtract(bd), ad.add(bc));
    }
    Fp2 square() {
      // (a + bu)² = (a² - b²) + (2ab)u
      return new Fp2(a.multiply(a).subtract(b.multiply(b)),
          a.multiply(b).shiftLeft(1));
    }
    Fp2 inverse() {
      // 1/(a + bu) = (a - bu)/(a² + b²)
      BigInteger denom = a.multiply(a).add(b.multiply(b)).mod(P);
      if (denom.signum() == 0) throw new ArithmeticException("division by zero in Fp2");
      BigInteger invDenom = denom.modInverse(P);
      return new Fp2(a.multiply(invDenom), b.negate().multiply(invDenom));
    }
    boolean isZero() { return a.signum() == 0 && b.signum() == 0; }
    @Override public boolean equals(Object o) {
      return o instanceof Fp2 that && a.equals(that.a) && b.equals(that.b);
    }
  }

  // ---- G2 elliptic curve over Fp² -------------------------------------------

  /** A point on the G2 curve E'(Fp²): y² = x³ + 4. */
  static final class G2Point {
    final Fp2 x, y;
    final boolean infinity;

    G2Point(Fp2 x, Fp2 y) { this.x = x; this.y = y; this.infinity = false; }
    private G2Point() { this.x = null; this.y = null; this.infinity = true; }
    static final G2Point INFINITY = new G2Point();
    static final G2Point GENERATOR = new G2Point(G2XFp2, G2YFp2);

    static final Fp2 FOUR = new Fp2(BigInteger.valueOf(4), BigInteger.ZERO);

    boolean isInfinity() { return infinity; }

    G2Point add(G2Point o) {
      if (infinity) return o;
      if (o.infinity) return this;
      if (equals(o)) return doublePoint();
      if (x.equals(o.x)) {
        // Points are negatives: (x, y) + (x, -y) = O
        return INFINITY;
      }
      Fp2 lambda = o.y.subtract(y).multiply(o.x.subtract(x).inverse());
      Fp2 x3 = lambda.square().subtract(x).subtract(o.x);
      Fp2 y3 = lambda.multiply(x.subtract(x3)).subtract(y);
      return new G2Point(x3, y3);
    }

    G2Point doublePoint() {
      if (infinity) return this;
      // λ = (3x²) / (2y)
      Fp2 lambda = x.square().multiply(new Fp2(BigInteger.valueOf(3), BigInteger.ZERO))
          .multiply(y.add(y).inverse());
      Fp2 x3 = lambda.square().subtract(x).subtract(x);
      Fp2 y3 = lambda.multiply(x.subtract(x3)).subtract(y);
      return new G2Point(x3, y3);
    }

    G2Point multiply(BigInteger scalar) {
      G2Point result = INFINITY;
      G2Point base = this;
      BigInteger s = scalar.mod(R);
      while (s.signum() > 0) {
        if (s.testBit(0)) result = result.add(base);
        base = base.doublePoint();
        s = s.shiftRight(1);
      }
      return result;
    }

    G2Point negate() {
      if (infinity) return this;
      return new G2Point(x, y.negate());
    }

    @Override public boolean equals(Object o) {
      if (!(o instanceof G2Point that)) return false;
      if (infinity) return that.infinity;
      return !that.infinity && x.equals(that.x) && y.equals(that.y);
    }

    // ---- G2 point encoding -------------------------------------------------

    /** Compress to 96 bytes (BLS zcash format). */
    byte[] toCompressed() {
      if (infinity) {
        byte[] out = new byte[96];
        out[0] = (byte) 0xc0; // infinity flag
        return out;
      }
      // x = x_a + x_b·u → encode x_b ‖ x_a ‖ y-bit
      byte yBit = (byte) (y.b.testBit(0) ? 0xa0 : 0x80); // simplified
      byte[] xa = toPadded(x.a, 48);
      byte[] xb = toPadded(x.b, 48);
      byte[] out = new byte[96];
      out[0] = (byte) (yBit | ((xb[0] >> 5) & 0x1f));
      System.arraycopy(xb, 1, out, 1, 47);
      System.arraycopy(xa, 0, out, 48, 48);
      return out;
    }

    /** Decompress from 96 bytes (BLS zcash format). */
    static G2Point fromCompressed(byte[] bytes) {
      if (bytes.length != 96) throw new IllegalArgumentException("G2 point must be 96 bytes");
      if ((bytes[0] & 0xe0) == 0xc0) return INFINITY;
      byte yBit = (byte) ((bytes[0] >> 5) & 7);
      byte[] xb = new byte[48];
      xb[0] = (byte) (bytes[0] & 0x1f);
      System.arraycopy(bytes, 1, xb, 1, 47);
      byte[] xa = new byte[48];
      System.arraycopy(bytes, 48, xa, 0, 48);
      Fp2 x = new Fp2(new BigInteger(1, xa), new BigInteger(1, xb));
      Fp2 y2 = x.square().multiply(x).add(FOUR);
      Fp2 y = sqrtFp2(y2);
      if (y.b.mod(BigInteger.TWO).intValue() != (yBit & 1)) y = y.negate();
      return new G2Point(x, y);
    }

    /** Decompress from 192 bytes (uncompressed: x ‖ y). */
    static G2Point fromUncompressed(byte[] bytes) {
      if (bytes.length != 192) throw new IllegalArgumentException("G2 uncompressed must be 192 bytes");
      byte[] xBytes = new byte[96];
      byte[] yBytes = new byte[96];
      System.arraycopy(bytes, 0, xBytes, 0, 96);
      System.arraycopy(bytes, 96, yBytes, 0, 96);
      return new G2Point(
          new Fp2(new BigInteger(1, Arrays.copyOfRange(xBytes, 0, 48)),
              new BigInteger(1, Arrays.copyOfRange(xBytes, 48, 96))),
          new Fp2(new BigInteger(1, Arrays.copyOfRange(yBytes, 0, 48)),
              new BigInteger(1, Arrays.copyOfRange(yBytes, 48, 96))));
    }

    static byte[] toPadded(BigInteger n, int len) {
      byte[] b = n.toByteArray();
      if (b.length == len) return b;
      byte[] out = new byte[len];
      int off = Math.max(0, len - b.length);
      System.arraycopy(b, Math.max(0, b.length - len), out, off, Math.min(b.length, len));
      return out;
    }

    /** Tonelli-Shanks sqrt in Fp². Simplified: compute y^((p+1)/4) if p ≡ 3 mod 4. */
    static Fp2 sqrtFp2(Fp2 a) {
      BigInteger exp = P.add(BigInteger.ONE).divide(BigInteger.valueOf(4));
      Fp2 result = Fp2.one();
      Fp2 base = a;
      BigInteger e = exp;
      while (e.signum() > 0) {
        if (e.testBit(0)) result = result.multiply(base);
        base = base.square();
        e = e.shiftRight(1);
      }
      return result;
    }
  }

  // ---- G2 Operations --------------------------------------------------------

  public static byte[] g2Compress(byte[] point) { return decodeG2(point).toCompressed(); }
  public static byte[] g2Uncompress(byte[] c) { return G2Point.fromCompressed(c).toCompressed(); }
  public static byte[] g2Add(byte[] a, byte[] b) { return decodeG2(a).add(decodeG2(b)).toCompressed(); }
  public static byte[] g2Neg(byte[] a) { return decodeG2(a).negate().toCompressed(); }
  public static byte[] g2ScalarMul(byte[] a, BigInteger s) { return decodeG2(a).multiply(s).toCompressed(); }
  public static boolean g2Equal(byte[] a, byte[] b) { return decodeG2(a).equals(decodeG2(b)); }
  public static byte[] g2HashToGroup(byte[] m) {
    BigInteger h = new BigInteger(1, m).mod(R);
    return G2Point.GENERATOR.multiply(h).toCompressed();
  }

  private static G2Point decodeG2(byte[] bytes) {
    if (bytes.length == 192) {
      // Uncompressed: try to compress by decoding as-is
      // For uncompressed G2: first 96 bytes = x, next 96 bytes = y
      return G2Point.fromUncompressed(bytes);
    }
    return G2Point.fromCompressed(bytes);
  }

  private static byte[] g2UncompressTo96(byte[] bytes) {
    return decodeG2(bytes).toCompressed();
  }

  // ---- Pairing stubs --------------------------------------------------------

  private static UnsupportedOperationException pairingUnsupported() {
    return new UnsupportedOperationException(
        "BLS12-381 pairing (Miller loop + final exponentiation) requires native blst library");
  }
  public static byte[] millerLoop(byte[] g1, byte[] g2) { throw pairingUnsupported(); }
  public static byte[] mulMlResult(byte[] a, byte[] b) { throw pairingUnsupported(); }
  public static boolean finalVerify(byte[] a, byte[] b) { throw pairingUnsupported(); }
}
