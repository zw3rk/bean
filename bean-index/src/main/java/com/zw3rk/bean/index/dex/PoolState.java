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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Optional;

/**
 * A DEX liquidity pool's state at one chain point — decoded from a pool UTxO (ADR-0028). The
 * reserves are read straight from the UTxO value (the authoritative on-chain balance); spot price
 * is the reserve ratio (decimal-adjustment is a serving-layer concern, so it is not baked in here).
 *
 * <p>An asset side is {@link Optional#empty()} when it is <b>ADA</b> (the lovelace coin, which has
 * no entry in a multi-asset value); its reserve is then the pool UTxO's coin.
 */
public record PoolState(
    Dex dex,
    String poolId,
    Optional<AssetId> assetA,
    BigInteger reserveA,
    Optional<AssetId> assetB,
    BigInteger reserveB,
    int feeNumerator,
    int feeDenominator,
    int bidFeeNumerator,
    int bidFeeDenominator,
    int askFeeNumerator,
    int askFeeDenominator,
    long slot,
    long blockNo,
    String txId) {

  public PoolState(
      Dex dex,
      String poolId,
      Optional<AssetId> assetA,
      BigInteger reserveA,
      Optional<AssetId> assetB,
      BigInteger reserveB,
      int feeNumerator,
      int feeDenominator,
      long slot,
      long blockNo,
      String txId) {
    this(
        dex,
        poolId,
        assetA,
        reserveA,
        assetB,
        reserveB,
        feeNumerator,
        feeDenominator,
        feeNumerator,
        feeDenominator,
        feeNumerator,
        feeDenominator,
        slot,
        blockNo,
        txId);
  }

  /** Internal identity key: pool ids are DEX-local, so state maps must include the DEX. */
  public String key() {
    return key(dex, poolId);
  }

  public static String key(Dex dex, String poolId) {
    return dex.name() + ":" + poolId;
  }

  /** Raw spot price of A in units of B (reserveB / reserveA), <b>not</b> decimal-adjusted. */
  public double rawPriceBPerA() {
    if (reserveA.signum() == 0) {
      return 0.0;
    }
    return reserveB.doubleValue() / reserveA.doubleValue();
  }

  /** Whether side A / side B is ADA (lovelace). */
  public boolean isAdaA() {
    return assetA.isEmpty();
  }

  public boolean isAdaB() {
    return assetB.isEmpty();
  }

  /** Whether the pool exposes different bid and ask fee schedules. */
  public boolean hasDirectionalFees() {
    return bidFeeNumerator != askFeeNumerator || bidFeeDenominator != askFeeDenominator;
  }
}
