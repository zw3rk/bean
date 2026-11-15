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
 * HC62 follow-up: the CON-22 high-water mark ({@link ChainDb#highWaterBlockNo}) only ever rose, so
 * after a TRUSTED deep re-anchor (#183, {@code rollbackTo(hash, true)}) left the tip more than
 * {@code k} below it, every later rollback was measured from the abandoned chain's height: the
 * store refused honest {@code <= k} rollbacks on the adopted chain, and the ChainSync guard (which
 * reads the same mark since HC62) banned the peers that sent them. The mark is now re-seated on the
 * new tip when a trusted re-anchor goes deeper than {@code k}.
 */
final class Regression_hc62_trusted_reanchor_reseats_high_water {

  private static final int K = 4;
  private static final int TOP = 30;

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

  /**
   * A store holding blocks 0..30 with (nearly) all of them still volatile: the settler is gated
   * while they are added, so the trusted re-anchor below can target a block deep in the fragment.
   */
  private static ChainDb store(Path dir, CountDownLatch gate) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb.SettleAppender gated =
        (bn, sl, h, hd, bd) -> {
          try {
            gate.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, K, gated);
    for (int i = 0; i <= TOP; i++) {
      assertTrue(db.addBlock(block(i)), "block " + i + " links");
    }
    assertEquals(TOP, db.highWaterBlockNo());
    return db;
  }

  /** (−) After a trusted re-anchor 10 below the mark, a 1-deep rollback on the new chain works. */
  @Test
  @Timeout(60)
  void aTrustedDeepReanchorReseatsTheMark(@TempDir Path dir) {
    CountDownLatch gate = new CountDownLatch(1);
    ChainDb db = store(dir, gate);
    try {
      gate.countDown(); // the fenced re-anchor pauses the settler right after the first settle
      assertTrue(db.rollbackTo(hash(20), true), "trusted deep re-anchor to block 20");
      assertEquals(20, db.tip().orElseThrow().blockNo());
      assertEquals(20, db.highWaterBlockNo(), "the abandoned chain's height no longer counts");
      assertTrue(db.rollbackTo(hash(19)), "an ordinary 1-deep rollback on the adopted chain");
    } finally {
      gate.countDown();
      db.close();
    }
  }

  /** (+) A trusted re-anchor that stays within k keeps the mark: CON-22 still binds. */
  @Test
  @Timeout(60)
  void aShallowTrustedReanchorKeepsTheMark(@TempDir Path dir) {
    CountDownLatch gate = new CountDownLatch(1);
    ChainDb db = store(dir, gate);
    try {
      gate.countDown();
      assertTrue(db.rollbackTo(hash(28), true));
      assertEquals(TOP, db.highWaterBlockNo());
      assertFalse(db.rollbackTo(hash(25)), "30 - 25 = 5 > k from the kept mark (CON-22)");
    } finally {
      gate.countDown();
      db.close();
    }
  }
}
