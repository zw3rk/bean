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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cross-DEX/cross-pool arbitrage detection (ADR-0028 P5) — a pure function over the latest {@link
 * PoolState}s. The same trading pair priced on more than one pool (a second Minswap pool, or
 * another DEX) lets a trader buy on the cheaper pool and sell on the dearer one; the spread is the
 * gross opportunity. Because {@link DexDef#decodePool} orders {@code assetA}/{@code assetB}
 * deterministically, pools of the same pair share an orientation, so their raw {@code
 * reserveB/reserveA} prices are directly comparable here (fees + slippage are downstream
 * refinements, not modelled in this gross spread).
 */
public final class Arbitrage {

  private Arbitrage() {}

  /** A gross arbitrage opportunity: buy {@code buyPoolId} (low), sell {@code sellPoolId} (high). */
  public record Opportunity(
      String pairKey,
      String buyPoolId,
      double buyPrice,
      String sellPoolId,
      double sellPrice,
      double spreadFraction) {}

  /**
   * Opportunities whose price spread exceeds {@code minSpreadFraction} (e.g. {@code 0.01} = 1%),
   * across pools sharing a pair. Pools with a zero/degenerate price are skipped; a pair with fewer
   * than two priced pools yields nothing.
   */
  public static List<Opportunity> find(Iterable<PoolState> pools, double minSpreadFraction) {
    Map<String, List<PoolState>> byPair = new LinkedHashMap<>();
    for (PoolState p : pools) {
      if (p.rawPriceBPerA() > 0.0) {
        byPair.computeIfAbsent(pairKey(p), k -> new ArrayList<>()).add(p);
      }
    }
    List<Opportunity> out = new ArrayList<>();
    byPair.forEach(
        (pair, group) -> {
          if (group.size() < 2) {
            return;
          }
          PoolState low = group.get(0);
          PoolState high = group.get(0);
          for (PoolState p : group) {
            if (p.rawPriceBPerA() < low.rawPriceBPerA()) {
              low = p;
            }
            if (p.rawPriceBPerA() > high.rawPriceBPerA()) {
              high = p;
            }
          }
          double spread = (high.rawPriceBPerA() - low.rawPriceBPerA()) / low.rawPriceBPerA();
          if (spread > minSpreadFraction) {
            out.add(
                new Opportunity(
                    pair,
                    low.poolId(),
                    low.rawPriceBPerA(),
                    high.poolId(),
                    high.rawPriceBPerA(),
                    spread));
          }
        });
    return out;
  }

  private static String pairKey(PoolState p) {
    return side(p.assetA()) + "|" + side(p.assetB());
  }

  private static String side(Optional<com.zw3rk.bean.ledger.conway.AssetId> s) {
    return s.map(Object::toString).orElse("ada");
  }
}
