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

import com.zw3rk.bean.crypto.BytesKey;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A stored ledger stake snapshot (one of {@code ssStakeMark/Set/Go}): each staking credential's
 * frozen active {@code stake} (UTxO coin + reward balance) and the pool it delegates to. The
 * pool-stake distribution is the per-pool sum of the stake of the credentials delegated to it —
 * exactly what the ledger aggregates into the {@code PoolDistr} used for leader election and
 * rewards.
 *
 * <p>{@code poolVrfs} is the snapshot's own <b>frozen pool set</b> (pool id hex → VRF key hash) —
 * cardano-ledger's per-snapshot {@code ssStakePoolsSnapShot}, captured at the same freeze instant
 * as the stake (WP12). Upstream computes {@code nesPd} from THIS set ({@code calculatePoolDistr'}),
 * never from the current registration state — so a pool that retires after the freeze keeps its
 * {@code nesPd} entry (and Leios committee seat) for the epochs the snapshot governs. {@code null}
 * for legacy sources (a bootstrap snapshot / old checkpoint that carries no pool set); consumers
 * then fall back to the caller-supplied current registration map.
 *
 * <p>{@code poolParams} is the snapshot's own <b>frozen pool parameters</b> (pool id hex → {@link
 * PoolParameters}) — cardano-ledger's {@code ssPoolParams}, the third component of {@code SnapShot}
 * and captured at the same freeze instant as the stake. Upstream's reward calculation destructures
 * {@code SnapShot stake delegs poolParams = ssStakeGo ss} and pays the leader/member split from
 * THESE parameters, never from the current registration state (L-PPFREEZE): a pool that
 * re-registers after the freeze — with a new {@code rewardAccount}, margin, cost, pledge or owners
 * — is still paid under the parameters frozen here for the epochs this snapshot governs. {@code
 * null} for legacy sources (a genesis seed / an old checkpoint that carries no frozen parameters);
 * consumers then fall back to the caller-supplied live parameter map.
 *
 * <p>Decoded from the Conway snapshot's {@code SnapShot}, whose stake and delegation are combined
 * into a single map {@code {credential => [coin, poolId]}} (verified empirically against the
 * Preview snapshot).
 *
 * <p>A final class (not a record) so {@link #stakeByPool()} and {@link #totalStake()} are computed
 * once and cached: both previously re-scanned all ~1.5 M mainnet credentials on every call — the
 * boundary read-out calls them on every block — while the snapshot itself is immutable. The
 * aggregation loop is unchanged (same visit order, same per-pool {@code +=} and same {@code
 * Math.addExact} total), so the cached values are exactly what the recomputation returned; the
 * accessors keep the record's names and shapes so call sites are untouched.
 */
public final class StakeSnapshot {
  private final Map<Credential, Long> stake;
  private final Map<Credential, byte[]> delegations;
  private final Map<String, byte[]> poolVrfs;
  private final Map<String, PoolParameters> poolParams;

  /**
   * The per-pool aggregation, built once by {@link #ensureCached()}; an unmodifiable view (callers
   * only ever read it — every derived copy wraps or copies it). Volatile for safe publication; the
   * snapshot is frozen, so racing builders compute the identical map.
   */
  private volatile Map<String, Long> byPoolCache;

  /**
   * The delegated-stake total, built once by {@link #ensureCached()}; {@code -1L} while unbuilt (a
   * total over non-negative stakes can never be negative).
   */
  private volatile long totalCache = -1L;

  /**
   * The stake map is held as a {@link CredentialLongMap} (parallel key and {@code long} arrays, no
   * node and no boxed value per credential) behind an unmodifiable {@code Map} view: a mainnet
   * snapshot has ~1.5 M credentials and three or more are live at once. A map that is already such
   * a view is kept as is; any other is copied once.
   */
  public StakeSnapshot(
      Map<Credential, Long> stake,
      Map<Credential, byte[]> delegations,
      Map<String, byte[]> poolVrfs,
      Map<String, PoolParameters> poolParams) {
    if (stake != null && CredentialLongMap.ownerOf(stake) == null) {
      stake = CredentialLongMap.copyOf(stake).asMapView();
    }
    this.stake = stake;
    this.delegations = delegations;
    this.poolVrfs = poolVrfs;
    this.poolParams = poolParams;
  }

  /**
   * Without the snapshot's own frozen pool parameters (a source predating L-PPFREEZE); the reward
   * calculation falls back to the live parameter map.
   */
  public StakeSnapshot(
      Map<Credential, Long> stake,
      Map<Credential, byte[]> delegations,
      Map<String, byte[]> poolVrfs) {
    this(stake, delegations, poolVrfs, null);
  }

  /** Legacy construction without a frozen pool set (bootstrap snapshots, old checkpoints). */
  public StakeSnapshot(Map<Credential, Long> stake, Map<Credential, byte[]> delegations) {
    this(stake, delegations, null, null);
  }

  public Map<Credential, Long> stake() {
    return stake;
  }

  public Map<Credential, byte[]> delegations() {
    return delegations;
  }

  public Map<String, byte[]> poolVrfs() {
    return poolVrfs;
  }

  public Map<String, PoolParameters> poolParams() {
    return poolParams;
  }

  /** One delegated credential: the credential, its pool's id bytes, and its frozen stake. */
  @FunctionalInterface
  interface DelegatedStakeConsumer {
    /**
     * @param credential a delegated credential of this snapshot
     * @param pool the pool id bytes it delegates to — borrowed from the delegation map, do not
     *     retain or mutate
     * @param stake its frozen stake
     */
    void accept(Credential credential, byte[] pool, long stake);
  }

  /**
   * Visit every delegated credential once, in stake-map order, passing its pool and stake without
   * boxing the stake or allocating a map entry per credential: the hot loops (the reward
   * calculation's per-pool and per-member passes) share this traversal instead of each paying a
   * full {@code entrySet} iteration with a {@code delegations.get} per credential. Credentials
   * with no delegation are not visited. The visited sum (plain wrapping {@code +=}, exactly the
   * accumulation the callers performed) is returned.
   */
  long forEachDelegatedStake(DelegatedStakeConsumer action) {
    CredentialLongMap compact = CredentialLongMap.ownerOf(stake);
    if (compact != null) {
      long[] total = new long[1];
      compact.forEach(
          (credential, coin) -> {
            byte[] pool = delegations.get(credential);
            if (pool != null) {
              total[0] += coin;
              action.accept(credential, pool, coin);
            }
          });
      return total[0];
    }
    long total = 0L;
    for (Map.Entry<Credential, Long> entry : stake.entrySet()) {
      byte[] pool = delegations.get(entry.getKey());
      if (pool != null) {
        total += entry.getValue();
        action.accept(entry.getKey(), pool, entry.getValue());
      }
    }
    return total;
  }

  /**
   * Aggregate stake by pool: each delegated credential's stake is added to its pool, keyed by the
   * pool id's hex (28-byte hash). Credentials with no delegation contribute to no pool.
   *
   * <p>Computed once and cached: the snapshot is immutable, so every call returns the same
   * unmodifiable map.
   */
  public Map<String, Long> stakeByPool() {
    Map<String, Long> cached = byPoolCache;
    if (cached == null) {
      cached = ensureCached();
    }
    return cached;
  }

  /**
   * The sum of the delegated credentials' frozen stake, without the per-pool grouping {@link
   * #stakeByPool} builds: the same membership test ({@code delegations.get(credential) != null}),
   * so this total equals the sum of that map's values — for call sites that need the total but not
   * the distribution (the set/go totals of a boundary read-out), skipping the grouping saves a full
   * pass of key allocations, hashing and hex encoding.
   *
   * <p>Computed once and cached together with {@link #stakeByPool()} in a single pass over the
   * stake entries (same order, same {@code Math.addExact} accumulation as the uncached loop).
   */
  public long totalStake() {
    if (totalCache == -1L) {
      ensureCached();
    }
    return totalCache;
  }

  /**
   * Runs the aggregation pass unless a racing call already did; returns this for the caches. The
   * loop visits the stake entries exactly as the uncached methods did, accumulating the per-pool
   * sums and the {@code Math.addExact} total together — so both cached values equal their
   * recomputed originals entry for entry (non-delegated stake contributes to neither).
   */
  private synchronized Map<String, Long> ensureCached() {
    Map<String, Long> byPool = byPoolCache;
    if (byPool == null) {
      Map<BytesKey, long[]> byPoolBytes = new HashMap<>();
      long total = 0L;
      for (Map.Entry<Credential, Long> entry : stake.entrySet()) {
        byte[] pool = delegations.get(entry.getKey());
        if (pool != null) {
          byPoolBytes.computeIfAbsent(BytesKey.of(pool), k -> new long[1])[0] += entry.getValue();
          total = Math.addExact(total, entry.getValue());
        }
      }
      Map<String, Long> built = HashMap.newHashMap(byPoolBytes.size());
      byPoolBytes.forEach((pool, poolTotal) -> built.put(pool.toHex(), poolTotal[0]));
      byPool = Collections.unmodifiableMap(built);
      // Publish the total before the map: a reader that sees a non-null map must see the total.
      totalCache = total;
      byPoolCache = byPool;
    }
    return byPool;
  }

  @Override
  public boolean equals(Object o) {
    if (o == this) {
      return true;
    }
    if (!(o instanceof StakeSnapshot that)) {
      return false;
    }
    return Objects.equals(stake, that.stake)
        && Objects.equals(delegations, that.delegations)
        && Objects.equals(poolVrfs, that.poolVrfs)
        && Objects.equals(poolParams, that.poolParams);
  }

  @Override
  public int hashCode() {
    return Objects.hash(stake, delegations, poolVrfs, poolParams);
  }

  @Override
  public String toString() {
    return "StakeSnapshot[stake="
        + stake
        + ", delegations="
        + delegations
        + ", poolVrfs="
        + poolVrfs
        + ", poolParams="
        + poolParams
        + "]";
  }
}
