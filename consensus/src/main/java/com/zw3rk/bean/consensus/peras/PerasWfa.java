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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Weighted Fait-Accompli (WFA) seat splitting for the Peras committee, verified against upstream
 * {@code Committee/WFA.hs}: eligible pools are sorted <b>descending</b> by stake, ties broken by
 * {@code wFATiebreakerWithEpochNonce} ({@code Blake2b-256(epochNonceBytes || poolIdBytes)},
 * compared as unsigned bytes); seats are then granted persistently from the front while {@code
 * isAbovePersistentSeatThreshold} holds, and every remaining seat is non-persistent. Persistent
 * seats are therefore always a prefix of the sorted order, which is what makes the certificate
 * bitmap's "last {@code len(vrfSigs)} set bits" encoding sound.
 *
 * <p>This class is Peras-only and shares nothing with the Leios committee builder, whose seat
 * order is ascending: the two schemes assign different indices to the same pool.
 */
public final class PerasWfa {

  private PerasWfa() {}

  /**
   * One eligible committee candidate.
   *
   * @param poolId the 28-byte pool-id hash (cold-key hash)
   * @param stake the pool's absolute stake (lovelace, {@code >= 0})
   * @param blsPublicKey the 96-byte compressed G2 BLS public key from the ledger distribution
   */
  public record Entry(byte[] poolId, BigInteger stake, byte[] blsPublicKey) {

    public Entry {
      Objects.requireNonNull(poolId, "poolId");
      Objects.requireNonNull(stake, "stake");
      Objects.requireNonNull(blsPublicKey, "blsPublicKey");
      if (poolId.length != 28) {
        throw new IllegalArgumentException("pool id must be 28 bytes, got " + poolId.length);
      }
      if (stake.signum() < 0) {
        throw new IllegalArgumentException("pool stake must be non-negative");
      }
      if (blsPublicKey.length != 96) {
        throw new IllegalArgumentException(
            "BLS public key must be 96 bytes, got " + blsPublicKey.length);
      }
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
      return other instanceof Entry that
          && Arrays.equals(poolId, that.poolId)
          && stake.equals(that.stake)
          && Arrays.equals(blsPublicKey, that.blsPublicKey);
    }

    @Override
    public int hashCode() {
      int result = Arrays.hashCode(poolId);
      result = 31 * result + stake.hashCode();
      return 31 * result + Arrays.hashCode(blsPublicKey);
    }
  }

  /**
   * The outcome of a WFA split.
   *
   * @param sorted every candidate in seat order (descending stake, fair tie-break)
   * @param persistentCount seats {@code [0, persistentCount)} are persistent
   * @param nonPersistentCount {@code targetCommitteeSize - persistentCount} (expected count)
   * @param persistentStake total stake of the persistent seats
   * @param nonPersistentStake total stake of every remaining candidate
   */
  public record Split(
      List<Entry> sorted,
      long persistentCount,
      long nonPersistentCount,
      BigInteger persistentStake,
      BigInteger nonPersistentStake) {}

  /**
   * Sort candidates descending by stake with the upstream epoch-nonce tie-breaker. Equal stakes
   * are ordered by {@code Blake2b-256(epochNonce || poolId)} as unsigned bytes (a neutral nonce
   * contributes no bytes, exactly as upstream); a hash collision falls back to the pool id bytes
   * so the order stays total and deterministic.
   */
  public static List<Entry> sortDescending(List<Entry> entries, Nonce epochNonce) {
    Objects.requireNonNull(entries, "entries");
    Objects.requireNonNull(epochNonce, "epochNonce");
    byte[] nonceBytes = epochNonce.value();
    // Precompute each tie-break hash ONCE (L-3): the comparator must not re-hash O(N log N) times.
    java.util.IdentityHashMap<Entry, byte[]> tieBreakHashes = new java.util.IdentityHashMap<>();
    List<Entry> sorted = new ArrayList<>(entries);
    for (Entry entry : sorted) {
      tieBreakHashes.put(entry, tieBreakHash(nonceBytes, entry.poolId()));
    }
    sorted.sort(
        Comparator.<Entry, BigInteger>comparing(Entry::stake, Comparator.reverseOrder())
            .thenComparing(
                (a, b) -> {
                  int byHash =
                      compareUnsignedBytes(tieBreakHashes.get(a), tieBreakHashes.get(b));
                  return byHash != 0 ? byHash : compareUnsignedBytes(a.poolId(), b.poolId());
                }));
    return List.copyOf(sorted);
  }

  /** Upstream {@code wFATiebreakerWithEpochNonce}: {@code hashWithNonce poolId}. */
  public static byte[] tieBreakHash(byte[] epochNonceBytes, byte[] poolId) {
    Objects.requireNonNull(epochNonceBytes, "epochNonceBytes");
    Objects.requireNonNull(poolId, "poolId");
    byte[] material = new byte[epochNonceBytes.length + poolId.length];
    System.arraycopy(epochNonceBytes, 0, material, 0, epochNonceBytes.length);
    System.arraycopy(poolId, 0, material, epochNonceBytes.length, poolId.length);
    return Blake2b.hash256(material);
  }

