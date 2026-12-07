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
import java.util.HashMap;
import java.util.Map;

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
 */
public record StakeSnapshot(
    Map<Credential, Long> stake,
    Map<Credential, byte[]> delegations,
    Map<String, byte[]> poolVrfs,
    Map<String, PoolParameters> poolParams) {

  /**
   * The stake map is held as a {@link CredentialLongMap} (parallel key and {@code long} arrays, no
   * node and no boxed value per credential) behind an unmodifiable {@code Map} view: a mainnet
   * snapshot has ~1.5 M credentials and three or more are live at once. A map that is already such
   * a view is kept as is; any other is copied once.
   */
  public StakeSnapshot {
    if (stake != null && CredentialLongMap.ownerOf(stake) == null) {
      stake = CredentialLongMap.copyOf(stake).asMapView();
    }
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

  /**
   * Aggregate stake by pool: each delegated credential's stake is added to its pool, keyed by the
   * pool id's hex (28-byte hash). Credentials with no delegation contribute to no pool.
   */
  public Map<String, Long> stakeByPool() {
    Map<BytesKey, long[]> byPoolBytes = new HashMap<>();
    for (Map.Entry<Credential, Long> entry : stake.entrySet()) {
      byte[] pool = delegations.get(entry.getKey());
      if (pool != null) {
        byPoolBytes.computeIfAbsent(BytesKey.of(pool), k -> new long[1])[0] += entry.getValue();
      }
    }
    Map<String, Long> byPool = HashMap.newHashMap(byPoolBytes.size());
    byPoolBytes.forEach((pool, total) -> byPool.put(pool.toHex(), total[0]));
    return byPool;
  }

  /**
   * The sum of the delegated credentials' frozen stake, without the per-pool grouping {@link
   * #stakeByPool} builds: the same membership test ({@code delegations.get(credential) != null}),
   * so this total equals the sum of that map's values — for call sites that need the total but not
   * the distribution (the set/go totals of a boundary read-out), skipping the grouping saves a full
   * pass of key allocations, hashing and hex encoding.
   */
  public long totalStake() {
    long total = 0L;
    for (Map.Entry<Credential, Long> entry : stake.entrySet()) {
      if (delegations.get(entry.getKey()) != null) {
        total = Math.addExact(total, entry.getValue());
      }
    }
    return total;
  }
}
