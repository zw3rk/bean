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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Hotspot-1 regression: the multi-asset decode fast paths. Decoding already accumulates into an
 * unordered working map (no sorting on the decode path) and only copies defensively at the end;
 * {@link MultiAsset#copyOf} fast-paths the empty and single-asset bundles that dominate on-chain
 * outputs. These tests pin the equivalence: same bundle, same immutability, same equality, whether
 * the CBOR policies arrive sorted or not and whether the strict or the lenient decoder ran.
 */
final class MultiAssetHotpathTest {

  private static final byte[] P1 = filled(28, 0x11);
  private static final byte[] P2 = filled(28, 0x22);
  private static final String P1_HEX = HexFormat.of().formatHex(P1);
  private static final String P2_HEX = HexFormat.of().formatHex(P2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(String h) {
    byte[] bytes = HexFormat.of().parseHex(h.replace(" ", ""));
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** {@code {P1 => {0x61 => 100}}}, the dominant on-chain shape. */
  private static String singleAssetCbor() {
    return "a1 581c " + P1_HEX + " a1 4161 1864";
  }

  /**
   * Two policies arriving out of order at the CBOR level ({@code P2} first): {@code {P2 => {0x62
   * => 7}, P1 => {0x61 => 100, 0x62 => 200}}}}.
   */
  private static String multiAssetOutOfOrderCbor() {
    return "a2 581c "
        + P2_HEX
        + " a1 4162 07 581c "
        + P1_HEX
        + " a2 4161 1864 4162 18c8";
  }

  private static String multiAssetSortedCbor() {
    return "a2 581c "
        + P1_HEX
        + " a2 4161 1864 4162 18c8 581c "
        + P2_HEX
        + " a1 4162 07";
  }

  private static MultiAsset strict(String cbor) {
    return ConwayOutputCodec.decodeMultiAsset(reader(cbor), false, false, false);
  }

  private static MultiAsset lenient(String cbor) {
    return ConwayOutputCodec.decodeMultiAsset(reader(cbor), false, true, true);
  }

  @Test
  void copyOfEmptyIsTheSharedEmptyBundle() {
    assertSame(MultiAsset.EMPTY, MultiAsset.copyOf(Map.of()));
    assertSame(MultiAsset.EMPTY, MultiAsset.copyOf(new HashMap<>()));
  }

  @Test
  void copyOfSingletonIsEqualAndImmutable() {
    AssetId id = new AssetId(P1, new byte[] {0x61});
    MultiAsset single = MultiAsset.copyOf(Map.of(id, BigInteger.valueOf(100)));

    assertEquals(1, single.quantities().size());
    assertEquals(BigInteger.valueOf(100), single.quantities().get(id));
    assertEquals(new MultiAsset(Map.of(id, BigInteger.valueOf(100))), single);
    assertThrows(
        UnsupportedOperationException.class, () -> single.quantities().put(id, BigInteger.ONE));
  }

  @Test
  void copyOfMultiAssetIsEqualAndImmutable() {
    Map<AssetId, BigInteger> working = new HashMap<>();
    working.put(new AssetId(P1, new byte[] {0x61}), BigInteger.valueOf(100));
    working.put(new AssetId(P1, new byte[] {0x62}), BigInteger.valueOf(200));
    working.put(new AssetId(P2, new byte[] {0x62}), BigInteger.valueOf(7));
    MultiAsset bundle = MultiAsset.copyOf(working);

    assertEquals(3, bundle.quantities().size());
    assertEquals(working, bundle.quantities());
    assertEquals(new MultiAsset(working), bundle);
    assertThrows(
        UnsupportedOperationException.class,
        () -> bundle.quantities().remove(new AssetId(P1, new byte[] {0x61})));
  }

  @Test
  void strictDecodeOfSingleAssetOutput() {
    MultiAsset decoded = strict(singleAssetCbor());

    AssetId id = new AssetId(P1, new byte[] {0x61});
    assertEquals(Map.of(id, BigInteger.valueOf(100)), decoded.quantities());
    assertEquals(new MultiAsset(Map.of(id, BigInteger.valueOf(100))), decoded);
    assertThrows(
        UnsupportedOperationException.class, () -> decoded.quantities().put(id, BigInteger.ONE));
  }

  @Test
  void decodeIsOrderInsensitiveAndCanonical() {
    // Out-of-order policies at the CBOR level decode to the same bundle as sorted ones: bundles
    // are unordered maps, and equality is map equality.
    MultiAsset outOfOrder = strict(multiAssetOutOfOrderCbor());
    MultiAsset sorted = strict(multiAssetSortedCbor());
    assertEquals(sorted, outOfOrder);
    assertEquals(sorted.hashCode(), outOfOrder.hashCode());

    assertEquals(BigInteger.valueOf(100), outOfOrder.quantities().get(new AssetId(P1, new byte[] {0x61})));
    assertEquals(BigInteger.valueOf(200), outOfOrder.quantities().get(new AssetId(P1, new byte[] {0x62})));
    assertEquals(BigInteger.valueOf(7), outOfOrder.quantities().get(new AssetId(P2, new byte[] {0x62})));
  }

  @Test
  void lenientDecodeAgreesWithStrictOnNonZeroAmounts() {
    // The pre-Conway decoder repacks through per-policy maps; on non-zero amounts it must agree
    // exactly with the strict decoder (which accumulates straight into the flat bundle).
    assertEquals(strict(singleAssetCbor()), lenient(singleAssetCbor()));
    assertEquals(strict(multiAssetOutOfOrderCbor()), lenient(multiAssetOutOfOrderCbor()));
  }

  @Test
  void decodedBundlesAreImmutableValues() {
    MultiAsset decoded = strict(multiAssetOutOfOrderCbor());
    assertThrows(
        UnsupportedOperationException.class,
        () -> decoded.quantities().put(new AssetId(P1, new byte[] {0x63}), BigInteger.ONE));
    assertEquals(strict(multiAssetOutOfOrderCbor()), decoded);
  }

  @Test
  void assetIdHashIsTheCachedFormula() {
    // The numeric hash is pinned: the class form caches exactly the old record formula, so maps
    // built before and after agree bit-for-bit.
    byte[] policy = filled(28, 0x33);
    byte[] name = new byte[] {0x61, 0x62};
    AssetId id = new AssetId(policy, name);
    assertEquals(
        31 * java.util.Arrays.hashCode(policy) + java.util.Arrays.hashCode(name), id.hashCode());
  }

  @Test
  void adoptedIdsMatchClonedOnesAndStayImmutable() {
    byte[] policy = filled(28, 0x33);
    byte[] first = new byte[] {0x61};
    byte[] second = new byte[] {0x62};
    // One policy's ids share its array (no per-asset clone): still equal, still hashed, still
    // immutable through the cloning accessors.
    AssetId adoptedFirst = AssetId.adopt(policy, first);
    AssetId adoptedSecond = AssetId.adopt(policy, second);
    assertEquals(new AssetId(policy, first), adoptedFirst);
    assertEquals(new AssetId(policy, second), adoptedSecond);
    assertEquals(new AssetId(policy, first).hashCode(), adoptedFirst.hashCode());
    assertEquals(new AssetId(policy, first).toString(), adoptedFirst.toString());

    adoptedFirst.policyId()[0] ^= 0x01;
    adoptedFirst.assetName()[0] ^= 0x01;
    assertEquals(new AssetId(policy, first), adoptedFirst);
    assertEquals(
        new AssetId(policy, first),
        new AssetId(adoptedFirst.policyIdReadOnly(), adoptedFirst.assetNameReadOnly()));
  }

  @Test
  void strictDecodeRejectsDuplicatePolicyAndAsset() {
    String policyHex = HexFormat.of().formatHex(P1);
    // The same policy twice.
    assertThrows(
        RuntimeException.class,
        () ->
            strict(
                "a2 581c " + policyHex + " a1 4161 01 581c " + policyHex + " a1 4161 01"),
        "a repeated policy id must fail the strict decode");
    // The same asset twice under one policy.
    assertThrows(
        RuntimeException.class,
        () -> strict("a1 581c " + policyHex + " a2 4161 01 4161 02"),
        "a repeated asset name must fail the strict decode");
  }

  @Test
  void strictDecodeRejectsEmptyInnerAssetMap() {
    String policyHex = HexFormat.of().formatHex(P1);
    assertThrows(
        RuntimeException.class,
        () -> strict("a1 581c " + policyHex + " a0"),
        "an empty asset map is malformed in the strict domain");
  }

  @Test
  void lenientDecodePrunesZerosAndFoldsRepeatedKeys() {
    String policyHex = HexFormat.of().formatHex(P1);
    // Zero amounts prune (pre-Conway decodeWord64-then-prune); the bundle is empty.
    MultiAsset pruned = lenient("a1 581c " + policyHex + " a1 4161 00");
    assertEquals(MultiAsset.EMPTY, pruned);
    // A repeated policy keeps the later inner map (the node's fold, not a rejection); a repeated
    // asset keeps the later amount.
    MultiAsset folded =
        lenient(
            "a2 581c "
                + policyHex
                + " a1 4161 01 581c "
                + policyHex
                + " a1 4162 07");
    assertEquals(
        Map.of(new AssetId(P1, new byte[] {0x62}), BigInteger.valueOf(7)),
        folded.quantities());
  }
}
