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
 * sleep, then (if still running) send a probe with a fresh cookie, until {@code running} goes false or the connection
 * drops (the probe throws). It exists to single-source the {@code periodicKeepAlive} loop that the
 * relay's three follow shells (and, later, the node + observer follows) each hand-rolled
 * identically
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
   * Probe {@code keepAlive} every {@code intervalMillis} while {@code running}, returning when
   * {@code running} goes false, the thread is interrupted, or the connection drops (the probe
   * throws). Swallows the drop — the owning follow loop handles the reconnect.
   *
   * <p>HC14: each probe carries a fresh cookie ({@link KeepAlive#nextCookie}), seeded from {@code
   * cookie} — the one an initial liveness probe on the same connection used — so no echo of an
   * earlier probe can satisfy a later one.
   */
  public static void runPeriodic(
      KeepAliveClient keepAlive, int cookie, long intervalMillis, BooleanSupplier running) {
    runPeriodic(keepAlive, cookie, intervalMillis, running, null);
  }

  /**
   * As {@link #runPeriodic(KeepAliveClient, int, long, BooleanSupplier)}, additionally invoking
   * {@code closeOnFailure} when a probe throws. Use this when the keepalive prober owns liveness
   * for a mux/bearer and must tear it down promptly on failure.
   */
  public static void runPeriodic(
      KeepAliveClient keepAlive,
      int cookie,
      long intervalMillis,
      BooleanSupplier running,
      Runnable closeOnFailure) {
    int[] next = {cookie};
    runPeriodic(
        intervalMillis,
        running,
        () -> {
          next[0] = KeepAlive.nextCookie(next[0]);
          keepAlive.probe(next[0]);
        },
        closeOnFailure);
  }

  /**
   * Run an arbitrary keepalive probe every {@code intervalMillis}. The probe may maintain its own
   * cookie/RTT state in the closure. If the probe throws, {@code closeOnFailure} is invoked exactly
   * once.
   */
  public static void runPeriodic(
      long intervalMillis, BooleanSupplier running, Runnable probe, Runnable closeOnFailure) {
    boolean failed = false;
    try {
      while (running.getAsBoolean()) {
        Thread.sleep(intervalMillis);
        if (!running.getAsBoolean()) {
          return; // torn down while we slept — do not probe a dead connection
        }
        probe.run();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ended) {
      failed = true;
      // connection dropped — end this prober quietly; the follow loop reconnects
    } finally {
      if (failed && closeOnFailure != null) {
        closeOnFailure.run();
      }
    }
  }
}
