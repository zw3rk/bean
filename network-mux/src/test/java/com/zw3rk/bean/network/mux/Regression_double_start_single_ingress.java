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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: {@code Mux.start()} must be idempotent — calling it twice (as {@code
 * CaptureConnectionManager.connect} did on top of {@code connectTcp}, which already starts the mux)
 * spawned a <b>second</b> {@code mux-ingress} thread that races {@link MuxBearer#readFully} with
 * the first. The loser never wins a read and times out idle, logging phantom "0 SDUs" drops (and,
 * under load, the two readers can interleave a frame's header/payload). Here a bearer records the
 * peak number of concurrent {@code readFully} calls: with one ingress thread it is 1; the bug makes
 * it 2.
 */
final class Regression_double_start_single_ingress {

  @Test
  @Timeout(10)
  void doubleStartSpawnsExactlyOneIngressThread() throws Exception {
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger peakInFlight = new AtomicInteger();
    CountDownLatch firstRead = new CountDownLatch(1);

    // A bearer whose readFully parks long enough for any second ingress thread to enter it too —
    // so concurrent readers overlap and are observed — then fails to end the loop.
    MuxBearer parkingBearer =
        new MuxBearer() {
          @Override
          public void readFully(byte[] dst, int off, int len) {
            int n = inFlight.incrementAndGet();
            peakInFlight.accumulateAndGet(n, Math::max);
            firstRead.countDown();
            try {
              Thread.sleep(400); // hold the read so a racing second reader overlaps
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            throw new MuxException("test bearer: end of stream");
          }

          @Override
          public void writeFully(byte[] src, int off, int len) {}

          @Override
          public void close() {}
        };

    Mux mux = new Mux(parkingBearer);
    mux.start();
    mux.start(); // the bug: a second start() used to spawn a second ingress thread

    firstRead.await(2, TimeUnit.SECONDS);
    Thread.sleep(150); // give a (would-be) second ingress thread time to enter readFully too
    assertEquals(
        1,
        peakInFlight.get(),
        "start() must be idempotent — exactly one ingress thread per bearer");
    mux.close();
  }
}
