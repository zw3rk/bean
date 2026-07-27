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
package com.zw3rk.bean.index;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kalxas-owned value builders for index-domain tests.
 *
 * <p>{@link Fixtures} deliberately remains the raw Conway transaction fixture builder. Tests that
 * cross from those provider fixtures into an index, DEX, CNT, or HTTP consumer use this helper to
 * make the ownership boundary explicit.
 */
public final class KalxasFixtures {

  private KalxasFixtures() {}

  /** An index-domain asset under a one-byte-repeated policy id with a UTF-8 asset name. */
  public static AssetId asset(int policyFill, String name) {
    return asset(Fixtures.hash28(policyFill), name.getBytes(StandardCharsets.UTF_8));
  }

  /** An index-domain asset with the supplied policy and asset-name bytes. */
  public static AssetId asset(byte[] policyId, byte[] assetName) {
    return new AssetId(policyId, assetName);
  }

  /** An index-domain copy of a raw Conway fixture asset. */
  public static AssetId asset(com.zw3rk.bean.ledger.conway.AssetId asset) {
    return fromLedger(asset);
  }

  /** An index-domain copy of a raw Conway fixture asset. */
  public static AssetId fromLedger(com.zw3rk.bean.ledger.conway.AssetId asset) {
    return asset(asset.policyId(), asset.assetName());
  }

  /** A single-asset index-domain bundle of {@code quantity}. */
  public static MultiAsset oneAsset(AssetId asset, long quantity) {
    return oneAsset(asset, BigInteger.valueOf(quantity));
  }

  /** A single-asset index-domain bundle without narrowing its quantity. */
  public static MultiAsset oneAsset(AssetId asset, BigInteger quantity) {
    return multiAsset(Map.of(asset, quantity));
  }

  /** An index-domain bundle that snapshots the supplied quantities. */
  public static MultiAsset multiAsset(Map<AssetId, BigInteger> quantities) {
    return quantities.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(quantities);
  }

  /** An index-domain copy of a raw Conway fixture value. */
  public static MultiAsset multiAsset(com.zw3rk.bean.ledger.conway.MultiAsset value) {
    return fromLedger(value);
  }

  /** An index-domain copy of a raw Conway fixture value. */
  public static MultiAsset fromLedger(com.zw3rk.bean.ledger.conway.MultiAsset value) {
    if (value.isEmpty()) {
      return MultiAsset.EMPTY;
    }
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    value.quantities()
        .forEach(
            (asset, quantity) ->
                quantities.put(fromLedger(asset), quantity));
    return multiAsset(quantities);
  }

  /** A raw Conway fixture copy of an index-domain asset. */
  public static com.zw3rk.bean.ledger.conway.AssetId toLedger(AssetId asset) {
    return new com.zw3rk.bean.ledger.conway.AssetId(
        asset.policyId(), asset.assetName());
  }

  /** A raw Conway fixture copy of an index-domain value. */
  public static com.zw3rk.bean.ledger.conway.MultiAsset toLedger(MultiAsset value) {
    if (value.isEmpty()) {
      return com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY;
    }
    Map<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> quantities =
        new LinkedHashMap<>();
    value.quantities()
        .forEach((asset, quantity) -> quantities.put(toLedger(asset), quantity));
    return new com.zw3rk.bean.ledger.conway.MultiAsset(quantities);
  }

  /** Project a raw transaction through the production owner-neutral indexing seam. */
  public static LedgerTransactionProjection.TransactionView projected(Transaction transaction) {
    return LedgerIndexingProjection.fromBlockTransaction(Fixtures.btx(transaction)).transaction();
  }
}
