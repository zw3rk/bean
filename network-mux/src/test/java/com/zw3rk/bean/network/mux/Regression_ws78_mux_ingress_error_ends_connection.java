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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: an {@link Error} on a connection's {@code mux-ingress} thread ends that connection and is
 * counted under {@code mux-ingress} ({@code bean_peer_thread_failures_total}). Before WS78 the
 * ingress loop's {@code finally} closed the bearer, but the {@code Error} then left the thread as
 * an uncaught exception: one stderr line and no count.
 */
final class Regression_ws78_mux_ingress_error_ends_connection {

  @Test
  @Timeout(10)
  void anErrorReadingTheBearerEndsTheConnectionAndIsCounted() throws Exception {
    CountDownLatch bearerClosed = new CountDownLatch(1);
    MuxBearer poisoned =
        new MuxBearer() {
          @Override
          public void readFully(byte[] dst, int off, int len) {
            throw new StackOverflowError("injected on the ingress thread");
          }

          @Override
          public void writeFully(byte[] src, int off, int len) {}

          @Override
          public void close() {
            bearerClosed.countDown();
          }
        };
    long before = PeerThreadFailures.shared().failures("mux-ingress");
    Mux mux = new Mux(poisoned).peerLabel("ws78-ingress-peer");
    mux.start();
    assertTrue(bearerClosed.await(5, TimeUnit.SECONDS), "the bearer is closed");
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (PeerThreadFailures.shared().failures("mux-ingress") == before
        && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(
        before + 1,
        PeerThreadFailures.shared().failures("mux-ingress"),
        "the ingress thread's Error is counted as a per-connection failure");
    assertTrue(mux.isClosed());
  }
}
