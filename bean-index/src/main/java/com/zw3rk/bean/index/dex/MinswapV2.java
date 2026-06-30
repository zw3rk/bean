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

import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Minswap V2 identification. All V2 NFTs/LP tokens share one "authen" policy ({@link
 * #AUTHEN_POLICY}), distinguished by asset name: a pool UTxO is marked by the shared {@code MSP}
 * NFT, while the <b>pool id is the LP token's asset name</b> ({@code SHA256(SHA256(A)‖SHA256(B))})
 * — the only authen-policy asset that isn't one of the system names ({@code MSP}/{@code MSF}/{@code
 * MSGS}). Orders are posted to a single order script ({@link #ORDER_CRED_HEX}); the fee is per-pool
 * (in the pool datum, denominator 10000). See {@code lode/research/dex/minswap.md}.
 */
public final class MinswapV2 implements DexDef {

  static final byte[] AUTHEN_POLICY =
      HexFormat.of().parseHex("f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c");
  static final byte[] MSP = HexFormat.of().parseHex("4d5350"); // pool NFT
  static final byte[] MSF = HexFormat.of().parseHex("4d5346"); // factory
  static final byte[] MSGS = HexFormat.of().parseHex("4d534753"); // global setting

  /** Pool script payment-credential hash (hex). */
  static final String POOL_CRED_HEX = "ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b";

  /** Order/batcher script payment-credential hash (hex). */
  static final String ORDER_CRED_HEX = "c3e28c36c3447315ba5a56f33da6a6ddc1770a876a8d9f0cb3a97c4c";

  public static final int FEE_DENOMINATOR = 10_000;
  static final int DEFAULT_FEE_NUMERATOR = 30; // 0.3% — used if the datum's fee can't be read
  private static final int FEE_FIELD_INDEX = 6; // baseFeeANumerator in the V2 pool datum
  private static final HexFormat HEX = HexFormat.of();

  private final MinswapV2PoolPairResolver poolPairResolver;

  public MinswapV2() {
    this(MinswapV2PoolPairResolver.none());
  }

  public MinswapV2(MinswapV2PoolPairResolver poolPairResolver) {
    this.poolPairResolver = Objects.requireNonNull(poolPairResolver, "poolPairResolver");
  }

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V2;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    boolean hasPoolNft = false;
    String lpName = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId a = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(a.policyId(), AUTHEN_POLICY)) {
        continue;
      }
      byte[] n = a.assetName();
      if (Arrays.equals(n, MSP)) {
        hasPoolNft = true;
      } else if (!Arrays.equals(n, MSF) && !Arrays.equals(n, MSGS)) {
        if (lpName != null) {
          return Optional.empty();
        }
        lpName = HexFormat.of().formatHex(n); // the LP token — its name is the pool id
      }
    }
    return hasPoolNft && lpName != null ? Optional.of(lpName) : Optional.empty();
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return CardanoAddress.paymentCredentialHex(address).map(ORDER_CRED_HEX::equals).orElse(false);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    try {
      Optional<SwapExactInOrder> parsed = parseSwapExactInOrder(inlineDatum);
      if (parsed.isEmpty()) {
        return Optional.empty();
      }
      SwapExactInOrder order = parsed.get();
      MinswapV2PoolPairContext context = poolPairResolver.resolve(order.lpAsset());
      if (context == null || !context.isCurrentUnambiguous()) {
        return Optional.empty();
      }
      MinswapV2PoolPair pair = context.poolPair().orElseThrow();
      if (!pair.lpAsset().equals(order.lpAsset())
          || !pair.poolId().equals(HEX.formatHex(order.lpAsset().assetName()))) {
        return Optional.empty();
      }

      Optional<AssetId> offerAsset = order.aToB() ? pair.assetA() : pair.assetB();
      Optional<AssetId> receiveAsset = order.aToB() ? pair.assetB() : pair.assetA();
      if (!offerValueMatches(value, coin, offerAsset, order.offerAmount())) {
        return Optional.empty();
      }
      return Optional.of(
          DexOrderIntent.directedSwapExactIn(
              Optional.of(pair.poolId()),
              amount(offerAsset, order.offerAmount()),
              amount(receiveAsset, order.minimumReceiveAmount()),
              order.aToB() ? "A_TO_B" : "B_TO_A"));
    } catch (RuntimeException e) {
      return Optional.empty();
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
    if (address == null
        || CardanoAddress.paymentCredentialHex(address).filter(POOL_CRED_HEX::equals).isEmpty()) {
      return Optional.empty();
    }
    return DexDef.super.decodePool(value, coin, inlineDatum, slot, blockNo, txId);
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), AUTHEN_POLICY); // covers MSP/MSF/MSGS + LP (one policy)
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    int numerator = DEFAULT_FEE_NUMERATOR;
    if (inlineDatum != null) {
      try {
        PlutusData d = PlutusData.decode(inlineDatum);
        if (d instanceof PlutusData.Constr c
            && c.fields().size() > FEE_FIELD_INDEX
            && c.fields().get(FEE_FIELD_INDEX) instanceof PlutusData.DataInt fee) {
          numerator = fee.value().intValueExact(); // baseFeeANumerator
        }
      } catch (RuntimeException e) {
        // malformed datum ⇒ fall back to the default fee (fail-soft, never throws into the fold)
      }
    }
    return new Fee(numerator, FEE_DENOMINATOR);
  }

  private static Optional<SwapExactInOrder> parseSwapExactInOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      if (!(PlutusData.decode(inlineDatum) instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 9
          || !(datum.fields().get(6) instanceof PlutusData.Constr step)
          || step.alternative() != 0
          || step.fields().size() != 4
          || !(step.fields().get(1) instanceof PlutusData.Constr amountOption)
          || amountOption.alternative() != 0
          || amountOption.fields().size() != 1) {
        return Optional.empty();
      }
      Optional<AssetId> lpAsset = asset(datum.fields().get(5));
      Optional<Boolean> direction = bool(step.fields().get(0));
      Optional<BigInteger> offerAmount = integer(amountOption.fields().getFirst());
      Optional<BigInteger> minReceive = integer(step.fields().get(2));
      Optional<Boolean> killable = bool(step.fields().get(3));
      Optional<BigInteger> maxBatcherFee = integer(datum.fields().get(7));
      if (lpAsset.isEmpty()
          || direction.isEmpty()
          || offerAmount.isEmpty()
          || offerAmount.get().signum() <= 0
          || minReceive.isEmpty()
          || minReceive.get().signum() <= 0
          || killable.isEmpty()
          || maxBatcherFee.isEmpty()
          || maxBatcherFee.get().signum() < 0) {
        return Optional.empty();
      }
      return Optional.of(
          new SwapExactInOrder(
              lpAsset.get(), direction.get(), offerAmount.get(), minReceive.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private boolean offerValueMatches(
      MultiAsset value, long coin, Optional<AssetId> offerAsset, BigInteger offerAmount) {
    if (offerAsset.isEmpty() && BigInteger.valueOf(coin).compareTo(offerAmount) < 0) {
      return false;
    }
    if (offerAsset.isPresent()
        && !offerAmount.equals(
            value.quantities().getOrDefault(offerAsset.get(), BigInteger.ZERO))) {
      return false;
    }
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0) {
        continue;
      }
      if (offerAsset.filter(e.getKey()::equals).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  private static DexOrderIntent.AssetAmount amount(Optional<AssetId> asset, BigInteger value) {
    return asset
        .map(a -> DexOrderIntent.AssetAmount.nativeAsset(a, value))
        .orElseGet(() -> DexOrderIntent.AssetAmount.ada(value));
  }

  private static Optional<AssetId> asset(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() != 2) {
      return Optional.empty();
    }
    if (!(c.fields().get(0) instanceof PlutusData.DataBytes policy)
        || !(c.fields().get(1) instanceof PlutusData.DataBytes name)
        || policy.bytes().length != 28
        || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(policy.bytes(), name.bytes()));
  }

  private static Optional<Boolean> bool(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || !c.fields().isEmpty()) {
      return Optional.empty();
    }
    if (c.alternative() == 0) {
      return Optional.of(false);
    }
    if (c.alternative() == 1) {
      return Optional.of(true);
    }
    return Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private record SwapExactInOrder(
      AssetId lpAsset, boolean aToB, BigInteger offerAmount, BigInteger minimumReceiveAmount) {}
}
