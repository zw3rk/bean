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
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/** Unregistered Spectrum legacy CFMM v1 pool decoder. */
public final class SpectrumLegacyCfmm implements DexDef {

  static final String POOL_CRED_HEX = "e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf";
  private static final int FEE_DENOMINATOR = 1000;
  private static final byte[] NFT_SUFFIX = HexFormat.of().parseHex("5f4e4654");
  private static final byte[] LQ_SUFFIX = HexFormat.of().parseHex("5f4c51");

  @Override
  public Dex dex() {
    return Dex.SPECTRUM_LEGACY_CFMM;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    String id = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId asset = e.getKey();
      if (e.getValue().signum() <= 0 || !hasSuffix(asset.assetName(), NFT_SUFFIX)) {
        continue;
      }
      if (!BigInteger.ONE.equals(e.getValue()) || id != null) {
        return Optional.empty();
      }
      id = assetKey(asset);
    }
    return Optional.ofNullable(id);
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return false;
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return hasSuffix(asset.assetName(), NFT_SUFFIX) || hasSuffix(asset.assetName(), LQ_SUFFIX);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return parsePoolDatum(inlineDatum)
        .flatMap(SpectrumLegacyCfmm::feeFromKeepNumerator)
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
    if (!isPoolAddress(address)) {
      return Optional.empty();
    }
    Optional<SpectrumPoolDatum> datum = parsePoolDatum(inlineDatum);
    if (datum.isEmpty()
        || datum.get().assetA().equals(datum.get().assetB())
        || !BigInteger.ONE.equals(
            value.quantities().get(datum.get().poolNft().asset().orElseThrow()))
        || reserve(value, coin, datum.get().assetA()).isEmpty()
        || reserve(value, coin, datum.get().assetB()).isEmpty()
        || !hasPositive(value, datum.get().lqToken().asset().orElseThrow())
        || !valueContainsOnlyDatumAssets(value, datum.get())) {
      return Optional.empty();
    }
    Optional<Integer> feeNumerator = feeFromKeepNumerator(datum.get());
    if (feeNumerator.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new PoolState(
            dex(),
            assetKey(datum.get().poolNft().asset().orElseThrow()),
            datum.get().assetA().asset(),
            reserve(value, coin, datum.get().assetA()).orElseThrow(),
            datum.get().assetB().asset(),
            reserve(value, coin, datum.get().assetB()).orElseThrow(),
            feeNumerator.get(),
            FEE_DENOMINATOR,
            slot,
            blockNo,
            txId));
  }

  private static boolean isPoolAddress(byte[] address) {
    return address != null
        && CardanoAddress.paymentCredentialHex(address).map(POOL_CRED_HEX::equals).orElse(false);
  }

  private static Optional<SpectrumPoolDatum> parsePoolDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 7) {
        return Optional.empty();
      }
      Optional<AssetRef> poolNft = assetRef(datum.fields().get(0));
      Optional<AssetRef> assetA = assetRef(datum.fields().get(1));
      Optional<AssetRef> assetB = assetRef(datum.fields().get(2));
      Optional<AssetRef> lqToken = assetRef(datum.fields().get(3));
      Optional<BigInteger> keepNumerator = integer(datum.fields().get(4));
      if (poolNft.isEmpty()
          || poolNft.get().isAda()
          || assetA.isEmpty()
          || assetB.isEmpty()
          || lqToken.isEmpty()
          || lqToken.get().isAda()
          || keepNumerator.isEmpty()
          || !(datum.fields().get(5) instanceof PlutusData.DataList)
          || integer(datum.fields().get(6)).isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(
          new SpectrumPoolDatum(
              poolNft.get(), assetA.get(), assetB.get(), lqToken.get(), keepNumerator.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<Integer> feeFromKeepNumerator(SpectrumPoolDatum datum) {
    try {
      int keep = datum.keepNumerator().intValueExact();
      int fee = FEE_DENOMINATOR - keep;
      return fee >= 0 && keep > 0 ? Optional.of(fee) : Optional.empty();
    } catch (ArithmeticException e) {
      return Optional.empty();
    }
  }

  private static Optional<AssetRef> assetRef(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() != 2) {
      return Optional.empty();
    }
    Optional<byte[]> policy = bytes(c.fields().get(0));
    Optional<byte[]> name = bytes(c.fields().get(1));
    if (policy.isEmpty() || name.isEmpty()) {
      return Optional.empty();
    }
    if (policy.get().length == 0 && name.get().length == 0) {
      return Optional.of(AssetRef.ADA);
    }
    if (policy.get().length != 28 || name.get().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetRef(Optional.of(new AssetId(policy.get(), name.get()))));
  }

  private static boolean valueContainsOnlyDatumAssets(MultiAsset value, SpectrumPoolDatum datum) {
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0) {
        continue;
      }
      AssetId asset = e.getKey();
      if (!datum.poolNft().matches(asset)
          && !datum.lqToken().matches(asset)
          && !datum.assetA().matches(asset)
          && !datum.assetB().matches(asset)) {
        return false;
      }
    }
    return true;
  }

  private static Optional<BigInteger> reserve(MultiAsset value, long coin, AssetRef asset) {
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

  private static Optional<byte[]> bytes(PlutusData data) {
    return data instanceof PlutusData.DataBytes b ? Optional.of(b.bytes()) : Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private static boolean hasSuffix(byte[] bytes, byte[] suffix) {
    return bytes.length >= suffix.length
        && Arrays.equals(
            Arrays.copyOfRange(bytes, bytes.length - suffix.length, bytes.length), suffix);
  }

  private static String assetKey(AssetId asset) {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(asset.policyId()) + "." + hex.formatHex(asset.assetName());
  }

  private record SpectrumPoolDatum(
      AssetRef poolNft,
      AssetRef assetA,
      AssetRef assetB,
      AssetRef lqToken,
      BigInteger keepNumerator) {}

  private record AssetRef(Optional<AssetId> asset) {
    static final AssetRef ADA = new AssetRef(Optional.empty());

    boolean isAda() {
      return asset.isEmpty();
    }

    boolean matches(AssetId other) {
      return asset.filter(a -> a.equals(other)).isPresent();
    }
  }
}
