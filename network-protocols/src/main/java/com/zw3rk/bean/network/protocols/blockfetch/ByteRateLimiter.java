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
package com.zw3rk.bean.network.protocols.blockfetch;

import java.util.function.LongSupplier;

/**
 * A token bucket over served bytes (NET-16). One instance paces one peer connection: bursts up to
 * {@code capacityBytes} pass immediately, sustained serving is bounded by {@code bytesPerSecond}.
 * The clock is injected so the refill math is unit-testable without sleeping.
 */
final class ByteRateLimiter {

  private final long capacityBytes;
  private final double bytesPerNano;
  private final LongSupplier nanoClock;
  private double available;
  private long lastNanos;

  /**
   * @param capacityBytes burst budget; also the initial balance (a fresh peer may burst at once)
   * @param bytesPerSecond sustained rate; must be positive
   * @param nanoClock time source (production: {@link System#nanoTime})
   */
  ByteRateLimiter(long capacityBytes, long bytesPerSecond, LongSupplier nanoClock) {
    if (capacityBytes < 1) {
      throw new IllegalArgumentException("capacityBytes must be positive");
    }
    if (bytesPerSecond < 1) {
      throw new IllegalArgumentException("bytesPerSecond must be positive");
    }
    this.capacityBytes = capacityBytes;
    this.bytesPerNano = (double) bytesPerSecond / 1_000_000_000.0;
    this.nanoClock = nanoClock;
    this.available = capacityBytes;
    this.lastNanos = nanoClock.getAsLong();
  }

  /**
   * Reserve {@code bytes} from the bucket. Returns the nanoseconds the caller must wait before
   * serving (0 when the burst budget covers it). The reservation is accounted immediately, so a
   * caller that ignores the wait still debits the bucket.
   */
  synchronized long reserve(long bytes) {
    long now = nanoClock.getAsLong();
    long elapsed = Math.max(0, now - lastNanos);
    lastNanos = now;
    available = Math.min(capacityBytes, available + elapsed * bytesPerNano);
    if (available >= bytes) {
      available -= bytes;
      return 0;
    }
    long waitNanos = (long) Math.ceil((bytes - available) / bytesPerNano);
    available = 0;
    return Math.max(0, waitNanos);
  }
}
