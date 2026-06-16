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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for the {@code G1c-rewards-live} σ-drift. A node bootstrapped from a Conway snapshot
 * must seed the <em>current</em> epoch's per-pool block counts ({@code nesBcur}), not just the
 * previous epoch's ({@code nesBprev}). A Mithril snapshot sits near the <b>end</b> of its epoch
 * (measured: snapshot@1329 already held 3336 of epoch 1329's ~3362 blocks), so discarding {@code
 * nesBcur} loses almost the whole epoch's count. At the first boundary the rotation {@code nesBprev
 * ← nesBcur} then carries an almost-empty count, and the reward calculation two epochs out
 * under-credits exactly the pools that made the lost blocks — a per-pool (ratio-changing) deficit
 * that drifts σ low and flips leader-election decisions ({@code BlockCountSeedDriftIT} quantifies
 * it against two consecutive-epoch snapshots).
 *
 * <p>The invariant this guards: after a boundary, a pool's {@code nesBprev} must equal the blocks
 * it made across the <em>whole</em> snapshot epoch — the {@code nesBcur} seeded from the snapshot
 * <b>plus</b> the blocks the live follow recorded after the snapshot point — never just the live
 * remainder.
 */
final class Regression_nesbcur_seed_block_count_drift {

  private static String pool(int b) {
    byte[] id = new byte[28];
    java.util.Arrays.fill(id, (byte) b);
    return HexFormat.of().formatHex(id);
  }

  @Test
  void seededNesBcurPlusLiveBlocksSurviveTheBoundaryAsNesBprev() {
    String madePreBoot = pool(0xBB); // a pool that made blocks BEFORE the bootstrap snapshot point
    String madeLive = pool(0xCC); // a pool that made blocks the live follow itself observed
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());

    LedgerState s = new LedgerState();
    // Bootstrap exactly as FullNodeMain does: seed nesBprev (epoch e-1) and nesBcur (epoch e so
    // far).
    s.seedBlocksPrevEpoch(Map.of(pool(0xAA), 5L)); // epoch e-1, rotates out at the boundary
    s.seedBlocksThisEpoch(
        Map.of(madePreBoot, 7L)); // epoch e, already made before the snapshot point
    s.seedSnapshots(empty, empty, empty, 300L);

    // The live follow then records blocks from the snapshot point forward, in epoch e.
    s.recordBlock(madeLive);
    s.recordBlock(madeLive);
    s.recordBlock(madePreBoot); // same pool makes one more after the snapshot point

    // Cross the e→(e+1) boundary: nesBprev ← nesBcur.
    s.tickEpoch();
    assertEquals(301L, s.currentEpoch());

    // nesBprev now reflects the FULL epoch e: 7 seeded + 1 live for madePreBoot, 2 live for
    // madeLive.
    assertEquals(
        8L,
        s.blocksPrevEpochOf(madePreBoot),
        "pre-bootstrap blocks (seeded nesBcur) must survive the boundary, not be discarded");
    assertEquals(2L, s.blocksPrevEpochOf(madeLive), "live-recorded blocks counted too");
    // epoch e-1's count has rotated out; nesBcur is reset.
    assertEquals(0L, s.blocksPrevEpochOf(pool(0xAA)));
    assertEquals(0L, s.blocksThisEpochOf(madePreBoot));
  }
}
