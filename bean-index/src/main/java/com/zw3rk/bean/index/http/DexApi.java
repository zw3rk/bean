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

import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.dex.Candle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTrade;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.Ohlc;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * DEX read model (ADR-0028): serves the live pool state the {@link DexPoolTracker} folds — every
 * pool ({@code /dex/pools}), one pool by id ({@code /dex/pool/{id}}), and the distinct trading
 * pairs with aggregate reserves across their pools ({@code /dex/pairs}). Reserves are the on-chain
 * values; an ADA side is rendered as {@code {"ada":true}} (decimal-adjustment is a client concern).
 */
public final class DexApi {

  private static final HexFormat HEX = HexFormat.of();

  private final DexPoolTracker pools;
  private final DexTradeTracker trades; // nullable: the trade/volume/OHLC surfaces

  public DexApi(DexPoolTracker pools) {
    this(pools, null);
  }

  public DexApi(DexPoolTracker pools, DexTradeTracker trades) {
    this.pools = Objects.requireNonNull(pools, "pools");
    this.trades = trades;
  }

  /** Every tracked pool's latest state, by pool id. */
  public String pools() {
    Json.Arr arr = Json.arr();
    pools.allLatest().stream()
        .sorted(Comparator.comparing(PoolState::poolId))
        .forEach(p -> arr.raw(poolJson(p)));
    return arr.build();
  }

  /** A single pool's latest state, or empty if untracked. */
  public Optional<String> pool(String poolId) {
    return pools.latest(poolId).map(DexApi::poolJson);
  }

  /** The distinct trading pairs, each with its pool count and summed reserves. */
  public String pairs() {
    Map<String, PairAgg> byPair = new LinkedHashMap<>();
    for (PoolState p : pools.allLatest()) {
      String key = sideKey(p.assetA()) + "|" + sideKey(p.assetB());
      byPair.computeIfAbsent(key, k -> new PairAgg(p.assetA(), p.assetB())).add(p);
    }
    Json.Arr arr = Json.arr();
    byPair.values().stream()
        .sorted(Comparator.comparing(agg -> sideKey(agg.assetA) + "|" + sideKey(agg.assetB)))
        .forEach(
            agg ->
                arr.raw(
                    Json.obj()
                        .raw("asset_a", assetJson(agg.assetA))
                        .raw("asset_b", assetJson(agg.assetB))
                        .num("pool_count", agg.poolCount)
                        .num("reserve_a", agg.reserveA)
                        .num("reserve_b", agg.reserveB)
                        .build()));
    return arr.build();
  }

  /** Cumulative ADA volume + trade count per pair ({@code /dex/volume}). */
  public String volumes() {
    Json.Arr arr = Json.arr();
    if (trades != null) {
      trades.pairs().stream()
          .sorted()
          .forEach(
              pair ->
                  trades
                      .volume(pair)
                      .ifPresent(
                          v ->
                              arr.raw(
                                  Json.obj()
                                      .str("pair", pair)
                                      .num("ada_volume", v.adaVolume())
                                      .num("trade_count", v.tradeCount())
                                      .build())));
    }
    return arr.build();
  }

  /** Recent trades for a pair ({@code /dex/trades/{pair}}), oldest first. */
  public String pairTrades(String pairKey) {
    Json.Arr arr = Json.arr();
    if (trades != null) {
      trades.recentTrades(pairKey).forEach(t -> arr.raw(tradeJson(t)));
    }
    return arr.build();
  }

  /** OHLC candlesticks for a pair over {@code intervalSlots} ({@code /dex/ohlc/{pair}}). */
  public String ohlc(String pairKey, long intervalSlots) {
    Json.Arr arr = Json.arr();
    if (trades != null) {
      for (Candle c : Ohlc.candles(trades.recentTrades(pairKey), intervalSlots)) {
        arr.raw(
            Json.obj()
                .num("bucket_start", c.bucketStart())
                .num("interval", c.intervalSlots())
                .raw("open", numJson(c.open()))
                .raw("high", numJson(c.high()))
                .raw("low", numJson(c.low()))
                .raw("close", numJson(c.close()))
                .num("volume_ada", c.volumeAda())
                .num("trades", c.trades())
                .build());
      }
    }
    return arr.build();
  }

  private static String tradeJson(DexTrade t) {
    Json.Obj o =
        Json.obj()
            .str("dex", t.dex().name())
            .str("pool_id", t.poolId())
            .raw("asset_in", assetJson(t.assetIn()))
            .num("amount_in", t.amountIn())
            .raw("asset_out", assetJson(t.assetOut()))
            .num("amount_out", t.amountOut())
            .num("slot", t.slot())
            .num("block_no", t.blockNo())
            .str("tx_id", t.txId());
    t.adaVolume().ifPresent(v -> o.num("ada_volume", v));
    return o.build();
  }

  /** A finite double as a JSON number, else {@code null} (no NaN/Infinity in JSON). */
  private static String numJson(double d) {
    return Double.isFinite(d) ? Double.toString(d) : "null";
  }

  private static String poolJson(PoolState p) {
    return Json.obj()
        .str("dex", p.dex().name())
        .str("pool_id", p.poolId())
        .raw("asset_a", assetJson(p.assetA()))
        .num("reserve_a", p.reserveA())
        .raw("asset_b", assetJson(p.assetB()))
        .num("reserve_b", p.reserveB())
        .num("fee_numerator", p.feeNumerator())
        .num("fee_denominator", p.feeDenominator())
        .num("bid_fee_numerator", p.bidFeeNumerator())
        .num("bid_fee_denominator", p.bidFeeDenominator())
        .num("ask_fee_numerator", p.askFeeNumerator())
        .num("ask_fee_denominator", p.askFeeDenominator())
        .num("slot", p.slot())
        .num("block_no", p.blockNo())
        .str("tx_id", p.txId())
        .build();
  }

  /** An asset side: {@code {"ada":true}} for the lovelace side, else policy/name/fingerprint. */
  private static String assetJson(Optional<AssetId> side) {
    if (side.isEmpty()) {
      return Json.obj().bool("ada", true).build();
    }
    AssetId id = side.get();
    return Json.obj()
        .str("policy_id", HEX.formatHex(id.policyId()))
        .str("asset_name", HEX.formatHex(id.assetName()))
        .str("fingerprint", AssetFingerprint.of(id))
        .build();
  }

  private static String sideKey(Optional<AssetId> side) {
    return side.map(AssetId::toString).orElse("ada");
  }

  /** A mutable accumulator for one pair's pools (local to {@link #pairs()}). */
  private static final class PairAgg {
    private final Optional<AssetId> assetA;
    private final Optional<AssetId> assetB;
    private int poolCount;
    private BigInteger reserveA = BigInteger.ZERO;
    private BigInteger reserveB = BigInteger.ZERO;

    PairAgg(Optional<AssetId> assetA, Optional<AssetId> assetB) {
      this.assetA = assetA;
      this.assetB = assetB;
    }

    void add(PoolState p) {
      poolCount++;
      reserveA = reserveA.add(p.reserveA());
      reserveB = reserveB.add(p.reserveB());
    }
  }
}
