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
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * The Leios committee-key <b>registry</b> for an epoch (CIP-0164 §4–5; ouroboros-leios {@code
 * crypto-benchmarks.rs/src/registry.rs}). It binds each pool's registered BLS verification key to
 * its active stake, runs the Fait-Accompli split ({@link FaCommittee}), and exposes the lookups a
 * certificate verifier needs:
 *
 * <ul>
 *   <li>a <b>persistent</b> voter's key by its {@code persistent_voter_id} (its index in the
 *       descending-stake persistent prefix);
 *   <li>a <b>non-persistent</b> voter's key by pool id, together with its share of the
 *       non-persistent stake (the {@link LeiosSortition} {@code s} argument) — present only if the
 *       pool is actually a non-persistent committee candidate.
 * </ul>
 *
 * <p>This mirrors the reference {@code Registry::make}, which itself calls {@code
 * FaSortition::fait_accompli(pools, voters)} and stores {@code fa.rho} as the non-persistent stake.
 * Keys are assumed to have been proof-of-possession-verified at registration time ({@link
 * com.zw3rk.bean.crypto.BlsVote#verifyLeiosPop}); the registry itself only stores them.
 *
 * <p>Immutable and freeze-independent: a value type over a stake/key map, not a wire format.
 */
public final class LeiosRegistry {

  /**
   * One pool's registration: its id, BLS verification key (96-byte compressed G2), active stake.
   */
  public record Entry(byte[] poolId, byte[] publicKey, long stake) {
    public Entry {
      poolId = poolId.clone();
      publicKey = publicKey.clone();
      if (stake < 0) {
        throw new IllegalArgumentException("stake must be non-negative: " + stake);
      }
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] publicKey() {
      return publicKey;
    }
  }

  private final FaCommittee.Result fa;
  private final Map<ByteBuffer, byte[]> keyByPool; // pool id -> BLS key
  private final Map<ByteBuffer, Long> stakeByPool; // pool id -> active stake
  private final Map<ByteBuffer, FixedPoint> nonPersistentFraction; // pool id -> s (rho-normalised)
  private final long totalStake;
  private final Map<ByteBuffer, Integer> persistentVoterIdByPool; // pool id -> persistent_voter_id
  private final byte[][] persistentKeysById; // BLS key indexed by persistent_voter_id
  private final long[] persistentStakeById; // active stake indexed by persistent_voter_id

  private LeiosRegistry(
      FaCommittee.Result fa,
      Map<ByteBuffer, byte[]> keyByPool,
      Map<ByteBuffer, Long> stakeByPool,
      Map<ByteBuffer, FixedPoint> nonPersistentFraction,
      long totalStake,
      Map<ByteBuffer, Integer> persistentVoterIdByPool,
      byte[][] persistentKeysById,
      long[] persistentStakeById) {
    this.fa = fa;
    this.keyByPool = keyByPool;
    this.stakeByPool = stakeByPool;
    this.nonPersistentFraction = nonPersistentFraction;
    this.totalStake = totalStake;
    this.persistentVoterIdByPool = persistentVoterIdByPool;
    this.persistentKeysById = persistentKeysById;
    this.persistentStakeById = persistentStakeById;
  }

  /**
   * Build a registry from the epoch's pool registrations and the target committee size {@code
   * voters}. Runs {@link FaCommittee#select} to partition the pools. Duplicate pool ids are
   * rejected (by {@link FaCommittee}).
   */
  public static LeiosRegistry make(List<Entry> entries, int voters) {
    List<PoolStake> stakes = new ArrayList<>(entries.size());
    Map<ByteBuffer, byte[]> keyByPool = new HashMap<>();
    Map<ByteBuffer, Long> stakeByPool = new HashMap<>();
    long total = 0;
    for (Entry e : entries) {
      stakes.add(new PoolStake(e.poolId(), e.stake()));
      keyByPool.put(bufKey(e.poolId()), e.publicKey());
      stakeByPool.put(bufKey(e.poolId()), e.stake());
      total = Math.addExact(total, e.stake());
    }
    FaCommittee.Result fa = FaCommittee.select(stakes, voters);
    Map<ByteBuffer, FixedPoint> fraction = new HashMap<>();
    for (FaCommittee.NonPersistent np : fa.nonPersistent()) {
      fraction.put(bufKey(np.poolId()), np.stakeFraction());
    }
    List<FaCommittee.Persistent> persistent = fa.persistent();
    Map<ByteBuffer, Integer> voterIdByPool = new HashMap<>(Math.max(16, persistent.size() * 2));
    byte[][] keysById = new byte[persistent.size()][];
    long[] stakeById = new long[persistent.size()];
    for (int i = 0; i < persistent.size(); i++) {
      byte[] poolId = persistent.get(i).poolId();
      voterIdByPool.put(bufKey(poolId), i);
      keysById[i] = keyByPool.get(readKey(poolId));
      Long stake = stakeByPool.get(readKey(poolId));
      stakeById[i] = stake == null ? 0L : stake;
    }
    return new LeiosRegistry(
        fa, keyByPool, stakeByPool, fraction, total, voterIdByPool, keysById, stakeById);
  }

  /** The committee size {@code voters} (the {@code votes} argument to {@link LeiosSortition}). */
  public int committeeSize() {
    return fa.targetSize();
  }

  /** Total active stake of every registered pool (the quorum denominator). */
  public long totalStake() {
    return totalStake;
  }

  /** The number of deterministic persistent voters. */
  public int persistentCount() {
    return fa.persistent().size();
  }

  /** A persistent voter's BLS key by its {@code persistent_voter_id}, if that id is in range. */
  public Optional<byte[]> persistentKey(int persistentVoterId) {
    if (persistentVoterId < 0 || persistentVoterId >= persistentKeysById.length) {
      return Optional.empty();
    }
    return Optional.of(persistentKeysById[persistentVoterId]);
  }

  /** A persistent voter's active stake by its {@code persistent_voter_id}. */
  public long persistentStake(int persistentVoterId) {
    return persistentStakeById[persistentVoterId];
  }

  /** A persistent voter's pool id by its {@code persistent_voter_id}, if in range. */
  public Optional<byte[]> persistentPool(int persistentVoterId) {
    List<FaCommittee.Persistent> ps = fa.persistent();
    if (persistentVoterId < 0 || persistentVoterId >= ps.size()) {
      return Optional.empty();
    }
    return Optional.of(ps.get(persistentVoterId).poolId().clone());
  }

  /** Any registered pool's BLS key. */
  public Optional<byte[]> key(byte[] poolId) {
    return Optional.ofNullable(keyByPool.get(readKey(poolId)));
  }

  /** Any registered pool's active stake. */
  public OptionalLong stake(byte[] poolId) {
    Long s = stakeByPool.get(readKey(poolId));
    return s == null ? OptionalLong.empty() : OptionalLong.of(s);
  }

  /**
   * A pool's share of the <b>non-persistent</b> stake (Fait-Accompli {@code rho}-normalised) — the
   * {@code s} argument to {@link LeiosSortition#isEligible}. Empty iff the pool is not a
   * non-persistent committee candidate (it is persistent, has zero stake, or is unregistered).
   */
  public Optional<FixedPoint> nonPersistentStakeFraction(byte[] poolId) {
    return Optional.ofNullable(nonPersistentFraction.get(readKey(poolId)));
  }

  /** The {@code persistent_voter_id} of a pool, if it is a persistent voter. */
  public OptionalInt persistentVoterId(byte[] poolId) {
    Integer id = persistentVoterIdByPool.get(readKey(poolId));
    return id == null ? OptionalInt.empty() : OptionalInt.of(id);
  }

  /** Total non-persistent stake ({@code rho_star} / {@code fa.rho}). */
  public BigInteger nonPersistentStake() {
    return fa.nonPersistentStake();
  }

  private static ByteBuffer bufKey(byte[] poolId) {
    return ByteBuffer.wrap(poolId.clone());
  }

  /**
   * A read-only lookup key over {@code poolId} without cloning it. The caller must not mutate
   * {@code poolId} during the lookup; insertion paths keep using {@link #bufKey}.
   */
  private static ByteBuffer readKey(byte[] poolId) {
    return ByteBuffer.wrap(poolId);
  }
}
