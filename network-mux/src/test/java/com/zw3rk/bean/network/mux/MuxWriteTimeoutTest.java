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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * MUX-W1: a peer that stops draining its socket (zero TCP receive window) must not pin the mux
 * egress lock forever. A blocking TCP {@code write} has no OS send timeout, so the mux applies an
 * application-level write deadline: if a framed message does not finish writing within {@link
 * Mux#DEFAULT_WRITE_TIMEOUT_MILLIS}, a watchdog closes the bearer, unblocking the stuck write
 * (which then throws) and tearing the connection down. Without the watchdog this test hangs
 * forever.
 */
final class MuxWriteTimeoutTest {

  /**
   * A bearer whose {@code writeFully} blocks until {@code close()} is called — a non-draining peer.
   */
  private static final class StallingBearer implements MuxBearer {
    final CountDownLatch writeEntered = new CountDownLatch(1);
    final CountDownLatch closed = new CountDownLatch(1);
    final AtomicBoolean wasClosed = new AtomicBoolean(false);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      // No ingress in this test; block so a stray reader (none here) would not busy-spin.
      try {
        closed.await();
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      throw new MuxException("bearer closed");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      writeEntered.countDown();
      try {
        closed.await(); // block like a socket whose send buffer never drains
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      // Once closed (by the watchdog), a real socket write throws — mirror that.
      throw new MuxException("bearer write failed: Socket closed");
    }

    @Override
    public void close() {
      wasClosed.set(true);
      closed.countDown();
    }
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void stalledWriteIsTornDownByTheWatchdog() throws InterruptedException {
    StallingBearer bearer = new StallingBearer();
    // Short write timeout so the test is fast; the default is 60 s.
    Mux mux = new Mux(bearer, 150);

    // writeSdu is package-private; drive it directly (no ingress loop started).
    MuxException thrown =
        assertThrows(
            MuxException.class,
            () -> mux.writeSdu(MiniProtocolId.CHAIN_SYNC.number(), true, new byte[8], 0, 8));
    // The watchdog must have closed the bearer to unblock the stuck write.
    assertTrue(bearer.wasClosed.get(), "watchdog should close the bearer on a stalled write");
    assertTrue(
        thrown.getMessage().contains("write"), "stuck write should surface as a write failure");
  }
}
