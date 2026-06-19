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
package com.zw3rk.bean.index.defi;

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The worked reserves-in-value adapter (ADR-0011, Tier&nbsp;3) for an ADA/token constant-product
 * pool: a pool UTxO sits at one of the protocol's script addresses and holds ADA plus the paired
 * token; the tradable reserves are the UTxO's coin (minus the non-tradable ADA padding) and the
 * token quantity. This is the shape Minswap V1, Splash, WingRiders, and SundaeSwap pools follow
 * (reserves carried in the value); V2-style pools that also store reserves in the datum subclass
 * this with a datum read. Configure with the protocol's pool addresses, the token, and the padding.
 */
public final class ConstantProductAdapter implements PoolAdapter {

  private final String protocol;
  private final Set<String> poolAddressesHex;
  private final AssetId token;
  private final long adaPadding;

  public ConstantProductAdapter(
      String protocol, Set<String> poolAddressesHex, AssetId token, long adaPadding) {
    this.protocol = Objects.requireNonNull(protocol, "protocol");
    this.poolAddressesHex = Set.copyOf(poolAddressesHex);
    this.token = Objects.requireNonNull(token, "token");
    if (adaPadding < 0) {
      throw new IllegalArgumentException("adaPadding must be non-negative");
    }
    this.adaPadding = adaPadding;
  }

  @Override
  public String protocol() {
    return protocol;
  }

  @Override
  public boolean isPool(Match utxo) {
    return utxo.isUnspent()
        && poolAddressesHex.contains(utxo.addressHex())
        && utxo.assets().quantities().containsKey(token);
  }

  @Override
  public Optional<DexPool> decode(Match utxo) {
    if (!isPool(utxo)) {
      return Optional.empty();
    }
    BigInteger tokenReserve = utxo.assets().quantities().get(token);
    if (tokenReserve == null || tokenReserve.signum() <= 0) {
      return Optional.empty();
    }
    BigInteger adaReserve = BigInteger.valueOf(Math.max(0, utxo.coin() - adaPadding));
    return Optional.of(new DexPool(protocol, adaReserve, token, tokenReserve));
  }
}
