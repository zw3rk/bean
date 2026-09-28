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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-SDU. The write path and the PROXY-header watchdog flip an {@code AtomicBoolean} so a deadline
 * task that has already been dequeued does not close a bearer whose operation just finished.
 * {@code readSdu} must do the same: a completed SDU stays up, and a read that is still blocked
 * when the deadline fires still closes.
 */
final class Regression_n_sdu_settled_cas {

  /**
   * Accepts the deadline task and reports it as already running, so {@code cancel(false)} cannot
   * suppress it. The test runs the task only after the SDU has been delivered.
   */
  private static final class HoldingWatchdog extends ScheduledThreadPoolExecutor {
    private volatile Runnable task;
    private final CountDownLatch armed = new CountDownLatch(1);

    HoldingWatchdog() {
      super(1);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      task = command;
      armed.countDown();
      return new Accepted();
    }

    void runAcceptedTask() {
      task.run();
    }
  }

  /** A future {@code cancel(false)} will not remove, because the task has already started. */
  private static final class Accepted implements ScheduledFuture<Void> {
    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      return false;
    }

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public boolean isDone() {
      return false;
    }

    @Override
    public Void get() {
      return null;
    }

    @Override
    public Void get(long timeout, TimeUnit unit) {
      return null;
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return 0;
    }

    @Override
    public int compareTo(Delayed other) {
      return 0;
    }
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /**
   * (−) The deadline task is already dequeued when the read's {@code finally} runs. Running it
   * after the SDU was delivered must not kill the bearer. Today {@code sduDeadlineExpired} closes
   * unconditionally, so the next SDU fails.
   */
  @Test
  @Timeout(15)
  void aCompletedSduIsNotClosedByADequeuedWatchdog() throws Exception {
    HoldingWatchdog hold = new HoldingWatchdog();
    PipedInputStream nearIn = new PipedInputStream(1 << 16);
    PipedInputStream farIn = new PipedInputStream(1 << 16);
    PipedOutputStream nearOut = new PipedOutputStream(farIn);
    PipedOutputStream farOut = new PipedOutputStream(nearIn);
    Mux near = new Mux(new StreamBearer(nearIn, nearOut)).sduWatchdog(hold);
    Mux far = new Mux(new StreamBearer(farIn, farOut));
    try {
      near.start();
      far.start();
      far.channel(MiniProtocolId.KEEP_ALIVE).send(uint(1));
      assertEquals(
          1L, near.responderChannel(MiniProtocolId.KEEP_ALIVE).receive(CborReader::readUInt));
      assertEquals(0L, hold.armed.getCount(), "the deadline task was accepted during that SDU");
      hold.runAcceptedTask();
      far.channel(MiniProtocolId.KEEP_ALIVE).send(uint(2));
      assertEquals(
          2L,
          near.responderChannel(MiniProtocolId.KEEP_ALIVE).receive(CborReader::readUInt),
          "a watchdog that lost the race must not close a completed SDU");
    } finally {
      hold.shutdownNow();
      near.close();
      far.close();
    }
  }

  /**
   * (+) A peer that stops after the first header byte still loses the bearer when the deadline
   * fires. The blocked read is the wait; there is no sleep.
   */
  @Test
  @Timeout(15)
  void aStalledHeaderStillClosesAtTheDeadline() throws Exception {
    PipedInputStream nearIn = new PipedInputStream(1 << 16);
    PipedOutputStream farOut = new PipedOutputStream(nearIn);
    PipedOutputStream nearOut = new PipedOutputStream(new PipedInputStream(1 << 16));
    Mux near =
        new Mux(new StreamBearer(nearIn, nearOut)).sduReadTimeoutMillis(50);
    try {
      near.start();
      MuxChannel waiting = near.responderChannel(MiniProtocolId.KEEP_ALIVE);
      farOut.write(0);
      farOut.flush();
      assertThrows(
          MuxException.class, () -> waiting.receive(CborReader::readUInt, 5_000_000_000L));
    } finally {
      near.close();
      farOut.close();
    }
  }
}
