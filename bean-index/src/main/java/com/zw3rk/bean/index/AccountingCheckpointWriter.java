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

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Writes a settled ledger-accounting checkpoint from a live {@link LedgerAccountingProjection}
 * (task&nbsp;#73) — the single place the two catch-up stages ({@link AccountingBootstrapCatchup},
 * {@link AccountingRelayCatchup}) assemble the on-disk {@link AccountingCheckpointStore} payload
 * from the projection's state, so they cannot drift.
 *
 * <p>Two modes, chosen by {@code complete}:
 *
 * <ul>
 *   <li><b>complete</b> — a from-genesis fold captured the whole UTxO, so the checkpoint carries
 *       the <em>full</em> state: the {@link LedgerState.Snapshot} (σ / rewards / pots / cert
 *       state), the complete live incremental stake (per-credential aggregate + per-output index),
 *       and the projection's monotone accumulators (in-progress tx count, lifetime per-pool blocks
 *       + rewards). A next restart restores this and folds only the settled delta — no genesis
 *       re-fold.
 *   <li><b>snapshot-style</b> — a snapshot seed did not fold the whole UTxO, so the checkpoint
 *       carries only the {@link LedgerState.Snapshot} and the restore re-derives the incremental
 *       stake from the persisted index (the pre-#73 {@code v1} behaviour).
 * </ul>
 */
final class AccountingCheckpointWriter {

  private AccountingCheckpointWriter() {}

  /**
   * Write the settled checkpoint for {@code accounting} at {@code tip} into {@code checkpointDir}.
   * A {@code complete} write captures the full from-genesis state; otherwise it writes the
   * σ/pots-only snapshot-style checkpoint whose incremental stake the restore re-derives from the
   * index.
   */
  static ProjectionSnapshot write(
      Path checkpointDir, IndexPoint tip, LedgerAccountingProjection accounting, boolean complete)
      throws IOException {
    LedgerState ledger = accounting.ledger();
    LedgerState.Snapshot snapshot = ledger.snapshot();
    if (!complete) {
      return AccountingCheckpointStore.write(checkpointDir, tip, snapshot);
    }
    AccountingCheckpointStore.LiveStake liveStake =
        new AccountingCheckpointStore.LiveStake(
            true, ledger.incrementalStakeByCredential(), ledger.incrementalStakeIndex());
    AccountingCheckpointStore.Accumulators accumulators =
        new AccountingCheckpointStore.Accumulators(
            accounting.currentEpochTxCount(),
            accounting.lifetimeBlocks(),
            accounting.lifetimePoolRewards());
    return AccountingCheckpointStore.write(checkpointDir, tip, snapshot, liveStake, accumulators);
  }
}
