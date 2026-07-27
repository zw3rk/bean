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

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Converts owner-neutral zw3rk ledger projection values into Kalxas-owned immutable values.
 *
 * <p>This is the sole value-model boundary: it deliberately has no overload for the zw3rk ledger's
 * private {@code AssetId} or {@code MultiAsset} types.
 */
public final class LedgerValueAdapter {

  private LedgerValueAdapter() {}

  /** Snapshot one projected native-asset identifier into the Kalxas model. */
  public static AssetId assetId(LedgerTransactionProjection.Asset asset) {
    Objects.requireNonNull(asset, "asset");
    return new AssetId(asset.policyId(), asset.assetName());
  }

  /**
   * Convert every native-asset quantity in a projected value.
   *
   * <p>Quantities retain their arbitrary precision and sign. Repeated identifiers are rejected
   * explicitly because silently overwriting one observation would lose ledger information.
   */
  public static MultiAsset multiAsset(LedgerTransactionProjection.Value value) {
    Objects.requireNonNull(value, "value");
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    for (LedgerTransactionProjection.Asset asset : value.assets()) {
      AssetId assetId = assetId(asset);
      BigInteger previous = quantities.putIfAbsent(assetId, asset.quantity());
      if (previous != null) {
        throw new IllegalArgumentException("duplicate asset in projected value: " + assetId);
      }
    }
    return quantities.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(quantities);
  }
}
