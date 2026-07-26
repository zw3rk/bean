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

/** Owner-neutral WingRiders V2 constant-product pending-order definition. */
public final class WingRidersV2OrderDef implements DexOrderDef {

  static final String REQUEST_CRED_HEX = "86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959";
  public static final long REQUEST_OIL_ADA = 2_000_000L;
  public static final long REQUEST_BATCHER_FEE_ADA = 2_000_000L;

  @Override
  public Dex dex() {
    return Dex.WINGRIDERS_V2;
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return PendingOrderAddress.hasPaymentCredential(address, REQUEST_CRED_HEX);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    try {
      Optional<RequestDatum> datum = parseRequestDatum(inlineDatum);
      if (datum.isEmpty() || datum.get().action().kind() != RequestActionKind.SWAP) {
        return Optional.empty();
      }
      RequestDatum request = datum.get();
      RequestAction action = request.action();
      AssetRef offerAsset =
          action.swapDirection() == SwapDirection.A_TO_B ? request.assetA() : request.assetB();
      AssetRef receiveAsset =
          action.swapDirection() == SwapDirection.A_TO_B ? request.assetB() : request.assetA();
      Optional<DexOrderIntent.AssetAmount> offer = offerAmount(value, coin, offerAsset);
      if (offer.isEmpty() || action.minimumReceive().signum() <= 0) {
        return Optional.empty();
      }
      DexOrderIntent.AssetAmount minimum =
          receiveAsset.isAda()
              ? DexOrderIntent.AssetAmount.ada(action.minimumReceive())
              : DexOrderIntent.AssetAmount.nativeAsset(
                  receiveAsset.asset().orElseThrow(), action.minimumReceive());
      return Optional.of(DexOrderIntent.swapExactIn(Optional.empty(), offer.get(), minimum));
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static Optional<RequestDatum> parseRequestDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PendingPlutusData data = PendingPlutusData.decode(inlineDatum);
      if (!(data instanceof PendingPlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 2
          || !(datum.fields().get(0) instanceof PendingPlutusData.Constr metadata)
          || metadata.alternative() != 0
          || metadata.fields().size() != 4) {
        return Optional.empty();
      }
      Optional<AssetPair> pair = assetPair(metadata.fields().get(3));
      Optional<RequestAction> action = requestAction(datum.fields().get(1));
      if (pair.isEmpty() || action.isEmpty() || pair.get().a().equals(pair.get().b())) {
        return Optional.empty();
      }
      return Optional.of(new RequestDatum(pair.get().a(), pair.get().b(), action.get()));
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static Optional<RequestAction> requestAction(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr action)) {
      return Optional.empty();
    }
    if (action.alternative() != 0) {
      return Optional.of(new RequestAction(RequestActionKind.NON_SWAP, null, BigInteger.ZERO));
    }
    if (action.fields().size() != 2
        || !(action.fields().get(0) instanceof PendingPlutusData.Constr directionData)) {
      return Optional.empty();
    }
    Optional<BigInteger> minimum = integer(action.fields().get(1));
    if (minimum.isEmpty() || minimum.get().signum() <= 0) {
      return Optional.empty();
    }
    SwapDirection direction =
        switch ((int) directionData.alternative()) {
          case 0 -> SwapDirection.A_TO_B;
          case 1 -> SwapDirection.B_TO_A;
          default -> null;
        };
    return direction == null
        ? Optional.empty()
        : Optional.of(new RequestAction(RequestActionKind.SWAP, direction, minimum.get()));
  }

  private static Optional<DexOrderIntent.AssetAmount> offerAmount(
      MultiAsset value, long coin, AssetRef offerAsset) {
    if (offerAsset.isAda()) {
      BigInteger offer =
          BigInteger.valueOf(coin)
              .subtract(BigInteger.valueOf(REQUEST_OIL_ADA))
              .subtract(BigInteger.valueOf(REQUEST_BATCHER_FEE_ADA));
      if (offer.signum() <= 0 || hasPositiveNativeAssets(value)) {
        return Optional.empty();
      }
      return Optional.of(DexOrderIntent.AssetAmount.ada(offer));
    }
    if (coin != REQUEST_OIL_ADA + REQUEST_BATCHER_FEE_ADA) {
      return Optional.empty();
    }
    AssetId asset = offerAsset.asset().orElseThrow();
    BigInteger offer = value.quantities().get(asset);
    if (offer == null || offer.signum() <= 0) {
      return Optional.empty();
    }
    for (Map.Entry<AssetId, BigInteger> entry : value.quantities().entrySet()) {
      if (entry.getValue().signum() > 0 && !entry.getKey().equals(asset)) {
        return Optional.empty();
      }
    }
    return Optional.of(DexOrderIntent.AssetAmount.nativeAsset(asset, offer));
  }

  private static Optional<AssetPair> assetPair(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr constructor)
        || constructor.alternative() != 0
        || constructor.fields().size() != 2) {
      return Optional.empty();
    }
    Optional<AssetRef> a = assetRef(constructor.fields().get(0));
    Optional<AssetRef> b = assetRef(constructor.fields().get(1));
    return a.isPresent() && b.isPresent()
        ? Optional.of(new AssetPair(a.get(), b.get()))
        : Optional.empty();
  }

  private static Optional<AssetRef> assetRef(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr constructor)
        || constructor.alternative() != 0
        || constructor.fields().size() != 2) {
      return Optional.empty();
    }
    Optional<byte[]> policy = bytes(constructor.fields().get(0));
    Optional<byte[]> name = bytes(constructor.fields().get(1));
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

  private static boolean hasPositiveNativeAssets(MultiAsset value) {
    return value.quantities().values().stream().anyMatch(quantity -> quantity.signum() > 0);
  }

  private static Optional<byte[]> bytes(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataBytes bytes
        ? Optional.of(bytes.bytes())
        : Optional.empty();
  }

  private static Optional<BigInteger> integer(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataInt integer
        ? Optional.of(integer.value())
        : Optional.empty();
  }

  private enum RequestActionKind {
    SWAP,
    NON_SWAP
  }

  private enum SwapDirection {
    A_TO_B,
    B_TO_A
  }

  private record RequestDatum(AssetRef assetA, AssetRef assetB, RequestAction action) {}

  private record RequestAction(
      RequestActionKind kind, SwapDirection swapDirection, BigInteger minimumReceive) {}

  private record AssetPair(AssetRef a, AssetRef b) {}

  private record AssetRef(Optional<AssetId> asset) {
    static final AssetRef ADA = new AssetRef(Optional.empty());

    boolean isAda() {
      return asset.isEmpty();
    }
  }
}
