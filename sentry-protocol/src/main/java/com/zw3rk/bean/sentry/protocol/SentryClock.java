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

import java.time.Instant;

/**
 * The sentry's time source — the foundation of every diffusion measurement (design §7). Each
 * observation carries a wall-clock UTC nanos stamp (for cross-sensor comparison, interpreted within
 * the {@code clockErrorBoundMicros}) and a monotonic nanos stamp (for same-sensor ordering). The
 * error bound is reported by the host's NTP discipline; we default conservatively and let the agent
 * refine it from chrony.
 */
public final class SentryClock {

  private final long clockErrorBoundMicros;

  public SentryClock(long clockErrorBoundMicros) {
    this.clockErrorBoundMicros = clockErrorBoundMicros;
  }

  /** Wall-clock capture time in UTC nanoseconds since the epoch. */
  public long nowUnixNanos() {
    Instant now = Instant.now();
    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
  }

  /** Monotonic capture time (relative; only same-sensor differences are meaningful). */
  public long nowMonotonicNanos() {
    return System.nanoTime();
  }

  /** The sensor's estimated wall-clock error bound, in microseconds. */
  public long clockErrorBoundMicros() {
    return clockErrorBoundMicros;
  }

  /** A default clock with a conservative 5 ms error bound (refine from NTP in the agent). */
  public static SentryClock systemDefault() {
    return new SentryClock(5_000);
  }
}
