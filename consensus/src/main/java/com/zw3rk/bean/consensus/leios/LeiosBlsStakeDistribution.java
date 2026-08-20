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

import java.util.List;

/**
 * One epoch's Leios committee input: the per-pool {@link LeiosBlsStake} entries <b>together with the
 * ledger's own total active stake</b>, which is the quorum denominator and is not derivable from the
 * entries.
 *
 * <h2>Why the total has to travel separately</h2>
 *
 * {@code StakeSnapshots.distributionOf} sums {@code totalActiveStake} over EVERY pool in the frozen
 * snapshot ({@code StakeSnapshots.java:135}) and only <em>then</em> drops the pools that hold no VRF
 * key at the freeze ({@code :141}, {@code if (vrf == null) continue;}) — mirroring cardano-ledger's
 * {@code calculatePoolDistr'}, which computes the total before applying its filter. So
 * <b>Σ(entries.stake()) ≤ totalActiveStake, with strict inequality whenever any pool was filtered
 * out</b>, which is the ordinary production shape.
 *
 * <p>Rebuilding the denominator by summing the entries therefore produces one that is too SMALL, and
 * that errs in the dangerous direction: {@link LeiosVoteTally} divides by {@link
 * LeiosCommittee#totalActiveStake()} for an exact τ comparison, so a small denominator INFLATES
 * bean's signed-stake fraction. bean then judges a quorum reached where the network judges it not,
 * assembles a certificate on that basis, and peers reject the block carrying it. Signed 300 is ≥ 3/4
 * of 399 and is not ≥ 3/4 of 401.
 *
 * <p><b>The total is also not recoverable from σ.</b> {@code StakingQueryCodec.encodePoolDistr}
 * GCD-reduces each {@code sigmaNumerator/sigmaDenominator}, so 250/400 and 50/400 arrive as 5/8 and
 * 1/8: the denominators can agree on 8 while the real total is 400. Reading the denominator back out
 * of a reduced rational was tried and reverted as unsound. The only authority is {@code
 * PoolDistribution.totalActiveStake()}, carried here verbatim by {@link LeiosBlsStakeLoader#join}.
 *
 * @param entries one entry per pool the distribution lists, in the distribution's own order (order
 *     is irrelevant to the result — {@link LeiosSeatCommittee#select} imposes its own)
 * @param totalActiveStake the ledger's published total active stake — the quorum denominator
 */
public record LeiosBlsStakeDistribution(List<LeiosBlsStake> entries, long totalActiveStake) {

  /**
   * {@code Σ(entries.stake()) ≤ totalActiveStake} is the invariant, and only that direction.
   *
   * <p>A shortfall is not an error — it is the production case above, and the whole reason this
   * record exists. An <em>excess</em> is a malformed distribution: no ledger computation can seat
   * more stake than it counted, so it means the entries and the total came from different states,
   * and a denominator smaller than its own numerators would certify anything. Rejected at
   * construction rather than carried into the tally, where it would be invisible.
   */
  public LeiosBlsStakeDistribution {
    entries = List.copyOf(entries); // defensive; also rejects a null element
    if (totalActiveStake < 0) {
      throw new IllegalArgumentException(
          "total active stake must be non-negative: " + totalActiveStake);
    }
    long sum = 0;
    for (LeiosBlsStake e : entries) {
      sum = Math.addExact(sum, e.stake());
    }
    if (sum > totalActiveStake) {
      throw new IllegalArgumentException(
          "the listed pools' stake ("
              + sum
              + ") exceeds the distribution's total active stake ("
              + totalActiveStake
              + "): the entries and the total are from different ledger states");
    }
  }

  /** Whether the join produced nothing — the fail-closed case, never a benign "no pools". */
  public boolean isEmpty() {
    return entries.isEmpty();
  }

  /** How many pools the distribution lists (NOT how many hold a seat). */
  public int size() {
    return entries.size();
  }

  /**
   * A distribution whose total is Σ over the entries — <b>test fixtures only</b>, where there is no
   * ledger to publish a total.
   *
   * <p>Deliberately named, deliberately not an overload of the canonical constructor and
   * deliberately not offered to production code: summing the listed pools is precisely the defect
   * this type exists to prevent, and a convenient unnamed API for it would reintroduce it the first
   * time a caller had a list and no total to hand.
   */
  public static LeiosBlsStakeDistribution withSummedTotalForTesting(List<LeiosBlsStake> entries) {
    long sum = 0;
    for (LeiosBlsStake e : entries) {
      sum = Math.addExact(sum, e.stake());
    }
    return new LeiosBlsStakeDistribution(entries, sum);
  }
}
