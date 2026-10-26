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
package com.zw3rk.bean.consensus.leios;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the headers that announce an endorser block larger than the limit bean runs on, but not
 * larger than the network's enacted {@code maxEndorserBlockReferencesSize}.
 *
 * <p>That gap exists only while a schedule keeps an enacted value above the 600,000 B wire ceiling
 * out ({@code LeiosParamsSchedule}, owner decision Q4). Upstream's {@code LeiosEbTooBig} compares
 * against the enacted value, so bean accepts such a header (the owner's rule: accept what upstream
 * accepts); it cannot fetch that EB over the wire. The count and a WARNING once per epoch make the
 * gap visible.
 *
 * <p>The count is per judgement, not per distinct header: every peer's validator judges the same
 * header, so one header can be counted once per peer that sent it.
 *
 * <p>Static on purpose: {@code HeaderValidator.leiosHeaderChecks} is a static pure function with no
 * instance to hold a counter, and the process has one header path. The counter is monotonic; {@link
 * #resetForTesting} is for tests.
 */
public final class LeiosKeptLimitWatch {

  private static final System.Logger LOG = System.getLogger(LeiosKeptLimitWatch.class.getName());

  private static final AtomicLong COUNT = new AtomicLong();
  private static final AtomicLong WARNED_EPOCH = new AtomicLong(-1);

  private LeiosKeptLimitWatch() {}

  /**
   * A header in {@code epoch} ({@code -1}: unknown, then it is only counted) announced {@code
   * announced} bytes, above the kept limit {@code kept} and within the enacted {@code enacted}.
   */
  public static void record(long epoch, long announced, long kept, long enacted) {
    COUNT.incrementAndGet();
    if (epoch < 0) {
      return; // no slot-to-epoch map: counted, but there is no epoch to warn once for
    }
    long epochKey = epoch;
    long seen = WARNED_EPOCH.get();
    if (epochKey > seen && WARNED_EPOCH.compareAndSet(seen, epochKey)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 [leios] header announces an endorser block of %d B, above the %d B bean runs on"
                  + " (an enacted maxEndorserBlockReferencesSize above the wire ceiling is kept"
                  + " out) but within the enacted %d B: accepted as upstream's LeiosEbTooBig would,"
                  + " though bean cannot fetch that EB over the wire (key %d). Counted in"
                  + " bean_leios_header_over_kept_limit_total.",
              announced, kept, enacted, epochKey));
    }
  }

  /** Headers accepted above the kept limit since start. */
  public static long count() {
    return COUNT.get();
  }

  /** For tests. */
  public static void resetForTesting() {
    COUNT.set(0);
    WARNED_EPOCH.set(-1);
  }
}
