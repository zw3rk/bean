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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-6: a connection that goes silent is evicted after the steady-state idle timeout. The per-SDU
 * watchdog bounds a started frame and the wait for the first header byte had no deadline at all, so
 * a connected-but-silent peer held its slot (and parked reassembly buffers) forever. Without the
 * fix there is no idle deadline API and the silent connection is never evicted.
 */
final class Regression_net6_mux_idle_timeout {

  /** A bearer that serves nothing and blocks until closed (the silent peer). */
  private static final class SilentBearer implements MuxBearer {
    private final CountDownLatch closed = new CountDownLatch(1);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      try {
        closed.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new MuxException("closed");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }

    boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
      return closed.await(timeout, unit);
    }
  }

  @Test
  @Timeout(15)
  void silentConnectionIsEvictedAfterTheIdleTimeout() throws Exception {
    SilentBearer bearer = new SilentBearer();
    Mux mux = new Mux(bearer).idleTimeoutMillis(200);
    mux.start();
    try {
      assertTrue(
          bearer.awaitClosed(5, TimeUnit.SECONDS),
          "a connection silent past the idle timeout must be evicted");
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(15)
  void idleTimeoutIsDisabledByDefault() throws Exception {
    SilentBearer bearer = new SilentBearer();
    Mux mux = new Mux(bearer);
    mux.start();
    try {
      assertFalse(
          bearer.awaitClosed(500, TimeUnit.MILLISECONDS),
          "no idle eviction unless the timeout is armed (prior behaviour)");
    } finally {
      mux.close();
    }
  }
}
