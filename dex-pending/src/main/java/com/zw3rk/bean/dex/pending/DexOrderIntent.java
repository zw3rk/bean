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
package com.zw3rk.bean.dex.pending;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Optional;

/** A normalized swap intent decoded from an order UTxO datum. */
public record DexOrderIntent(
    String kind,
    Optional<String> poolId,
    AssetAmount offer,
    AssetAmount minimumReceive,
    Optional<String> direction) {

  public DexOrderIntent {
    poolId = poolId == null ? Optional.empty() : poolId;
    direction = direction == null ? Optional.empty() : direction;
  }

  public static DexOrderIntent swapExactIn(
      Optional<String> poolId, AssetAmount offer, AssetAmount minimumReceive) {
    return new DexOrderIntent("swap_exact_in", poolId, offer, minimumReceive, Optional.empty());
  }

  public static DexOrderIntent swapExactOut(
      Optional<String> poolId, AssetAmount offer, AssetAmount minimumReceive) {
    return new DexOrderIntent("swap_exact_out", poolId, offer, minimumReceive, Optional.empty());
  }

  public static DexOrderIntent directedSwapExactIn(
      Optional<String> poolId, AssetAmount offer, AssetAmount minimumReceive, String direction) {
    return new DexOrderIntent(
        "swap_exact_in", poolId, offer, minimumReceive, Optional.of(direction));
  }

  public record AssetAmount(Optional<AssetId> asset, BigInteger amount) {
    public AssetAmount {
      asset = asset == null ? Optional.empty() : asset;
    }

    public static AssetAmount ada(BigInteger amount) {
      return new AssetAmount(Optional.empty(), amount);
    }

    public static AssetAmount nativeAsset(AssetId asset, BigInteger amount) {
      return new AssetAmount(Optional.of(asset), amount);
    }

    public boolean isAda() {
      return asset.isEmpty();
    }
  }
}
