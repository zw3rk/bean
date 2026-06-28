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
 * Local-only Splash current CFMM datum parser for pinned fixture readiness.
 *
 * <p>This is intentionally not a {@link DexDef}: current Splash accounting needs more model work
 * before public pool/trade rows can be registered safely.
 */
final class SplashCfmmDatumDecoder {

  private static final int HASH_BYTES = 28;

  Optional<SplashCfmmDatum> decode(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr top) || top.alternative() != 0) {
        return Optional.empty();
      }
      return switch (top.fields().size()) {
        case 11 -> decodeV5(top);
        case 15 -> decodeV6(top);
        default -> Optional.empty();
      };
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<SplashCfmmDatum> decodeV5(PlutusData.Constr top) {
    Optional<CommonFields> common = commonFields(top);
    Optional<BigInteger> treasuryFee = integer(top.fields().get(5));
    Optional<BigInteger> treasuryX = integer(top.fields().get(6));
    Optional<BigInteger> treasuryY = integer(top.fields().get(7));
    Optional<byte[]> stakingCredential = stakingCredential(top.fields().get(8));
    Optional<BigInteger> poolLqBound = integer(top.fields().get(9));
    Optional<byte[]> tailBytes = bytes(top.fields().get(10));
    if (common.isEmpty()
        || treasuryFee.isEmpty()
        || treasuryX.isEmpty()
        || treasuryY.isEmpty()
        || stakingCredential.isEmpty()
        || poolLqBound.isEmpty()
        || tailBytes.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new SplashCfmmDatum(
            "v5",
            common.get().poolNft(),
            common.get().assetX(),
            common.get().assetY(),
            common.get().lqToken(),
            common.get().poolFeeNumerator(),
            treasuryFee.get(),
            treasuryX.get(),
            treasuryY.get(),
            BigInteger.ZERO,
            BigInteger.ZERO,
            BigInteger.ZERO,
            stakingCredential.get(),
            tailBytes.get(),
            new byte[0],
            BigInteger.ZERO,
            poolLqBound.get()));
  }

  private static Optional<SplashCfmmDatum> decodeV6(PlutusData.Constr top) {
    Optional<CommonFields> common = commonFields(top);
    Optional<BigInteger> treasuryFee = integer(top.fields().get(5));
    Optional<BigInteger> royaltyFee = integer(top.fields().get(6));
    Optional<BigInteger> treasuryX = integer(top.fields().get(7));
    Optional<BigInteger> treasuryY = integer(top.fields().get(8));
    Optional<BigInteger> royaltyX = integer(top.fields().get(9));
    Optional<BigInteger> royaltyY = integer(top.fields().get(10));
    Optional<byte[]> stakingCredential = stakingCredential(top.fields().get(11));
    Optional<byte[]> tailBytes = bytes(top.fields().get(12));
    Optional<byte[]> royaltyPk = bytes(top.fields().get(13));
    Optional<BigInteger> royaltyNonce = integer(top.fields().get(14));
    if (common.isEmpty()
        || treasuryFee.isEmpty()
        || royaltyFee.isEmpty()
        || treasuryX.isEmpty()
        || treasuryY.isEmpty()
        || royaltyX.isEmpty()
        || royaltyY.isEmpty()
        || stakingCredential.isEmpty()
        || tailBytes.isEmpty()
        || royaltyPk.isEmpty()
        || royaltyNonce.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new SplashCfmmDatum(
            "v6",
            common.get().poolNft(),
            common.get().assetX(),
            common.get().assetY(),
            common.get().lqToken(),
            common.get().poolFeeNumerator(),
            treasuryFee.get(),
            treasuryX.get(),
            treasuryY.get(),
            royaltyFee.get(),
            royaltyX.get(),
            royaltyY.get(),
            stakingCredential.get(),
            tailBytes.get(),
            royaltyPk.get(),
            royaltyNonce.get(),
            BigInteger.ZERO));
  }

  private static Optional<CommonFields> commonFields(PlutusData.Constr top) {
    Optional<AssetRef> poolNft = assetRef(top.fields().get(0));
    Optional<AssetRef> assetX = assetRef(top.fields().get(1));
    Optional<AssetRef> assetY = assetRef(top.fields().get(2));
    Optional<AssetRef> lqToken = assetRef(top.fields().get(3));
    Optional<BigInteger> poolFeeNumerator = integer(top.fields().get(4));
    if (poolNft.isEmpty()
        || poolNft.get().isAda()
        || assetX.isEmpty()
        || assetY.isEmpty()
        || lqToken.isEmpty()
        || lqToken.get().isAda()
        || poolFeeNumerator.isEmpty()
        || poolFeeNumerator.get().signum() < 0) {
      return Optional.empty();
    }
    return Optional.of(
        new CommonFields(
            poolNft.get(), assetX.get(), assetY.get(), lqToken.get(), poolFeeNumerator.get()));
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

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private record CommonFields(
      AssetRef poolNft,
      AssetRef assetX,
      AssetRef assetY,
      AssetRef lqToken,
      BigInteger poolFeeNumerator) {}

  record SplashCfmmDatum(
      String version,
      AssetRef poolNft,
      AssetRef assetX,
      AssetRef assetY,
      AssetRef lqToken,
      BigInteger poolFeeNumerator,
      BigInteger treasuryFee,
      BigInteger treasuryX,
      BigInteger treasuryY,
      BigInteger royaltyFee,
      BigInteger royaltyX,
      BigInteger royaltyY,
      byte[] stakingCredential,
      byte[] tailBytes,
      byte[] royaltyPk,
      BigInteger royaltyNonce,
      BigInteger poolLqBound) {
    SplashCfmmDatum {
      stakingCredential = stakingCredential.clone();
      tailBytes = tailBytes.clone();
      royaltyPk = royaltyPk.clone();
    }

    @Override
    public byte[] stakingCredential() {
      return stakingCredential.clone();
    }

    @Override
    public byte[] tailBytes() {
      return tailBytes.clone();
    }

    @Override
    public byte[] royaltyPk() {
      return royaltyPk.clone();
    }
  }

  record AssetRef(Optional<AssetId> asset) {
    static final AssetRef ADA = new AssetRef(Optional.empty());

    boolean isAda() {
      return asset.isEmpty();
    }
  }
}
