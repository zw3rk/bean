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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reshapes native tokens into cardanoscan.io's token shapes (the {@code /token/:x} page + {@code
 * /api/v1/asset*}). All on-chain-derivable from the index's asset projections: supply
 * (minted−burned), holders + count, CIP-14 fingerprint, first-mint slot, and the per-policy asset
 * list. Off-chain / on-chain metadata (CIP-25/68/26 name/ticker/decimals) is a later enrichment
 * pass (null-stubbed — see {@link ScanStubs}).
 */
public final class ScanAssetApi {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;

  public ScanAssetApi(QueryIndex index) {
    this.index = index;
  }

  /**
   * {@code /token/:x} + {@code /api/v1/asset}: one token's supply, holders, fingerprint, first
   * mint.
   */
  public String asset(AssetId id) {
    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(index, id);
    // txCount ≈ distinct transactions that created or spent a UTxO carrying the asset.
    Set<String> txs = new LinkedHashSet<>();
    for (Match m : index.matchesByAsset(id)) {
      txs.add(m.ref().txIdHex());
      m.spent().ifPresent(s -> txs.add(HEX.formatHex(s.spendingTxId())));
    }

    Json.Obj o =
        Json.obj()
            .str("policyId", HEX.formatHex(id.policyId()))
            .str("assetName", HEX.formatHex(id.assetName()))
            .str("assetId", assetId(id))
            .str("fingerprint", stats.fingerprint())
            .num("totalSupply", stats.totalSupply())
            .num("txCount", txs.size())
            .num("holderCount", stats.holderCount());
    o =
        stats.firstMintSlot().isPresent()
            ? o.num("mintedOnSlot", stats.firstMintSlot().getAsLong())
            : o.nul("mintedOnSlot");
    ScanStubs.nul(o, "metadata");
    return o.build();
  }

  /**
   * {@code /tokenHolders/:x} + {@code /api/v1/asset/holders/byAssetId}: address → held quantity.
   */
  public String holdersByAsset(AssetId id) {
    Map<String, BigInteger> holders = AssetAnalytics.holders(index, id);
    Json.Arr arr = Json.arr();
    holders.forEach(
        (addressHex, qty) ->
            arr.raw(
                Json.obj()
                    .str("address", CardanoAddress.toBech32(HEX.parseHex(addressHex)))
                    .num("quantity", qty)
                    .build()));
    return Json.obj()
        .str("assetId", assetId(id))
        .num("holderCount", holders.size())
        .raw("holders", arr.build())
        .build();
  }

  /**
   * {@code /tokenPolicy/:x} + {@code /api/v1/asset/list/byPolicyId}: the assets minted under a
   * policy.
   */
  public String assetsByPolicy(byte[] policyId) {
    Set<AssetId> assets = new LinkedHashSet<>();
    for (Match m : index.matchesByPolicy(policyId)) {
      for (AssetId id : m.assets().quantities().keySet()) {
        if (Arrays.equals(id.policyId(), policyId)) {
          assets.add(id);
        }
      }
    }
    Json.Arr arr = Json.arr();
    for (AssetId id : assets) {
      arr.raw(
          Json.obj()
              .str("assetName", HEX.formatHex(id.assetName()))
              .str("fingerprint", AssetFingerprint.of(id))
              .num("supply", index.assetSupply(id))
              .build());
    }
    return Json.obj()
        .str("policyId", HEX.formatHex(policyId))
        .num("assetCount", assets.size())
        .raw("assets", arr.build())
        .build();
  }

  /** The cardanoscan asset id: {@code policyIdHex ‖ assetNameHex}. */
  private static String assetId(AssetId id) {
    return HEX.formatHex(id.policyId()) + HEX.formatHex(id.assetName());
  }
}
