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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.HexFormat;
import java.math.BigInteger;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/** Renders rows for {@code sentry.cnt_asset} in ClickHouse JSONEachRow form. */
public final class CntAssetRows {

  private static final HexFormat HEX = HexFormat.of();

  private CntAssetRows() {}

  public static String row(String network, QueryIndex index, AssetId asset, Cip26Registry cip26) {
    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(index, asset);
    return row(
        network,
        asset,
        stats.totalSupply(),
        stats.holderCount(),
        stats.firstMintSlot(),
        cip26);
  }

  public static String row(
      String network,
      AssetId asset,
      BigInteger supply,
      int holderCount,
      OptionalLong firstMintSlot,
      Cip26Registry cip26) {
    Optional<Cip26Entry> entry = cip26 == null ? Optional.empty() : cip26.lookup(asset);
    OptionalInt decimals = entry.map(Cip26Entry::decimalsOpt).orElse(OptionalInt.empty());
    String ticker = entry.flatMap(Cip26Entry::tickerOpt).orElse("");
    String name = entry.flatMap(Cip26Entry::nameOpt).orElse("");

    return Json.obj()
        .str("network", network)
        .str("policy_id", HEX.formatHex(asset.policyId()))
        .str("asset_name", HEX.formatHex(asset.assetName()))
        .str("fingerprint", AssetFingerprint.of(asset))
        .num("supply", supply)
        .num("holder_count", holderCount)
        .num("first_mint_slot", firstMintSlot.orElse(0L))
        .str("ticker", ticker)
        .num("decimals", decimals.orElse(0))
        .str("name", name)
        .build();
  }
}
