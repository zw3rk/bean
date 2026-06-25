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
package com.zw3rk.bean.index.dex;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds OHLC candlesticks for a pair from its {@link DexTrade} stream (ADR-0028) — a pure function
 * of (trades, interval), so it's trivially rollback-correct (re-run on the current trade list). A
 * trade's price is the token's ADA price (ADA-side amount / token-side amount) when one side is
 * ADA, else the raw {@code amountOut/amountIn} ratio; volume is the ADA-side amount. Trades are
 * bucketed by {@code slot / interval}; only non-empty buckets become candles, time-ascending.
 */
public final class Ohlc {

  private Ohlc() {}

  /** Candlesticks for {@code trades} (time-ascending) bucketed by {@code intervalSlots}. */
  public static List<Candle> candles(List<DexTrade> trades, long intervalSlots) {
    if (intervalSlots <= 0) {
      throw new IllegalArgumentException("intervalSlots must be > 0: " + intervalSlots);
    }
    Map<Long, Builder> buckets = new LinkedHashMap<>();
    for (DexTrade t : trades) {
      long bucketStart = Math.floorDiv(t.slot(), intervalSlots) * intervalSlots;
      buckets
          .computeIfAbsent(bucketStart, s -> new Builder(s, intervalSlots))
          .add(price(t), t.adaVolume().orElse(BigInteger.ZERO));
    }
    List<Candle> out = new ArrayList<>(buckets.size());
    buckets.values().stream()
        .sorted((x, y) -> Long.compare(x.bucketStart, y.bucketStart))
        .forEach(b -> out.add(b.build()));
    return out;
  }

  /** A trade's price as ADA per token (ADA side / token side), or the raw ratio for token/token. */
  static double price(DexTrade t) {
    if (t.assetIn().isEmpty()) {
      return t.amountIn().doubleValue() / t.amountOut().doubleValue(); // ADA in, token out
    }
    if (t.assetOut().isEmpty()) {
      return t.amountOut().doubleValue() / t.amountIn().doubleValue(); // token in, ADA out
    }
    return t.amountOut().doubleValue() / t.amountIn().doubleValue(); // token/token raw ratio
  }

  private static final class Builder {
    private final long bucketStart;
    private final long intervalSlots;
    private double open;
    private double high;
    private double low;
    private double close;
    private BigInteger volumeAda = BigInteger.ZERO;
    private long trades;

    Builder(long bucketStart, long intervalSlots) {
      this.bucketStart = bucketStart;
      this.intervalSlots = intervalSlots;
    }

    void add(double price, BigInteger volume) {
      if (trades == 0) {
        open = high = low = price;
      } else {
        high = Math.max(high, price);
        low = Math.min(low, price);
      }
      close = price;
      volumeAda = volumeAda.add(volume);
      trades++;
    }

    Candle build() {
      return new Candle(bucketStart, intervalSlots, open, high, low, close, volumeAda, trades);
    }
  }
}
