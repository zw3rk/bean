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
package com.zw3rk.bean.consensus;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

/**
 * At-most-one-WARNING-per-gap log gate for lines a hostile or odd peer can trigger at will (same
 * shape as the ZD6 limiter in the EB follower). Calls inside the gap are counted and reported in
 * the next emitted line.
 */
public final class RateLimitedLog {

  private final long gapNanos;
  private final AtomicLong lastLog;
  private final AtomicLong suppressed = new AtomicLong();

  public RateLimitedLog(long gapNanos) {
    this.gapNanos = gapNanos;
    this.lastLog = new AtomicLong(System.nanoTime() - gapNanos);
  }

  /**
   * Log at WARNING if the gap has elapsed; the message function receives the number of calls
   * suppressed since the previous line. Returns whether a line was written.
   */
  public boolean warn(System.Logger log, LongFunction<String> message) {
    return warnAt(System.nanoTime(), log, message);
  }

  boolean warnAt(long now, System.Logger log, LongFunction<String> message) {
    long last = lastLog.get();
    if (now - last >= gapNanos && lastLog.compareAndSet(last, now)) {
      log.log(System.Logger.Level.WARNING, message.apply(suppressed.getAndSet(0)));
      return true;
    }
    suppressed.incrementAndGet();
    return false;
  }
}
