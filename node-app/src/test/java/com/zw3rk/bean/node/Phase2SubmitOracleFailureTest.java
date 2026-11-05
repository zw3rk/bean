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

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/** The oracle's reply deadline, connect-failure backoff and off-the-admission-path enqueue. */
class Phase2SubmitOracleFailureTest {

  private static final byte[] TX =
      B4Rig.pay(B4Rig.fund(new java.util.HashMap<>(), 0, 5_000_000), 300_000, 4_700_000);

  private static Phase2SubmitOracle.Job job() {
    byte[] id = new byte[32];
    return Phase2SubmitOracle.jobForTesting(id, Phase2InclusionDifferential.Verdict.VALID, TX);
  }

  /** A fake LocalTxSubmission connection: blocks until closed (never replies), or answers. */
  static final class FakeConn implements Phase2SubmitOracle.Conn {
    final boolean silent;
    final boolean accept;
    final CountDownLatch closed = new CountDownLatch(1);
    final CountDownLatch entered = new CountDownLatch(1);

    FakeConn(boolean silent, boolean accept) {
      this.silent = silent;
      this.accept = accept;
    }

    @Override
    public Phase2SubmitOracle.Result submit(byte[] genTx) throws Exception {
      entered.countDown();
      if (silent) {
        closed.await();
        throw new IOException("closed while waiting");
      }
      return new Phase2SubmitOracle.Result(accept, accept ? null : new byte[] {(byte) 0x81, 0});
    }

    @Override
    public boolean isClosed() {
      return closed.getCount() == 0;
    }

    @Override
    public void close() {
      closed.countDown();
    }
  }

  @Test
  void aSilentNodeTimesOutAndTheNextSubmissionUsesANewConnection() {
    AtomicInteger connects = new AtomicInteger();
    FakeConn[] conns = {new FakeConn(true, false), new FakeConn(false, true)};
    Phase2SubmitOracle.SocketSubmitter sub =
        new Phase2SubmitOracle.SocketSubmitter(() -> conns[connects.getAndIncrement()], 50);
    AtomicLong clock = new AtomicLong(1_000_000_000_000L);
    Phase2SubmitOracle oracle = new Phase2SubmitOracle(sub, clock::get);
    try {
      oracle.handle(job());
      assertEquals(1, oracle.timeouts());
      assertTrue(conns[0].isClosed(), "the silent connection is closed");
      // Inside the backoff window the job is discarded, not sent.
      oracle.handle(job());
      assertEquals(1, oracle.backoffSkipped());
      assertEquals(1, connects.get());
      // Past the backoff: a new connection, a normal verdict.
      clock.addAndGet(Phase2SubmitOracle.BACKOFF_MIN_NANOS + 1);
      oracle.handle(job());
      assertEquals(2, connects.get());
      assertEquals(1, oracle.cross(Phase2SubmitOracle.Cross.AGREE_VALID));
      StringBuilder m = new StringBuilder();
      oracle.prometheus(m);
      assertTrue(m.toString().contains("bean_phase2_oracle_timeouts_total 1\n"));
      assertTrue(m.toString().contains("bean_phase2_oracle_backoff_skipped_total 1\n"));
    } finally {
      oracle.close();
    }
  }

  @Test
  void aMissingSocketIsCountedWithDoublingBackoffAndNothingEscapes() {
    AtomicInteger connects = new AtomicInteger();
    Phase2SubmitOracle.SocketSubmitter sub =
        new Phase2SubmitOracle.SocketSubmitter(
            () -> {
              connects.incrementAndGet();
              throw new IOException("no such socket");
            },
            50);
    AtomicLong clock = new AtomicLong(0);
    Phase2SubmitOracle oracle = new Phase2SubmitOracle(sub, clock::get);
    try {
      oracle.handle(job());
      oracle.handle(job()); // inside backoff: skipped, no reconnect
      assertEquals(1, oracle.connectFailures());
      assertEquals(1, oracle.backoffSkipped());
      assertEquals(1, connects.get());
      clock.addAndGet(Phase2SubmitOracle.BACKOFF_MIN_NANOS + 1);
      oracle.handle(job()); // second failure: backoff doubles to 2 s
      assertEquals(2, oracle.connectFailures());
      clock.addAndGet(Phase2SubmitOracle.BACKOFF_MIN_NANOS + 1); // only 1 s: still backing off
      oracle.handle(job());
      assertEquals(2, connects.get());
      assertEquals(2, oracle.backoffSkipped());
      assertEquals(0, oracle.failures());
    } finally {
      oracle.close();
    }
  }

  @Test
  void enqueueNeverBlocksEvenWhenTheWorkerIsStuckAndTheQueueIsFull() {
    CountDownLatch never = new CountDownLatch(1);
    Phase2SubmitOracle oracle =
        new Phase2SubmitOracle(
            g -> {
              never.await(); // a worker stuck forever
              return null;
            });
    try {
      long t0 = System.nanoTime();
      for (int i = 0; i < Phase2SubmitOracle.QUEUE_CAP + 50; i++) {
        oracle.offer(new byte[32], Phase2InclusionDifferential.Verdict.VALID, TX);
      }
      assertTrue(
          System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "offer is a non-blocking enqueue");
      StringBuilder m = new StringBuilder();
      oracle.prometheus(m);
      assertTrue(m.toString().contains("bean_phase2_oracle_dropped_total"));
    } finally {
      oracle.close();
    }
  }

  @Test
  void normalAcceptAndRejectAreStillCountedThroughTheSocketSubmitter() {
    AtomicInteger n = new AtomicInteger();
    Phase2SubmitOracle.SocketSubmitter sub =
        new Phase2SubmitOracle.SocketSubmitter(
            () -> new FakeConn(false, n.getAndIncrement() == 0), 1_000);
    LongSupplier clock = () -> 0L;
    Phase2SubmitOracle oracle = new Phase2SubmitOracle(sub, clock);
    try {
      oracle.handle(job());
      assertEquals(1, oracle.cross(Phase2SubmitOracle.Cross.AGREE_VALID));
      // FakeConn is not closed after a reply, so the same connection is reused (accepting).
      oracle.handle(job());
      assertEquals(2, oracle.cross(Phase2SubmitOracle.Cross.AGREE_VALID));
      assertEquals(0, oracle.timeouts() + oracle.connectFailures() + oracle.failures());
    } finally {
      oracle.close();
    }
  }
}
