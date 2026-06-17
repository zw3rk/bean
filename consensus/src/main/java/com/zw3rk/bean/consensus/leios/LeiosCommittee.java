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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The Leios voting committee for an epoch — selected by <b>Fait-Accompli</b> stake truncation
 * (CIP-0164 §4): pools are ordered by active stake descending and taken, in order, until their
 * cumulative stake first reaches the coverage target {@code σ_c}. That truncated set is the
 * committee; every member may vote on every EB in the epoch, and a member's {@code voter_id} is its
 * index in the descending-stake order. There is <b>no per-EB lottery</b> — selection is
 * deterministic from the epoch-boundary stake distribution.
 *
 * <p>The committee is the basis for verifying a {@link
 * com.zw3rk.bean.network.protocols.leios.LeiosCertificate}: each signer index must be a
 * member (bounds), and the signers' cumulative stake must meet the quorum threshold {@code τ} of
 * the <em>total active</em> stake (not the committee stake) — see {@link #reachesQuorum}.
 *
 * <p>Pure and freeze-independent: this is an algorithm over a stake map, not a wire format. See
 * {@code lode/plan/leios-implementation.md} (M8.0/M8.1/M8.3) and {@code
 * lode/decisions/0018-leios-architecture.md}.
 */
public final class LeiosCommittee {

  /** One committee member: its pool identity, its active stake, and its {@code voter_id}. */
  public record Member(byte[] poolId, long stake, int voterId) {
    public Member {
      poolId = poolId.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Member m
          && m.stake == stake
          && m.voterId == voterId
          && Arrays.equals(m.poolId, poolId);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * Long.hashCode(stake) + voterId) + Arrays.hashCode(poolId);
    }
  }

  private final List<Member> members;
  private final long totalActiveStake;
  private final long committeeStake;

  private LeiosCommittee(List<Member> members, long totalActiveStake, long committeeStake) {
    this.members = members;
    this.totalActiveStake = totalActiveStake;
    this.committeeStake = committeeStake;
  }

  /**
   * Select the committee covering at least the fraction {@code sigmaNum/sigmaDen} of total active
   * stake. {@code distribution} need not be sorted and must not contain duplicate pool ids; pools
   * with zero stake never enter the committee. The coverage fraction must lie in {@code (0, 1]}.
   */
  public static LeiosCommittee select(
      Collection<PoolStake> distribution, long sigmaNum, long sigmaDen) {
    if (sigmaDen <= 0 || sigmaNum <= 0 || sigmaNum > sigmaDen) {
      throw new IllegalArgumentException(
          "committee coverage σ_c must be in (0,1], got " + sigmaNum + "/" + sigmaDen);
    }
    // Deterministic order: stake descending, then pool id ascending (unsigned) as the tie-break.
    List<PoolStake> sorted = new ArrayList<>(distribution);
    sorted.sort(
        Comparator.comparingLong(PoolStake::stake)
            .reversed()
            .thenComparing(PoolStake::poolId, Arrays::compareUnsigned));

    long total = 0;
    for (PoolStake p : sorted) {
      total = Math.addExact(total, p.stake());
    }
    rejectDuplicates(sorted);

    List<Member> committee = new ArrayList<>();
    long cumulative = 0;
    if (total > 0) {
      for (PoolStake p : sorted) {
        if (p.stake() == 0) {
          break; // sorted descending: nothing past here contributes stake
        }
        committee.add(new Member(p.poolId(), p.stake(), committee.size()));
        cumulative += p.stake();
        if (atLeastRatio(cumulative, total, sigmaNum, sigmaDen)) {
          break;
        }
      }
    }
    return new LeiosCommittee(List.copyOf(committee), total, cumulative);
  }

  /** The committee members, in descending-stake (voter_id) order. */
  public List<Member> members() {
    return members;
  }

  /** Committee size — the {@code N} the certificate bitfield is sized for. */
  public int size() {
    return members.size();
  }

  /** Total active stake of the whole distribution (the quorum denominator). */
  public long totalActiveStake() {
    return totalActiveStake;
  }

  /** Cumulative stake covered by the committee (≥ σ_c · total when any stake exists). */
  public long committeeStake() {
    return committeeStake;
  }

  /** The {@code voter_id} of a pool, if it is on the committee. */
  public OptionalInt voterId(byte[] poolId) {
    for (Member m : members) {
      if (Arrays.equals(m.poolId, poolId)) {
        return OptionalInt.of(m.voterId);
      }
    }
    return OptionalInt.empty();
  }

  /** The member at a given {@code voter_id}, if in range. */
  public Optional<Member> member(int voterId) {
    return (voterId >= 0 && voterId < members.size())
        ? Optional.of(members.get(voterId))
        : Optional.empty();
  }

  /** Whether every given index is a committee member. */
  public boolean allMembers(Collection<Integer> voterIds) {
    for (int id : voterIds) {
      if (id < 0 || id >= members.size()) {
        return false;
      }
    }
    return true;
  }

  /**
   * The cumulative stake of the given signer ids. Every id must be a committee member; call {@link
   * #allMembers} first when verifying an untrusted certificate.
   */
  public long signedStake(Collection<Integer> voterIds) {
    long sum = 0;
    for (int id : voterIds) {
      Member m =
          member(id)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "voter id " + id + " is not a committee member"));
      sum += m.stake;
    }
    return sum;
  }

  /**
   * Whether the given signers meet the quorum threshold {@code tauNum/tauDen} of total active
   * stake: {@code Σ stake(signers) ≥ τ · totalActiveStake}. All ids must be members.
   */
  public boolean reachesQuorum(Collection<Integer> signerVoterIds, long tauNum, long tauDen) {
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    return atLeastRatio(signedStake(signerVoterIds), totalActiveStake, tauNum, tauDen);
  }

  // ---- internals ------------------------------------------------------------

  /** {@code value/total ≥ num/den}, computed exactly via BigInteger to avoid overflow. */
  private static boolean atLeastRatio(long value, long total, long num, long den) {
    return BigInteger.valueOf(value)
            .multiply(BigInteger.valueOf(den))
            .compareTo(BigInteger.valueOf(total).multiply(BigInteger.valueOf(num)))
        >= 0;
  }

  private static void rejectDuplicates(List<PoolStake> distribution) {
    // Detect on a pool-id-sorted copy, so duplicates are caught regardless of their stake values
    // (a stake-sorted order would separate two entries that share an id but differ in stake).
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
