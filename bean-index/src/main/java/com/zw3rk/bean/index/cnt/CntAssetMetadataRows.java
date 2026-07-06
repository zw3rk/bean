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

import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;
import java.util.stream.Collectors;

/** Renders rows for {@code sentry.cnt_asset_metadata} in ClickHouse JSONEachRow form. */
public final class CntAssetMetadataRows {

  private static final HexFormat HEX = HexFormat.of();

  private CntAssetMetadataRows() {}

  public static Optional<String> row(
      String network, AssetId asset, Optional<TokenMetadata> metadata) {
    return metadata.map(md -> row(network, asset, md));
  }

  public static String row(String network, AssetId asset, TokenMetadata metadata) {
    Json.Obj o =
        Json.obj()
            .str("network", network)
            .str("policy_id", HEX.formatHex(asset.policyId()))
            .str("asset_name", HEX.formatHex(asset.assetName()))
            .str("source", metadata.source())
            .str("metadata_sources", metadata.source())
            .str("name", metadata.name())
            .str("name_source", metadata.nameSource())
            .str("description", metadata.description())
            .str("description_source", metadata.descriptionSource())
            .str("ticker", metadata.ticker())
            .str("ticker_source", metadata.tickerSource());
    nullableNum(o, "decimals", metadata.decimals());
    o.str("decimals_source", metadata.decimalsSource())
        .str("url", metadata.url())
        .str("url_source", metadata.urlSource())
        .str("logo", metadata.logo())
        .str("logo_source", metadata.logoSource())
        .str("image", metadata.image())
        .str("image_source", metadata.imageSource())
        .str("media_type", metadata.mediaType())
        .str("media_type_source", metadata.mediaTypeSource())
        .str("properties_sources", propertiesSources(metadata));
    nullableNum(o, "slot_no", metadata.slotNo());
    nullableNum(o, "block_no", metadata.blockNo());
    o.str("tx_id", metadata.txId()).str("reference_tx_id", metadata.referenceTxId());
    nullableNum(o, "reference_index", metadata.referenceIndex());
    return o.build();
  }

  private static void nullableNum(Json.Obj o, String field, BigInteger value) {
    if (value == null) {
      o.nul(field);
    } else {
      o.num(field, value);
    }
  }

  private static void nullableNum(Json.Obj o, String field, Long value) {
    if (value == null) {
      o.nul(field);
    } else {
      o.num(field, value);
    }
  }

  private static String propertiesSources(TokenMetadata metadata) {
    return metadata.propertiesSource().stream().sorted().collect(Collectors.joining("+"));
  }
}
