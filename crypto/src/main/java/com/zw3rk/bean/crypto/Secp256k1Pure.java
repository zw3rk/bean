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

/**
 * Minimal pure-Java secp256k1 point arithmetic for BIP340 Schnorr verification.
 * Uses Jacobian projective coordinates for scalar multiplication (no per-step
 * modular inverse), converting to affine only at the end.
 */
public final class Secp256k1Pure {

  public static final BigInteger P = new BigInteger(
      "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16);
  public static final BigInteger N = new BigInteger(
      "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
  public static final BigInteger GX = new BigInteger(
      "79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16);
  public static final BigInteger GY = new BigInteger(
      "483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16);

  public record Point(BigInteger x, BigInteger y) {
    static final Point INFINITY = new Point(null, null);
    boolean isInfinity() { return x == null; }
  }

  public static final Point G = new Point(GX, GY);

  // ── Jacobian projective coordinates ──────────────────────────────────────

  /** A point in Jacobian coordinates: (X, Y, Z). Affine: x = X/Z², y = Y/Z³.
   *  Z = 0 represents the point at infinity. */
  private static final class Jacobian {
    final BigInteger x, y, z;
    static final Jacobian INFINITY = new Jacobian(BigInteger.ZERO, BigInteger.ONE, BigInteger.ZERO);

    Jacobian(BigInteger x, BigInteger y, BigInteger z) { this.x = x; this.y = y; this.z = z; }

    /** Convert affine point to Jacobian with Z=1. */
    static Jacobian fromAffine(Point p) {
      if (p.isInfinity()) return INFINITY;
      return new Jacobian(p.x, p.y, BigInteger.ONE);
    }

    /** Convert to affine coordinates (x = X/Z², y = Y/Z³). */
    Point toAffine() {
      if (z.equals(BigInteger.ZERO)) return Point.INFINITY;
      BigInteger zInv = z.modInverse(P);
      BigInteger zzInv = zInv.multiply(zInv).mod(P);
      BigInteger zzzInv = zzInv.multiply(zInv).mod(P);
      return new Point(x.multiply(zzInv).mod(P), y.multiply(zzzInv).mod(P));
    }
  }

  // ── Jacobian doubling (secp256k1, a=0) ──────────────────────────────────

  /** Double a point in Jacobian coordinates. M = 3·X² (a=0). */
  private static Jacobian jacobianDouble(Jacobian j) {
    if (j.z.equals(BigInteger.ZERO)) return Jacobian.INFINITY;
    BigInteger yy = j.y.multiply(j.y).mod(P);
    BigInteger s = j.x.multiply(yy).multiply(BigInteger.valueOf(4)).mod(P);  // 4·X·Y²
    BigInteger m = j.x.multiply(j.x).multiply(BigInteger.valueOf(3)).mod(P); // 3·X²  (a=0)
    BigInteger x3 = m.multiply(m).subtract(s.shiftLeft(1)).mod(P);           // M² - 2S
    BigInteger y3 = m.multiply(s.subtract(x3))
                       .subtract(yy.multiply(yy).multiply(BigInteger.valueOf(8))).mod(P); // M·(S-X₃) - 8·Y⁴
    BigInteger z3 = j.y.multiply(j.z).multiply(BigInteger.TWO).mod(P);       // 2·Y·Z
    return new Jacobian(x3, y3, z3);
  }

  // ── Jacobian addition (mixed: J + A where A has Z=1) ────────────────────

  /** Add a Jacobian point J to an affine point A (Z=1). */
  private static Jacobian jacobianAddMixed(Jacobian j, Point a) {
    if (j.z.equals(BigInteger.ZERO)) return Jacobian.fromAffine(a);
    if (a.isInfinity()) return j;

    BigInteger zz = j.z.multiply(j.z).mod(P);           // Z²
    BigInteger zzz = zz.multiply(j.z).mod(P);            // Z³
    BigInteger u2 = a.x.multiply(zz).mod(P);             // X₂·Z²
    BigInteger s2 = a.y.multiply(zzz).mod(P);            // Y₂·Z³

    BigInteger h = u2.subtract(j.x).mod(P);              // H = U2 - X1
    if (h.equals(BigInteger.ZERO)) {
      if (s2.subtract(j.y).mod(P).equals(BigInteger.ZERO)) return jacobianDouble(j);
      return Jacobian.INFINITY;
    }

    BigInteger hh = h.multiply(h).mod(P);                // H²
    BigInteger hhh = hh.multiply(h).mod(P);              // H³
    BigInteger r = s2.subtract(j.y).mod(P).multiply(BigInteger.TWO).mod(P); // 2·(S2 - Y1)
    BigInteger v = j.x.multiply(hh).mod(P);              // X1·H²

    BigInteger x3 = r.multiply(r).subtract(hhh)
                       .subtract(v.shiftLeft(1)).mod(P); // R² - H³ - 2·V
    BigInteger y3 = r.multiply(v.subtract(x3))
                       .subtract(j.y.multiply(hhh)).mod(P); // R·(V - X₃) - Y1·H³
    BigInteger z3 = h.multiply(j.z).mod(P);              // H·Z1
    return new Jacobian(x3, y3, z3);
  }

  // ── Jacobian addition (full: J + J) ─────────────────────────────────────

  /** Add two Jacobian points. */
  private static Jacobian jacobianAdd(Jacobian a, Jacobian b) {
    if (a.z.equals(BigInteger.ZERO)) return b;
    if (b.z.equals(BigInteger.ZERO)) return a;

    BigInteger zz1 = a.z.multiply(a.z).mod(P);
    BigInteger zz2 = b.z.multiply(b.z).mod(P);
    BigInteger u1 = a.x.multiply(zz2).mod(P);          // X1·Z2²
    BigInteger u2 = b.x.multiply(zz1).mod(P);          // X2·Z1²
    BigInteger s1 = a.y.multiply(b.z).mod(P).multiply(zz2).mod(P); // Y1·Z2³
    BigInteger s2 = b.y.multiply(a.z).mod(P).multiply(zz1).mod(P); // Y2·Z1³

    BigInteger h = u2.subtract(u1).mod(P);
    if (h.equals(BigInteger.ZERO)) {
      if (s2.subtract(s1).mod(P).equals(BigInteger.ZERO)) return jacobianDouble(a);
      return Jacobian.INFINITY;
    }

    BigInteger hh = h.multiply(h).mod(P);
    BigInteger hhh = hh.multiply(h).mod(P);
    BigInteger r = s2.subtract(s1).mod(P);
    BigInteger v = u1.multiply(hh).mod(P);

    BigInteger x3 = r.multiply(r).subtract(hhh)
                       .subtract(v.shiftLeft(1)).mod(P);
    BigInteger y3 = r.multiply(v.subtract(x3))
                       .subtract(s1.multiply(hhh)).mod(P);
    BigInteger z3 = a.z.multiply(b.z).mod(P).multiply(h).mod(P);
    return new Jacobian(x3, y3, z3);
  }

  // ── Scalar multiplication using Jacobian (double-and-add) ───────────────

  private static Jacobian jacobianMultiply(Jacobian P, BigInteger k) {
    if (P.z.equals(BigInteger.ZERO)) return Jacobian.INFINITY;
    Jacobian result = Jacobian.INFINITY;
    Jacobian addend = P;
    BigInteger kk = k.mod(N);
    while (kk.signum() > 0) {
      if (kk.testBit(0)) result = jacobianAdd(result, addend);
      addend = jacobianDouble(addend);
      kk = kk.shiftRight(1);
    }
    return result;
  }

  // ── Affine double-and-add (faster than Jacobian for verification) ───────

  /** Point addition in affine coordinates. */
  private static Point addAffine(Point a, Point b) {
    if (a.isInfinity()) return b;
    if (b.isInfinity()) return a;
    if (a.x.equals(b.x)) {
      if (a.y.equals(b.y)) return doubleAffine(a);
      return Point.INFINITY;
    }
    BigInteger lambda = b.y.subtract(a.y).multiply(b.x.subtract(a.x).modInverse(P)).mod(P);
    BigInteger x3 = lambda.multiply(lambda).subtract(a.x).subtract(b.x).mod(P);
    BigInteger y3 = lambda.multiply(a.x.subtract(x3)).subtract(a.y).mod(P);
    return new Point(x3, y3);
  }

  /** Point doubling in affine coordinates. */
  private static Point doubleAffine(Point a) {
    if (a.isInfinity()) return Point.INFINITY;
    BigInteger lambda = a.x.pow(2).multiply(BigInteger.valueOf(3))
        .multiply(a.y.multiply(BigInteger.TWO).modInverse(P)).mod(P);
    BigInteger x3 = lambda.multiply(lambda).subtract(a.x.shiftLeft(1)).mod(P);
    BigInteger y3 = lambda.multiply(a.x.subtract(x3)).subtract(a.y).mod(P);
    return new Point(x3, y3);
  }

  /** Scalar multiplication in affine coordinates (double-and-add). */
  private static Point multiplyAffine(Point P, BigInteger k) {
    if (P.isInfinity()) return Point.INFINITY;
    Point result = Point.INFINITY;
    Point addend = P;
    BigInteger kk = k.mod(N);
    while (kk.signum() > 0) {
      if (kk.testBit(0)) result = addAffine(result, addend);
      addend = doubleAffine(addend);
      kk = kk.shiftRight(1);
    }
    return result;
  }

  // ── Public API ──────────────────────────────────────────────────────────

  public static Point liftX(BigInteger x) {
    if (x.signum() < 0 || x.compareTo(P) >= 0) return null;
    BigInteger y2 = x.pow(3).add(BigInteger.valueOf(7)).mod(P);
    BigInteger y = y2.modPow(P.add(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);
    if (!y.multiply(y).mod(P).equals(y2)) return null;
    if (!y.testBit(0)) return new Point(x, y);
    return new Point(x, P.subtract(y));
  }

  /** Scalar multiplication using Jacobian coordinates. */
  public static Point multiplyJ(Point P, BigInteger k) {
    return jacobianMultiply(Jacobian.fromAffine(P), k).toAffine();
  }

  public static boolean verifySchnorr(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) return false;
    if (publicKey.length != 32 || signature.length != 64) return false;

    byte[] rBytes = Arrays.copyOfRange(signature, 0, 32);
    byte[] sBytes = Arrays.copyOfRange(signature, 32, 64);
    BigInteger r = new BigInteger(1, rBytes);
    BigInteger s = new BigInteger(1, sBytes);
    if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) return false;

    Point Pk = liftX(new BigInteger(1, publicKey));
    if (Pk == null) return false;

    try {
      byte[] ci = new byte[32 + 32 + message.length];
      System.arraycopy(rBytes, 0, ci, 0, 32);
      byte[] pkX = ensure32(Pk.x.toByteArray());
      System.arraycopy(pkX, 0, ci, 32, 32);
      System.arraycopy(message, 0, ci, 64, message.length);
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] tagBytes = "BIP0340/challenge".getBytes("UTF-8");
      byte[] tagHash = MessageDigest.getInstance("SHA-256").digest(tagBytes);
      md.update(tagHash); md.update(tagHash); md.update(ci);
      BigInteger e = new BigInteger(1, md.digest()).mod(N);

      // R = sG - ePk using affine coordinates
      Point G = new Point(GX, GY);
      Point sG = multiplyAffine(G, s);
      Point ePk = multiplyAffine(Pk, e);
      if (!ePk.isInfinity()) ePk = new Point(ePk.x, P.subtract(ePk.y)); // negate
      Point R = addAffine(sG, ePk);
      return R.x.equals(r) && !R.y.testBit(0); // even y
    } catch (Exception ex) {
      return false;
    }
  }

  private static byte[] ensure32(byte[] b) {
    if (b.length == 32) return b;
    byte[] out = new byte[32];
    int offset = Math.max(0, 32 - b.length);
    int srcOffset = Math.max(0, b.length - 32);
    System.arraycopy(b, srcOffset, out, offset, Math.min(b.length, 32));
    return out;
  }
}
