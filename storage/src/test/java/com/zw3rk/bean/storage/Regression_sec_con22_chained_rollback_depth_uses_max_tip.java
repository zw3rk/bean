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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for SECURITY CON-22: the {@link ChainDb} class Javadoc claims the asynchronous settle
 * backlog ({@code MAX_SETTLE_BACKLOG = 4096}) never widens the accepted rollback target set, but
 * {@code rollbackDepthExceedsK} measured depth from the <em>current</em> mutable tip ({@code
 * currentTip - target > k}). A sequence of back-to-back structural rollbacks, each stepping
 * backward by {@code <= k} blocks, could therefore walk all the way back through the entire
 * unsettled fragment to the settled tip — an effective multi-step rollback depth of {@code k +
 * backlog} (up to {@code k + 4096}) — and expose the CON-1 settle front.
 *
 * <p>The fix measures rollback depth from the maximum observed tip ({@code maxTipBlockNo}): the
 * total displacement of a rollback sequence from the high-water mark must stay within {@code k}, so
 * chained {@code <= k} steps can no longer span the backlog. With {@code k = 4} and a high-water
 * mark of 10, stepping back to 6 (total depth 4) stays legal while stepping on to 5 (total depth 5)
 * is refused.
 */
final class Regression_sec_con22_chained_rollback_depth_uses_max_tip {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  @Test
  @Timeout(60)
  void chainedStepwiseRollbacksCannotWalkBackPastKFromTheHighWaterMark(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 4;

    // Gate the settler so blocks 0..10 accumulate in the volatile fragment (a catch-up backlog
    // far beyond k), then open the gate before rolling back.
    CountDownLatch gate = new CountDownLatch(1);
    ChainDb.SettleAppender gated =
        (bn, sl, h, hd, bd) -> {
          try {
            gate.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(bn, sl, h, hd, bd);
        };

    ChainDb db = new ChainDb(immutable, k, gated);
    try {
      for (int i = 0; i <= 10; i++) {
        assertTrue(db.addBlock(block(i)), "block " + i + " links");
      }
      assertEquals(10, db.tip().orElseThrow().blockNo(), "high-water mark is block 10");
      gate.countDown();

      // Each step is <= k from the current tip, so every one of them looks legal in isolation.
      assertTrue(db.rollbackTo(hash(9)));
      assertTrue(db.rollbackTo(hash(8)));
      assertTrue(db.rollbackTo(hash(7)));
      assertTrue(db.rollbackTo(hash(6)), "total depth 10 - 6 = 4 <= k stays legal");
      assertEquals(6, db.tip().orElseThrow().blockNo());
      assertFalse(
          db.rollbackTo(hash(5)),
          "total depth 10 - 5 = 5 exceeds k = 4 from the high-water mark (CON-22)");
      assertEquals(6, db.tip().orElseThrow().blockNo(), "refused rollback changes nothing");
    } finally {
      gate.countDown();
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void forwardProgressRePaysTheRollbackBudget(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 4;

    try (ChainDb db = new ChainDb(immutable, k)) {
      for (int i = 0; i <= 10; i++) {
        assertTrue(db.addBlock(block(i)), "block " + i + " links");
      }
      db.awaitSettled();
      // A single rollback within k of the high-water mark stays legal ...
      assertTrue(db.rollbackTo(hash(8)));
      assertEquals(8, db.tip().orElseThrow().blockNo());
      // ... and re-extending past the old mark restores the full budget from the new mark.
      assertTrue(db.addBlock(block(9)));
      assertTrue(db.addBlock(block(10)));
      assertTrue(db.addBlock(block(11)));
      assertTrue(db.rollbackTo(hash(8)), "depth 11 - 8 = 3 <= k from the new mark stays legal");
      assertEquals(8, db.tip().orElseThrow().blockNo());
    }
  }
}
