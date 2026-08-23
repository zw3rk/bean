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
package com.zw3rk.bean.network.protocols.peerselection;

/**
 * Shared cool-off backoff policy for a dead/dropped peer address: how long it is held out of
 * re-dial/re-discovery, doubling per strike up to a ceiling.
 */
public final class CoolOffPolicy {

  private CoolOffPolicy() {}

  /** Cool-off base for a failed/dropped address — doubles per strike, capped at the ceiling. */
  public static final long COOLOFF_BASE_NANOS = 30_000_000_000L; // 30 s

  /** Cool-off ceiling — a repeatedly-dead address is held out of re-discovery at most this long. */
  public static final long COOLOFF_MAX_NANOS = 1_800_000_000_000L; // 30 min

  /** Cap on tracked cool-off addresses — bounds memory against a long tail of dead peers. */
  public static final int MAX_COOLOFF_ENTRIES = 8192;

  /**
   * Backoff for the given strike count, doubling per strike and capped at {@link
   * #COOLOFF_MAX_NANOS}.
   */
  public static long backoffNanos(int strikes) {
    return Math.min(COOLOFF_MAX_NANOS, COOLOFF_BASE_NANOS << Math.min(strikes - 1, 16));
  }
}
