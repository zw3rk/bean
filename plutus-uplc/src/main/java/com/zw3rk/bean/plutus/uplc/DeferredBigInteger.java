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
package com.zw3rk.bean.plutus.uplc;

import java.math.BigInteger;

/**
 * Package-private lazy product representation for large UPLC integers whose exact sign, bit length,
 * and 2-adic valuation ({@code getLowestSetBit}) are determined by 256-bit interval arithmetic
 * without allocating multi-megabit magnitude arrays unless the full value is inspected.
 *
 * <p>Deliberately does <em>not</em> subclass {@link BigInteger}, preserving HotSpot CHA leaf-class
 * inlining on all {@link BigInteger} methods across the JVM. Each deferred value is represented by
 * a unique 2047-bit {@link BigInteger} sentinel instance mapped in a small thread-local ring.
 */
final class DeferredBigInteger {

  /**
   * Wave 9 Phase 1 instrumentation gate: when {@code -Dcardano.bean.uplc.profile=true}, the
   * multiplication-route and materialization hooks below record into the thread-confined {@link
   * UplcProfile} window collector. Absent, the JIT eliminates every hook.
   */
  private static final boolean PROFILE = Boolean.getBoolean("cardano.bean.uplc.profile");

  static final int SENTINEL_BIT_LENGTH = 2047;
  private static final int PREC = 256;
  private static final int DEFER_BIT_THRESHOLD = 4096;
  private static final int RING_MASK = 63;

  private static final byte[] SENTINEL_MAG = buildSentinelMag();

  private static byte[] buildSentinelMag() {
    byte[] mag = new byte[256];
    mag[0] = 0x40; // bit 2046 set -> bitLength == 2047
    mag[255] = 0x01; // odd -> not a power of two, so negative sentinel also has bitLength == 2047
    return mag;
  }

  private static final class Ring {
    final DeferredBigInteger[] entries = new DeferredBigInteger[RING_MASK + 1];
    int head = 0;

    void put(DeferredBigInteger d) {
      head = (head + 1) & RING_MASK;
      entries[head] = d;
    }

    DeferredBigInteger find(BigInteger candidate) {
      int h = head;
      for (int i = 0; i <= RING_MASK; i++) {
        DeferredBigInteger d = entries[(h - i) & RING_MASK];
        if (d == null) {
          return null;
        }
        if (d.sentinel == candidate) {
          return d;
        }
      }
      return null;
    }
  }

  private static final ThreadLocal<Ring> RING = ThreadLocal.withInitial(Ring::new);

  final BigInteger sentinel;
  private final BigInteger left;
  private final BigInteger right;
  private final DeferredBigInteger leftDef;
  private final DeferredBigInteger rightDef;
  final int sign;
  final int absBitLen;
  final int lowestSetBit;
  private final BigInteger lo;
  private final BigInteger hi;
  private final int shift;
  private volatile BigInteger materialized;

  private DeferredBigInteger(
      BigInteger left,
      BigInteger right,
      DeferredBigInteger leftDef,
      DeferredBigInteger rightDef,
      int sign,
      int absBitLen,
      int lowestSetBit,
      BigInteger lo,
      BigInteger hi,
      int shift) {
    this.sentinel = new BigInteger(sign, SENTINEL_MAG);
    this.left = left;
    this.right = right;
    this.leftDef = leftDef;
    this.rightDef = rightDef;
    this.sign = sign;
    this.absBitLen = absBitLen;
    this.lowestSetBit = lowestSetBit;
    this.lo = lo;
    this.hi = hi;
    this.shift = shift;
  }

  static DeferredBigInteger find(BigInteger x) {
    if (x.bitLength() != SENTINEL_BIT_LENGTH) {
      return null;
    }
    DeferredBigInteger d = RING.get().find(x);
    if (PROFILE) {
      UplcProfile.deferRingSearch(d != null);
    }
    return d;
  }

