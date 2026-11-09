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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD57: {@link HistoryRetention#startPruner} keyed the prune horizon on the volatile tip, which
 * runs up to k slots ahead of the settled tip its javadoc (and the sibling EB collector) name, so a
 * node kept up to k slots less settled history than the configured window.
 */
final class Regression_zd57_pruner_frontier_is_the_settled_tip {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  @Test
  void theFrontierIsTheSettledTipNotTheVolatileTip(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      for (int n = 0; n <= 8; n++) {
        db.addBlock(block(n));
      }
      db.awaitSettled();
      long tipSlot = db.tip().orElseThrow().slotNo();
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      assertTrue(settledSlot < tipSlot, "the fixture keeps k blocks volatile");

      long frontier = HistoryRetention.prunerFrontier(db).getAsLong();

      assertEquals(settledSlot, frontier);
    }
  }

  @Test
  void anEmptyStoreHasNothingToPrune(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      assertEquals(0L, HistoryRetention.prunerFrontier(db).getAsLong());
    }
  }
}
