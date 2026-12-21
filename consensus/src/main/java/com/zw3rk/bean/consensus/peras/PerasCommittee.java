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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The Peras voting committee for one epoch: every BLS-keyed pool from the active stake
 * distribution seated in descending-stake order (upstream {@code WFALSVotingCommittee} built by
 * {@code mkPerasVotingCommitteeInput} from {@code PoolDistr}/{@code individualPoolStakeBls}), the
 * first {@code persistentCount} seats persistent and the rest non-persistent candidates.
 *
 * <p>Seat indices are positions in that descending order and are exactly the indices a {@code
 * PerasVote} carries and a certificate bitmap marks. This class is completely separate from the
 * Leios committee (ascending order, different eligibility semantics): the only shared input is
 * the low-level stake-plus-BLS-key reading of the pool distribution.
 *
 * <p>Vote weights are exact rationals over the total stake of every candidate in the
 * distribution. A persistent seat weighs its stake share. A non-persistent seat weighs per the
 * committee's {@link NonPersistentWeightMode}: {@code SPEC_MODEL} (default) grants each won seat
 * {@code nonPersistentStake / nonPersistentCommitteeSize} of stake; {@code UPSTREAM_BUG_COMPAT}
 * reproduces upstream {@code WFALS.hs:542-545}.
 */
