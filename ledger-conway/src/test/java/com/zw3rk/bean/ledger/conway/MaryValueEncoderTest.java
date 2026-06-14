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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Byte-identity vectors for {@link MaryValueEncoder} against the reference {@code EncCBOR
 * MaryValue} (cardano-ledger {@code Cardano.Ledger.Mary.Value}). Expected bytes are computed by
 * hand from the CBOR grammar so the test is an independent oracle, not a round-trip tautology.
 */
final class MaryValueEncoderTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] name(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void adaOnlyIsJustTheCoin() {
    // empty multi-asset -> encCBOR c. 1_000_000 = 0x0f4240 -> 1a 000f4240.
    Transaction.Value v = Transaction.Value.ada(1_000_000);
    assertArrayEquals(hex("1a000f4240"), MaryValueEncoder.encode(v));
    assertEquals(5, MaryValueEncoder.encodedSize(v));

    assertArrayEquals(hex("00"), MaryValueEncoder.encode(Transaction.Value.ada(0)));
    assertEquals(1, MaryValueEncoder.encodedSize(Transaction.Value.ada(0)));
  }

  @Test
  void oneAssetIsArrayCoinNestedMap() {
    byte[] policy = filled(28, 0xAB);
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    q.put(new AssetId(policy, name("TOKEN")), BigInteger.valueOf(100));
    Transaction.Value v = new Transaction.Value(2, new MultiAsset(q));
    // 82 (array2) 02 (coin) a1 (map1) 581c <28xAB> a1 (map1) 45 "TOKEN" 1864 (100)
    assertArrayEquals(
        hex(
            "8202a1581c"
                + "abababababababababababababababababababababababababababab"
                + "a145544f4b454e1864"),
        MaryValueEncoder.encode(v));
  }

  @Test
  void sortsPoliciesAndAssetsLexicographicallyNotByLength() {
    byte[] pLo = filled(28, 0x01);
    byte[] pHi = filled(28, 0x02);
    // Insertion order is deliberately the WRONG (unsorted) order.
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    q.put(new AssetId(pHi, name("x")), BigInteger.valueOf(9)); // pHi inserted first
    q.put(new AssetId(pLo, name("z")), BigInteger.valueOf(1)); // 1-byte "z" (0x7a)
    q.put(new AssetId(pLo, name("aa")), BigInteger.valueOf(2)); // 2-byte "aa" (0x6161)
    Transaction.Value v = new Transaction.Value(1, new MultiAsset(q));
    // Expected ascending order: policy 01 before 02; within 01, "aa" (0x61..) before "z" (0x7a)
    // — lexicographic, NOT CBOR length-first (which would put 1-byte "z" first).
    // 82 01 a2
    //   581c<28x01> a2 426161 02 417a 01
    //   581c<28x02> a1 4178 09
    assertArrayEquals(expectedSorted(pLo, pHi), MaryValueEncoder.encode(v));
  }

  /** The byte-exact expectation for {@link #sortsPoliciesAndAssetsLexicographicallyNotByLength}. */
  private static byte[] expectedSorted(byte[] pLo, byte[] pHi) {
    return concat(
        hex("8201a2"), // array2, coin 1, map2 (two policies)
        hex("581c"),
        pLo,
        hex("a2"), // pLo -> map2 (two assets)
        hex("426161"),
        hex("02"), // "aa" -> 2
        hex("417a"),
        hex("01"), // "z" -> 1
        hex("581c"),
        pHi,
        hex("a1"), // pHi -> map1
        hex("4178"),
        hex("09")); // "x" -> 9
  }

  @Test
  void emptyAssetNameAndBignumQuantity() {
    byte[] policy = filled(28, 0xCC);
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    // empty (0-byte) asset name; quantity 2^64 forces a positive bignum (tag 2).
    q.put(new AssetId(policy, new byte[0]), new BigInteger("18446744073709551616"));
    Transaction.Value v = new Transaction.Value(0, new MultiAsset(q));
    // 82 00 a1 581c<28xCC> a1 40 (empty name) c2 49 01 00*8
    assertArrayEquals(
        concat(hex("8200a1581c"), policy, hex("a1"), hex("40"), hex("c249010000000000000000")),
        MaryValueEncoder.encode(v));
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int i = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, i, p.length);
      i += p.length;
    }
    return out;
  }
}
