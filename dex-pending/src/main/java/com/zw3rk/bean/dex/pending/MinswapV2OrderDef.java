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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Owner-neutral, pool-context-gated Minswap V2 pending-order definition. */
public final class MinswapV2OrderDef implements DexOrderDef {

  static final byte[] AUTHEN_POLICY =
      HexFormat.of().parseHex("f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c");
  static final String ORDER_CRED_HEX = "c3e28c36c3447315ba5a56f33da6a6ddc1770a876a8d9f0cb3a97c4c";
  private static final HexFormat HEX = HexFormat.of();

  private final MinswapV2PoolPairResolver poolPairResolver;

  public MinswapV2OrderDef() {
    this(MinswapV2PoolPairResolver.none());
  }

  public MinswapV2OrderDef(MinswapV2PoolPairResolver poolPairResolver) {
    this.poolPairResolver = Objects.requireNonNull(poolPairResolver, "poolPairResolver");
  }

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V2;
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return PendingOrderAddress.hasPaymentCredential(address, ORDER_CRED_HEX);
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
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static Optional<SwapExactInOrder> parseSwapExactInOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      if (!(PendingPlutusData.decode(inlineDatum) instanceof PendingPlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 9
          || !(datum.fields().get(6) instanceof PendingPlutusData.Constr step)
          || step.alternative() != 0
          || step.fields().size() != 4
          || !(step.fields().get(1) instanceof PendingPlutusData.Constr amountOption)
          || amountOption.alternative() != 0
          || amountOption.fields().size() != 1) {
        return Optional.empty();
      }
      Optional<AssetId> lpAsset = asset(datum.fields().get(5));
      Optional<Boolean> direction = bool(step.fields().get(0));
      Optional<BigInteger> offerAmount = integer(amountOption.fields().getFirst());
      Optional<BigInteger> minimumReceive = integer(step.fields().get(2));
      Optional<Boolean> killable = bool(step.fields().get(3));
      Optional<BigInteger> maxBatcherFee = integer(datum.fields().get(7));
      if (lpAsset.isEmpty()
          || direction.isEmpty()
          || offerAmount.isEmpty()
          || offerAmount.get().signum() <= 0
          || minimumReceive.isEmpty()
          || minimumReceive.get().signum() <= 0
          || killable.isEmpty()
          || maxBatcherFee.isEmpty()
          || maxBatcherFee.get().signum() < 0) {
        return Optional.empty();
      }
      return Optional.of(
          new SwapExactInOrder(
              lpAsset.get(), direction.get(), offerAmount.get(), minimumReceive.get()));
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static boolean offerValueMatches(
      MultiAsset value, long coin, Optional<AssetId> offerAsset, BigInteger offerAmount) {
    if (offerAsset.isEmpty() && BigInteger.valueOf(coin).compareTo(offerAmount) < 0) {
      return false;
    }
    if (offerAsset.isPresent()
        && !offerAmount.equals(
            value.quantities().getOrDefault(offerAsset.get(), BigInteger.ZERO))) {
      return false;
    }
    for (Map.Entry<AssetId, BigInteger> entry : value.quantities().entrySet()) {
      if (entry.getValue().signum() > 0 && offerAsset.filter(entry.getKey()::equals).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  private static DexOrderIntent.AssetAmount amount(Optional<AssetId> asset, BigInteger value) {
    return asset
        .map(id -> DexOrderIntent.AssetAmount.nativeAsset(id, value))
        .orElseGet(() -> DexOrderIntent.AssetAmount.ada(value));
  }

  private static Optional<AssetId> asset(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr constructor)
        || constructor.alternative() != 0
        || constructor.fields().size() != 2
        || !(constructor.fields().get(0) instanceof PendingPlutusData.DataBytes policy)
        || !(constructor.fields().get(1) instanceof PendingPlutusData.DataBytes name)
        || policy.bytes().length != 28
        || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(policy.bytes(), name.bytes()));
  }

  private static Optional<Boolean> bool(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr constructor)
        || !constructor.fields().isEmpty()) {
      return Optional.empty();
    }
    return switch ((int) constructor.alternative()) {
      case 0 -> Optional.of(false);
      case 1 -> Optional.of(true);
      default -> Optional.empty();
    };
  }

  private static Optional<BigInteger> integer(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataInt integer
        ? Optional.of(integer.value())
        : Optional.empty();
  }

  private record SwapExactInOrder(
      AssetId lpAsset, boolean aToB, BigInteger offerAmount, BigInteger minimumReceiveAmount) {}
}
