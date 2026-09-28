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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS23. A lock-free forge read must not observe the new protocol parameters together with the
 * pre-rebuild snapshot while the withhold is still open. {@code setProtocolParams} used to publish
 * {@code forgeValidationSources} and only then arm {@code forgeRebuildPending}.
 */
final class Regression_ws23_forge_sources_before_arm {

  @Test
  @Timeout(30)
  @DisplayName("(-) an open forge view does not pair the new parameters with the old snapshot")
  void anOpenForgeViewDoesNotPairNewParametersWithTheOldSnapshot() throws Exception {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1L << 20);
    List<Mempool.Tx> before = mempool.forgeSnapshot();
    ProtocolParams updated = new ProtocolParams(44, 155_381);
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    mempool.pauseBeforeForgeSourcesPublish(arrived, go);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread writer =
        new Thread(
            () -> {
              try {
                mempool.setProtocolParams(updated);
              } catch (Throwable thrown) {
                failure.set(thrown);
              }
            },
            "ws23-set-protocol-params");
    writer.start();
    try {
      assertTrue(arrived.await(10, TimeUnit.SECONDS), "setProtocolParams did not reach the pause");
      Mempool.ForgeValidationState state = mempool.forgeValidationState();
      boolean paired =
          !mempool.forgeRebuildPending()
              && (mempool.forgeViewEpoch() & 1L) == 0L
              && state != null
              && state.pparams() == updated
              && mempool.forgeSnapshot() == before;
      assertFalse(
          paired,
          "open forge pairs the new parameters with the pre-rebuild snapshot");
    } finally {
      go.countDown();
    }
    writer.join(10_000);
    assertFalse(writer.isAlive(), "setProtocolParams did not return after the pause");
    if (failure.get() != null) {
      throw new AssertionError("setProtocolParams failed", failure.get());
    }
    assertFalse(mempool.forgeRebuildPending(), "the rebuild releases the withhold");
    assertTrue((mempool.forgeViewEpoch() & 1L) == 0L, "a committed rebuild leaves an even epoch");
    Mempool.ForgeValidationState published = mempool.forgeValidationState();
    assertNotNull(published, "the released forge view names a parent state");
    assertSame(updated, published.pparams(), "the released view publishes the new parameters");
  }
}
