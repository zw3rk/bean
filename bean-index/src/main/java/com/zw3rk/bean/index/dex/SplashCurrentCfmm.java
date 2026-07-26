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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/** Unregistered local Splash current CFMM v5/v6 pool-state decoder. */
public final class SplashCurrentCfmm implements DexDef {

  static final String CFMM_V5_POOL_CRED_HEX =
      "9dee0659686c3ab807895c929e3284c11222affd710b09be690f924d";
  static final String CFMM_V6_POOL_CRED_HEX =
      "cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1";
  private static final int FEE_DENOMINATOR = 100_000;

  private final SplashCfmmDatumDecoder datumDecoder = new SplashCfmmDatumDecoder();

  @Override
  public Dex dex() {
    return Dex.SPLASH_CURRENT_CFMM;
  }

  @Override
  public boolean requiresContextTradeDecoder() {
    return true;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    return poolIdentity(value).map(SplashCurrentCfmm::assetKey);
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return false;
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return false;
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return datumDecoder
        .decode(inlineDatum)
        .flatMap(datum -> feeNumerator(datum.poolFeeNumerator()))
        .map(n -> new Fee(n, FEE_DENOMINATOR))
        .orElseGet(() -> new Fee(0, FEE_DENOMINATOR));
  }

  @Override
  public Optional<PoolState> decodePool(
      MultiAsset value,
      long coin,
      byte[] inlineDatum,
      byte[] address,
      long slot,
      long blockNo,
      String txId) {
    Optional<SplashCfmmDatumDecoder.SplashCfmmDatum> datum = datumDecoder.decode(inlineDatum);
    if (datum.isEmpty()
        || !isExpectedPoolAddress(address, datum.get().version())
        || !nonNegativeAccounting(datum.get())
        || datum.get().assetX().equals(datum.get().assetY())
        || datum.get().poolNft().asset().isEmpty()
        || datum.get().lqToken().asset().isEmpty()
        || !BigInteger.ONE.equals(
            value.quantities().get(datum.get().poolNft().asset().orElseThrow()))
        || !hasPositive(value, datum.get().lqToken().asset().orElseThrow())
        || !valueContainsOnlyDatumAssets(value, datum.get())) {
      return Optional.empty();
    }
    Optional<BigInteger> reserveX = reserve(value, coin, datum.get().assetX());
    Optional<BigInteger> reserveY = reserve(value, coin, datum.get().assetY());
    Optional<Integer> feeNumerator = feeNumerator(datum.get().poolFeeNumerator());
    if (reserveX.isEmpty() || reserveY.isEmpty() || feeNumerator.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new PoolState(
            dex(),
            assetKey(datum.get().poolNft().asset().orElseThrow()),
            datum.get().assetX().asset(),
            reserveX.get(),
            datum.get().assetY().asset(),
            reserveY.get(),
            feeNumerator.get(),
            FEE_DENOMINATOR,
            slot,
            blockNo,
            txId));
  }

  private static Optional<AssetId> poolIdentity(MultiAsset value) {
    AssetId id = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (BigInteger.ONE.equals(e.getValue())) {
        if (id != null) {
          return Optional.empty();
        }
        id = e.getKey();
      }
    }
    return Optional.ofNullable(id);
  }

  private static boolean isExpectedPoolAddress(byte[] address, String version) {
    return CardanoAddress.paymentCredentialHex(address)
        .map(
            credential ->
                switch (version) {
                  case "v5" -> CFMM_V5_POOL_CRED_HEX.equals(credential);
                  case "v6" -> CFMM_V6_POOL_CRED_HEX.equals(credential);
                  default -> false;
                })
        .orElse(false);
  }

  private static boolean nonNegativeAccounting(SplashCfmmDatumDecoder.SplashCfmmDatum datum) {
    return datum.treasuryFee().signum() >= 0
        && datum.treasuryX().signum() >= 0
        && datum.treasuryY().signum() >= 0
        && datum.royaltyFee().signum() >= 0
        && datum.royaltyX().signum() >= 0
        && datum.royaltyY().signum() >= 0
        && datum.royaltyNonce().signum() >= 0
        && datum.poolLqBound().signum() >= 0;
  }

  private static Optional<Integer> feeNumerator(BigInteger keepNumerator) {
    try {
      int keep = keepNumerator.intValueExact();
      int fee = FEE_DENOMINATOR - keep;
      return fee >= 0 && keep > 0 ? Optional.of(fee) : Optional.empty();
    } catch (ArithmeticException e) {
      return Optional.empty();
    }
  }

  private static boolean valueContainsOnlyDatumAssets(
      MultiAsset value, SplashCfmmDatumDecoder.SplashCfmmDatum datum) {
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0) {
        continue;
      }
      AssetId asset = e.getKey();
      if (!matches(datum.poolNft(), asset)
          && !matches(datum.lqToken(), asset)
          && !matches(datum.assetX(), asset)
          && !matches(datum.assetY(), asset)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matches(SplashCfmmDatumDecoder.AssetRef ref, AssetId other) {
    return ref.asset().filter(a -> a.equals(other)).isPresent();
  }

  private static Optional<BigInteger> reserve(
      MultiAsset value, long coin, SplashCfmmDatumDecoder.AssetRef asset) {
    if (asset.isAda()) {
      return coin > 0 ? Optional.of(BigInteger.valueOf(coin)) : Optional.empty();
    }
    BigInteger quantity = value.quantities().get(asset.asset().orElseThrow());
    return quantity != null && quantity.signum() > 0 ? Optional.of(quantity) : Optional.empty();
  }

  private static boolean hasPositive(MultiAsset value, AssetId asset) {
    BigInteger quantity = value.quantities().get(asset);
    return quantity != null && quantity.signum() > 0;
  }

  private static String assetKey(AssetId asset) {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(asset.policyId()) + "." + hex.formatHex(asset.assetName());
  }
}
