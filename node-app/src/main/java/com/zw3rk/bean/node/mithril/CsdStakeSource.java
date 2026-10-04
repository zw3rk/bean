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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Bean's input to a {@code CardanoStakeDistribution}: the {@code mark} stake snapshot frozen at the
 * boundary INTO an epoch.
 *
 * <p>Upstream signs {@code CardanoStakeDistribution(e)} during epoch {@code e+1} over the
 * distribution the signer observed then: {@code GetStakeSnapshots}, {@code snapshot_mark_pool} per
 * pool, only pools with {@code mark > 0} ({@code
 * internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/pallas_observer.rs:213-235}
 * at mithril {@code 3f6cb73f}). The signer records the observed distribution under epoch+1 ({@code
 * mithril-signer/src/runtime/runner.rs:267-272} and {@code
 * mithril-common/src/entities/epoch.rs:80-82}, {@code offset_to_recording_epoch}). The store offset
 * on retrieval is {@code CARDANO_STAKE_DISTRIBUTION_SNAPSHOT_OFFSET = 2} ({@code
 * mithril-common/src/entities/epoch.rs:42-44,94-97}). Only with the recording step does the +2
 * retrieval offset give: CSD(e) is the mark observed during epoch {@code e+1}, that is bean's mark
 * entering epoch {@code e+1}. The offline replay of mainnet epoch 658 to 659 proved bean's mark
 * equal to the published CSD(658) for all 2,673 pools (H1, plan §8 item 10).
 */
public interface CsdStakeSource {

  /**
   * O(1) readiness probe, taken at the same gate as {@link #markSnapshot}: the snapshots are
   * seeded, the ledger is exactly at {@code enteringEpoch} and the mark is not empty. It never
   * aggregates the mark, so the signer loop may poll it every tick.
   */
  boolean markReady(long enteringEpoch);

  /**
   * Bean's {@code mark} entering {@code enteringEpoch} ({@code hex(poolId) -> lovelace}, {@code >
   * 0} only, an immutable copy). Empty when the ledger is not exactly at {@code enteringEpoch} (the
   * boundary is not folded yet, or the mark has already rotated into {@code set}) or has no seeded
   * snapshots. Empty means "not ready", never "no pools".
   */
  Optional<Map<String, Long>> markSnapshot(long enteringEpoch);

  /**
   * Reads the mark through {@code gate}, so the epoch check and the mark come from ONE fold
   * position (A-MED-24: the snapshots are mutated in place and rotate at the boundary).
   */
  static CsdStakeSource ofLedger(LedgerReadGate gate) {
    return ofLedger(gate, new MithrilMetrics(false));
  }

  /**
   * As {@link #ofLedger(LedgerReadGate)}, and records the time the fold monitor is held by {@link
   * #markSnapshot} under {@link MithrilMetrics.TimerName#MARK_READ} (default-off timer, {@link
   * MithrilMetrics#TIMERS_ENABLED_PROPERTY}).
   */
  static CsdStakeSource ofLedger(LedgerReadGate gate, MithrilMetrics metrics) {
    Objects.requireNonNull(gate, "gate");
    Objects.requireNonNull(metrics, "metrics");
    return new CsdStakeSource() {
      @Override
      public boolean markReady(long enteringEpoch) {
        return Boolean.TRUE.equals(gate.read(ls -> readyOf(ls, enteringEpoch)));
      }

      @Override
      public Optional<Map<String, Long>> markSnapshot(long enteringEpoch) {
        MithrilMetrics.Timing hold =
            metrics.startTimer(
                SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, MithrilMetrics.TimerName.MARK_READ);
        StakeSnapshot mark;
        try {
          mark = gate.read(ls -> markOf(ls, enteringEpoch));
        } finally {
          hold.stop();
        }
        // The record is captured under the gate; its maps are fresh copies made at the boundary
        // and rotate/restore re-point the record rather than mutate it (StakeSnapshots), so the
        // per-credential pass runs outside the fold monitor.
        return Optional.ofNullable(mark).map(CsdStakeSource::positivePools);
      }
    };
  }

  private static boolean readyOf(LedgerState ls, long enteringEpoch) {
    if (ls == null) {
      return false;
    }
    Optional<StakeSnapshots> snaps = ls.stakeSnapshots();
    return snaps.isPresent()
        && snaps.get().currentEpoch() == enteringEpoch
        && !snaps.get().mark().stake().isEmpty();
  }

  /** Under the gate: the epoch check and the mark record, taken at ONE fold position. */
  private static StakeSnapshot markOf(LedgerState ls, long enteringEpoch) {
    if (ls == null) {
      return null;
    }
    Optional<StakeSnapshots> snaps = ls.stakeSnapshots();
    if (snaps.isEmpty() || snaps.get().currentEpoch() != enteringEpoch) {
      return null;
    }
    return snaps.get().mark();
  }

  /** Outside the gate: per-pool aggregation, {@code > 0} only, as an immutable copy. */
  private static Map<String, Long> positivePools(StakeSnapshot mark) {
    Map<String, Long> positive = new HashMap<>();
    mark.stakeByPool()
        .forEach(
            (pool, stake) -> {
              if (stake > 0) {
                positive.put(pool, stake);
              }
            });
    return Map.copyOf(positive);
  }
}
