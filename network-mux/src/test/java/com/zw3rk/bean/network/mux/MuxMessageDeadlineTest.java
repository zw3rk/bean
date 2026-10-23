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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mux egress (ouroboros-network mux write path; no cardano-ledger rule exists at the pin). A
 * multi-chunk HIGH message holds the egress slot for all its chunks, so one deadline must span the
 * message: a peer draining one frame just inside each per-chunk window must still be cut off.
 */
final class MuxMessageDeadlineTest {

  /** Bearer that takes {@code delayMillis} per write (interruptible by close). */
  private static final class SlowBearer implements MuxBearer {
    final CountDownLatch closed = new CountDownLatch(1);
    final AtomicInteger writes = new AtomicInteger();
    final long delayMillis;

    SlowBearer(long delayMillis) {
      this.delayMillis = delayMillis;
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      try {
        closed.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new MuxException("bearer closed");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      try {
        if (closed.await(delayMillis, TimeUnit.MILLISECONDS)) {
          throw new MuxException("bearer write failed: Socket closed");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new MuxException("interrupted");
      }
      writes.incrementAndGet();
    }

    @Override
    public void close() {
      closed.countDown();
    }
  }

  private static final int CHUNKS = 10;
  private static final byte[] BODY = new byte[Mux.MAX_SDU_PAYLOAD * CHUNKS];

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void dribbledHighMessageIsCutOffByTheMessageDeadline() {
    SlowBearer bearer = new SlowBearer(400); // each chunk inside the 600 ms window
    Mux mux = new Mux(bearer, 600);
    long t0 = System.nanoTime();
    assertThrows(
        MuxException.class,
        () -> mux.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, BODY, 0, BODY.length));
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 3_000, "message must be cut off near its budget, took " + ms + " ms");
    assertTrue(bearer.writes.get() < CHUNKS, "message must not complete");
  }

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void dribbledLowMessageIsCutOffByTheMessageDeadline() {
    // NET-7: TxSubmission2 ReplyTxs is LOW (yields the egress slot per chunk) and used to arm
    // only the per-chunk watchdog — a peer draining one chunk per window stretched the message
    // across chunks x window with no whole-message bound. Now the LOW path carries the same
    // message deadline as HIGH: this 10-chunk dribble must be cut off near its ~700 ms budget,
    // not run the full 4 s.
    SlowBearer link = new SlowBearer(400); // each chunk inside the 600 ms window
    Mux mux = new Mux(link, 600);
    long t0 = System.nanoTime();
    assertThrows(
        MuxException.class,
        () -> mux.writeSdu(MiniProtocolId.TX_SUBMISSION2.number(), true, BODY, 0, BODY.length));
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 3_000, "LOW message must be cut off near its budget, took " + ms + " ms");
    assertTrue(link.writes.get() < CHUNKS, "LOW message must not complete");
  }

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void promptlyDrainedLowMessageCompletes() {
    SlowBearer link = new SlowBearer(0);
    Mux mux = new Mux(link, 600);
    mux.writeSdu(MiniProtocolId.TX_SUBMISSION2.number(), true, BODY, 0, BODY.length);
    assertEquals(CHUNKS, link.writes.get());
  }

  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void promptlyDrainedHighMessageCompletes() {
    SlowBearer bearer = new SlowBearer(0);
    Mux mux = new Mux(bearer, 600);
    mux.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, BODY, 0, BODY.length);
    assertEquals(CHUNKS, bearer.writes.get());
  }
}
