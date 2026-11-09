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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.node.forge.ForgePendingWait;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD73 at the wiring seam: {@link ProducerWiring#pendingWaitGatePerPool} must hand every pool its
 * own pending-wait gate. The once-per-slot latch lives in each gate, so a factory that returned one
 * shared instance would let the second pool skip the wait.
 */
final class Regression_zd73_producer_wiring_gates_per_pool {

  /** (+) two pools drawing from the factory each wait for the same slot. */
  @Test
  void eachPoolDrawingFromTheFactoryWaits(@TempDir Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(
        new ChainDb.Block(0, 100, new byte[32], new byte[0], new byte[] {1}, new byte[] {2}));
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    Supplier<ForgeLoop.ForgeableGate> factory =
        ProducerWiring.pendingWaitGatePerPool(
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
    ForgeLoop.ForgeableGate pool1 = factory.get();
    ForgeLoop.ForgeableGate pool2 = factory.get();
    pool1.decide(111, db.tip());
    pool2.decide(111, db.tip());
    assertEquals(2, stats.timeout(), "both pools waited: the gates are distinct instances");
  }
}
