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
package com.zw3rk.bean.consensus.leios;

import java.math.BigInteger;
import java.util.Arrays;

/**
 * One pool's active stake at an epoch boundary — the input to Leios committee selection. {@code
 * poolId} is the pool's key hash (the stable per-pool identity); {@code stake} is its active stake
 * in lovelace; {@code stakeNumerator/stakeDenominator} is its <b>relative</b> stake σ as an exact
 * rational.
 *
 * <p><b>σ orders the committee, not the lovelace total.</b> Upstream {@code getLeiosCommittee}
 * (Dijkstra, {@code Shelley/Ledger/Ledger.hs}) feeds {@code mkCommitteeEveryoneVotes} with {@code
 * individualPoolStake ips} — the ledger's <em>relative</em> stake out of {@code nesPd} — and sorts
 * on it ({@code sortOn voterWeight}, {@code LeiosDemoTypes.hs:680}). The absolute lovelace total
 * ({@code individualTotalPoolStake}) is a different quantity and ranks pools differently wherever σ
 * carries a per-pool denominator, so ordering by it can seat pools in an order the network does not
 * share.
 *
 * <p>The two-argument constructor keeps the legacy meaning by taking σ = {@code stake/1}, so
 * callers that only have an absolute stake order exactly as before.
 *
 * <p>Used by {@link LeiosCommittee#select} to order pools. See {@code
 * lode/research/leios/cip-0164.md} §4.
 */
public record PoolStake(byte[] poolId, long stake, long stakeNumerator, long stakeDenominator) {

  public PoolStake {
    poolId = poolId.clone();
    if (stake < 0) {
      throw new IllegalArgumentException("stake must be non-negative: " + stake);
    }
    if (stakeNumerator < 0) {
      throw new IllegalArgumentException("σ numerator must be non-negative: " + stakeNumerator);
    }
    if (stakeDenominator <= 0) {
      throw new IllegalArgumentException("σ denominator must be positive: " + stakeDenominator);
    }
  }

  /**
   * A pool known only by its absolute stake: σ is taken as {@code stake/1}, which orders
   * identically to the absolute stake. Prefer the four-argument form with the ledger's {@code
   * individualPoolStake} wherever the real σ is available.
   */
  public PoolStake(byte[] poolId, long stake) {
    this(poolId, stake, stake, 1L);
  }

  /**
   * Compares this pool's σ to {@code other}'s exactly, by cross-multiplication in {@link
   * BigInteger} — never in {@code double}, whose 53-bit mantissa collapses distinct σ values at
   * mainnet magnitudes and would reintroduce the ties this ordering exists to break.
   */
  public int compareRelativeStake(PoolStake other) {
    BigInteger left =
        BigInteger.valueOf(stakeNumerator).multiply(BigInteger.valueOf(other.stakeDenominator));
    BigInteger right =
        BigInteger.valueOf(other.stakeNumerator).multiply(BigInteger.valueOf(stakeDenominator));
    return left.compareTo(right);
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] poolId() {
    return poolId;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PoolStake p
        && p.stake == stake
        && p.stakeNumerator == stakeNumerator
        && p.stakeDenominator == stakeDenominator
        && Arrays.equals(p.poolId, poolId);
  }

  @Override
  public int hashCode() {
    return 31
            * (31 * (31 * Long.hashCode(stake) + Long.hashCode(stakeNumerator))
                + Long.hashCode(stakeDenominator))
        + Arrays.hashCode(poolId);
  }
}
