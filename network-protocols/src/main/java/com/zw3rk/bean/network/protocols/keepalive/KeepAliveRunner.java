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
package com.zw3rk.bean.network.protocols.keepalive;

import java.util.function.BooleanSupplier;

/**
 * The periodic KeepAlive prober every long-lived follow connection runs on its own virtual thread:
 * sleep, then (if still running) rotate a probe, until {@code running} goes false or the connection
 * drops (the probe throws). It exists to single-source the {@code periodicKeepAlive} loop that the
 * relay's three follow shells (and, later, the node + sentry follows) each hand-rolled identically
 * (#58 W2.3).
 *
 * <p>The per-connection condition is supplied as {@code running}: an accept-side follow that should
 * also stop when it stops accepting passes {@code () -> running.getAsBoolean() && accepting}. The
 * loop re-checks {@code running} <em>after</em> the sleep so it never probes a connection that was
 * torn down while it slept.
 */
public final class KeepAliveRunner {

  /** The standard probe interval — comfortably under any peer's KeepAlive response timeout. */
  public static final long DEFAULT_INTERVAL_MILLIS = 20_000;

  private KeepAliveRunner() {}

  /**
   * Probe {@code keepAlive} with {@code cookie} every {@code intervalMillis} while {@code running},
   * returning when {@code running} goes false, the thread is interrupted, or the connection drops
   * (the probe throws). Swallows the drop — the owning follow loop handles the reconnect.
   */
  public static void runPeriodic(
      KeepAliveClient keepAlive, int cookie, long intervalMillis, BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        Thread.sleep(intervalMillis);
        if (!running.getAsBoolean()) {
          return; // torn down while we slept — do not probe a dead connection
        }
        keepAlive.probe(cookie);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ended) {
      // connection dropped — end this prober quietly; the follow loop reconnects
    }
  }
}
