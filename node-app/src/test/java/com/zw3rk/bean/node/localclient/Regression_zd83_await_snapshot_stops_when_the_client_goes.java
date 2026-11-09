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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD83: a LocalTxMonitor client that disconnects while awaiting a changed mempool snapshot must not
 * leave its connection thread polling at 100 Hz for ever.
 */
final class Regression_zd83_await_snapshot_stops_when_the_client_goes {

  @Test
  @Timeout(10)
  void aCancelledAwaitReturnsInsteadOfPollingForever() throws Exception {
    MempoolTxMonitor monitor = new MempoolTxMonitor(Mempool.witnessesValid(4L << 20));
    LocalTxMonitorHandler.Snapshot current = monitor.snapshot();
    AtomicBoolean gone = new AtomicBoolean();
    Thread waiter =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    monitor.awaitSnapshot(current, gone::get); // the mempool never changes
                  } catch (InterruptedException expected) {
                    // the cancelled await ends this way
                  }
                });
    Thread.sleep(100);
    assertTrue(waiter.isAlive(), "still awaiting an unchanged mempool");
    gone.set(true);
    waiter.join(5_000);
    assertFalse(waiter.isAlive(), "the await ended once the client was gone");
  }

  @Test
  void aChangedSnapshotStillWinsOverNotCancelled() throws Exception {
    MempoolTxMonitor monitor = new MempoolTxMonitor(Mempool.witnessesValid(4L << 20));
    // previous == null: any snapshot is "new", returned at once even with a cancel that is false.
    assertTrue(monitor.awaitSnapshot(null, () -> false).txs().isEmpty());
  }

  @Test
  void theDefaultHandlerAwaitHonoursCancellationToo() {
    LocalTxMonitorHandler.Snapshot fixed =
        new LocalTxMonitorHandler.Snapshot(
            1, java.util.List.of(), java.util.List.of(), 1 << 20, 0);
    LocalTxMonitorHandler handler = () -> fixed;
    assertThrows(InterruptedException.class, () -> handler.awaitSnapshot(fixed, () -> true));
  }
}
