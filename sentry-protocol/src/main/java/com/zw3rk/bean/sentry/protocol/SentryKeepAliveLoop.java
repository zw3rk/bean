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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Sentry keepalive prober that tears down its owning mux/connection on probe failure. */
final class SentryKeepAliveLoop {

  private SentryKeepAliveLoop() {}

  static void run(
      int initialCookie,
      boolean probeImmediately,
      long intervalMillis,
      BooleanSupplier running,
      IntConsumer probe,
      Runnable closeOnFailure) {
    int[] cookie = {initialCookie & 0xFFFF};
    Runnable closeOnce = closeOnce(closeOnFailure);
    if (probeImmediately) {
      try {
        probe.accept(cookie[0]);
      } catch (RuntimeException failed) {
        closeOnce.run();
        return;
      }
    }
    KeepAliveRunner.runPeriodic(
        intervalMillis,
        running,
        () -> {
          cookie[0] = (cookie[0] + 1) & 0xFFFF;
          probe.accept(cookie[0]);
        },
        closeOnce);
  }

  private static Runnable closeOnce(Runnable closeOnFailure) {
    AtomicBoolean closed = new AtomicBoolean(false);
    return () -> {
      if (closeOnFailure != null && closed.compareAndSet(false, true)) {
        closeOnFailure.run();
      }
    };
  }
}
