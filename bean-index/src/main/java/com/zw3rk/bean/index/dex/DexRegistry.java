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

import com.zw3rk.bean.dex.pending.DexOrderDef;
import com.zw3rk.bean.dex.pending.DexOrderLookup;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairResolver;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The set of {@link DexDef}s the analytics layer recognises (ADR-0028) — a data-driven registry, so
 * adding a DEX is adding a {@link DexDef} to the list. Matching is by the pool's identity NFT in
 * the UTxO value (pools) or the order script's payment credential (orders), both stateless.
 */
public final class DexRegistry implements DexOrderLookup {

  private final List<DexDef> defs;

  public DexRegistry(List<DexDef> defs) {
    this.defs = List.copyOf(Objects.requireNonNull(defs, "defs"));
  }

  /** The mainnet registry of DEX protocols with production-safe pool/order identification. */
  public static DexRegistry mainnet() {
    return mainnet(MinswapV2PoolPairResolver.none());
  }

  /**
   * Mainnet registry with a trusted Minswap V2 LP-asset resolver for pending-order intent decode.
   */
  public static DexRegistry mainnet(MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    return new DexRegistry(
        List.of(
            new MinswapV1(),
            new MinswapV2(minswapV2PoolPairResolver),
            new SundaeSwapV3(),
            new WingRidersV2()));
  }

  /** An empty registry for networks whose DEX identifiers have not been confirmed. */
  public static DexRegistry empty() {
    return new DexRegistry(List.of());
  }

  /** Network-aware registry: only mainnet has researched identifiers today. */
  public static DexRegistry forNetwork(String network) {
    return "mainnet".equalsIgnoreCase(network) ? mainnet() : empty();
  }

  /** Network-aware registry with optional mainnet-only Minswap V2 resolver context. */
  public static DexRegistry forNetwork(
      String network, MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    return "mainnet".equalsIgnoreCase(network) ? mainnet(minswapV2PoolPairResolver) : empty();
  }

  public List<DexDef> defs() {
    return defs;
  }

  /** The DEX whose pool this UTxO {@code value} is, if any (first match wins). */
  public Optional<DexDef> poolDexOf(MultiAsset value) {
    return defs.stream().filter(d -> d.poolIdOf(value).isPresent()).findFirst();
  }

  /** The DEX whose order/batcher script {@code address} is, if any. */
  public Optional<DexDef> orderDexOf(byte[] address) {
    return defs.stream().filter(d -> d.isOrderAddress(address)).findFirst();
  }

  @Override
  public Optional<DexOrderDef> findOrder(byte[] address) {
    return orderDexOf(address).map(def -> def);
  }
}
