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
package com.zw3rk.bean.kalxas.adapter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Contract vectors for converting owner-neutral ledger values into Kalxas-owned values. */
final class LedgerValueAdapterTest {

  @Test
  void snapshotsAssetIdentifierBytesAcrossTheOwnerBoundary() {
    byte[] policy = {(byte) 0xAB, 0x00};
    byte[] name = {0x01, (byte) 0xFE};
    LedgerTransactionProjection.Asset projected =
        new LedgerTransactionProjection.Asset(policy, name, BigInteger.TEN);

    AssetId converted = LedgerValueAdapter.assetId(projected);
    policy[0] = 0;
    name[0] = 0;
    byte[] projectedPolicy = projected.policyId();
    byte[] projectedName = projected.assetName();
    projectedPolicy[0] = 0;
    projectedName[0] = 0;
    byte[] returnedPolicy = converted.policyId();
    byte[] returnedName = converted.assetName();
    returnedPolicy[0] = 0;
    returnedName[0] = 0;

    assertArrayEquals(new byte[] {(byte) 0xAB, 0x00}, converted.policyId());
    assertArrayEquals(new byte[] {0x01, (byte) 0xFE}, converted.assetName());
  }

  @Test
  void convertsAnAdaOnlyValueToTheSharedEmptyBundle() {
    LedgerTransactionProjection.Value projected =
        new LedgerTransactionProjection.Value(42L, List.of());

    assertSame(MultiAsset.EMPTY, LedgerValueAdapter.multiAsset(projected));
  }

  @Test
  void preservesNegativeAndBeyondLongQuantitiesExactly() {
    BigInteger beyondLong = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(17));
    LedgerTransactionProjection.Asset burned =
        asset(new byte[] {1}, new byte[] {2}, BigInteger.valueOf(-7));
    LedgerTransactionProjection.Asset minted = asset(new byte[] {3}, new byte[] {4}, beyondLong);

    MultiAsset converted =
        LedgerValueAdapter.multiAsset(
            new LedgerTransactionProjection.Value(0L, List.of(burned, minted)));

    assertEquals(
        Map.of(
            new AssetId(new byte[] {1}, new byte[] {2}),
            BigInteger.valueOf(-7),
            new AssetId(new byte[] {3}, new byte[] {4}),
            beyondLong),
        converted.quantities());
  }

  @Test
  void rejectsDuplicateAssetIdentifiersInsteadOfOverwriting() {
    LedgerTransactionProjection.Asset first =
        asset(new byte[] {1, 2}, new byte[] {3}, BigInteger.ONE);
    LedgerTransactionProjection.Asset duplicate =
        asset(new byte[] {1, 2}, new byte[] {3}, BigInteger.TWO);

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerValueAdapter.multiAsset(
                    new LedgerTransactionProjection.Value(0L, List.of(first, duplicate))));

    assertTrue(failure.getMessage().contains("duplicate asset"));
  }

  private static LedgerTransactionProjection.Asset asset(
      byte[] policyId, byte[] assetName, BigInteger quantity) {
    return new LedgerTransactionProjection.Asset(policyId, assetName, quantity);
  }
}
