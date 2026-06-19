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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression: a native-asset quantity in {@code (2^63-1, 2^64-1]} must re-encode as a canonical
 * plain {@code uint64} (CBOR major 0, head {@code 0x1b}), exactly as cardano-node does, NOT as a
 * tag-2 bignum ({@code 0xc2 …}).
 *
 * <p>The old {@code MemPackTxOut.writeMultiAsset} branched on {@code amount > Long.MAX_VALUE}
 * (2^63-1) and emitted a tag-2 bignum for the whole top half of the unsigned-64-bit range — a
 * byte-for-byte divergence from the node on a legal output served over N2C {@code
 * GetUTxOByAddress}. The fix routes the amount through {@code CborWriter.writeInteger} (the
 * canonical encoder used by {@code MaryValueEncoder}).
 */
final class Regression_mempack_txout_bignum_uint64 {

  private static byte[] policy() {
    byte[] p = new byte[28];
    java.util.Arrays.fill(p, (byte) 0x01);
    return p;
  }

  private static Transaction.Value valueWith(BigInteger quantity) {
    MultiAsset ma = new MultiAsset(Map.of(new AssetId(policy(), new byte[0]), quantity));
    return new Transaction.Value(1, ma);
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  @Test
  @DisplayName("quantity 2^64-1 encodes as uint64 (0x1b ff..ff), not a tag-2 bignum")
  void maxUnsigned64() {
    BigInteger q = BigInteger.TWO.pow(64).subtract(BigInteger.ONE); // 0xffff_ffff_ffff_ffff
    byte[] cbor = MemPackTxOut.valueCbor(valueWith(q));

    byte[] canonicalUint64 = {
      0x1b,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff,
      (byte) 0xff
    };
    assertTrue(contains(cbor, canonicalUint64), "amount must be a canonical uint64 (0x1b ff..ff)");
    // No bignum tag anywhere (we control every other byte; none is 0xc2).
    for (byte b : cbor) {
      assertTrue(b != (byte) 0xc2, "no tag-2 bignum head (0xc2) may appear");
    }
  }

  @Test
  @DisplayName("quantity 2^63 (just above Long.MAX_VALUE) encodes as uint64, not a bignum")
  void justAboveLongMax() {
    BigInteger q = BigInteger.TWO.pow(63); // 0x8000_0000_0000_0000 — the boundary of the old bug
    byte[] cbor = MemPackTxOut.valueCbor(valueWith(q));

    byte[] canonicalUint64 = {0x1b, (byte) 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    assertTrue(contains(cbor, canonicalUint64), "amount must be a canonical uint64 (0x1b 80 00..)");
    for (byte b : cbor) {
      assertTrue(b != (byte) 0xc2, "no tag-2 bignum head (0xc2) may appear");
    }
  }
}
