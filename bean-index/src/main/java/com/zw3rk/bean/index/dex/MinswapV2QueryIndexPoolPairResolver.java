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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPair;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairResolver;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves Minswap V2 pending-order LP assets from the live {@link QueryIndex} UTxO view.
 *
 * <p>This is intentionally conservative: the resolver returns current context only when exactly one
 * unspent Minswap V2 pool UTxO carries the LP asset and can be decoded with its available datum
 * context. Missing, stale, ambiguous, and unresolved hash-only states stay fail-closed so pending
 * orders remain visible without guessed intent labels.
 */
public final class MinswapV2QueryIndexPoolPairResolver implements MinswapV2PoolPairResolver {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;
  private final MinswapV2 decoder = new MinswapV2();

  public MinswapV2QueryIndexPoolPairResolver(QueryIndex index) {
    this.index = Objects.requireNonNull(index, "index");
  }

  /** Returns the current, unambiguous Minswap V2 pool pairs visible in the live UTxO view. */
  public List<MinswapV2PoolPair> currentPairs() {
    Map<String, AssetId> candidateLpAssets = new LinkedHashMap<>();
    for (Match match : index.matchesByPolicy(MinswapV2.AUTHEN_POLICY)) {
      if (!match.isUnspent() || !isPoolAddress(match)) {
        continue;
      }
      poolLpAsset(match.assets())
          .ifPresent(lp -> candidateLpAssets.putIfAbsent(HEX.formatHex(lp.assetName()), lp));
    }
    return candidateLpAssets.values().stream()
        .map(this::resolve)
        .filter(MinswapV2PoolPairContext::isCurrentUnambiguous)
        .map(context -> context.poolPair().orElseThrow())
        .sorted(Comparator.comparing(MinswapV2PoolPair::poolId))
        .toList();
  }

  @Override
  public MinswapV2PoolPairContext resolve(AssetId lpAsset) {
    Objects.requireNonNull(lpAsset, "lpAsset");
    if (!isMinswapV2LpAsset(lpAsset)) {
      return MinswapV2PoolPairContext.missing();
    }

    String poolId = HEX.formatHex(lpAsset.assetName());
    List<Match> candidates =
        index.matchesByAsset(lpAsset).stream()
            .filter(MinswapV2QueryIndexPoolPairResolver::isPoolAddress)
            .filter(match -> decoder.poolIdOf(match.assets()).filter(poolId::equals).isPresent())
            .toList();
    List<Match> unspent = candidates.stream().filter(Match::isUnspent).toList();

    if (unspent.isEmpty()) {
      return newestDecoded(candidates)
          .map(pair -> MinswapV2PoolPairContext.stale(pair))
          .orElseGet(MinswapV2PoolPairContext::missing);
    }
    if (unspent.size() > 1) {
      return MinswapV2PoolPairContext.ambiguous();
    }

    Match current = unspent.getFirst();
    if (current.datum().kind() == Match.DatumRef.Kind.HASH && resolvedDatum(current).isEmpty()) {
      return MinswapV2PoolPairContext.hashOnly();
    }
    return decode(current)
        .map(MinswapV2PoolPairContext::current)
        .orElseGet(MinswapV2PoolPairContext::missing);
  }

  private Optional<MinswapV2PoolPair> newestDecoded(List<Match> matches) {
    return matches.stream()
        .sorted(Comparator.comparing(Match::createdAt).reversed())
        .map(this::decode)
        .flatMap(Optional::stream)
        .findFirst();
  }

  private Optional<MinswapV2PoolPair> decode(Match match) {
    return decoder
        .decodePool(
            match.assets(),
            match.coin(),
            resolvedDatum(match).orElse(null),
            match.address(),
            match.createdAt().slot(),
            0L,
            match.ref().txIdHex())
        .map(
            pool ->
                new MinswapV2PoolPair(
                    pool.poolId(),
                    new AssetId(MinswapV2.AUTHEN_POLICY, HexFormat.of().parseHex(pool.poolId())),
                    pool.assetA(),
                    pool.assetB()));
  }

  private Optional<byte[]> resolvedDatum(Match match) {
    return switch (match.datum().kind()) {
      case NONE -> Optional.empty();
      case INLINE -> Optional.of(match.datum().inline());
      case HASH -> {
        byte[] hash = match.datum().hash();
        yield index.datum(hash).filter(bytes -> Arrays.equals(Blake2b.hash256(bytes), hash));
      }
    };
  }

  private static boolean isMinswapV2LpAsset(AssetId asset) {
    if (!Arrays.equals(asset.policyId(), MinswapV2.AUTHEN_POLICY)) {
      return false;
    }
    byte[] name = asset.assetName();
    return name.length > 0
        && !Arrays.equals(name, MinswapV2.MSP)
        && !Arrays.equals(name, MinswapV2.MSF)
        && !Arrays.equals(name, MinswapV2.MSGS);
  }

  private static boolean isPoolAddress(Match match) {
    return CardanoAddress.paymentCredentialHex(match.address())
        .filter(MinswapV2.POOL_CRED_HEX::equals)
        .isPresent();
  }

  private static Optional<AssetId> poolLpAsset(MultiAsset value) {
    boolean hasPoolNft = false;
    AssetId lpAsset = null;
    for (Map.Entry<AssetId, java.math.BigInteger> e : value.quantities().entrySet()) {
      AssetId asset = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(asset.policyId(), MinswapV2.AUTHEN_POLICY)) {
        continue;
      }
      if (Arrays.equals(asset.assetName(), MinswapV2.MSP)) {
        hasPoolNft = true;
      } else if (isMinswapV2LpAsset(asset)) {
        if (lpAsset != null) {
          return Optional.empty();
        }
        lpAsset = asset;
      }
    }
    return hasPoolNft && lpAsset != null ? Optional.of(lpAsset) : Optional.empty();
  }
}
