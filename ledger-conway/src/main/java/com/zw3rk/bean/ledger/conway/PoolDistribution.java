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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.BytesKey;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The stake-pool distribution ({@code nesPd}) — each registered pool's share of the active stake,
 * as the ledger pre-computes it for VRF leader election. The per-pool relative stakes partition the
 * active stake, so they sum to ~1.
 *
 * <p>Conway layout (verified against cardano-ledger {@code State.PoolDistr}): {@code PoolDistr = [
 * {poolId => IndividualPoolStake}, totalActiveStake ]} and {@code IndividualPoolStake = [
 * relativeStake(Rational), totalStake(Coin), vrfKeyHash ]}.
 */
public final class PoolDistribution {

  private static final HexFormat HEX = HexFormat.of();

  private final List<PoolStake> pools;
  private final long totalActiveStake;
  private final Map<String, PoolStake> byPoolIdHex;
  private final Map<BytesKey, PoolStake> byPoolIdBytes;
  private final java.util.concurrent.ConcurrentHashMap<String, Ratio> relativeStakeByPoolId =
      new java.util.concurrent.ConcurrentHashMap<>();

  public PoolDistribution(List<PoolStake> pools, long totalActiveStake) {
    this.pools = List.copyOf(pools);
    this.totalActiveStake = totalActiveStake;
    Map<String, PoolStake> index = HashMap.newHashMap(this.pools.size());
    Map<BytesKey, PoolStake> bytesIndex = HashMap.newHashMap(this.pools.size());
    for (PoolStake p : this.pools) {
      if (p.poolId != null) {
        index.putIfAbsent(HEX.formatHex(p.poolId), p);
        bytesIndex.putIfAbsent(BytesKey.of(p.poolId), p);
      }
    }
    this.byPoolIdHex = Collections.unmodifiableMap(index);
    this.byPoolIdBytes = Collections.unmodifiableMap(bytesIndex);
  }

  public List<PoolStake> pools() {
    return pools;
  }

  public long totalActiveStake() {
    return totalActiveStake;
  }

  /**
   * Look up a pool's entry by its lowercase hex pool ID in {@code O(1)} without cloning {@code
   * poolId} or formatting hex on every lookup ({@code Z-NOSYNCRATE}, {@code Z-LEADOFF}). Returns
   * {@code null} when absent.
   */
  public PoolStake poolForId(String poolIdHex) {
    return poolIdHex == null ? null : byPoolIdHex.get(poolIdHex);
  }

  /**
   * Look up a pool's entry by its raw pool-id bytes in {@code O(1)} without formatting hex. Returns
   * {@code null} when absent (or when {@code poolId} is {@code null}).
   */
  public PoolStake poolForId(byte[] poolId) {
    return poolId == null ? null : byPoolIdBytes.get(BytesKey.of(poolId));
  }

  /**
   * A pool's exact relative stake ({@code numerator/denominator}) by its lowercase hex pool ID, in
   * {@code O(1)} after the first call: the {@link Ratio} is built once per pool and cached (the
   * distribution is immutable, so the cache never goes stale). Returns {@code null} when absent (or
   * when {@code poolIdHex} is {@code null}).
   */
  public Ratio relativeStakeForId(String poolIdHex) {
    if (poolIdHex == null) {
      return null;
    }
    Ratio cached = relativeStakeByPoolId.get(poolIdHex);
    if (cached != null) {
      return cached;
    }
    PoolStake stake = byPoolIdHex.get(poolIdHex);
    if (stake == null) {
      return null;
    }
    // Exactly Ratio.of(numerator, denominator) — including a zero denominator, which the threshold
    // comparison downstream reads exactly as the freshly built ratio would.
    Ratio ratio = Ratio.of(stake.stakeNumerator(), stake.stakeDenominator());
    relativeStakeByPoolId.putIfAbsent(poolIdHex, ratio);
    return ratio;
  }

  /** The sum of the per-pool relative stakes (≈ 1.0 for a well-formed distribution). */
  public double totalRelativeStake() {
    return pools.stream().mapToDouble(PoolStake::relativeStake).sum();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PoolDistribution that
        && totalActiveStake == that.totalActiveStake
        && Objects.equals(pools, that.pools);
  }

  @Override
  public int hashCode() {
    return Objects.hash(pools, totalActiveStake);
  }

  @Override
  public String toString() {
    return "PoolDistribution[pools=" + pools + ", totalActiveStake=" + totalActiveStake + "]";
  }

  /**
   * One pool's entry: its id (28-byte cold-key hash), VRF key hash, relative active stake as an
   * exact {@code numerator/denominator}, and its absolute total stake (lovelace).
   */
  public record PoolStake(
      byte[] poolId,
      byte[] vrfKeyHash,
      long stakeNumerator,
      long stakeDenominator,
      long totalStake) {

    /** Defensively copies the hash arrays at construction and exposure. */
    public PoolStake {
      poolId = poolId == null ? null : poolId.clone();
      vrfKeyHash = vrfKeyHash == null ? null : vrfKeyHash.clone();
    }

    @Override
    public byte[] poolId() {
      return poolId == null ? null : poolId.clone();
    }

    @Override
    public byte[] vrfKeyHash() {
      return vrfKeyHash == null ? null : vrfKeyHash.clone();
    }

    /**
     * The VRF key hash array itself, without the defensive copy {@link #vrfKeyHash()} makes: for
     * read-only hot-path use (comparisons, map keys) where the caller never mutates it. The
     * canonical constructor cloned it at construction, so it is privately owned.
     */
    public byte[] vrfKeyHashReadOnly() {
      return vrfKeyHash;
    }

    public double relativeStake() {
      return stakeDenominator == 0 ? 0.0 : (double) stakeNumerator / stakeDenominator;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof PoolStake p
          && java.util.Arrays.equals(p.poolId, poolId)
          && java.util.Arrays.equals(p.vrfKeyHash, vrfKeyHash)
          && p.stakeNumerator == stakeNumerator
          && p.stakeDenominator == stakeDenominator
          && p.totalStake == totalStake;
    }

    @Override
    public int hashCode() {
      int h = java.util.Arrays.hashCode(poolId);
      h = 31 * h + java.util.Arrays.hashCode(vrfKeyHash);
      h = 31 * h + Long.hashCode(stakeNumerator);
      h = 31 * h + Long.hashCode(stakeDenominator);
      h = 31 * h + Long.hashCode(totalStake);
      return h;
    }
  }
}
