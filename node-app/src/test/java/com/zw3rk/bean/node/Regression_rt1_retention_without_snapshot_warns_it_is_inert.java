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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.RetentionPolicy;
import org.junit.jupiter.api.Test;

/**
 * RT1 (release item 3, history truncation): a node started without {@code --snapshot} replays its
 * ledger from block 0 at every boot, so {@code LocalServicesStage} pins its prune floor at slot 0
 * (STO25-1) and the pruner never removes a block. With {@code --history-retention} set, the node
 * still logged "pruning settled blocks below the horizon", and the operator got an unbounded store
 * without being told. The node now warns that the window has no effect there.
 */
final class Regression_rt1_retention_without_snapshot_warns_it_is_inert {

  @Test
  void aWindowOnAFromGenesisNodeIsReportedAsInert() {
    assertTrue(
        HistoryRetention.inertRetentionWarning(RetentionPolicy.ofSlots(3_600), true)
            .orElseThrow()
            .contains("no effect"),
        "a window the from-genesis floor disarms must be reported");
  }

  @Test
  void aSnapshotNodeOrTheArchivalDefaultIsNotWarned() {
    assertTrue(
        HistoryRetention.inertRetentionWarning(RetentionPolicy.ofSlots(3_600), false).isEmpty(),
        "a snapshot node prunes; no warning");
    assertTrue(
        HistoryRetention.inertRetentionWarning(RetentionPolicy.none(), true).isEmpty(),
        "archival keeps everything by request; no warning");
  }
}
