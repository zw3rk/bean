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

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.perf.MetricsSections;

/**
 * NDC-B22 operator surface for the empty-body rule: what the producer's forge status line and
 * {@code /metrics} say about forges that signed an EMPTY body because the ledger had not crossed
 * into the forging slot's epoch, or because a wired epoch source reported no epoch. A stalled
 * ledger fold shows up here as a counter that keeps climbing and a WARNING that keeps repeating
 * (see lode/runbooks/leios-darwin2-operations.md, "Empty bodies").
 *
 * <p>The grep strings are stable: the status-line fragment {@code boundaryEmpty=N
 * epochUnknownEmpty=M}, the log tag {@link #LOG_TAG}, and the two metric names (added, never
 * renamed: {@link #BOUNDARY_METRIC}, {@link #EPOCH_UNKNOWN_METRIC}).
 */
public final class ForgeEmptyBodyStatus {

  /** Greppable tag carried by every NDC-B22 empty-body log line of the forge body supplier. */
  public static final String LOG_TAG = "[forge-empty-body]";

  /** Prometheus counter: forges that signed an empty body at an epoch boundary not yet crossed. */
  public static final String BOUNDARY_METRIC = "bean_forge_empty_body_boundary_total";

  /** Prometheus counter: forges that signed an empty body because a wired epoch was unknown. */
  public static final String EPOCH_UNKNOWN_METRIC = "bean_forge_empty_body_epoch_unknown_total";

  /**
   * After the first epoch-unknown empty body of a run, the WARNING repeats at every this-many-th
   * consecutive one, so a stalled ledger fold stays loud without flooding the log.
   */
  static final long EPOCH_UNKNOWN_WARN_EVERY = 10L;

  private ForgeEmptyBodyStatus() {}

  /**
   * Whether the {@code consecutive}-th (1-based) epoch-unknown empty body in a row logs a WARNING:
   * the first, then every {@link #EPOCH_UNKNOWN_WARN_EVERY}-th.
   */
  static boolean warnEpochUnknown(long consecutive) {
    return consecutive == 1L || (consecutive > 0L && consecutive % EPOCH_UNKNOWN_WARN_EVERY == 0L);
  }

  /**
   * The forge status line fragment. Both counters print their zero, so "never happened" reads as a
   * number, not as a missing field. Empty when no counters are wired (no mempool).
   */
  static String statusFragment(Mempool.RegistrationRefusals refusals) {
    return refusals == null
        ? ""
        : " boundaryEmpty="
            + refusals.boundaryEmptyBodies()
            + " epochUnknownEmpty="
            + refusals.epochUnknownEmptyBodies();
  }

  /** Prometheus text for both counters (HELP/TYPE even at zero). Never null. */
  static String prometheus(Mempool.RegistrationRefusals refusals) {
    long boundary = refusals == null ? 0L : refusals.boundaryEmptyBodies();
    long unknown = refusals == null ? 0L : refusals.epochUnknownEmptyBodies();
    return counter(
            BOUNDARY_METRIC,
            "Forges that signed an empty body because the ledger had not crossed into the forging"
                + " slot's epoch (NDC-B22; a climbing value is a stalled ledger fold)",
            boundary)
        + counter(
            EPOCH_UNKNOWN_METRIC,
            "Forges that signed an empty body because a wired epoch source reported no epoch"
                + " (NDC-B22 fail closed)",
            unknown);
  }

  private static String counter(String name, String help, long v) {
    return "# HELP "
        + name
        + ' '
        + help
        + "\n# TYPE "
        + name
        + " counter\n"
        + name
        + ' '
        + v
        + '\n';
  }

  /**
   * Put both counters on {@code /metrics} through {@link MetricsSections}. A null mempool
   * registers nothing; the caller closes the result on shutdown (null when nothing registered).
   */
  static MetricsSections.Registration register(MetricsSections sections, Mempool mempool) {
    if (mempool == null) {
      return null;
    }
    Mempool.RegistrationRefusals refusals = mempool.registrationRefusals();
    return sections.register("forge-empty-body", () -> prometheus(refusals));
  }
}
