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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
final class RelayBlockPushLifecycleTest {
  @Test
  void emptySourceStopsWhenChannelCloses() throws Exception {
    checkEmptySourceStops(false);
  }

  @Test
  void emptySourceStopsWhenInterruptedAndTeardownJoins() throws Exception {
    checkEmptySourceStops(true);
  }

  private static void checkEmptySourceStops(boolean interrupt) throws Exception {
    try (Mux mux =
        new Mux(
            new StreamBearer(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()))) {
      var channel = mux.channel(MiniProtocolId.RELAY_BLOCK_PUSH);
      var polled = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var source =
          new RelayBlockPushClient.BlockSource() {
            @Override
            public long currentVersion() {
              return 0;
            }

            @Override
            public Optional<Next> awaitNext(long version, Duration timeout) {
              polled.countDown();
              try {
                release.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
              } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
              }
              return Optional.empty();
            }
          };
      Thread worker =
          Thread.ofVirtual().start(new RelayBlockPushClient(channel, source, () -> true)::run);
      try {
        assertTrue(polled.await(2, TimeUnit.SECONDS));
        if (interrupt) {
          Thread.currentThread().interrupt();
          RelayUpstreamClient.stopPushWorker(worker);
          assertTrue(Thread.interrupted(), "teardown preserves the owner's interrupt status");
        } else {
          channel.retire();
          release.countDown();
          worker.join(2_000);
        }
        assertFalse(worker.isAlive(), "an idle source must not retain a connection worker");
      } finally {
        Thread.interrupted();
        mux.close();
        release.countDown();
        RelayUpstreamClient.stopPushWorker(worker);
      }
    }
  }
}
