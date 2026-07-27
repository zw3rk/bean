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
package com.zw3rk.bean.kalxas.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Compatibility vectors for the Kalxas-owned immutable native-asset bundle. */
final class MultiAssetTest {

  @Test
  void snapshotsTheMapAndExposesAnUnmodifiableCopy() {
    AssetId asset = new AssetId(new byte[] {1}, new byte[] {2});
    Map<AssetId, BigInteger> input = new LinkedHashMap<>();
    input.put(asset, BigInteger.TEN);

    MultiAsset value = new MultiAsset(input);
    input.put(new AssetId(new byte[] {3}, new byte[] {4}), BigInteger.ONE);

    assertEquals(Map.of(asset, BigInteger.TEN), value.quantities());
    assertNotSame(input, value.quantities());
    assertThrows(
        UnsupportedOperationException.class, () -> value.quantities().put(asset, BigInteger.ZERO));
  }

  @Test
  void equalityAndHashCodeDelegateToMapContents() {
    AssetId asset = new AssetId(new byte[] {1}, new byte[] {2});
    MultiAsset left = new MultiAsset(Map.of(asset, BigInteger.valueOf(-7)));
    MultiAsset equal =
        new MultiAsset(Map.of(new AssetId(new byte[] {1}, new byte[] {2}), BigInteger.valueOf(-7)));
    MultiAsset different = new MultiAsset(Map.of(asset, BigInteger.valueOf(7)));

    assertEquals(left, equal);
    assertEquals(left.hashCode(), equal.hashCode());
    assertFalse(left.equals(different));
  }

  @Test
  void emptySentinelHasHistoricalEmptySemantics() {
    assertTrue(MultiAsset.EMPTY.isEmpty());
    assertTrue(MultiAsset.EMPTY.quantities().isEmpty());
    assertEquals(new MultiAsset(Map.of()), MultiAsset.EMPTY);
  }

  @Test
  void rejectsNullMapEntriesLikeMapCopyOf() {
    AssetId asset = new AssetId(new byte[] {1}, new byte[] {2});
    Map<AssetId, BigInteger> nullValue = new LinkedHashMap<>();
    nullValue.put(asset, null);
    Map<AssetId, BigInteger> nullKey = new LinkedHashMap<>();
    nullKey.put(null, BigInteger.ONE);

    assertThrows(NullPointerException.class, () -> new MultiAsset(nullValue));
    assertThrows(NullPointerException.class, () -> new MultiAsset(nullKey));
    assertThrows(NullPointerException.class, () -> new MultiAsset(null));
  }
}
