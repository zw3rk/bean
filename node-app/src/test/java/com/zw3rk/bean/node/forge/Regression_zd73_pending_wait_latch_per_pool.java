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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD73: the pending-block wait's once-per-slot latch lives in each {@link ForgePendingWait#wrap}
 * instance and is keyed to the slot alone, so ONE instance shared by every pool's ForgeLoop let a
 * second elected pool's only consult for the slot skip the wait and forge a sibling on the
 * pre-adoption tip. The wiring now wraps once per pool; these tests pin the contract it relies on:
 * the latch is per instance (a second pool's own instance waits) and per slot (a re-consult of the
 * same instance for the same slot, the TIP_MOVED re-forge, does not wait again).
 */
final class Regression_zd73_pending_wait_latch_per_pool {

  private static final long LED_SLOT = 111;

  private static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(
        new ChainDb.Block(0, 100, new byte[32], new byte[0], new byte[] {1}, new byte[] {2}));
    return db;
  }

  private static ForgeLoop.ForgeableGate gate(ChainDb db, ForgePendingWait.Stats stats) {
    // A pending candidate one block above the tip, from an earlier slot, never adopted: every
    // consult that is allowed to wait waits out the (short) bound and counts one timeout.
    return ForgePendingWait.wrap(
        null,
        db,
        () ->
            new BestCandidateTip(
                new SelectView(1, 108, new byte[0], 0, new byte[0]), new byte[32]),
        s -> Long.MAX_VALUE / 2,
        () -> 0L,
        null,
        30,
        stats);
  }

  /** (+) a pool with its own wrap waits even though another pool already consulted that slot. */
  @Test
  void eachPoolsOwnWrapWaitsForTheSlot(@TempDir Path dir) {
    ChainDb db = chain(dir);
    Optional<ImmutableDb.StoredBlock> tip = db.tip();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate pool1 = gate(db, stats);
    ForgeLoop.ForgeableGate pool2 = gate(db, stats);
    pool1.decide(LED_SLOT, tip);
    pool2.decide(LED_SLOT, tip);
    assertEquals(2, stats.timeout(), "both pools waited for the pending block");
  }

  /** (-) one wrap shared by two consults of the same slot waits once: the latch is per slot. */
  @Test
  void aSharedWrapWaitsOnlyOncePerSlot(@TempDir Path dir) {
    ChainDb db = chain(dir);
    Optional<ImmutableDb.StoredBlock> tip = db.tip();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate shared = gate(db, stats);
    shared.decide(LED_SLOT, tip);
    shared.decide(LED_SLOT, tip);
    assertEquals(1, stats.timeout(), "the second consult of the slot skipped the wait");
  }
}
