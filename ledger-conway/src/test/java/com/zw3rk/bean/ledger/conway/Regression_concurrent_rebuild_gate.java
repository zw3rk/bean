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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An enactment {@code setProtocolParams} and another rebuild (a second enactment, or a prune that
 * still owes one) can pass off the monitor at the same time. The first to commit must not open the
 * forge while the other pass is still owed.
 */
final class Regression_concurrent_rebuild_gate {

  @Test
  @Timeout(60)
  @DisplayName("(-) the first of two in-flight rebuilds does not open the forge")
  void theFirstFinisherDoesNotOpenTheForge() throws Exception {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1L << 20);
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    mempool.pauseNextOffMonitorPass(arrived, go);
    Thread first =
        new Thread(
            () -> mempool.setProtocolParams(new ProtocolParams(0, 0)), "rebuild-first");
    first.start();
    assertTrue(arrived.await(30, TimeUnit.SECONDS), "the first rebuild did not leave the monitor");
    Thread second =
        new Thread(
            () -> mempool.setProtocolParams(new ProtocolParams(1, 0)), "rebuild-second");
    second.start();
    second.join();
    assertTrue(first.isAlive(), "the first rebuild must still be in flight");
    assertTrue(
        mempool.forgeRebuildPending(),
        "the first of two in-flight rebuilds cleared the forge gate while another was still owed");
    go.countDown();
    first.join();
    assertFalse(mempool.forgeRebuildPending(), "the last owed rebuild releases the forge");
    assertEquals(0L, mempool.forgeViewEpoch() & 1L, "a finished pair of rebuilds leaves an even epoch");
    assertEquals(0, mempool.forgeSnapshot().size());
  }
}
