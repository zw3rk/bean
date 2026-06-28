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

import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Optional;

/**
 * Local-only Splash/Spectrum weighted v2 datum parser for pinned fixture readiness.
 *
 * <p>This is intentionally not a {@link DexDef}: weighted-pool accounting needs an explicit
 * pool/trade model before public rows can be registered safely.
 */
final class SplashWeightedDatumDecoder {

  private static final int HASH_BYTES = 28;
  private static final BigInteger WEIGHTED_V2_X_WEIGHT = BigInteger.ONE;
  private static final BigInteger WEIGHTED_V2_Y_WEIGHT = BigInteger.valueOf(4);
  private static final BigInteger FEE_DENOMINATOR = BigInteger.valueOf(100_000);

  Optional<SplashWeightedDatum> decode(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr top)
          || top.alternative() != 0
          || top.fields().size() != 10) {
        return Optional.empty();
      }
      return decodeV2(top);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<SplashWeightedDatum> decodeV2(PlutusData.Constr top) {
    Optional<AssetRef> poolNft = assetRef(top.fields().get(0));
    Optional<AssetRef> assetX = assetRef(top.fields().get(1));
    Optional<AssetRef> assetY = assetRef(top.fields().get(2));
    Optional<AssetRef> lqToken = assetRef(top.fields().get(3));
    Optional<BigInteger> poolFeeNumerator = nonNegativeInteger(top.fields().get(4));
    Optional<BigInteger> treasuryFee = nonNegativeInteger(top.fields().get(5));
    Optional<BigInteger> treasuryX = nonNegativeInteger(top.fields().get(6));
    Optional<BigInteger> treasuryY = nonNegativeInteger(top.fields().get(7));
    Optional<byte[]> stakingCredential = stakingCredential(top.fields().get(8));
    Optional<byte[]> tailBytes = bytes(top.fields().get(9));

    if (poolNft.isEmpty()
        || poolNft.get().isAda()
        || assetX.isEmpty()
        || assetY.isEmpty()
        || lqToken.isEmpty()
        || lqToken.get().isAda()
        || poolFeeNumerator.isEmpty()
        || treasuryFee.isEmpty()
        || treasuryX.isEmpty()
        || treasuryY.isEmpty()
        || stakingCredential.isEmpty()
        || tailBytes.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        new SplashWeightedDatum(
            "v2",
            poolNft.get(),
            assetX.get(),
            assetY.get(),
            lqToken.get(),
            WEIGHTED_V2_X_WEIGHT,
            WEIGHTED_V2_Y_WEIGHT,
            poolFeeNumerator.get(),
            FEE_DENOMINATOR,
            treasuryFee.get(),
            treasuryX.get(),
            treasuryY.get(),
            stakingCredential.get(),
            tailBytes.get()));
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
    if (policy.get().length != HASH_BYTES || name.get().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetRef(Optional.of(new AssetId(policy.get(), name.get()))));
  }

  private static Optional<byte[]> stakingCredential(PlutusData data) {
    if (!(data instanceof PlutusData.DataList list) || list.items().size() != 1) {
      return Optional.empty();
    }
    if (!(list.items().getFirst() instanceof PlutusData.Constr outer)
        || outer.alternative() != 0
        || outer.fields().size() != 1) {
      return Optional.empty();
    }
    if (!(outer.fields().getFirst() instanceof PlutusData.Constr inner)
        || inner.alternative() != 1
        || inner.fields().size() != 1) {
      return Optional.empty();
    }
    Optional<byte[]> credential = bytes(inner.fields().getFirst());
    return credential.filter(bytes -> bytes.length == HASH_BYTES);
  }

  private static Optional<byte[]> bytes(PlutusData data) {
    return data instanceof PlutusData.DataBytes b ? Optional.of(b.bytes()) : Optional.empty();
  }

  private static Optional<BigInteger> nonNegativeInteger(PlutusData data) {
    if (!(data instanceof PlutusData.DataInt i) || i.value().signum() < 0) {
      return Optional.empty();
    }
    return Optional.of(i.value());
  }

  record SplashWeightedDatum(
      String version,
      AssetRef poolNft,
      AssetRef assetX,
      AssetRef assetY,
      AssetRef lqToken,
      BigInteger xWeight,
      BigInteger yWeight,
      BigInteger poolFeeNumerator,
      BigInteger poolFeeDenominator,
      BigInteger treasuryFee,
      BigInteger treasuryX,
      BigInteger treasuryY,
      byte[] stakingCredential,
      byte[] tailBytes) {
    SplashWeightedDatum {
      stakingCredential = stakingCredential.clone();
      tailBytes = tailBytes.clone();
    }

    @Override
    public byte[] stakingCredential() {
      return stakingCredential.clone();
    }

    @Override
    public byte[] tailBytes() {
      return tailBytes.clone();
    }
  }

  record AssetRef(Optional<AssetId> asset) {
    static final AssetRef ADA = new AssetRef(Optional.empty());

    boolean isAda() {
      return asset.isEmpty();
    }
  }
}
