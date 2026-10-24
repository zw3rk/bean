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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CBOR36-1: {@link MaryValueEncoder} writes indefinite-length map framing ({@code 0xbf ... 0xff})
 * whenever a policy or asset map has more than 23 entries, matching cardano-ledger's {@code
 * encodeMapSkel} ({@code Binary/Encoding/Encoder.hs:402-407, 432-443}) — the exact measure {@code
 * OutputTooBigUTxO} uses.
 */
final class Cbor36_1IndefiniteFramingTest {

  private static byte[] policy(int lo) {
    byte[] p = new byte[28];
    Arrays.fill(p, (byte) 0xAB);
    p[27] = (byte) lo;
    return p;
  }

  /** Value with assetCount 1-byte-named assets of quantity 1 under one policy, coin 2. */
  private static Transaction.Value value(int policyLo, int assetCount) {
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    byte[] p = policy(policyLo);
    for (int i = 0; i < assetCount; i++) {
      q.put(new AssetId(p, new byte[] {(byte) i}), BigInteger.ONE);
    }
    return new Transaction.Value(2, new MultiAsset(q));
  }

  /** Value with policyCount policies each holding one asset, coin 2. */
  private static Transaction.Value multiPolicyValue(int policyCount) {
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    for (int p = 0; p < policyCount; p++) {
      q.put(new AssetId(policy(p), new byte[] {0x41}), BigInteger.ONE);
    }
    return new Transaction.Value(2, new MultiAsset(q));
  }

  private static MultiAsset roundTrip(Transaction.Value v) {
    byte[] encoded = MaryValueEncoder.encode(v);
    CborReader r = new CborReader(MemorySegment.ofArray(encoded));
    r.readArrayHeader(); // [coin, multiasset]
    r.readUInt(); // coin
    return ConwayOutputCodec.decodeMultiAsset(r, false, false, true);
  }

  @Test
  void twentyThreeAssetsStayDefinite() {
    byte[] encoded = MaryValueEncoder.encode(value(1, 23));
    // 82 02 a1 581c<28> b7 — the inner map header is definite 23 (0xb7).
    assertEquals((byte) 0xb7, encoded[1 + 1 + 1 + 2 + 28], "23 assets keep a definite map header");
    assertEquals(23, roundTrip(value(1, 23)).quantities().size());
  }

  @Test
  void twentyFourAssetsUseIndefiniteFraming() {
    byte[] encoded = MaryValueEncoder.encode(value(1, 24));
    int innerAt = 1 + 1 + 1 + 2 + 28;
    assertEquals((byte) 0xbf, encoded[innerAt], "24 assets open an indefinite map");
    assertEquals((byte) 0xff, encoded[encoded.length - 1], "indefinite map closes with break");
    assertEquals(24, roundTrip(value(1, 24)).quantities().size());
  }

  @Test
  void twoHundredFiftySixAssetsSaveOneByteOverDefinite() {
    // Hand-computed canonical size: 82(1) 02(1) a1(1) 581c+28(30) bf(1) + 256*(4100..41ff +
    // 01)(768)
    // + ff(1) = 803. Definite framing would cost 0xb90100 (3 bytes) instead of bf/ff (2).
    byte[] encoded = MaryValueEncoder.encode(value(1, 256));
    assertEquals(803, encoded.length);
    assertEquals((byte) 0xbf, encoded[1 + 1 + 1 + 2 + 28]);
    assertEquals((byte) 0xff, encoded[encoded.length - 1]);
    assertEquals(256, roundTrip(value(1, 256)).quantities().size());
  }

  @Test
  void twentyFourPoliciesUseIndefiniteOuterFraming() {
    byte[] encoded = MaryValueEncoder.encode(multiPolicyValue(24));
    // 82 02 bf ... ff — the outer map is indefinite.
    assertEquals((byte) 0xbf, encoded[2], "24 policies open an indefinite outer map");
    assertEquals((byte) 0xff, encoded[encoded.length - 1]);
    assertEquals(24, roundTrip(multiPolicyValue(24)).quantities().size());
  }

  @Test
  void twentyThreePoliciesStayDefinite() {
    byte[] encoded = MaryValueEncoder.encode(multiPolicyValue(23));
    assertEquals((byte) 0xb7, encoded[2], "23 policies keep a definite outer map header");
    assertEquals(23, roundTrip(multiPolicyValue(23)).quantities().size());
  }

  @Test
  void twoHundredFiftySixPoliciesSaveOneByteOverDefinite() {
    // Per policy: 581c+28 (30) + a1 (1) + 4141 (2) + 01 (1) = 34 bytes; total 2 + 1 + 256*34 + 1.
    byte[] encoded = MaryValueEncoder.encode(multiPolicyValue(256));
    assertEquals(2 + 1 + 256 * 34 + 1, encoded.length);
    assertEquals((byte) 0xbf, encoded[2]);
    assertEquals((byte) 0xff, encoded[encoded.length - 1]);
    assertEquals(256, roundTrip(multiPolicyValue(256)).quantities().size());
  }

  @Test
  void indefiniteEncodingMatchesTheOutputTooBigBoundary() {
    // The same 256-asset value with definite framing (the old encoder's shape) is exactly one
    // byte longer: 0xb90100 (3 bytes) vs 0xbf ... 0xff (1 + 1 bytes). A maxValSize of 803 admits
    // the value on the node, so the encoder must measure 803, not 804 (OutputTooBigUTxO).
    Transaction.Value v = value(1, 256);
    assertEquals(803, MaryValueEncoder.encodedSize(v));
    com.zw3rk.bean.cbor.CborWriter definite = new com.zw3rk.bean.cbor.CborWriter();
    definite.writeArrayHeader(2).writeInteger(java.math.BigInteger.valueOf(2));
    definite.writeMapHeader(1).writeBytes(policy(1));
    definite.writeMapHeader(256);
    for (int i = 0; i < 256; i++) {
      definite.writeBytes(new byte[] {(byte) i}).writeInteger(java.math.BigInteger.ONE);
    }
    assertEquals(804, definite.toByteArray().length, "definite framing overcounts by one byte");
  }
}
