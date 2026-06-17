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
package com.zw3rk.bean.ledger.api;

import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * How the node acquires its starting ledger state — the three bootstrap modes of <a
 * href="../../../../../../../../lode/decisions/0018-genesis-sync-full-historical-validation.md">ADR-0018</a>,
 * selected at boot (e.g. {@code --bootstrap <flag>}).
 *
 * <p>Full genesis sync is <em>additive</em>: {@link #SNAPSHOT} (the verified Mithril fast path,
 * "turbodaedalus") remains the {@linkplain #defaultMode() default}; {@link #GENESIS} and {@link
 * #VERIFY} are the new trustless modes. This enum is the shared vocabulary the boot path and the
 * (forthcoming) replay engine dispatch on; the genesis-sync plan stages the modes in {@code
 * lode/plan/sync-from-genesis.md} (M8.10 wires all three into the node).
 */
public enum BootstrapMode {

  /**
   * Load a Mithril-verified ledger snapshot and follow the tip — the fast path ("turbodaedalus").
   * Trust root: honest-majority of signing stake + the pinned Mithril genesis vkey.
   */
  SNAPSHOT(
      "snapshot",
      "Load a Mithril-verified ledger snapshot and follow the tip (the fast 'turbodaedalus'"
          + " path)."),

  /**
   * Replay and validate the chain from slot 0, re-deriving all state — trusting only the genesis
   * files and their pinned hashes. The maximally-trustless cold start.
   */
  GENESIS(
      "genesis", "Replay and validate the chain from genesis, trusting only the genesis files."),

  /**
   * Replay from genesis <em>and</em> load a snapshot, asserting the replayed state equals the
   * snapshot at its point before trusting it — the long-range-attack defence.
   */
  VERIFY(
      "verify",
      "Replay from genesis and cross-check a snapshot against the replayed state before trusting"
          + " it.");

  private final String flag;
  private final String description;

  BootstrapMode(String flag, String description) {
    this.flag = flag;
    this.description = description;
  }

  /** The lowercase command-line flag value (e.g. for {@code --bootstrap <flag>}). */
  public String flag() {
    return flag;
  }

  /** A one-line human-readable description of what this mode does. */
  public String description() {
    return description;
  }

  /**
   * The default when none is specified: {@link #SNAPSHOT} — genesis sync never demotes the fast
   * path.
   */
  public static BootstrapMode defaultMode() {
    return SNAPSHOT;
  }

  /**
   * Parse a bootstrap mode from its flag value (case-insensitive, trimmed).
   *
   * @throws IllegalArgumentException if no mode has that flag (the message lists the valid flags)
   */
  public static BootstrapMode fromFlag(String flag) {
    Objects.requireNonNull(flag, "flag must not be null");
    String normalized = flag.trim();
    for (BootstrapMode mode : values()) {
      if (mode.flag.equalsIgnoreCase(normalized)) {
        return mode;
      }
    }
    throw new IllegalArgumentException(
        "unknown bootstrap mode '" + flag + "'; expected one of " + validFlags());
  }

  /** The valid flag values, comma-separated — for help text and error messages. */
  public static String validFlags() {
    return Arrays.stream(values()).map(BootstrapMode::flag).collect(Collectors.joining(", "));
  }
}
