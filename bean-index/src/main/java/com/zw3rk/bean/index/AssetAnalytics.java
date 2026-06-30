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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Native-asset analytics derived from the index (ADR-0011, Tier&nbsp;1.5 CNT) — the numbers a
 * Cardanoscan-style asset page and TapTools-style token views need that are <em>fully on-chain
 * derivable</em>: total/circulating supply (the signed mint sum), holder count and distribution
 * (the current UTxO set grouped by address), and the first-mint slot. Price/volume need DEX
 * adapters (Tier&nbsp;3); these do not.
 *
 * <p>"Circulating" here is the spec-defined {@code minted − burned} (== {@link #totalSupply}); any
 * "minus locked/treasury" refinement is a deliberate downstream policy choice, not computed here.
 */
public final class AssetAnalytics {

  private AssetAnalytics() {}

  /** Net minted supply (Σ signed mint over history): {@code minted − burned}. */
  public static BigInteger totalSupply(QueryIndex index, AssetId asset) {
    return index.assetSupply(asset);
  }

  /** The first slot at which a positive quantity of {@code asset} was minted. */
  public static OptionalLong firstMintSlot(QueryIndex index, AssetId asset) {
    return index.assetFirstMintSlot(asset);
  }

  /**
   * Current holders: {@code address (hex) -> quantity held}, summed over that address's unspent
   * outputs containing {@code asset}. Zero/absent entries are omitted.
   */
  public static Map<String, BigInteger> holders(QueryIndex index, AssetId asset) {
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
  public static int holderCount(QueryIndex index, AssetId asset) {
    return holders(index, asset).size();
  }

  /** A snapshot of the headline asset stats for an asset page. */
  public static AssetStats stats(QueryIndex index, AssetId asset) {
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

  /** How to rank the token leaderboard. */
  public enum Ranking {
    TOP_SUPPLY,
    MOST_HOLDERS,
    NEWEST
  }

  /** One ranked leaderboard row. */
  public record RankedToken(
      AssetId asset,
      String fingerprint,
      BigInteger supply,
      int holderCount,
      OptionalLong firstMintSlot) {}

  /** Optional backend hook for projection-backed leaderboard reads. */
  public interface LeaderboardSource {
    List<RankedToken> leaderboard(Ranking ranking, int limit);
  }

  /**
   * The top {@code limit} tokens by {@code ranking}, over the index's minted-asset registry. {@code
   * TOP_SUPPLY}/{@code NEWEST} materialize each asset's sort keys once, then compute holder counts
   * only for the surviving top-{@code limit}; {@code MOST_HOLDERS} needs a single pass over the UTxO
   * set to tally distinct holders per asset, then ranks. Fully-burned (supply 0) assets are
   * excluded.
   */
  public static List<RankedToken> leaderboard(QueryIndex index, Ranking ranking, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    if (index instanceof LeaderboardSource source) {
      return source.leaderboard(ranking, limit);
    }
    return computeLeaderboard(index, ranking, limit);
  }

  static List<RankedToken> computeLeaderboard(QueryIndex index, Ranking ranking, int limit) {
    return switch (ranking) {
      case TOP_SUPPLY -> topSupply(index, limit);
      case NEWEST -> newest(index, limit);
      case MOST_HOLDERS -> mostHolders(index, limit);
    };
  }

  private static List<RankedToken> topSupply(QueryIndex index, int limit) {
    List<LeaderboardRow> rows = new ArrayList<>();
    for (AssetId asset : index.mintedAssets()) {
      BigInteger supply = index.assetSupply(asset);
      if (supply.signum() > 0) {
        rows.add(new LeaderboardRow(asset, supply, UNKNOWN_HOLDER_COUNT, OptionalLong.empty()));
      }
    }
    rows.sort(
        Comparator.comparing(LeaderboardRow::supply)
            .thenComparing(LeaderboardRow::asset, AssetAnalytics::compareAssetId)
            .reversed());
    return rows.stream().limit(limit).map(row -> rank(index, row)).toList();
  }

  private static List<RankedToken> newest(QueryIndex index, int limit) {
    List<LeaderboardRow> rows = new ArrayList<>();
    for (AssetId asset : index.mintedAssets()) {
      OptionalLong firstMintSlot = index.assetFirstMintSlot(asset);
      if (firstMintSlot.isEmpty()) {
        continue;
      }
      BigInteger supply = index.assetSupply(asset);
      if (supply.signum() > 0) {
        rows.add(new LeaderboardRow(asset, supply, UNKNOWN_HOLDER_COUNT, firstMintSlot));
      }
    }
    rows.sort(
        Comparator.comparingLong((LeaderboardRow row) -> row.firstMintSlot().getAsLong())
            .thenComparing(LeaderboardRow::asset, AssetAnalytics::compareAssetId)
            .reversed());
    return rows.stream().limit(limit).map(row -> rank(index, row)).toList();
  }

  private static List<RankedToken> mostHolders(QueryIndex index, int limit) {
    Map<AssetId, Set<String>> holders = new HashMap<>();
    for (Match m : index.allMatches()) {
      if (!m.isUnspent()) {
        continue;
      }
      for (Map.Entry<AssetId, BigInteger> e : m.assets().quantities().entrySet()) {
        if (e.getValue().signum() > 0) {
          holders.computeIfAbsent(e.getKey(), x -> new HashSet<>()).add(m.addressHex());
        }
      }
    }
    List<HolderRow> rows = new ArrayList<>();
    for (Map.Entry<AssetId, Set<String>> e : holders.entrySet()) {
      rows.add(new HolderRow(e.getKey(), e.getValue().size()));
    }
    rows.sort(
        Comparator.comparingInt(HolderRow::holderCount)
            .thenComparing(HolderRow::asset, AssetAnalytics::compareAssetId)
            .reversed());
    return rows.stream()
        .limit(limit)
        .map(
            row ->
                new RankedToken(
                    row.asset(),
                    AssetFingerprint.of(row.asset()),
                    index.assetSupply(row.asset()),
                    row.holderCount(),
                    index.assetFirstMintSlot(row.asset())))
        .toList();
  }

  static RankedToken rank(QueryIndex index, AssetId asset) {
    return rank(
        index,
        new LeaderboardRow(
            asset, index.assetSupply(asset), UNKNOWN_HOLDER_COUNT, OptionalLong.empty()));
  }

  private static RankedToken rank(QueryIndex index, LeaderboardRow row) {
    AssetId asset = row.asset();
    return new RankedToken(
        asset,
        AssetFingerprint.of(asset),
        row.supply(),
        row.holderCount() == UNKNOWN_HOLDER_COUNT ? holderCount(index, asset) : row.holderCount(),
        row.firstMintSlot().isPresent() ? row.firstMintSlot() : index.assetFirstMintSlot(asset));
  }

  private static final int UNKNOWN_HOLDER_COUNT = -1;

  private record LeaderboardRow(
      AssetId asset, BigInteger supply, int holderCount, OptionalLong firstMintSlot) {}

  private record HolderRow(AssetId asset, int holderCount) {}

  private static int compareAssetId(AssetId a, AssetId b) {
    int policy = compareUnsigned(a.policyId(), b.policyId());
    return policy != 0 ? policy : compareUnsigned(a.assetName(), b.assetName());
  }

  private static int compareUnsigned(byte[] a, byte[] b) {
    int n = Math.min(a.length, b.length);
    for (int i = 0; i < n; i++) {
      int cmp = Integer.compare(a[i] & 0xff, b[i] & 0xff);
      if (cmp != 0) {
        return cmp;
      }
    }
    return Integer.compare(a.length, b.length);
  }
}
