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
 * The Leios voting committee for an epoch. Selection covers the coverage target {@code σ_c} by
 * cumulative stake (the Fait-Accompli truncation — with {@code σ_c = 1/1}, the live Musashi respin
 * setting, <b>every</b> {@code nesPd} entry is on the committee, zero-stake entries included: the
 * upstream "everyone votes" scheme, {@code mkCommitteeEveryoneVotes} over {@code nesPd}, applies no
 * truncation and {@code calculatePoolDistr'} seats any snapshot pool with {@code spssNumDelegators
 * > 0} even at stake 0 — WP12). There is <b>no per-EB lottery</b> — selection is deterministic from
 * the epoch-boundary stake distribution.
 *
 * <p><b>voter_id order (Musashi respin, prototype-2026w27).</b> A member's {@code voter_id} is its
 * index in the committee sorted <b>ASCENDING by the RELATIVE stake σ</b> — the ledger's {@code
 * individualPoolStake} out of {@code nesPd}, NOT the absolute lovelace total, which is a different
 * quantity that ranks pools differently — ties in ascending unsigned pool-id byte order: the
 * upstream {@code sortOn voterWeight} over the {@code Map.toList} (pool-id-ascending) input, a
 * stable sort ({@code LeiosDemoTypes.hs mkCommitteeEveryoneVotes}). Duplicate entries (which would
 * derive duplicate voting vkeys — the vote key is a pure function of the pool id) are <b>dropped
 * keeping the first occurrence</b> ({@code nubBy}, first wins), never rejected. This index is the
 * seat the wire {@code voter_id} names and the certificate bitfield bit each voter occupies.
 *
 * <p>The committee is the basis for verifying a Leios certificate: each signer index must be a
 * member (bounds), and the signers' cumulative stake must meet the quorum threshold {@code τ} of
 * the <em>total active</em> stake — see {@link #reachesQuorum} (τ = 3/4 on the respin net).
 *
 * <p>Pure and freeze-independent: this is an algorithm over a stake map, not a wire format. See
 * {@code lode/research/leios/respin-wire-2026-07.md} §"Committee + quorum" and {@code
 * lode/decisions/0020-leios-architecture.md}.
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
   * stake. With {@code σ_c = 1/1} (the live respin setting) <b>every distribution entry is
   * seated</b> — the upstream "everyone votes" scheme applies NO truncation over {@code nesPd}
   * ({@code mkCommitteeEveryoneVotes}), and {@code nesPd} DOES carry zero-stake entries: {@code
   * calculatePoolDistr'} seats every snapshot pool with {@code spssNumDelegators > 0} even at stake
   * 0 (WP12 — the live Musashi committee's seat 0 is a pool with {@code active_stake = 0}; dropping
   * it shifted every positional {@code voter_id} above it and no vote verified in either
   * direction). {@code distribution} need not be sorted; duplicate pool ids (⇒ duplicate derived
   * voting vkeys) are dropped keeping the <b>first occurrence</b> (upstream {@code nubBy}, first
   * wins). The coverage fraction must lie in {@code (0, 1]}.
   *
   * <p>With {@code σ_c < 1} (a Fait-Accompli truncation — no upstream counterpart yet, the upstream
   * stake-based scheme is TODO) coverage selects the <em>largest</em>-stake pools first; zero-stake
   * pools contribute no coverage and are not seated there. Either way the selected members' {@code
   * voter_id}s are assigned in the respin order: stake <b>ascending</b>, ties in ascending unsigned
   * pool-id byte order (see the class doc).
   */
  public static LeiosCommittee select(
      Collection<PoolStake> distribution, long sigmaNum, long sigmaDen) {
    if (sigmaDen <= 0 || sigmaNum <= 0 || sigmaNum > sigmaDen) {
      throw new IllegalArgumentException(
          "committee coverage σ_c must be in (0,1], got " + sigmaNum + "/" + sigmaDen);
    }
    // Duplicate pool ids would derive duplicate voting vkeys (the demo vote key is a pure function
    // of the pool id): drop them keeping the FIRST occurrence in input order — the upstream
    // mkCommitteeEveryoneVotes `nubBy ((==) `on` fst)` over its input list. (Upstream inputs come
    // from a Map, so a real duplicate is impossible; bean mirrors the rule rather than rejecting.)
    List<PoolStake> deduped = dropDuplicatesKeepingFirst(distribution);

    long total = 0;
    for (PoolStake p : deduped) {
      total = Math.addExact(total, p.stake());
    }

    List<PoolStake> selected;
    long cumulative;
    if (sigmaNum == sigmaDen) {
      // σ_c = 1/1 — everyone votes: EVERY nesPd entry is a seat, zero-stake entries included
      // (upstream mkCommitteeEveryoneVotes has no truncation; see the method doc / WP12).
      selected = new ArrayList<>(deduped);
      cumulative = total;
    } else {
      // Coverage: take the LARGEST pools until cumulative stake first reaches σ_c·total.
      // Deterministic: stake descending, pool id ascending.
      List<PoolStake> byStakeDescending = new ArrayList<>(deduped);
      byStakeDescending.sort(
          Comparator.comparingLong(PoolStake::stake)
              .reversed()
              .thenComparing(PoolStake::poolId, Arrays::compareUnsigned));
      selected = new ArrayList<>();
      cumulative = 0;
      if (total > 0) {
        for (PoolStake p : byStakeDescending) {
          if (p.stake() == 0) {
            break; // sorted descending: nothing past here contributes coverage
          }
          selected.add(p);
          cumulative += p.stake();
          if (atLeastRatio(cumulative, total, sigmaNum, sigmaDen)) {
            break;
          }
        }
      }
    }

    // voter_id order (respin): RELATIVE stake σ ASCENDING, ties ascending pool id — the upstream
    // stable `sortOn voterWeight` over the pool-id-ascending Map.toList, where voterWeight is
    // `toRational (individualPoolStake ips) / totalWeight` (LeiosDemoTypes.hs:680,
    // Ledger.hs:1009). The common denominator drops out, so ordering on σ alone is exact.
    //
    // NOT the absolute lovelace total: σ and the total rank pools differently wherever σ carries a
    // per-pool denominator, so sorting on the total can seat pools in an order the network does not
    // share. This pins the RULE to upstream's; it is not by itself a fix for any observed
    // divergence.
    selected.sort(
        Comparator.comparing((PoolStake p) -> p, PoolStake::compareRelativeStake)
            .thenComparing(PoolStake::poolId, Arrays::compareUnsigned));
    List<Member> committee = new ArrayList<>(selected.size());
    for (PoolStake p : selected) {
      committee.add(new Member(p.poolId(), p.stake(), committee.size()));
    }
    return new LeiosCommittee(List.copyOf(committee), total, cumulative);
  }

  /** The committee members, in ascending-stake (voter_id) order. */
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

  /**
   * Drop duplicate pool ids keeping the <b>first occurrence</b> in input iteration order — the
   * upstream {@code nubBy} rule ("duplicate vkeys dropped, first wins"). Comparison is by the full
   * pool-id bytes (a duplicate id derives a duplicate voting vkey).
   */
  private static List<PoolStake> dropDuplicatesKeepingFirst(Collection<PoolStake> distribution) {
    List<PoolStake> out = new ArrayList<>(distribution.size());
    java.util.Set<String> seen = new java.util.HashSet<>(distribution.size() * 2);
    for (PoolStake p : distribution) {
      if (seen.add(java.util.HexFormat.of().formatHex(p.poolId()))) {
        out.add(p);
      }
    }
    return out;
  }
}
