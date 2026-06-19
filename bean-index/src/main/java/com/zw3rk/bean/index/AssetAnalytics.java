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

import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Native-asset analytics derived from the index (ADR-0011, Tier&nbsp;1.5 CNT) — the numbers a
 * Cardanoscan-style asset page and TapTools-style token views need that are <em>fully on-chain
 * derivable</em>: total/circulating supply (the signed mint sum), holder count and distribution
 * (the current UTxO set grouped by address), and the first-mint slot. Price/volume need DEX adapters
 * (Tier&nbsp;3); these do not.
 *
 * <p>"Circulating" here is the spec-defined {@code minted − burned} (== {@link #totalSupply}); any
 * "minus locked/treasury" refinement is a deliberate downstream policy choice, not computed here.
 */
public final class AssetAnalytics {

  private AssetAnalytics() {}

  /** Net minted supply (Σ signed mint over history): {@code minted − burned}. */
  public static BigInteger totalSupply(InMemoryIndex index, AssetId asset) {
    return index.assetSupply(asset);
  }

  /** The first slot at which a positive quantity of {@code asset} was minted. */
  public static OptionalLong firstMintSlot(InMemoryIndex index, AssetId asset) {
    return index.assetFirstMintSlot(asset);
  }

  /**
   * Current holders: {@code address (hex) -> quantity held}, summed over that address's unspent
   * outputs containing {@code asset}. Zero/absent entries are omitted.
   */
  public static Map<String, BigInteger> holders(InMemoryIndex index, AssetId asset) {
    Map<String, BigInteger> byAddress = new LinkedHashMap<>();
    for (Match m : index.matchesByAsset(asset)) {
      if (!m.isUnspent()) {
        continue;
      }
      BigInteger qty = m.assets().quantities().get(asset);
      if (qty == null || qty.signum() == 0) {
        continue;
      }
      byAddress.merge(m.addressHex(), qty, BigInteger::add);
    }
    return byAddress;
  }

  /** The number of distinct addresses currently holding {@code asset}. */
  public static int holderCount(InMemoryIndex index, AssetId asset) {
    return holders(index, asset).size();
  }

  /** A snapshot of the headline asset stats for an asset page. */
  public static AssetStats stats(InMemoryIndex index, AssetId asset) {
    Objects.requireNonNull(asset, "asset");
    return new AssetStats(
        AssetFingerprint.of(asset),
        totalSupply(index, asset),
        holderCount(index, asset),
        firstMintSlot(index, asset));
  }

  /** Headline asset stats (the asset-page summary). */
  public record AssetStats(
      String fingerprint, BigInteger totalSupply, int holderCount, OptionalLong firstMintSlot) {}
}
