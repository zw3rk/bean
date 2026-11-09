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

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD59: the history-retention prune floor must be the slot of the overlay's DURABLE resume point,
 * so a restart's resume point is never pruned. {@code LocalServicesStage} passed the overlay's live
 * applied point instead, which advances on every block, silently disarming the pruner's cap.
 */
final class Regression_zd59_prune_floor_is_the_durable_checkpoint {

  private static byte[] hashFor(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  @Test
  void theFloorStaysAtTheDurableResumePointWhileTheLivePointAdvances(@TempDir Path dir)
      throws Exception {
    LedgerPoint base = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore raw =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 3, 1, null);

      lsm.setLivePoint(new LedgerPoint(500, hashFor(50))); // the follow advanced, nothing settled

      assertEquals(500L, lsm.currentPoint().slot(), "the live point moved");
      assertEquals(
          100L,
          LocalServicesStage.pruneCheckpointFloor(lsm),
          "the floor is the durable resume point, not the live one");
    }
  }

  @Test
  void noOverlayLeavesTheFloorOpen() {
    assertEquals(Long.MAX_VALUE, LocalServicesStage.pruneCheckpointFloor(null));
  }
}
