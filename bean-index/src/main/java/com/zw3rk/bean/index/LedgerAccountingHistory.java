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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * <p><b>Bounded, never a silent cap.</b> Only the newest {@code maxEpochs} epochs are retained;
 * evicting the oldest entry logs the eviction (per the "no silent caps" rule). Memory scales with
 * {@code maxEpochs × (pools + delegators-that-earned-a-reward)} — the per-credential reward-delta
 * map is the heavy term (≈ one long per active delegator per retained epoch), so operators on large
 * networks tune {@code maxEpochs} accordingly.
 *
 * <p><b>Concurrency.</b> Written by the single ingest/index-writer thread (via the projection) and
 * read concurrently by the HTTP query threads; a {@link ConcurrentSkipListMap} makes that safe
 * without locking and keeps the epochs navigable (ordered range/latest queries).
 */
public final class LedgerAccountingHistory {

  /**
   * Default retained-epoch bound. ~256 epochs ≈ 2 years of testnet (5-day epochs) / ~3.5 years of
   * mainnet — enough for the "recent history" the explorer pages show, while keeping the per-epoch
   * reward-delta maps bounded. Configurable via the constructor / {@code --history-epochs}.
   */
  public static final int DEFAULT_MAX_EPOCHS = 256;

  private final int maxEpochs;

  /** epoch → (aggregate snapshot, per-credential reward deltas credited crossing the boundary). */
  private final ConcurrentNavigableMap<Long, Retained> byEpoch = new ConcurrentSkipListMap<>();

  /** One retained epoch: its aggregate snapshot and the per-credential reward deltas. */
  private record Retained(EpochHistory epoch, Map<Credential, Long> rewardDeltas) {}

  public LedgerAccountingHistory() {
    this(DEFAULT_MAX_EPOCHS);
  }

  public LedgerAccountingHistory(int maxEpochs) {
    if (maxEpochs < 1) {
      throw new IllegalArgumentException("maxEpochs must be >= 1");
    }
    this.maxEpochs = maxEpochs;
  }

  /**
   * Record (or overwrite, last-write-wins) the snapshot for {@code snapshot.epoch()} along with the
   * per-credential reward deltas credited crossing that epoch's boundary, then evict the oldest
   * epochs beyond the retention bound (logging each eviction — no silent caps).
   *
   * @param snapshot the completed epoch's aggregate snapshot
   * @param rewardDeltas stake credential → reward credited crossing this epoch's boundary (empty in
   *     σ-rotation mode); defensively copied
   */
  public void record(EpochHistory snapshot, Map<Credential, Long> rewardDeltas) {
    byEpoch.put(snapshot.epoch(), new Retained(snapshot, Map.copyOf(rewardDeltas)));
    while (byEpoch.size() > maxEpochs) {
      Map.Entry<Long, Retained> oldest = byEpoch.pollFirstEntry();
      if (oldest == null) {
        break;
      }
      System.out.println(
          "[bean-index] epoch-history retention: evicted epoch "
              + oldest.getKey()
              + " (bound "
              + maxEpochs
              + " epochs)");
    }
  }

  /** The retained aggregate snapshot for {@code epoch}, or empty if not retained. */
  public Optional<EpochHistory> epoch(long epoch) {
    Retained r = byEpoch.get(epoch);
    return r == null ? Optional.empty() : Optional.of(r.epoch());
  }

  /**
   * The reward credited to {@code credential} crossing {@code epoch}'s boundary ({@code 0} if
   * none).
   */
  public long rewardAt(long epoch, Credential credential) {
    Retained r = byEpoch.get(epoch);
    return r == null ? 0L : r.rewardDeltas().getOrDefault(credential, 0L);
  }

  /**
   * The per-epoch reward history of {@code credential}: for every retained epoch (ascending), the
   * reward it was credited crossing that epoch's boundary. Includes epochs with a {@code 0} amount
   * so the schema is stable and gaps are explicit; a caller may filter.
   */
  public List<EpochReward> rewardHistoryOf(Credential credential) {
    List<EpochReward> out = new ArrayList<>(byEpoch.size());
    for (Map.Entry<Long, Retained> e : byEpoch.entrySet()) {
      out.add(
          new EpochReward(e.getKey(), e.getValue().rewardDeltas().getOrDefault(credential, 0L)));
    }
    return out;
  }

  /** One (epoch, reward-amount) point of a reward account's per-epoch reward history. */
  public record EpochReward(long epoch, long reward) {}

  /** The lowest retained epoch, or empty when the store is empty. */
  public OptionalLong earliestEpoch() {
    return byEpoch.isEmpty() ? OptionalLong.empty() : OptionalLong.of(byEpoch.firstKey());
  }

  /** The highest retained epoch, or empty when the store is empty. */
  public OptionalLong latestEpoch() {
    return byEpoch.isEmpty() ? OptionalLong.empty() : OptionalLong.of(byEpoch.lastKey());
  }

  /** Whether {@code epoch}'s snapshot is currently retained. */
  public boolean contains(long epoch) {
    return byEpoch.containsKey(epoch);
  }

  public boolean isEmpty() {
    return byEpoch.isEmpty();
  }

  public int size() {
    return byEpoch.size();
  }

  /** The configured retention bound (number of most-recent epochs kept). */
  public int maxEpochs() {
    return maxEpochs;
  }
}
