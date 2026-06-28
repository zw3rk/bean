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
import java.util.Optional;

/**
 * WingRiders V2 constant-product decoder.
 *
 * <p>The public WingRiders V2 surface still uses the compact V1 serializer datum shape for
 * constant-product pools and requests. Stableswap uses a different validity policy and request hash
 * and is intentionally left unregistered until the analytics model can represent stableswap math.
 */
public final class WingRidersV2 implements DexDef {

  static final byte[] LIQUIDITY_POLICY =
      HexFormat.of().parseHex("026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570");
  static final byte[] VALIDITY_TOKEN_NAME = HexFormat.of().parseHex("4c");
  static final String POOL_CRED_HEX =
      "e6c90a5923713af5786963dee0fdffd830ca7e0c86a041d9e5833e91";
  static final String REQUEST_CRED_HEX =
      "86ae9eebd8b97944a45201e4aec1330a72291af2d071644bba015959";

  public static final int SWAP_FEE_NUMERATOR = 35;
  public static final int FEE_DENOMINATOR = 10_000;
  public static final long REQUEST_OIL_ADA = 2_000_000L;
  public static final long REQUEST_BATCHER_FEE_ADA = 2_000_000L;

  @Override
  public Dex dex() {
    return Dex.WINGRIDERS_V2;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    boolean hasValidityToken = false;
    String lpTokenName = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId asset = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(asset.policyId(), LIQUIDITY_POLICY)) {
        continue;
      }
      byte[] name = asset.assetName();
      if (Arrays.equals(name, VALIDITY_TOKEN_NAME)) {
        if (!BigInteger.ONE.equals(e.getValue())) {
          return Optional.empty();
        }
        hasValidityToken = true;
        continue;
      }
      String candidate = HexFormat.of().formatHex(name);
      if (lpTokenName != null && !lpTokenName.equals(candidate)) {
        return Optional.empty();
      }
      lpTokenName = candidate;
    }
    return hasValidityToken && lpTokenName != null ? Optional.of(lpTokenName) : Optional.empty();
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return CardanoAddress.paymentCredentialHex(address).map(REQUEST_CRED_HEX::equals).orElse(false);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    try {
      Optional<RequestDatum> datum = parseRequestDatum(inlineDatum);
      if (datum.isEmpty() || datum.get().action().kind() != RequestActionKind.SWAP) {
        return Optional.empty();
      }
      RequestDatum d = datum.get();
      RequestAction action = d.action();
      AssetRef offerAsset =
          action.swapDirection() == SwapDirection.A_TO_B ? d.assetA() : d.assetB();
      AssetRef receiveAsset =
          action.swapDirection() == SwapDirection.A_TO_B ? d.assetB() : d.assetA();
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
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), LIQUIDITY_POLICY);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return new Fee(SWAP_FEE_NUMERATOR, FEE_DENOMINATOR);
  }

  @Override
  public Optional<PoolState> decodePool(
      MultiAsset value, long coin, byte[] inlineDatum, long slot, long blockNo, String txId) {
    Optional<String> poolId = poolIdOf(value);
    if (poolId.isEmpty()) {
      return Optional.empty();
    }
    Optional<PoolDatum> datum = parsePoolDatum(inlineDatum);
    if (datum.isEmpty()
        || !Arrays.equals(datum.get().requestScriptHash(), requestCredentialHash())
        || datum.get().assetA().equals(datum.get().assetB())
        || !valueMatchesDatumAssets(value, datum.get().assetA(), datum.get().assetB())) {
      return Optional.empty();
    }
    Optional<BigInteger> reserveA = reserve(value, coin, datum.get().assetA(), datum.get().treasuryA());
    Optional<BigInteger> reserveB = reserve(value, coin, datum.get().assetB(), datum.get().treasuryB());
    if (reserveA.isEmpty() || reserveB.isEmpty()) {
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
            SWAP_FEE_NUMERATOR,
            FEE_DENOMINATOR,
            slot,
            blockNo,
            txId));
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
    return decodePool(value, coin, inlineDatum, slot, blockNo, txId);
  }

  private static boolean isPoolAddress(byte[] address) {
    return address != null
        && CardanoAddress.paymentCredentialHex(address).map(POOL_CRED_HEX::equals).orElse(false);
  }

  private static Optional<PoolDatum> parsePoolDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 2
          || !(datum.fields().get(1) instanceof PlutusData.Constr state)
          || state.alternative() != 0
          || state.fields().size() != 4) {
        return Optional.empty();
      }
      Optional<byte[]> requestHash = bytes(datum.fields().get(0));
      Optional<AssetPair> pair = assetPair(state.fields().get(0));
      Optional<BigInteger> lastInteracted = integer(state.fields().get(1));
      Optional<BigInteger> treasuryA = integer(state.fields().get(2));
      Optional<BigInteger> treasuryB = integer(state.fields().get(3));
      if (requestHash.isEmpty()
          || requestHash.get().length != 28
          || pair.isEmpty()
          || lastInteracted.isEmpty()
          || treasuryA.isEmpty()
          || treasuryB.isEmpty()
          || lastInteracted.get().signum() < 0
          || treasuryA.get().signum() < 0
          || treasuryB.get().signum() < 0) {
        return Optional.empty();
      }
      return Optional.of(
          new PoolDatum(
              requestHash.get(), pair.get().a(), pair.get().b(), treasuryA.get(), treasuryB.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<RequestDatum> parseRequestDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 2
          || !(datum.fields().get(0) instanceof PlutusData.Constr metadata)
          || metadata.alternative() != 0
          || metadata.fields().size() != 4) {
        return Optional.empty();
      }
      Optional<AssetPair> pair = assetPair(metadata.fields().get(3));
      Optional<RequestAction> action = requestAction(datum.fields().get(1));
      if (pair.isEmpty() || action.isEmpty()) {
        return Optional.empty();
      }
      if (pair.get().a().equals(pair.get().b())) {
        return Optional.empty();
      }
      return Optional.of(new RequestDatum(pair.get().a(), pair.get().b(), action.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<RequestAction> requestAction(PlutusData data) {
    if (!(data instanceof PlutusData.Constr action)) {
      return Optional.empty();
    }
    if (action.alternative() != 0) {
      return Optional.of(new RequestAction(RequestActionKind.NON_SWAP, null, BigInteger.ZERO));
    }
    if (action.fields().size() != 2 || !(action.fields().get(0) instanceof PlutusData.Constr dir)) {
      return Optional.empty();
    }
    Optional<BigInteger> min = integer(action.fields().get(1));
    if (min.isEmpty() || min.get().signum() <= 0) {
      return Optional.empty();
    }
    SwapDirection direction =
        switch ((int) dir.alternative()) {
          case 0 -> SwapDirection.A_TO_B;
          case 1 -> SwapDirection.B_TO_A;
          default -> null;
        };
    return direction == null
        ? Optional.empty()
        : Optional.of(new RequestAction(RequestActionKind.SWAP, direction, min.get()));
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
    BigInteger offer = value.quantities().get(offerAsset.asset().orElseThrow());
    if (offer == null || offer.signum() <= 0) {
      return Optional.empty();
    }
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() > 0 && !e.getKey().equals(offerAsset.asset().orElseThrow())) {
        return Optional.empty();
      }
    }
    return Optional.of(DexOrderIntent.AssetAmount.nativeAsset(offerAsset.asset().orElseThrow(), offer));
  }

  private boolean valueMatchesDatumAssets(MultiAsset value, AssetRef a, AssetRef b) {
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0 || isSystemAsset(e.getKey())) {
        continue;
      }
      if (!a.matches(e.getKey()) && !b.matches(e.getKey())) {
        return false;
      }
    }
    return true;
  }

  private static Optional<BigInteger> reserve(
      MultiAsset value, long coin, AssetRef asset, BigInteger treasury) {
    BigInteger full;
    if (asset.isAda()) {
      full = BigInteger.valueOf(coin);
    } else {
      full = value.quantities().get(asset.asset().orElseThrow());
      if (full == null) {
        return Optional.empty();
      }
    }
    BigInteger reserve = full.subtract(treasury);
    return reserve.signum() > 0 ? Optional.of(reserve) : Optional.empty();
  }

  private static Optional<AssetPair> assetPair(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() != 2) {
      return Optional.empty();
    }
    Optional<AssetRef> a = assetRef(c.fields().get(0));
    Optional<AssetRef> b = assetRef(c.fields().get(1));
    return a.isPresent() && b.isPresent() ? Optional.of(new AssetPair(a.get(), b.get())) : Optional.empty();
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

  private static boolean hasPositiveNativeAssets(MultiAsset value) {
    return value.quantities().values().stream().anyMatch(q -> q.signum() > 0);
  }

  private static Optional<byte[]> bytes(PlutusData data) {
    return data instanceof PlutusData.DataBytes b ? Optional.of(b.bytes()) : Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private static byte[] requestCredentialHash() {
    return HexFormat.of().parseHex(REQUEST_CRED_HEX);
  }

  private enum RequestActionKind {
    SWAP,
    NON_SWAP
  }

  private enum SwapDirection {
    A_TO_B,
    B_TO_A
  }

  private record PoolDatum(
      byte[] requestScriptHash,
      AssetRef assetA,
      AssetRef assetB,
      BigInteger treasuryA,
      BigInteger treasuryB) {
    private PoolDatum {
      requestScriptHash = requestScriptHash.clone();
    }

    @Override
    public byte[] requestScriptHash() {
      return requestScriptHash.clone();
    }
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

    boolean matches(AssetId other) {
      return asset.filter(a -> a.equals(other)).isPresent();
    }
  }
}
