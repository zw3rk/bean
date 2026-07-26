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
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/** Unregistered MuesliSwap AMM constant-product pool decoder. */
public final class MuesliSwapAmm implements DexDef {

  static final byte[] POOL_NFT_POLICY =
      HexFormat.of().parseHex("909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f");
  static final byte[] LP_POLICY =
      HexFormat.of().parseHex("af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f");
  static final byte[] FACTORY_POLICY =
      HexFormat.of().parseHex("de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f");
  static final byte[] FACTORY_NAME = HexFormat.of().parseHex("4d7565736c69537761705f414d4d");
  static final String POOL_CRED_HEX = "7045237d1eb0199c84dffe58fe6df7dc5d255eb4d418e4146d5721f8";
  static final String BATCH_ORDER_CRED_HEX =
      "73ede893f547edbd25da6953fda33caacd01f44047922bf7c5ceb951";

  private static final int FEE_DENOMINATOR = 10_000;

  @Override
  public Dex dex() {
    return Dex.MUESLISWAP_AMM;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    String poolNftName = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId asset = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(asset.policyId(), POOL_NFT_POLICY)) {
        continue;
      }
      if (!BigInteger.ONE.equals(e.getValue()) || poolNftName != null) {
        return Optional.empty();
      }
      poolNftName = HexFormat.of().formatHex(asset.assetName());
    }
    return Optional.ofNullable(poolNftName);
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return isBatchOrderAddress(address);
  }

  Optional<BatchOrderStep> batchOrderStepOf(byte[] address, byte[] inlineDatum) {
    if (!isBatchOrderAddress(address)) {
      return Optional.empty();
    }
    return parseBatchOrderStep(inlineDatum);
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), POOL_NFT_POLICY)
        || Arrays.equals(asset.policyId(), LP_POLICY)
        || isFactoryToken(asset);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    Optional<PoolDatum> datum = parsePoolDatum(inlineDatum);
    if (datum.isEmpty()) {
      return new Fee(0, FEE_DENOMINATOR);
    }
    try {
      return new Fee(datum.orElseThrow().swapFee().intValueExact(), FEE_DENOMINATOR);
    } catch (ArithmeticException e) {
      return new Fee(0, FEE_DENOMINATOR);
    }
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
    if (!isPoolAddress(address) || !hasFactoryToken(value)) {
      return Optional.empty();
    }
    Optional<String> poolId = poolIdOf(value);
    Optional<PoolDatum> datum = parsePoolDatum(inlineDatum);
    if (poolId.isEmpty() || datum.isEmpty() || datum.get().assetA().equals(datum.get().assetB())) {
      return Optional.empty();
    }
    Optional<BigInteger> reserveA = reserve(value, coin, datum.get().assetA());
    Optional<BigInteger> reserveB = reserve(value, coin, datum.get().assetB());
    if (reserveA.isEmpty()
        || reserveB.isEmpty()
        || !valueContainsOnlyDatumAssets(value, datum.get().assetA(), datum.get().assetB())) {
      return Optional.empty();
    }
    int feeNumerator;
    try {
      feeNumerator = datum.get().swapFee().intValueExact();
    } catch (ArithmeticException e) {
      return Optional.empty();
    }
    if (feeNumerator < 0) {
      return Optional.empty();
    }
    return Optional.of(
        new PoolState(
            dex(),
            poolId.get(),
            datum.get().assetA().asset(),
            reserveA.get(),
            datum.get().assetB().asset(),
            reserveB.get(),
            feeNumerator,
            FEE_DENOMINATOR,
            slot,
            blockNo,
            txId));
  }

  private static boolean isPoolAddress(byte[] address) {
    return address != null
        && CardanoAddress.paymentCredentialHex(address).map(POOL_CRED_HEX::equals).orElse(false);
  }

  private static boolean isBatchOrderAddress(byte[] address) {
    return address != null
        && CardanoAddress.paymentCredentialHex(address)
            .map(BATCH_ORDER_CRED_HEX::equals)
            .orElse(false);
  }

  private static Optional<BatchOrderStep> parseBatchOrderStep(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 8
          || !(datum.fields().get(3) instanceof PlutusData.Constr step)) {
        return Optional.empty();
      }
      return switch ((int) step.alternative()) {
        case 0 ->
            step.fields().size() == 1 ? Optional.of(BatchOrderStep.DEPOSIT) : Optional.empty();
        case 1 ->
            step.fields().size() == 2 ? Optional.of(BatchOrderStep.WITHDRAW) : Optional.empty();
        case 2 ->
            step.fields().size() == 2
                ? Optional.of(BatchOrderStep.ONE_SIDE_DEPOSIT)
                : Optional.empty();
        default -> Optional.empty();
      };
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<PoolDatum> parsePoolDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 4) {
        return Optional.empty();
      }
      Optional<AssetRef> assetA = assetRef(datum.fields().get(0));
      Optional<AssetRef> assetB = assetRef(datum.fields().get(1));
      Optional<BigInteger> totalLiquidity = integer(datum.fields().get(2));
      Optional<BigInteger> swapFee = integer(datum.fields().get(3));
      if (assetA.isEmpty()
          || assetB.isEmpty()
          || totalLiquidity.isEmpty()
          || swapFee.isEmpty()
          || totalLiquidity.get().signum() <= 0
          || swapFee.get().signum() < 0) {
        return Optional.empty();
      }
      return Optional.of(
          new PoolDatum(assetA.get(), assetB.get(), totalLiquidity.get(), swapFee.get()));
    } catch (RuntimeException e) {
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

  private boolean valueContainsOnlyDatumAssets(MultiAsset value, AssetRef assetA, AssetRef assetB) {
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0 || isSystemAsset(e.getKey())) {
        continue;
      }
      if (!assetA.matches(e.getKey()) && !assetB.matches(e.getKey())) {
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

  private static boolean hasFactoryToken(MultiAsset value) {
    return BigInteger.ONE.equals(value.quantities().get(new AssetId(FACTORY_POLICY, FACTORY_NAME)));
  }

  private static boolean isFactoryToken(AssetId asset) {
    return Arrays.equals(asset.policyId(), FACTORY_POLICY)
        && Arrays.equals(asset.assetName(), FACTORY_NAME);
  }

  private static Optional<byte[]> bytes(PlutusData data) {
    return data instanceof PlutusData.DataBytes b ? Optional.of(b.bytes()) : Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private record PoolDatum(
      AssetRef assetA, AssetRef assetB, BigInteger totalLiquidity, BigInteger swapFee) {}

  enum BatchOrderStep {
    DEPOSIT,
    WITHDRAW,
    ONE_SIDE_DEPOSIT
  }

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