  /** The right-cumulative stake at {@code index}: the stake of seats {@code [index, size)}. */
  public static BigInteger cumulativeStakeFrom(List<Entry> sorted, int index) {
    Objects.requireNonNull(sorted, "sorted");
    BigInteger cumulative = BigInteger.ZERO;
    for (int i = sorted.size() - 1; i >= index; i--) {
      cumulative = cumulative.add(sorted.get(i).stake());
    }
    return cumulative;
  }

  /**
   * Upstream {@code isAbovePersistentSeatThreshold}, in exact integer arithmetic:
   * {@code (1 - stake/cumulative)^2 < (totalSeats - seat - 1) / (totalSeats - seat)}, cleared of
   * denominators as {@code (cumulative - stake)^2 * (totalSeats - seat) < (totalSeats - seat -
   * 1) * cumulative^2}. A zero cumulative stake or a seat at/past the target can never be
   * persistent.
   */
  public static boolean isAbovePersistentSeatThreshold(
      long totalSeats, long seatIndex, BigInteger stake, BigInteger cumulativeStake) {
    Objects.requireNonNull(stake, "stake");
    Objects.requireNonNull(cumulativeStake, "cumulativeStake");
    if (cumulativeStake.signum() <= 0 || seatIndex >= totalSeats) {
      return false;
    }
    BigInteger tail = cumulativeStake.subtract(stake);
    BigInteger remaining = BigInteger.valueOf(totalSeats - seatIndex);
    if (remaining.signum() <= 0) {
      return false;
    }
    BigInteger lhs = tail.multiply(tail).multiply(remaining);
    BigInteger rhs =
        remaining.subtract(BigInteger.ONE).multiply(cumulativeStake).multiply(cumulativeStake);
    return lhs.compareTo(rhs) < 0;
  }

  /**
   * Split {@code sorted} (already in seat order) into persistent and non-persistent seats for
   * {@code targetCommitteeSize}. The threshold check is monotone, so once a seat fails it every
   * later seat is non-persistent (upstream's {@code checkPersistentSeatThreshold} latch).
   *
   * @throws IllegalArgumentException on an empty distribution (upstream {@code
   *     EmptyStakeDistribution}) or when fewer pools have positive stake than the target (upstream
   *     {@code NotEnoughPoolsWithPositiveStake})
   */
  public static Split split(List<Entry> sorted, long targetCommitteeSize) {
    Objects.requireNonNull(sorted, "sorted");
    if (sorted.isEmpty()) {
      throw new IllegalArgumentException("empty stake distribution");
    }
    if (targetCommitteeSize <= 0) {
      throw new IllegalArgumentException("target committee size must be positive");
    }
    // The input must already be in descending-stake seat order (L-3): a non-descending list
    // would silently assign persistent seats to the wrong pools. Use split(entries, nonce, ...)
    // or sortDescending first.
    for (int i = 1; i < sorted.size(); i++) {
      if (sorted.get(i - 1).stake().compareTo(sorted.get(i).stake()) < 0) {
        throw new IllegalArgumentException(
            "PerasWfa.split requires descending stake order (seat " + (i - 1) + " stake "
                + sorted.get(i - 1).stake() + " < seat " + i + " stake " + sorted.get(i).stake()
                + ")");
      }
    }
    long positiveStakePools = sorted.stream().filter(e -> e.stake().signum() > 0).count();
    if (positiveStakePools < targetCommitteeSize) {
      throw new IllegalArgumentException(
          "not enough pools with positive stake: target "
              + targetCommitteeSize
              + " > "
              + positiveStakePools);
    }
    BigInteger cumulative = BigInteger.ZERO;
    for (Entry entry : sorted) {
      cumulative = cumulative.add(entry.stake());
    }
    long persistentCount = 0;
    BigInteger persistentStake = BigInteger.ZERO;
    boolean checking = true;
    for (int seat = 0; seat < sorted.size(); seat++) {
      Entry entry = sorted.get(seat);
      // `cumulative` starts at the total stake; at seat i it is the right-cumulative stake
      // (seats [i, size)) before this seat's stake is peeled off for the next iteration.
      BigInteger rightCumulative = cumulative;
      cumulative = cumulative.subtract(entry.stake());
      boolean persistent =
          checking
              && isAbovePersistentSeatThreshold(
                  targetCommitteeSize, seat, entry.stake(), rightCumulative);
      if (persistent) {
        persistentCount++;
        persistentStake = persistentStake.add(entry.stake());
      } else {
        checking = false;
      }
    }
    BigInteger totalStake = BigInteger.ZERO;
    for (Entry entry : sorted) {
      totalStake = totalStake.add(entry.stake());
    }
    return new Split(
        List.copyOf(sorted),
        persistentCount,
        targetCommitteeSize - persistentCount,
        persistentStake,
        totalStake.subtract(persistentStake));
  }

  /** Split {@code entries} after sorting them descending for {@code epochNonce}. */
  public static Split split(List<Entry> entries, Nonce epochNonce, long targetCommitteeSize) {
    return split(sortDescending(entries, epochNonce), targetCommitteeSize);
  }

  static int compareUnsignedBytes(byte[] a, byte[] b) {
    int shared = Math.min(a.length, b.length);
    for (int i = 0; i < shared; i++) {
      int cmp = Byte.compareUnsigned(a[i], b[i]);
      if (cmp != 0) {
        return cmp;
      }
    }
    return Integer.compare(a.length, b.length);
  }
}
