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

import java.util.List;

/**
 * The stake-pool distribution ({@code nesPd}) — each registered pool's share of the active stake,
 * as the ledger pre-computes it for VRF leader election. The per-pool relative stakes partition the
 * active stake, so they sum to ~1.
 *
 * <p>Conway layout (verified against cardano-ledger {@code State.PoolDistr}): {@code PoolDistr = [
 * {poolId => IndividualPoolStake}, totalActiveStake ]} and {@code IndividualPoolStake = [
 * relativeStake(Rational), totalStake(Coin), vrfKeyHash ]}.
 */
public record PoolDistribution(List<PoolStake> pools, long totalActiveStake) {

  public PoolDistribution {
    pools = List.copyOf(pools);
  }

  /** The sum of the per-pool relative stakes (≈ 1.0 for a well-formed distribution). */
  public double totalRelativeStake() {
    return pools.stream().mapToDouble(PoolStake::relativeStake).sum();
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
