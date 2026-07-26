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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.dex.pending.MinswapV2PoolPair;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolver;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** Internal resolver surface for Minswap V2 pending-order LP asset context. */
final class MinswapV2PoolPairApi {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;

  MinswapV2PoolPairApi(QueryIndex index) {
    this.index = index;
  }

  String resolve(AssetId lpAsset) {
    MinswapV2PoolPairContext context =
        new MinswapV2QueryIndexPoolPairResolver(index).resolve(lpAsset);
    Json.Obj out =
        Json.obj().str("status", context.status().name()).str("lp_asset", assetId(lpAsset));
    index.tip().ifPresent(tip -> out.raw("tip", tipJson(tip)));
    context.poolPair().ifPresent(pair -> out.raw("pool_pair", poolPairJson(pair)));
    return out.build();
  }

  String snapshot() {
    var resolver = new MinswapV2QueryIndexPoolPairResolver(index);
    List<MinswapV2PoolPair> currentPairs = resolver.currentPairs();
    Json.Arr pairs = Json.arr();
    for (MinswapV2PoolPair pair : currentPairs) {
      pairs.raw(poolPairJson(pair));
    }
    Json.Obj out = Json.obj().num("pair_count", currentPairs.size());
    index.tip().ifPresent(tip -> out.raw("tip", tipJson(tip)));
    return out.raw("pairs", pairs.build()).build();
  }

  private static String tipJson(IndexPoint tip) {
    return Json.obj().num("slot", tip.slot()).str("hash", tip.hashHex()).build();
  }

  private static String poolPairJson(MinswapV2PoolPair pair) {
    return Json.obj()
        .str("pool_id", pair.poolId())
        .str("lp_asset", assetId(pair.lpAsset()))
        .raw("asset_a", assetJson(pair.assetA()))
        .raw("asset_b", assetJson(pair.assetB()))
        .build();
  }

  private static String assetJson(Optional<AssetId> asset) {
    if (asset.isEmpty()) {
      return Json.obj().bool("ada", true).build();
    }
    AssetId id = asset.get();
    return Json.obj()
        .str("policy_id", HEX.formatHex(id.policyId()))
        .str("asset_name", HEX.formatHex(id.assetName()))
        .str("asset_id", assetId(id))
        .str("fingerprint", AssetFingerprint.of(id))
        .build();
  }

  private static String assetId(AssetId id) {
    return HEX.formatHex(id.policyId()) + "." + HEX.formatHex(id.assetName());
  }
}
