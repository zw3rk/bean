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

import com.zw3rk.bean.consensus.FixedPoint;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * The <b>Fait-Accompli</b> committee split (CIP-0164 §4; ouroboros-leios {@code
 * crypto-benchmarks.rs/src/fait_accompli.rs}). Pools are ordered by active stake descending and
 * partitioned into two groups:
 *
 * <ul>
 *   <li><b>Persistent</b> voters — the top-stake pools whose individual stake is large enough that
 *       a sampling lottery could not represent them fairly. They are committee members
 *       <em>deterministically</em>, with no per-EB lottery; a persistent voter's {@code
 *       persistent_voter_id} is its index in this descending-stake prefix.
 *   <li><b>Non-persistent</b> voters — every remaining pool. Each may vote only if its eligibility
 *       signature wins {@link LeiosSortition} against its share of the <em>non-persistent</em>
 *       stake (its stake divided by {@link Result#nonPersistentStake() rho_star}).
 * </ul>
 *
 * <p>The cutoff is the smallest 1-based index {@code i_star} for which {@code fa_test} holds; the
 * persistent prefix is the first {@code i_star - 1} pools. With {@code s[i-1]} the stake of the
 * {@code i}-th pool and {@code rho[i-1]} the suffix sum from there on,
 *
 * <pre>{@code   fa_test(i)  ≡  rho[i-1] == 0  ∨  (1 - s[i-1]/rho[i-1])² ≥ (n-i)/(n-i+1)}</pre>
 *
 * where {@code n} is the target committee size. We evaluate it exactly in {@link BigInteger} by
 * cross-multiplying (all terms non-negative):
 *
 * <pre>{@code   (rho - s)² · (n-i+1)  ≥  (n-i) · rho²}</pre>
 *
 * <p>Pure and freeze-independent: an algorithm over a stake map, not a wire format. The persistent
 * set feeds {@link EbCertifier}/{@link EbCertVerifier}'s persistent path; the non-persistent
 * fractions feed {@link LeiosSortition}. See {@code lode/research/leios/bls-vote.md} and {@code
 * lode/decisions/0020-leios-architecture.md}.
 */
public final class FaCommittee {

  private FaCommittee() {}

  /** A deterministic (persistent) committee voter and its {@code persistent_voter_id}. */
  public record Persistent(byte[] poolId, BigInteger stake, int voterId) {
    public Persistent {
      poolId = poolId.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }
  }

  /**
   * A non-persistent committee candidate: its identity, raw stake, and its share of the
   * non-persistent stake ({@code stake / rho_star}) — the {@code s} argument to {@link
   * LeiosSortition#voterCheck} / {@link LeiosSortition#isEligible}.
   */
  public record NonPersistent(byte[] poolId, BigInteger stake, FixedPoint stakeFraction) {
    public NonPersistent {
      poolId = poolId.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }
  }

  /**
   * The Fait-Accompli partition for one epoch.
   *
   * @param persistent deterministic voters, in descending-stake ({@code persistent_voter_id}) order
   * @param nonPersistent sortition candidates, in descending-stake order
   * @param nonPersistentStake {@code rho_star} — the total non-persistent stake (the denominator of
   *     every {@link NonPersistent#stakeFraction}); zero iff there are no non-persistent pools
   * @param targetSize the committee size {@code n} the split was computed for
   */
  public record Result(
      List<Persistent> persistent,
      List<NonPersistent> nonPersistent,
      BigInteger nonPersistentStake,
      int targetSize) {}

  /**
   * Compute the Fait-Accompli persistent/non-persistent partition for a target committee size.
   * {@code distribution} need not be sorted and must not contain duplicate pool ids; zero-stake
   * pools never enter either group (they can be neither a whale nor a sortition winner).
   *
   * @param distribution the epoch-boundary active-stake distribution
   * @param targetSize the committee size {@code n} (must be ≥ 1)
   */
  public static Result select(Collection<PoolStake> distribution, int targetSize) {
    if (targetSize < 1) {
      throw new IllegalArgumentException("target committee size must be ≥ 1, got " + targetSize);
    }
    // Deterministic order: stake descending, then pool id descending (unsigned) — matching the
    // reference, which sorts (stake, poolId) ascending then reverses the whole vector.
    List<PoolStake> sorted = new ArrayList<>(distribution);
    sorted.sort(
        Comparator.comparing(PoolStake::stake)
            .thenComparing(PoolStake::poolId, Arrays::compareUnsigned)
            .reversed());
    rejectDuplicates(sorted);
    // Drop zero-stake pools (they sort last; nothing past the first zero contributes).
    int active = sorted.size();
    while (active > 0 && sorted.get(active - 1).stake() == 0) {
      active--;
    }

    if (active == 0) {
      return new Result(List.of(), List.of(), BigInteger.ZERO, targetSize);
    }

    BigInteger[] s = new BigInteger[active];
    for (int j = 0; j < active; j++) {
      s[j] = BigInteger.valueOf(sorted.get(j).stake());
    }
    // rho[j] = suffix sum of stakes from index j onward (rho[0] = total active stake).
    BigInteger[] rho = new BigInteger[active];
    BigInteger running = BigInteger.ZERO;
    for (int j = active - 1; j >= 0; j--) {
      running = running.add(s[j]);
      rho[j] = running;
    }

    // i_star = smallest 1-based i with fa_test(i); if none within the active pools (only possible
    // when n exceeds the pool count), every pool is persistent (i_star = active + 1).
    int iStar = active + 1;
    int cap = Math.min(active, targetSize);
    for (int i = 1; i <= cap; i++) {
      if (faTest(s, rho, targetSize, i)) {
        iStar = i;
        break;
      }
    }
    int nPersistent = iStar - 1;

    List<Persistent> persistent = new ArrayList<>(nPersistent);
    for (int j = 0; j < nPersistent; j++) {
      persistent.add(new Persistent(sorted.get(j).poolId(), s[j], j));
    }

    List<NonPersistent> nonPersistent = new ArrayList<>(active - nPersistent);
    BigInteger rhoStar = nPersistent < active ? rho[nPersistent] : BigInteger.ZERO;
    for (int j = nPersistent; j < active; j++) {
      FixedPoint fraction = FixedPoint.ofRational(s[j], rhoStar);
      nonPersistent.add(new NonPersistent(sorted.get(j).poolId(), s[j], fraction));
    }

    return new Result(List.copyOf(persistent), List.copyOf(nonPersistent), rhoStar, targetSize);
  }

  /**
   * The Fait-Accompli cutoff predicate, exact in {@link BigInteger}: {@code (rho-s)²·(n-i+1) ≥
   * (n-i)·rho²}, i.e. {@code (1 - s[i-1]/rho[i-1])² ≥ (n-i)/(n-i+1)}, treating {@code rho[i-1] ==
   * 0} as trivially satisfied. {@code i} is 1-based.
   */
  private static boolean faTest(BigInteger[] s, BigInteger[] rho, int n, int i) {
    BigInteger r = rho[i - 1];
    if (r.signum() == 0) {
      return true;
    }
    BigInteger diff = r.subtract(s[i - 1]); // rho - s = rho·(1 - s/rho)
    BigInteger lhs = diff.multiply(diff).multiply(BigInteger.valueOf((long) n - i + 1));
    BigInteger rhs = BigInteger.valueOf((long) n - i).multiply(r.multiply(r));
    return lhs.compareTo(rhs) >= 0;
  }

  private static void rejectDuplicates(List<PoolStake> distribution) {
    List<byte[]> ids = new ArrayList<>(distribution.size());
    for (PoolStake p : distribution) {
      ids.add(p.poolId());
    }
    ids.sort(Arrays::compareUnsigned);
    for (int i = 1; i < ids.size(); i++) {
      if (Arrays.equals(ids.get(i), ids.get(i - 1))) {
        throw new IllegalArgumentException("duplicate pool id in the stake distribution");
      }
    }
  }
}
