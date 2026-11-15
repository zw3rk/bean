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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T19: a LOW {@code writeChunksYielding} parked in {@code egress.begin(LOW)} behind our own HIGH
 * writers is local scheduling contention, not peer stall — the drain watchdog must credit the gate
 * wait instead of tearing down a healthy peer. An actually stalled peer (no gate wait, the whole
 * budget spent inside the socket write) is still torn down.
 */
final class MuxLowGateWatchdogCreditTest {

  /** Instant writes; records whether the watchdog ever closed it. */
  private static final class RecordingBearer implements MuxBearer {
    final AtomicBoolean closed = new AtomicBoolean(false);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("no ingress in this test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.set(true);
    }
  }

  /** Blocks in {@code writeFully} until closed — a non-draining peer. */
  private static final class StallingBearer implements MuxBearer {
    final CountDownLatch writeEntered = new CountDownLatch(1);
    final CountDownLatch closed = new CountDownLatch(1);
    final AtomicBoolean wasClosed = new AtomicBoolean(false);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("no ingress in this test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      writeEntered.countDown();
      try {
        closed.await();
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      throw new MuxException("Bearer [REDACTED] failed: Socket closed");
    }

    @Override
    public void close() {
      wasClosed.set(true);
      closed.countDown();
    }
  }

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void lowWriteParkedBehindHighContentionSurvivesItsBudget() throws Exception {
    RecordingBearer recording = new RecordingBearer();
    // 100 ms budget; 3 chunks widen it to ~103 ms. The HIGH hold below lasts 800 ms.
    // HC59: credit for a LOW writer parked behind HIGH is a priority-gate property.
    Mux mux = new Mux(recording, 100).egressScheduling(EgressScheduling.PRIORITY);
    EgressScheduler sched = mux.egressSchedulerForTest();
    CountDownLatch holding = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              sched.begin(EgressPriority.HIGH);
              try {
                holding.countDown();
                Thread.sleep(800);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                sched.end();
              }
            },
            "high-holder");
    holder.start();
    assertTrue(holding.await(10, TimeUnit.SECONDS), "HIGH holder must take the gate");

    byte[] payload = new byte[3 * Mux.MAX_SDU_PAYLOAD];
    mux.writeSdu(MiniProtocolId.TX_SUBMISSION2.number(), false, payload, 0, payload.length);
    holder.join(10_000);
    assertFalse(
        recording.closed.get(),
        "gate wait behind our own HIGH writers is contention, not a peer stall");
  }

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void stalledPeerWriteIsStillTornDown() throws Exception {
    StallingBearer stalling = new StallingBearer();
    Mux mux = new Mux(stalling, 150).egressScheduling(EgressScheduling.PRIORITY);
    byte[] payload = new byte[3 * Mux.MAX_SDU_PAYLOAD];
    assertThrows(
        MuxException.class,
        () ->
            mux.writeSdu(MiniProtocolId.TX_SUBMISSION2.number(), false, payload, 0, payload.length),
        "a genuinely stalled peer must still trip the watchdog");
    assertTrue(
        stalling.wasClosed.get(), "watchdog must close the Bearer [REDACTED] a stalled write");
  }
}