  static int bitLength(BigInteger x) {
    DeferredBigInteger d = find(x);
    return d != null ? d.bitLength() : x.bitLength();
  }

  static long memWords(BigInteger x) {
    DeferredBigInteger d = find(x);
    if (d != null) {
      int bitLen = d.bitLength();
      int log2 = (d.sign < 0 && d.lowestSetBit == bitLen) ? bitLen : (bitLen - 1);
      return (log2 / 64) + 1;
    }
    int bitLen = x.bitLength();
    int log2 = (x.signum() < 0 && x.getLowestSetBit() == bitLen) ? bitLen : (bitLen - 1);
    return (log2 / 64) + 1;
  }

  static BigInteger multiply(BigInteger a, BigInteger b) {
    int sa = a.signum();
    int sb = b.signum();
    if (sa == 0 || sb == 0) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_ZERO, 0);
      }
      return BigInteger.ZERO;
    }
    if (a.bitLength() == 1 && sa > 0) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_IDENTITY, 0);
      }
      return b;
    }
    if (b.bitLength() == 1 && sb > 0) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_IDENTITY, 0);
      }
      return a;
    }

    DeferredBigInteger da = find(a);
    DeferredBigInteger db = (a == b) ? da : find(b);
    int bla = da != null ? da.absBitLen : absBitLength(a);
    int blb = db != null ? db.absBitLen : absBitLength(b);
    if ((long) bla + (long) blb <= DEFER_BIT_THRESHOLD) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_EAGER, 0);
      }
      return materialize(a, da).multiply(materialize(b, db));
    }

    int lsbA = da != null ? da.lowestSetBit : a.getLowestSetBit();
    int lsbB = db != null ? db.lowestSetBit : b.getLowestSetBit();
    long lsbSum = (long) lsbA + (long) lsbB;
    if (lsbSum > Integer.MAX_VALUE) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_LSB_OVERFLOW, 0);
      }
      return materialize(a, da).multiply(materialize(b, db));
    }

    BigInteger loA;
    BigInteger hiA;
    int shiftA;
    if (da != null) {
      loA = da.lo;
      hiA = da.hi;
      shiftA = da.shift;
    } else {
      BigInteger magA = a.abs();
      if (bla > PREC) {
        shiftA = bla - PREC;
        loA = magA.shiftRight(shiftA);
        hiA = loA;
      } else {
        shiftA = 0;
        loA = magA;
        hiA = magA;
      }
    }

    BigInteger loB;
    BigInteger hiB;
    int shiftB;
    if (a == b) {
      loB = loA;
      hiB = hiA;
      shiftB = shiftA;
    } else if (db != null) {
      loB = db.lo;
      hiB = db.hi;
      shiftB = db.shift;
    } else {
      BigInteger magB = b.abs();
      if (blb > PREC) {
        shiftB = blb - PREC;
        loB = magB.shiftRight(shiftB);
        hiB = loB;
      } else {
        shiftB = 0;
        loB = magB;
        hiB = magB;
      }
    }

    BigInteger pMin = loA.multiply(loB);
    BigInteger maxFactorA = shiftA > 0 ? hiA.add(BigInteger.ONE) : hiA;
    BigInteger maxFactorB = shiftB > 0 ? hiB.add(BigInteger.ONE) : hiB;
    BigInteger pMax =
        (shiftA > 0 || shiftB > 0)
            ? maxFactorA.multiply(maxFactorB).subtract(BigInteger.ONE)
            : maxFactorA.multiply(maxFactorB);
    int pbl = pMin.bitLength();
    if (pbl != pMax.bitLength()) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_AMBIGUOUS, 0);
      }
      return materialize(a, da).multiply(materialize(b, db));
    }

    long totalShift = (long) shiftA + (long) shiftB;
    long totalBitLen = totalShift + pbl;
    if (totalBitLen > Integer.MAX_VALUE) {
      if (PROFILE) {
        UplcProfile.deferRoute(UplcProfile.DEFER_BITLEN_OVERFLOW, 0);
      }
      return materialize(a, da).multiply(materialize(b, db));
    }

    BigInteger nextLo = pMin;
    BigInteger nextHi = pMax;
    if (pbl > PREC) {
      int drop = pbl - PREC;
      nextLo = pMin.shiftRight(drop);
      nextHi = pMax.shiftRight(drop);
      totalShift += drop;
    }

    DeferredBigInteger res =
        new DeferredBigInteger(
            a,
            b,
            da,
            db,
            sa * sb,
            (int) totalBitLen,
            (int) lsbSum,
            nextLo,
            nextHi,
            (int) totalShift);
    RING.get().put(res);
    if (PROFILE) {
      UplcProfile.deferRoute(UplcProfile.DEFER_CREATED, totalBitLen);
    }
    return res.sentinel;
  }

  private static int absBitLength(BigInteger x) {
    int bl = x.bitLength();
    return (x.signum() < 0 && x.getLowestSetBit() == bl) ? (bl + 1) : bl;
  }

  static BigInteger materialize(BigInteger x) {
    DeferredBigInteger d = find(x);
    return d != null ? d.materialize() : x;
  }

  private static BigInteger materialize(BigInteger x, DeferredBigInteger d) {
    return d != null ? d.materialize() : x;
  }

  BigInteger materialize() {
    BigInteger m = materialized;
    if (m != null) {
      if (PROFILE) {
        UplcProfile.deferMaterialize(true);
      }
      return m;
    }
    if (PROFILE) {
      UplcProfile.deferMaterialize(false);
    }
    BigInteger ml = leftDef != null ? leftDef.materialize() : left;
    BigInteger mr = (left == right) ? ml : (rightDef != null ? rightDef.materialize() : right);
    m = ml.multiply(mr);
    materialized = m;
    return m;
  }

  static int compare(BigInteger a, BigInteger b) {
    if (a == b) {
      return 0;
    }
    int sa = a.signum();
    int sb = b.signum();
    if (sa != sb) {
      return Integer.compare(sa, sb);
    }
    if (sa == 0) {
      return 0;
    }
    DeferredBigInteger da = find(a);
    DeferredBigInteger db = find(b);
    if (da == null && db == null) {
      return a.compareTo(b);
    }
    int bla = da != null ? da.absBitLen : absBitLength(a);
    int blb = db != null ? db.absBitLen : absBitLength(b);
    if (bla != blb) {
      if (PROFILE) {
        UplcProfile.deferCompare(false);
      }
      return sa > 0 ? Integer.compare(bla, blb) : Integer.compare(blb, bla);
    }
    if (PROFILE) {
      UplcProfile.deferCompare(true);
    }
    return materialize(a, da).compareTo(materialize(b, db));
  }

  static boolean equals(BigInteger a, BigInteger b) {
    if (a == b) {
      return true;
    }
    if (a.signum() != b.signum()) {
      return false;
    }
    DeferredBigInteger da = find(a);
    DeferredBigInteger db = find(b);
    if (da == null && db == null) {
      return a.equals(b);
    }
    int bla = da != null ? da.bitLength() : a.bitLength();
    int blb = db != null ? db.bitLength() : b.bitLength();
    if (bla != blb) {
      if (PROFILE) {
        UplcProfile.deferEquals(false);
      }
      return false;
    }
    int lsbA = da != null ? da.lowestSetBit : a.getLowestSetBit();
    int lsbB = db != null ? db.lowestSetBit : b.getLowestSetBit();
    if (lsbA != lsbB) {
      if (PROFILE) {
        UplcProfile.deferEquals(false);
      }
      return false;
    }
    if (PROFILE) {
      UplcProfile.deferEquals(true);
    }
    return materialize(a, da).equals(materialize(b, db));
  }

  int bitLength() {
    if (sign < 0 && lowestSetBit == absBitLen - 1) {
      return absBitLen - 1;
    }
    return absBitLen;
  }
}
