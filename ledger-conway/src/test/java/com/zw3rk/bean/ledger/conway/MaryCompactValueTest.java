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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Decoding the on-disk MemPack {@code CompactForm (MaryValue)} (coin + assets). */
final class MaryCompactValueTest {

  private static byte[] policy(int b) {
    byte[] p = new byte[28];
    Arrays.fill(p, (byte) b);
    return p;
  }

  private static BigInteger quantityOf(MultiAsset ma, byte[] policy, byte[] name) {
    return ma.quantities().get(new AssetId(policy, name));
  }

  /**
   * Build a {@code rep} with two entries that share one policy: ("AAA" → 100) and ("" empty name →
   * 200). The empty name's offset points at the rep end, so its length differences to 0 — the case
   * the decoder must get right.
   */
  @Test
  void decodesRepWithSharedPolicyAndEmptyName() {
    byte[] p1 = policy(0x11);
    byte[] aaa = {0x41, 0x41, 0x41};
    int n = 2;
    int repLen = 12 * n + 28 + aaa.length; // A,B,C (12n) + one policy + "AAA"
    byte[] rep = new byte[repLen];
    // region A: quantities
    putU64(rep, 0, 100);
    putU64(rep, 8, 200);
    int pidStart = 12 * n; // 24
    int nameStart = pidStart + 28; // 52
    // region B: both entries point at the single policy
    putU16(rep, 8 * n, pidStart);
    putU16(rep, 8 * n + 2, pidStart);
    // region C: "AAA" at nameStart, "" at the rep end
    putU16(rep, 10 * n, nameStart);
    putU16(rep, 10 * n + 2, repLen);
    System.arraycopy(p1, 0, rep, pidStart, 28);
    System.arraycopy(aaa, 0, rep, nameStart, aaa.length);

    MultiAsset ma = MaryCompactValue.decodeRep(MemorySegment.ofArray(rep), 0, repLen, n);
    assertEquals(2, ma.quantities().size());
    assertEquals(BigInteger.valueOf(100), quantityOf(ma, p1, aaa));
    assertEquals(
        BigInteger.valueOf(200),
        quantityOf(ma, p1, new byte[0]),
        "empty asset name decodes to 0-length");
  }

  @Test
  void decodesAdaOnlyValue() {
    // value = [tag 0][VarLen coin]
    ByteArrayOutputStream blob = new ByteArrayOutputStream();
    blob.write(0);
    writeVarLen(blob, 2_000_000);
    long[] pos = {0};
    Transaction.Value v =
        MaryCompactValue.decodeValue(MemorySegment.ofArray(blob.toByteArray()), pos);
    assertEquals(2_000_000, v.coin());
    assertTrue(v.multiAsset().isEmpty());
    assertEquals(blob.size(), pos[0], "cursor advanced past the whole value");
  }

  @Test
  void decodesMultiAssetValue() {
    byte[] p1 = policy(0x11);
    byte[] aaa = {0x41, 0x41, 0x41};
    int n = 2;
    int repLen = 12 * n + 28 + aaa.length;
    byte[] rep = new byte[repLen];
    putU64(rep, 0, 100);
    putU64(rep, 8, 200);
    putU16(rep, 8 * n, 24);
    putU16(rep, 8 * n + 2, 24);
    putU16(rep, 10 * n, 52);
    putU16(rep, 10 * n + 2, repLen);
    System.arraycopy(p1, 0, rep, 24, 28);
    System.arraycopy(aaa, 0, rep, 52, aaa.length);

    // value = [tag 1][VarLen coin][VarLen n][VarLen repLen][rep]
    ByteArrayOutputStream blob = new ByteArrayOutputStream();
    blob.write(1);
    writeVarLen(blob, 5_000_000);
    writeVarLen(blob, n);
    writeVarLen(blob, repLen);
    blob.writeBytes(rep);

    long[] pos = {0};
    Transaction.Value v =
        MaryCompactValue.decodeValue(MemorySegment.ofArray(blob.toByteArray()), pos);
    assertEquals(5_000_000, v.coin());
    assertEquals(2, v.multiAsset().quantities().size());
    assertEquals(BigInteger.valueOf(100), quantityOf(v.multiAsset(), p1, aaa));
    assertEquals(BigInteger.valueOf(200), quantityOf(v.multiAsset(), p1, new byte[0]));
    assertEquals(blob.size(), pos[0], "cursor advanced past the whole value");
  }

  /**
   * Region A is {@code Word64} — the full unsigned 64-bit range. A quantity whose top bit is set
   * (above {@code 2^63-1}) must decode to its exact unsigned magnitude, never a negative. These are
   * the overflow boundaries: {@code 2^63-1} (max signed), {@code 2^63} (first value that wraps a
   * signed read), {@code 2^64-1} (max Word64), and the exact Preview value that disabled the live
   * ledger-state tracker. See {@link MaryCompactValue#decodeRep}.
   */
  @Test
  void decodesWord64QuantitiesAcrossTheSignedOverflowBoundary() {
    BigInteger twoPow64 = BigInteger.ONE.shiftLeft(64);
    // (storedBits, expectedUnsignedQuantity)
    long[] bits = {
      1L, // baseline positive
      Long.MAX_VALUE, // 2^63 - 1 (max signed long; still positive when read signed)
      Long.MIN_VALUE, // 2^63     (first value that a signed read turns negative)
      -1L, // 2^64 - 1 (max Word64)
      -4611684500000000002L // the exact Preview quantity that threw `positive_coin`
    };
    for (long b : bits) {
      BigInteger expected = b >= 0 ? BigInteger.valueOf(b) : BigInteger.valueOf(b).add(twoPow64);
      byte[] p1 = policy(0x22);
      byte[] name = {0x5A};
      int n = 1;
      int repLen = 12 * n + 28 + name.length;
      byte[] rep = new byte[repLen];
      putU64(rep, 0, b); // region A: the Word64 under test
      putU16(rep, 8 * n, 12 * n); // region B: policy at the start of region D
      putU16(rep, 10 * n, 12 * n + 28); // region C: name after the policy
      System.arraycopy(p1, 0, rep, 12 * n, 28);
      System.arraycopy(name, 0, rep, 12 * n + 28, name.length);

      BigInteger q =
          quantityOf(
              MaryCompactValue.decodeRep(MemorySegment.ofArray(rep), 0, repLen, n), p1, name);
      assertEquals(expected, q, "Word64 0x" + Long.toUnsignedString(b, 16) + " decodes unsigned");
      assertTrue(q.signum() > 0, "a Word64 output quantity is never decoded as negative");
      assertTrue(q.compareTo(twoPow64) < 0, "a Word64 quantity stays within [1, 2^64-1]");
    }
  }

  private static void putU64(byte[] b, int off, long v) {
    for (int i = 0; i < 8; i++) {
      b[off + i] = (byte) (v >>> (8 * i)); // little-endian
    }
  }

  private static void putU16(byte[] b, int off, int v) {
    b[off] = (byte) v;
    b[off + 1] = (byte) (v >>> 8); // little-endian
  }

  /** MemPack VarLen: base-128, most-significant 7-bit group first, high bit continues. */
  private static void writeVarLen(ByteArrayOutputStream out, long v) {
    java.util.List<Integer> groups = new java.util.ArrayList<>();
    do {
      groups.add((int) (v & 0x7F));
      v >>>= 7;
    } while (v != 0);
    for (int i = 0; i < groups.size(); i++) {
      int g = groups.get(groups.size() - 1 - i);
      out.write(i < groups.size() - 1 ? (g | 0x80) : g);
    }
  }
}
