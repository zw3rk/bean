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

import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Minswap V1 (classic AMM) identification. A V1 pool UTxO carries a unique pool-NFT under {@link
 * #POOL_NFT_POLICY}, and that NFT's <b>asset name is the pool id</b> (the LP token shares the same
 * name under the LP policy). Reserves are the assetA/assetB quantities in the pool UTxO value; the
 * fee is a fixed protocol constant 0.3% (= 3/1000). See {@code lode/research/dex/minswap.md}.
 *
 * <p>Orders are posted to one payment script, but live outputs can carry different staking parts,
 * so identification matches only the payment credential decoded from the documented mainnet order
 * address.
 */
public final class MinswapV1 implements DexDef {

  static final byte[] POOL_NFT_POLICY =
      HexFormat.of().parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  static final byte[] LP_POLICY =
      HexFormat.of().parseHex("e4214b7cce62ac6fbba385d164df48e157eae5863521b4b67ca71d86");
  static final byte[] FACTORY_POLICY =
      HexFormat.of().parseHex("13aa2accf2e1561723aa26871e071fdf32c867cff7e7d50ad470d62f");
  static final String ORDER_CRED_HEX =
      CardanoAddress.paymentCredentialHex(
              Bech32.decode(
                      "addr1zxn9efv2f6w82hagxqtn62ju4m293tqvw0uhmdl64ch8uw6j2c79gy9l76sdg0xwhd7r0c0kna0tycz4y5s6mlenh8pq6s3z70")
                  .data())
          .orElseThrow();
  public static final int FEE_NUMERATOR = 3;
  public static final int FEE_DENOMINATOR = 1000;

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V1;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    for (Map.Entry<AssetId, java.math.BigInteger> e : value.quantities().entrySet()) {
      AssetId a = e.getKey();
      if (e.getValue().signum() > 0 && Arrays.equals(a.policyId(), POOL_NFT_POLICY)) {
        return Optional.of(HexFormat.of().formatHex(a.assetName())); // V1 pool-NFT name = pool id
      }
    }
    return Optional.empty();
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return CardanoAddress.paymentCredentialHex(address).map(ORDER_CRED_HEX::equals).orElse(false);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 6
          || !(datum.fields().get(3) instanceof PlutusData.Constr step)
          || step.fields().size() != 2) {
        return Optional.empty();
      }
      Optional<DexOrderIntent.AssetAmount> desired =
          orderAsset(step.fields().get(0), integer(step.fields().get(1)));
      Optional<BigInteger> batcherFee = integer(datum.fields().get(4));
      Optional<BigInteger> depositAda = integer(datum.fields().get(5));
      if (desired.isEmpty()
          || batcherFee.isEmpty()
          || depositAda.isEmpty()
          || desired.get().amount().signum() <= 0
          || batcherFee.get().signum() < 0
          || depositAda.get().signum() < 0) {
        return Optional.empty();
      }
      Optional<DexOrderIntent.AssetAmount> offer =
          orderOffer(value, coin, batcherFee.get(), depositAda.get(), desired.get().asset());
      if (offer.isEmpty()) {
        return Optional.empty();
      }
      return switch ((int) step.alternative()) {
        case 0 ->
            Optional.of(DexOrderIntent.swapExactIn(Optional.empty(), offer.get(), desired.get()));
        case 1 ->
            Optional.of(DexOrderIntent.swapExactOut(Optional.empty(), offer.get(), desired.get()));
        default -> Optional.empty();
      };
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), POOL_NFT_POLICY)
        || Arrays.equals(asset.policyId(), LP_POLICY)
        || Arrays.equals(asset.policyId(), FACTORY_POLICY);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return new Fee(FEE_NUMERATOR, FEE_DENOMINATOR); // V1 fee is a 0.3% protocol constant
  }

  private Optional<DexOrderIntent.AssetAmount> orderOffer(
      MultiAsset value,
      long coin,
      BigInteger batcherFee,
      BigInteger depositAda,
      Optional<AssetId> desiredAsset) {
    BigInteger adaOffer = BigInteger.valueOf(coin).subtract(batcherFee).subtract(depositAda);
    Optional<DexOrderIntent.AssetAmount> offer = Optional.empty();
    if (adaOffer.signum() > 0 && desiredAsset.isPresent()) {
      offer = Optional.of(DexOrderIntent.AssetAmount.ada(adaOffer));
    }
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0 || desiredAsset.filter(e.getKey()::equals).isPresent()) {
        continue;
      }
      if (offer.isPresent()) {
        return Optional.empty();
      }
      offer = Optional.of(DexOrderIntent.AssetAmount.nativeAsset(e.getKey(), e.getValue()));
    }
    return offer;
  }

  private static Optional<DexOrderIntent.AssetAmount> orderAsset(
      PlutusData data, Optional<BigInteger> amount) {
    if (amount.isEmpty() || amount.get().signum() <= 0) {
      return Optional.empty();
    }
    Optional<AssetId> asset = asset(data);
    if (asset.isEmpty()) {
      if (isAda(data)) {
        return Optional.of(DexOrderIntent.AssetAmount.ada(amount.get()));
      }
      return Optional.empty();
    }
    return Optional.of(DexOrderIntent.AssetAmount.nativeAsset(asset.get(), amount.get()));
  }

  private static boolean isAda(PlutusData data) {
    return data instanceof PlutusData.Constr c
        && c.alternative() == 0
        && c.fields().size() == 2
        && c.fields().get(0) instanceof PlutusData.DataBytes policy
        && c.fields().get(1) instanceof PlutusData.DataBytes name
        && policy.bytes().length == 0
        && name.bytes().length == 0;
  }

  private static Optional<AssetId> asset(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() != 2) {
      return Optional.empty();
    }
    if (!(c.fields().get(0) instanceof PlutusData.DataBytes policy)
        || !(c.fields().get(1) instanceof PlutusData.DataBytes name)) {
      return Optional.empty();
    }
    if (policy.bytes().length != 28 || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(policy.bytes(), name.bytes()));
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }
}
