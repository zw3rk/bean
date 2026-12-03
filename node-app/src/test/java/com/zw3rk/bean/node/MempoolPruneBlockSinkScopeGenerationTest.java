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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class MempoolPruneBlockSinkScopeGenerationTest {

  @Test
  void olderScopeCloseCannotClearNewerReorgExclusion() throws Exception {
    assertOlderClosePreservesNewScope(false, false);
  }

  @Test
  void olderBatchAndScopeCloseCannotClearNewerReorgExclusion() throws Exception {
    assertOlderClosePreservesNewScope(true, false);
  }

  @Test
  void olderCloseCannotClearNewerForwardAdoptionVerdict() throws Exception {
    assertOlderClosePreservesNewScope(false, true);
  }

  private static void assertOlderClosePreservesNewScope(boolean batch, boolean forward)
      throws Exception {
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    LedgerPoint tip = new LedgerPoint(10, new byte[32]);
    mempool.publishRevalidatedAt(tip);
    CountDownLatch gate = new CountDownLatch(1);
    try (MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool)) {
      sink.workerGateForTest(gate);
      sink.setAsync(true);
      try {
        // Queue the old close behind a stopped worker, then open the next scope on the adoption
        // thread. This deterministically reproduces the worker lag without sleeps or timing bets.
        try (BlockSink.AdoptionScope oldScope = sink.adoptionScope()) {
          if (batch) {
            sink.beginReorgBatch();
            sink.endReorgBatch();
          }
        }
        try (BlockSink.AdoptionScope newerScope = sink.adoptionScope()) {
          if (forward) {
            sink.rollbackTo(tip);
          }
          assertTrue(mempool.reorgInFlight());
          assertEquals(forward, mempool.forwardAdoptionInFlight());
          gate.countDown();
          assertTrue(sink.awaitReconciled(10, TimeUnit.SECONDS), "old work must drain");
          assertTrue(mempool.reorgInFlight(), "older closes must preserve the active scope");
          assertEquals(
              forward,
              mempool.forwardAdoptionInFlight(),
              "older closes must preserve the newer scope's forward verdict");
        }
        assertTrue(sink.awaitReconciled(10, TimeUnit.SECONDS), "new scope close must drain");
        assertFalse(mempool.reorgInFlight(), "the owning scope close releases exclusion");
        assertFalse(mempool.forwardAdoptionInFlight());
      } finally {
        gate.countDown();
      }
    }
  }
}
