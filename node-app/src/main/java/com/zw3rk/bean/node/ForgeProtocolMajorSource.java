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

package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Enact;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The protocol major a block is stamped with, read from the live served protocol parameters.
 *
 * <p>When the parameters are momentarily unavailable at forge time (T3), the last major that was
 * read successfully is used, never a constant, with one WARNING per transition into the
 * unavailable state. When no major was ever read there is nothing to fall back to: {@link
 * #UNAVAILABLE} is returned, which the forge loop refuses as "no known era" (a logged, recorded
 * skip) instead of an exception thrown through the forge path. Both cases are counted in {@link
 * #METRIC}.
 */
final class ForgeProtocolMajorSource implements IntSupplier {

  /** Returned when no major was ever read and the live parameters are unavailable. */
  static final int UNAVAILABLE = -1;

  /** Prometheus counter: reads that found the live parameters unavailable, by what was served. */
  static final String METRIC = "bean_forge_protocol_major_unavailable_total";

  private static final System.Logger LOG =
      System.getLogger(ForgeProtocolMajorSource.class.getName());

  private static final AtomicLong USED_LAST = new AtomicLong();
  private static final AtomicLong REFUSED = new AtomicLong();

  private final Supplier<byte[]> servedPParams;
  private final AtomicInteger last = new AtomicInteger(UNAVAILABLE);
  private final java.util.concurrent.atomic.AtomicBoolean unavailable =
      new java.util.concurrent.atomic.AtomicBoolean();

  ForgeProtocolMajorSource(Supplier<byte[]> servedPParams) {
    this.servedPParams = servedPParams;
  }

  @Override
  public int getAsInt() {
    byte[] cbor = servedPParams.get();
    if (cbor != null && cbor.length > 0) {
      int major = (int) Enact.protocolVersionOf(cbor).major();
      last.set(major);
      if (unavailable.compareAndSet(true, false)) {
        LOG.log(
            System.Logger.Level.INFO,
            "⚒️  live pparams available again; forge protocol major " + major);
      }
      return major;
    }
    int fallback = last.get();
    if (unavailable.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          fallback == UNAVAILABLE
              ? "⚒️  live pparams unavailable and no protocol major was ever read; the forge"
                  + " refuses (counted in "
                  + METRIC
                  + ") until they are"
              : "⚒️  live pparams unavailable for protocol-major stamping; using the last major"
                  + " read, "
                  + fallback);
    }
    if (fallback == UNAVAILABLE) {
      REFUSED.incrementAndGet();
    } else {
      USED_LAST.incrementAndGet();
    }
    return fallback;
  }

  static long usedLast() {
    return USED_LAST.get();
  }

  static long refused() {
    return REFUSED.get();
  }

  /** Prometheus text; both samples print their zero. */
  static String prometheus() {
    return "# HELP "
        + METRIC
        + " Forge protocol-major reads that found the live pparams unavailable (served=last: the"
        + " last major read was used; served=none: nothing was ever read, the forge refuses)\n"
        + "# TYPE "
        + METRIC
        + " counter\n"
        + METRIC
        + "{served=\"last\"} "
        + USED_LAST.get()
        + '\n'
        + METRIC
        + "{served=\"none\"} "
        + REFUSED.get()
        + '\n';
  }
}
