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
package com.zw3rk.bean.index.ingest;

/** Deterministic exponential backoff helper for follower reconnect loops. */
public final class LeiosBackoffPolicy {

  private final long initialDelayMillis;
  private final long maxDelayMillis;
  private final double multiplier;
  private long nextDelayMillis;

  /** Default policy: 1s base, 60s max, ×2 growth. */
  public LeiosBackoffPolicy() {
    this(1_000L, 60_000L, 2.0);
  }

  public LeiosBackoffPolicy(long initialDelayMillis, long maxDelayMillis, double multiplier) {
    if (initialDelayMillis < 0) {
      throw new IllegalArgumentException("initialDelayMillis must be >= 0");
    }
    if (maxDelayMillis < initialDelayMillis) {
      throw new IllegalArgumentException(
          "maxDelayMillis must be >= initialDelayMillis: " + maxDelayMillis);
    }
    if (multiplier < 1.0) {
      throw new IllegalArgumentException("multiplier must be >= 1.0");
    }
    this.initialDelayMillis = initialDelayMillis;
    this.maxDelayMillis = maxDelayMillis;
    this.multiplier = multiplier;
    this.nextDelayMillis = initialDelayMillis;
  }

  /** Time to wait before the next reconnect attempt. Call after each failed attempt. */
  public long nextDelayMillis() {
    long current = nextDelayMillis;
    if (current < maxDelayMillis) {
      double grown = current * multiplier;
      long candidate = (long) Math.ceil(grown);
      nextDelayMillis = Math.min(maxDelayMillis, Math.max(initialDelayMillis, candidate));
    }
    return current;
  }

  /** Reset to initial after a successful pass so the next retry starts small again. */
  public void onSuccess() {
    nextDelayMillis = initialDelayMillis;
  }

  public long initialDelayMillis() {
    return initialDelayMillis;
  }

  public long maxDelayMillis() {
    return maxDelayMillis;
  }

  public double multiplier() {
    return multiplier;
  }
}
