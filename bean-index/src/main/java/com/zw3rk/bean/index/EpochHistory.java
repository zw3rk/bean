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

import com.zw3rk.bean.ledger.conway.Pots;
import java.util.Map;
import java.util.Objects;

/**
 * An <b>immutable</b> snapshot of one settled epoch's ledger-accounting aggregates, retained by
 * {@link LedgerAccountingHistory} so the cardanoscan HISTORICAL epoch pages ({@code /epoch/:x} for
 * a past epoch) serve real data rather than stubs. Captured by {@link LedgerAccountingProjection}
 * at the epoch-boundary tick — the {@code set} distribution + per-pool block counts + pots of the
 * epoch that just completed, before {@link
 * com.zw3rk.bean.ledger.conway.LedgerState#tickEpoch(com.zw3rk.bean.ledger.conway.RewardsCalculator.Result)}
 * rotates the snapshots and applies the reward update.
 *
 * <p><b>Why these are settled/immutable.</b> Under Praos the rollback journal is bounded by the
 * security parameter {@code k} (~2160 blocks; {@code InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH}),
 * which is strictly smaller than one epoch's worth of blocks ({@code epochLength · f} — on testnet
 * 86400·1/20 = 4320 blocks, on mainnet 432000·1/20 = 21600). So a rollback can never span a full
 * epoch, and reverting a boundary tick requires rolling <em>into</em> the just-completed epoch —
 * which makes it the current epoch again, at which point the historical pages serve it live (see
 * {@code ScanEpochApi}) and a re-crossing overwrites this snapshot in {@link
 * LedgerAccountingHistory} keyed by epoch. Hence a retained snapshot that is served (epoch &lt;
 * currentEpoch) is always consistent with the current chain, and the store needs no explicit
 * rollback awareness for already retained epochs.
 *
 * @param epoch the epoch this snapshot describes (the epoch that just completed at the boundary)
 * @param pots the money pots (treasury / reserves / accumulated {@code fees}) at the end of the
 *     epoch, before the boundary reward update moved them; never {@code null}
 * @param totalActiveStake the total active stake (lovelace) that governed leadership in the epoch
 *     (the aggregate of the {@code set} snapshot)
 * @param poolCount the number of pools with active stake in the epoch's leadership distribution
 * @param rewardsPaid the total lovelace credited to reward accounts by the reward update applied
 *     crossing this epoch's boundary ({@code 0} in σ-rotation mode, where no reward update runs)
 * @param activeStakePerPool pool-id hex → the pool's absolute active stake (lovelace) in the epoch
 * @param blocksPerPool pool-id hex → the number of blocks the pool produced during the epoch
 *     ({@code nesBcur} at the boundary)
 * @param txCount the total number of transactions in the epoch's blocks (the running per-epoch tx
 *     counter the projection folds, captured at the boundary; {@code 0} when the counter was not
 *     tracked at capture time)
 */
public record EpochHistory(
    long epoch,
    Pots pots,
    long totalActiveStake,
    int poolCount,
    long rewardsPaid,
    Map<String, Long> activeStakePerPool,
    Map<String, Long> blocksPerPool,
    long txCount) {

  /** Defensively copies the maps into unmodifiable ones so the record is deeply immutable. */
  public EpochHistory {
    Objects.requireNonNull(pots, "pots");
    activeStakePerPool = Map.copyOf(activeStakePerPool);
    blocksPerPool = Map.copyOf(blocksPerPool);
  }

  /**
   * Back-compatible constructor without a per-epoch transaction count ({@code txCount = 0}) — the
   * shape retained before task&nbsp;#21 wired the tx counter; kept so callers/tests that do not
   * supply a tx count still compile.
   */
  public EpochHistory(
      long epoch,
      Pots pots,
      long totalActiveStake,
      int poolCount,
      long rewardsPaid,
      Map<String, Long> activeStakePerPool,
      Map<String, Long> blocksPerPool) {
    this(
        epoch,
        pots,
        totalActiveStake,
        poolCount,
        rewardsPaid,
        activeStakePerPool,
        blocksPerPool,
        0L);
  }

  /** Total blocks produced during the epoch (Σ over pools of {@code nesBcur}). */
  public long blockCount() {
    long total = 0;
    for (long v : blocksPerPool.values()) {
      total += v;
    }
    return total;
  }

  /** The epoch's accumulated transaction fees (the snapshot's {@code ssFee} at the boundary). */
  public long fees() {
    return pots.fees();
  }
}
