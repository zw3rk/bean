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

import com.zw3rk.bean.crypto.BlsVote;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Builds the epoch's Leios {@link LeiosRegistry} from the active pool-stake distribution and each
 * pool's registered BLS voting key (CIP-0164 §4; ADR-0020, T2.2). It is the producer-side glue
 * between the consensus stake source (the same {@code nesPd}/active-stake map leader election reads)
 * and the Fait-Accompli committee + key registry the vote/cert layer needs: it runs {@link
 * FaCommittee#select} (via {@link LeiosRegistry#make}) to partition pools into deterministic
 * persistent voters (top stake) and non-persistent sortition candidates, binding each pool's 96-byte
 * compressed-G2 voting key.
 *
 * <p>A pool with <em>no</em> registered BLS voting key cannot be a committee member (it could neither
 * sign nor be verified), so the map/key-function convenience drops such pools — their stake does not
 * enter the committee total. Each entered key must be the correct {@link BlsVote#PUBLIC_KEY_SIZE}.
 *
 * <p>Pure and freeze-independent: an algorithm over a stake map + key lookup, not a wire format.
 */
public final class LeiosStakeLoader {

  private LeiosStakeLoader() {}

  /**
   * One pool's committee input: its 28-byte pool id (cold-key hash), active stake (lovelace), and
   * registered BLS voting public key (96-byte compressed G2).
   */
  public record PoolEntry(byte[] poolId, long stake, byte[] blsPublicKey) {
    public PoolEntry {
      poolId = poolId.clone();
      blsPublicKey = blsPublicKey.clone();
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
    public byte[] blsPublicKey() {
      return blsPublicKey;
    }
  }

  /**
   * Build the registry from explicit pool entries (id + stake + voting key) for a target committee
   * size {@code targetSize}. Every voting key must be {@link BlsVote#PUBLIC_KEY_SIZE} bytes;
   * duplicate pool ids are rejected (by {@link FaCommittee}).
   */
  public static LeiosRegistry load(List<PoolEntry> entries, int targetSize) {
    List<LeiosRegistry.Entry> registryEntries = new ArrayList<>(entries.size());
    for (PoolEntry e : entries) {
      requireKeySize(e.blsPublicKey());
      registryEntries.add(new LeiosRegistry.Entry(e.poolId(), e.blsPublicKey(), e.stake()));
    }
    return LeiosRegistry.make(registryEntries, targetSize);
  }

  /**
   * Build the registry from the active pool-stake map and a per-pool voting-key lookup, for a target
   * committee size {@code targetSize}. A pool whose lookup returns empty has no registered voting key
   * and is excluded from the committee (it cannot vote), so its stake is not in the committee total.
   *
   * @param stakeByPool the active stake (lovelace) per pool id — the same distribution leader
   *     election reads ({@code nesPd}); the keys are the 28-byte pool ids
   * @param votingKeyForPool resolves a pool id to its registered 96-byte compressed-G2 voting key,
   *     or empty when the pool has not registered one
   * @param targetSize the Fait-Accompli target committee size ({@code voters})
   */
  public static LeiosRegistry load(
      Map<byte[], Long> stakeByPool,
      Function<byte[], Optional<byte[]>> votingKeyForPool,
      int targetSize) {
    List<PoolEntry> entries = new ArrayList<>(stakeByPool.size());
    for (Map.Entry<byte[], Long> e : stakeByPool.entrySet()) {
      byte[] poolId = e.getKey();
      Optional<byte[]> key = votingKeyForPool.apply(poolId);
      if (key.isEmpty()) {
        continue; // no registered voting key ⇒ not a committee candidate
      }
      entries.add(new PoolEntry(poolId, e.getValue(), key.get()));
    }
    return load(entries, targetSize);
  }

  private static void requireKeySize(byte[] key) {
    if (key.length != BlsVote.PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "voting key must be " + BlsVote.PUBLIC_KEY_SIZE + " bytes, got " + key.length);
    }
  }
}
