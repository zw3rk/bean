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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Immutable registry of the pending-order protocols researched for one network. */
public final class DexOrderRegistry implements DexOrderLookup {

  private final List<DexOrderDef> defs;

  public DexOrderRegistry(List<? extends DexOrderDef> defs) {
    this.defs = List.copyOf(Objects.requireNonNull(defs, "defs"));
  }

  public static DexOrderRegistry mainnet() {
    return mainnet(MinswapV2PoolPairResolver.none());
  }

  public static DexOrderRegistry mainnet(MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    return new DexOrderRegistry(
        List.of(
            new MinswapV1OrderDef(),
            new MinswapV2OrderDef(minswapV2PoolPairResolver),
            new SundaeSwapV3OrderDef(),
            new WingRidersV2OrderDef()));
  }

  public static DexOrderRegistry empty() {
    return new DexOrderRegistry(List.of());
  }

  public static DexOrderRegistry forNetwork(String network) {
    return "mainnet".equalsIgnoreCase(network) ? mainnet() : empty();
  }

  public static DexOrderRegistry forNetwork(
      String network, MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    return "mainnet".equalsIgnoreCase(network) ? mainnet(minswapV2PoolPairResolver) : empty();
  }

  public List<DexOrderDef> defs() {
    return defs;
  }

  @Override
  public Optional<DexOrderDef> findOrder(byte[] address) {
    return defs.stream().filter(def -> def.isOrderAddress(address)).findFirst();
  }
}
