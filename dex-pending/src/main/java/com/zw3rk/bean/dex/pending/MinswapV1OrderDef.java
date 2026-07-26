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
import java.util.Map;
import java.util.Optional;

/** Owner-neutral Minswap V1 pending-order definition. */
public final class MinswapV1OrderDef implements DexOrderDef {

  static final String ORDER_CRED_HEX = "a65ca58a4e9c755fa830173d2a5caed458ac0c73f97db7faae2e7e3b";

  @Override
  public Dex dex() {
    return Dex.MINSWAP_V1;
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return PendingOrderAddress.hasPaymentCredential(address, ORDER_CRED_HEX);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PendingPlutusData data = PendingPlutusData.decode(inlineDatum);
      if (!(data instanceof PendingPlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 6
          || !(datum.fields().get(3) instanceof PendingPlutusData.Constr step)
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
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static Optional<DexOrderIntent.AssetAmount> orderOffer(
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
    for (Map.Entry<AssetId, BigInteger> entry : value.quantities().entrySet()) {
      if (entry.getValue().signum() <= 0
          || desiredAsset.filter(entry.getKey()::equals).isPresent()) {
        continue;
      }
      if (offer.isPresent()) {
        return Optional.empty();
      }
      offer = Optional.of(DexOrderIntent.AssetAmount.nativeAsset(entry.getKey(), entry.getValue()));
    }
    return offer;
  }

  private static Optional<DexOrderIntent.AssetAmount> orderAsset(
      PendingPlutusData data, Optional<BigInteger> amount) {
    if (amount.isEmpty() || amount.get().signum() <= 0) {
      return Optional.empty();
    }
    Optional<AssetId> asset = asset(data);
    if (asset.isEmpty()) {
      return isAda(data)
          ? Optional.of(DexOrderIntent.AssetAmount.ada(amount.get()))
          : Optional.empty();
    }
    return Optional.of(DexOrderIntent.AssetAmount.nativeAsset(asset.get(), amount.get()));
  }

  private static boolean isAda(PendingPlutusData data) {
    return data instanceof PendingPlutusData.Constr constructor
        && constructor.alternative() == 0
        && constructor.fields().size() == 2
        && constructor.fields().get(0) instanceof PendingPlutusData.DataBytes policy
        && constructor.fields().get(1) instanceof PendingPlutusData.DataBytes name
        && policy.bytes().length == 0
        && name.bytes().length == 0;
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

  private static Optional<BigInteger> integer(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataInt integer
        ? Optional.of(integer.value())
        : Optional.empty();
  }
}
