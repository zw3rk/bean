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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CredentialRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * A <b>bounded</b> retention store of per-epoch {@link EpochHistory} snapshots (plus the per-epoch
 * per-credential reward deltas), keyed by epoch, backing the cardanoscan HISTORICAL pages — the
 * epoch page ({@code /epoch/:x} for a settled epoch) and the reward-account reward history ({@code
 * /api/v1/rewardAccount/history}).
 *
 * <p><b>Settled ⇒ no rollback awareness needed.</b> {@link LedgerAccountingProjection} captures one
 * snapshot per epoch at the boundary tick, keyed by the epoch that just completed. A retained epoch
 * that is <em>served</em> (i.e. strictly below the projection's current epoch) can never be
 * invalidated by a rollback: under Praos a rollback is bounded by {@code k} blocks, which is less
 * than one epoch of blocks, so reverting a boundary tick necessarily drops the current epoch back
 * <em>into</em> the just-completed epoch — making it current again (served live, not from here),
 * and a re-crossing overwrites this store's entry (keyed by epoch). See {@link EpochHistory} for
 * the full argument. Consequently {@link #record} simply {@code put}s by epoch (last write wins)
 * and the store carries no inverse-op journal.
 *
 * <p><b>Bounded, never a silent cap.</b> Two independent bounds, because the two retained things
 * have wildly different sizes: the per-epoch <b>aggregate</b> snapshot is pool-scale (~thousands)
 * and is kept for {@code maxEpochs} (default 256 — deep + cheap), while the per-epoch
 * <b>per-credential reward deltas</b> are delegator-scale (~1M on mainnet) and are kept only for
 * the far shallower {@code maxRewardEpochs} (default 16). Evicting the oldest entry of either logs
 * it (the "no silent caps" rule). This keeps the historical epoch pages deep without the
 * reward-delta maps blowing up heap on a large network; both are tunable ({@code --history-epochs}
 * / {@code --history-reward-epochs}).
 *
 * <p><b>Concurrency.</b> Written by the single ingest/index-writer thread (via the projection) and
 * read concurrently by the HTTP query threads; a {@link ConcurrentSkipListMap} makes that safe
 * without locking and keeps the epochs navigable (ordered range/latest queries).
 */
public final class LedgerAccountingHistory {

  /**
   * Default bound for the (cheap) per-epoch <b>aggregate</b> snapshots — pools only, so ~256 epochs
   * (≈ 2 years testnet / 3.5 years mainnet) costs little. Configurable via {@code
   * --history-epochs}.
   */
  public static final int DEFAULT_MAX_EPOCHS = 256;

  /**
   * Default bound for the (heavy) per-epoch <b>per-credential reward-delta</b> maps — one long per
   * active delegator per epoch (~1M on mainnet), so this is kept far shallower than the aggregates.
   * Configurable via {@code --history-reward-epochs}. Held ≤ {@link #maxEpochs}.
   */
  public static final int DEFAULT_MAX_REWARD_EPOCHS = 16;

  private final int maxEpochs; // aggregate snapshots kept (cheap: pool-scale)
  private final int
      maxRewardEpochs; // per-credential reward-delta maps kept (heavy: delegator-scale)

  /** epoch → the (cheap) aggregate snapshot. */
  private final ConcurrentNavigableMap<Long, EpochHistory> aggregates =
      new ConcurrentSkipListMap<>();

  /** epoch → the (heavy) per-credential reward deltas credited crossing that boundary. */
  private final ConcurrentNavigableMap<Long, Map<Credential, Long>> rewardDeltas =
      new ConcurrentSkipListMap<>();

  public LedgerAccountingHistory() {
    this(DEFAULT_MAX_EPOCHS, DEFAULT_MAX_REWARD_EPOCHS);
  }

  /** Both bounds equal (the simple single-cap form). */
  public LedgerAccountingHistory(int maxEpochs) {
    this(maxEpochs, maxEpochs);
  }

  /**
   * @param maxEpochs how many most-recent epochs' aggregate snapshots to keep
   * @param maxRewardEpochs how many most-recent epochs' per-credential reward-delta maps to keep
   *     (clamped to {@code ≤ maxEpochs}; the heavy term, so kept shallower)
   */
  public LedgerAccountingHistory(int maxEpochs, int maxRewardEpochs) {
    if (maxEpochs < 1 || maxRewardEpochs < 1) {
      throw new IllegalArgumentException("bounds must be >= 1");
    }
    this.maxEpochs = maxEpochs;
    this.maxRewardEpochs = Math.min(maxRewardEpochs, maxEpochs);
  }

  /**
   * Record (or overwrite, last-write-wins) the aggregate snapshot for {@code snapshot.epoch()} and
   * its per-credential reward deltas, then evict the oldest epochs beyond each bound (logging every
   * eviction — no silent caps). The reward-delta window is the shallower of the two, so an epoch
   * may still have an aggregate snapshot after its reward deltas have been dropped.
   *
   * @param snapshot the completed epoch's aggregate snapshot
   * @param deltas stake credential → reward credited crossing this epoch's boundary (empty in
   *     σ-rotation mode); defensively copied
   */
  public void record(EpochHistory snapshot, Map<Credential, Long> deltas) {
    long epoch = snapshot.epoch();
    aggregates.put(epoch, snapshot);
    rewardDeltas.put(epoch, Map.copyOf(deltas));
    evict(aggregates, maxEpochs, "aggregate");
    evict(rewardDeltas, maxRewardEpochs, "reward-delta");
  }

  private static void evict(ConcurrentNavigableMap<Long, ?> map, int bound, String kind) {
    while (map.size() > bound) {
      Map.Entry<Long, ?> oldest = map.pollFirstEntry();
      if (oldest == null) {
        break;
      }
      System.out.println(
          "[bean-index] epoch-history retention: evicted "
              + kind
              + " for epoch "
              + oldest.getKey()
              + " (bound "
              + bound
              + " epochs)");
    }
  }

  /** The retained aggregate snapshot for {@code epoch}, or empty if not retained. */
  public Optional<EpochHistory> epoch(long epoch) {
    return Optional.ofNullable(aggregates.get(epoch));
  }

  /**
   * The reward credited to {@code credential} crossing {@code epoch}'s boundary ({@code 0} if none
   * or if that epoch's reward deltas have fallen out of the shallower reward-delta window).
   */
  public long rewardAt(long epoch, Credential credential) {
    Map<Credential, Long> deltas = rewardDeltas.get(epoch);
    return deltas == null ? 0L : deltas.getOrDefault(credential, 0L);
  }

  /**
   * The per-epoch reward history of {@code credential}: for every epoch still in the reward-delta
   * window (ascending), the reward it was credited crossing that epoch's boundary. Includes epochs
   * with a {@code 0} amount so the schema is stable and gaps are explicit; a caller may filter.
   */
  public List<EpochReward> rewardHistoryOf(Credential credential) {
    List<EpochReward> out = new ArrayList<>(rewardDeltas.size());
    for (Map.Entry<Long, Map<Credential, Long>> e : rewardDeltas.entrySet()) {
      out.add(new EpochReward(e.getKey(), e.getValue().getOrDefault(credential, 0L)));
    }
    return out;
  }

  /** The retained reward history of an owner-neutral staking credential. */
  public List<EpochReward> rewardHistoryOf(CredentialRef credential) {
    Objects.requireNonNull(credential, "credential");
    return rewardHistoryOf(new Credential(credential.script(), credential.hash()));
  }

  /** One (epoch, reward-amount) point of a reward account's per-epoch reward history. */
  public record EpochReward(long epoch, long reward) {}

  /** The lowest epoch with a retained aggregate snapshot, or empty when the store is empty. */
  public OptionalLong earliestEpoch() {
    return aggregates.isEmpty() ? OptionalLong.empty() : OptionalLong.of(aggregates.firstKey());
  }

  /** The highest epoch with a retained aggregate snapshot, or empty when the store is empty. */
  public OptionalLong latestEpoch() {
    return aggregates.isEmpty() ? OptionalLong.empty() : OptionalLong.of(aggregates.lastKey());
  }

  /** Whether {@code epoch}'s aggregate snapshot is currently retained. */
  public boolean contains(long epoch) {
    return aggregates.containsKey(epoch);
  }

  public boolean isEmpty() {
    return aggregates.isEmpty();
  }

  public int size() {
    return aggregates.size();
  }

  /** The configured aggregate-snapshot retention bound. */
  public int maxEpochs() {
    return maxEpochs;
  }

  /** The configured per-credential reward-delta retention bound. */
  public int maxRewardEpochs() {
    return maxRewardEpochs;
  }
}
