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
package com.zw3rk.bean.node.mithril;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.function.LongSupplier;

/**
 * Fails a response body that stops making progress (CON-21). The HTTP response timeout bounds only
 * the time until headers arrive; afterwards a hostile or stalled server could trickle one byte per
 * window and hold the snapshot download (and the boot) forever. This wrapper aborts with a {@link
 * SocketTimeoutException} once no byte has been delivered for {@code stallMillis} — every
 * successful read restarts the budget, so a slow-but-moving link is unaffected.
 */
final class StallTimeoutInputStream extends FilterInputStream {

  private final long stallMillis;
  private final LongSupplier clockMillis;
  private long lastProgressMillis;

  StallTimeoutInputStream(InputStream in, long stallMillis) {
    this(in, stallMillis, System::currentTimeMillis);
  }

  StallTimeoutInputStream(InputStream in, long stallMillis, LongSupplier clockMillis) {
    super(in);
    if (stallMillis <= 0) {
      throw new IllegalArgumentException("stall budget must be positive: " + stallMillis);
    }
    this.stallMillis = stallMillis;
    this.clockMillis = clockMillis;
    this.lastProgressMillis = clockMillis.getAsLong();
  }

  private void checkStall() throws SocketTimeoutException {
    long idle = clockMillis.getAsLong() - lastProgressMillis;
    if (idle > stallMillis) {
      throw new SocketTimeoutException(
          "Mithril response body stalled: no bytes for "
              + idle
              + " ms (budget "
              + stallMillis
              + " ms)");
    }
  }

  @Override
  public int read() throws IOException {
    checkStall();
    int b = super.read();
    if (b != -1) {
      lastProgressMillis = clockMillis.getAsLong();
    }
    return b;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    checkStall();
    int n = super.read(b, off, len);
    if (n > 0) {
      lastProgressMillis = clockMillis.getAsLong();
    }
    return n;
  }
}