public final class PerasCommittee {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * One committee seat.
   *
   * @param index seat index in descending-stake order
   * @param poolId the 28-byte pool-id hash
   * @param stake the pool's absolute stake
   * @param blsPublicKey the 96-byte compressed G2 BLS public key
   * @param persistent whether this seat is a persistent committee member
   * @param cumulativeStake right-cumulative stake from this seat to the end of the distribution
   */
  public record Seat(
      int index,
      byte[] poolId,
      BigInteger stake,
      byte[] blsPublicKey,
      boolean persistent,
      BigInteger cumulativeStake) {

    public Seat {
      Objects.requireNonNull(poolId, "poolId");
      Objects.requireNonNull(stake, "stake");
      Objects.requireNonNull(blsPublicKey, "blsPublicKey");
      Objects.requireNonNull(cumulativeStake, "cumulativeStake");
      poolId = poolId.clone();
      blsPublicKey = blsPublicKey.clone();
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    @Override
    public byte[] blsPublicKey() {
      return blsPublicKey.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Seat that
          && index == that.index
          && Arrays.equals(poolId, that.poolId)
          && stake.equals(that.stake)
          && Arrays.equals(blsPublicKey, that.blsPublicKey)
          && persistent == that.persistent
          && cumulativeStake.equals(that.cumulativeStake);
    }

    @Override
    public int hashCode() {
      int result = Integer.hashCode(index);
      result = 31 * result + Arrays.hashCode(poolId);
      result = 31 * result + stake.hashCode();
      result = 31 * result + Arrays.hashCode(blsPublicKey);
      result = 31 * result + Boolean.hashCode(persistent);
      return 31 * result + cumulativeStake.hashCode();
    }
  }

  private final long epoch;
  private final Nonce epochNonce;
  private final long targetCommitteeSize;
  private final NonPersistentWeightMode nonPersistentWeightMode;
  private final List<Seat> seats;
  private final long persistentCount;
  private final long nonPersistentCount;
  private final BigInteger persistentStake;
  private final BigInteger nonPersistentStake;
  private final BigInteger totalStake;
  private final Map<String, Seat> seatsByPoolIdHex;

  private PerasCommittee(
      long epoch,
      Nonce epochNonce,
      long targetCommitteeSize,
      NonPersistentWeightMode mode,
      PerasWfa.Split split) {
    this.epoch = epoch;
    this.epochNonce = epochNonce;
    this.targetCommitteeSize = targetCommitteeSize;
    this.nonPersistentWeightMode = mode;
    this.persistentCount = split.persistentCount();
    this.nonPersistentCount = split.nonPersistentCount();
    this.persistentStake = split.persistentStake();
    this.nonPersistentStake = split.nonPersistentStake();
    BigInteger total = BigInteger.ZERO;
    for (PerasWfa.Entry entry : split.sorted()) {
      total = total.add(entry.stake());
    }
    this.totalStake = total;
    // Accumulate the right-cumulative stake per seat, back to front.
    List<Seat> ordered = new ArrayList<>(split.sorted().size());
    BigInteger rightCumulative = BigInteger.ZERO;
    BigInteger[] cumulativeBySeat = new BigInteger[split.sorted().size()];
    for (int i = split.sorted().size() - 1; i >= 0; i--) {
      rightCumulative = rightCumulative.add(split.sorted().get(i).stake());
      cumulativeBySeat[i] = rightCumulative;
    }
    Map<String, Seat> byPoolId = new HashMap<>();
    for (int i = 0; i < split.sorted().size(); i++) {
      PerasWfa.Entry entry = split.sorted().get(i);
      Seat seat =
          new Seat(
              i,
              entry.poolId(),
              entry.stake(),
              entry.blsPublicKey(),
              i < split.persistentCount(),
              cumulativeBySeat[i]);
      ordered.add(seat);
      byPoolId.put(HEX.formatHex(seat.poolId()), seat);
    }
    this.seats = List.copyOf(ordered);
    this.seatsByPoolIdHex = Map.copyOf(byPoolId);
  }

  /**
   * Build the committee for {@code epoch} from the eligible (BLS-keyed) candidates.
   *
   * @param epoch the epoch this committee serves
   * @param epochNonce the Praos epoch nonce ({@code praosStateEpochNonce})
   * @param entries the eligible candidates; pools without a BLS key must already be excluded
   *     (upstream {@code extractPerasStakeDistrAndPublicKeys} drops them, they take no seat)
   * @param targetCommitteeSize the target committee size ({@code PerasParams.targetCommitteeSize})
   * @param mode how non-persistent vote weight is computed
   * @throws IllegalArgumentException on an empty distribution, duplicate pool ids, a zero target,
   *     or fewer positive-stake pools than the target
   */
  public static PerasCommittee of(
      long epoch,
      Nonce epochNonce,
      List<PerasWfa.Entry> entries,
      long targetCommitteeSize,
      NonPersistentWeightMode mode) {
    Objects.requireNonNull(epochNonce, "epochNonce");
    Objects.requireNonNull(entries, "entries");
    Objects.requireNonNull(mode, "mode");
    if (targetCommitteeSize <= 0) {
      throw new IllegalArgumentException("target committee size must be positive");
    }
    Map<String, Boolean> seen = new HashMap<>();
    for (PerasWfa.Entry entry : entries) {
      String hex = HEX.formatHex(entry.poolId());
      if (seen.putIfAbsent(hex, Boolean.TRUE) != null) {
        throw new IllegalArgumentException("duplicate pool id in Peras stake distribution: " + hex);
      }
    }
    PerasWfa.Split split = PerasWfa.split(entries, epochNonce, targetCommitteeSize);
    return new PerasCommittee(epoch, epochNonce, targetCommitteeSize, mode, split);
  }

  /** {@link #of} with the {@link NonPersistentWeightMode#SPEC_MODEL} default. */
  public static PerasCommittee of(
      long epoch, Nonce epochNonce, List<PerasWfa.Entry> entries, long targetCommitteeSize) {
    return of(epoch, epochNonce, entries, targetCommitteeSize, NonPersistentWeightMode.SPEC_MODEL);
  }

  /**
   * Build the committee from a ledger {@code PoolDistribution} joined with each pool's registered
   * BLS key — the bean analogue of upstream's single {@code PoolDistr} traversal: a pool with no
   * registered key takes no seat (upstream {@code individualPoolStakeBls = SNothing} is dropped),
   * and every other pool's absolute stake ({@code totalStake}) is its ledger stake.
   *
   * @param epoch the epoch this committee serves
   * @param epochNonce the Praos epoch nonce
   * @param distribution the epoch's pool distribution
   * @param blsKeyByPoolIdHex lowercase pool-id hex to 96-byte compressed G2 key
   * @param targetCommitteeSize the target committee size
   * @param mode how non-persistent vote weight is computed
   */
  public static PerasCommittee fromPoolDistribution(
      long epoch,
      Nonce epochNonce,
      PoolDistribution distribution,
      Map<String, byte[]> blsKeyByPoolIdHex,
      long targetCommitteeSize,
      NonPersistentWeightMode mode) {
    Objects.requireNonNull(distribution, "distribution");
    Objects.requireNonNull(blsKeyByPoolIdHex, "blsKeyByPoolIdHex");
    List<PerasWfa.Entry> entries = new ArrayList<>(distribution.pools().size());
    for (PoolDistribution.PoolStake pool : distribution.pools()) {
      if (pool.poolId() == null) {
        continue;
      }
      byte[] key = blsKeyByPoolIdHex.get(HEX.formatHex(pool.poolId()));
      if (key == null) {
        continue; // no BLS key: no seat, exactly upstream's SNothing case
      }
      entries.add(
          new PerasWfa.Entry(pool.poolId(), BigInteger.valueOf(pool.totalStake()), key));
    }
    return of(epoch, epochNonce, entries, targetCommitteeSize, mode);
  }

  public long epoch() {
    return epoch;
  }

  public Nonce epochNonce() {
    return epochNonce;
  }

  public long targetCommitteeSize() {
    return targetCommitteeSize;
  }

  public NonPersistentWeightMode nonPersistentWeightMode() {
    return nonPersistentWeightMode;
  }

  /** Every seat in committee (descending-stake) order. */
  public List<Seat> seats() {
    return seats;
  }

  public int size() {
    return seats.size();
  }

  /** The seat at {@code index}, or empty when out of range (never throws). */
  public Optional<Seat> seat(int index) {
    return index < 0 || index >= seats.size() ? Optional.empty() : Optional.of(seats.get(index));
  }

  /** The seat of {@code poolId}, or empty when the pool is not a candidate (never throws). */
  public Optional<Seat> seatByPoolId(byte[] poolId) {
    if (poolId == null) {
      return Optional.empty();
    }
    return Optional.ofNullable(seatsByPoolIdHex.get(HEX.formatHex(poolId)));
  }

  public long persistentCount() {
    return persistentCount;
  }

  /** The expected non-persistent committee size: {@code target - persistentCount}. */
  public long nonPersistentCount() {
    return nonPersistentCount;
  }

  public BigInteger persistentStake() {
    return persistentStake;
  }

  public BigInteger nonPersistentStake() {
    return nonPersistentStake;
  }

  /** Total stake of every candidate (the quorum denominator). */
  public BigInteger totalStake() {
    return totalStake;
  }

  public boolean isPersistent(int seatIndex) {
    return seatIndex >= 0 && seatIndex < persistentCount;
  }

  /**
   * How many seats local sortition grants the holder of {@code seatIndex} for a VRF output. A
   * persistent seat needs no sortition and always returns {@code 0} here (its eligibility is
   * membership itself); callers must not read that as ineligibility.
   */
  public long localSortitionNumSeats(int seatIndex, byte[] vrfSignature) {
    Seat seat = seats.get(seatIndex);
    if (seat.persistent()) {
      return 0;
    }
    return PerasLs.localSortitionNumSeats(
        nonPersistentCount, nonPersistentStake, seat.stake(), vrfSignature);
  }

  /**
   * The exact vote weight of a persistent seat: {@code stake / totalStake}.
   */
  public PerasRational persistentWeight(int seatIndex) {
    Seat seat = seats.get(seatIndex);
    if (!seat.persistent()) {
      throw new IllegalArgumentException("seat " + seatIndex + " is not persistent");
    }
    return rational(seat.stake(), totalStake);
  }

  /**
   * The exact vote weight of a non-persistent seat that won {@code numSeats} seats by local
   * sortition, under this committee's {@link NonPersistentWeightMode}.
   */
  public PerasRational nonPersistentWeight(int seatIndex, long numSeats) {
    Seat seat = seats.get(seatIndex);
    if (seat.persistent()) {
      throw new IllegalArgumentException("seat " + seatIndex + " is not non-persistent");
    }
    if (numSeats < 0) {
      throw new IllegalArgumentException("numSeats must be non-negative");
    }
    if (numSeats == 0 || totalStake.signum() == 0) {
      return PerasRational.ZERO;
    }
    return switch (nonPersistentWeightMode) {
      case SPEC_MODEL -> {
        if (nonPersistentCount == 0) {
          yield PerasRational.ZERO;
        }
        // numSeats * (nonPersistentStake / nonPersistentCount) / totalStake
        BigInteger numerator =
            BigInteger.valueOf(numSeats).multiply(nonPersistentStake);
        BigInteger denominator =
            BigInteger.valueOf(nonPersistentCount).multiply(totalStake);
        yield rational(numerator, denominator);
      }
      case UPSTREAM_BUG_COMPAT -> {
        if (nonPersistentStake.signum() == 0) {
          yield PerasRational.ZERO;
        }
        // WFALS.hs:542-545: numSeats * stake / nonPersistentStake, then / totalStake.
        BigInteger numerator = BigInteger.valueOf(numSeats).multiply(seat.stake());
        BigInteger denominator = nonPersistentStake.multiply(totalStake);
        yield rational(numerator, denominator);
      }
    };
  }

  /**
   * The exact vote weight of an eligibility witness: persistent seats by stake, non-persistent
   * seats by their local-sortition seat count under this committee's mode.
   */
  public PerasRational voteWeight(int seatIndex, PerasVoteEligibilityProof proof) {
    Objects.requireNonNull(proof, "proof");
    Seat seat = seats.get(seatIndex);
    if (proof.isPersistent()) {
      return persistentWeight(seatIndex);
    }
    long numSeats = localSortitionNumSeats(seatIndex, proof.vrfOutputOrNull());
    return nonPersistentWeight(seatIndex, numSeats);
  }

  private static PerasRational rational(BigInteger numerator, BigInteger denominator) {
    if (denominator.signum() == 0) {
      return PerasRational.ZERO;
    }
    return new PerasRational(numerator, denominator);
  }
}
