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
package com.zw3rk.bean.network.mux;

import java.util.Locale;

/**
 * HC59: how one bearer's mini-protocol writers share it — selected by {@value #PROPERTY}.
 *
 * <ul>
 *   <li>{@link #ROUND_ROBIN} (default): upstream's muxer. Every message, of every mini-protocol, is
 *       written one SDU at a time; after each SDU its writer goes to the back of one FIFO, so each
 *       active mini-protocol gets one SDU per round, in arrival order, and none can starve another
 *       (network-mux 0.11.0.0 {@code src/Network/Mux/Egress.hs} {@code muxer} / {@code
 *       processSingleWanton}: "each active demand gets a maxSDU's work of data processed each time
 *       it gets to the front of the queue … requeue … ensures that any other items on the queue
 *       will get some service first").
 *   <li>{@link #PRIORITY}: bean's high/low gate ({@link EgressPriority}): consensus-critical
 *       protocols hold the bearer for a whole message and are admitted ahead of any waiting
 *       best-effort writer, which yields per SDU and may wait indefinitely under sustained
 *       consensus egress (its slice-lane grant included, HC59). An explicit override.
 * </ul>
 *
 * <p>Both modes sit under the same node-wide egress budget ({@link EgressBudget}) and leave the
 * wire format unchanged: every SDU is self-tagged, and one channel's SDUs stay in order.
 */
public enum EgressScheduling {
  ROUND_ROBIN,
  PRIORITY;

  /** {@code -Dcardano.bean.mux.egress=round-robin|priority} (default {@code round-robin}). */
  public static final String PROPERTY = "cardano.bean.mux.egress";

  /** The upstream default (OWNER 11-02: default to upstream; bean behaviour is an override). */
  public static final EgressScheduling DEFAULT = ROUND_ROBIN;

  private static final System.Logger LOG = System.getLogger(EgressScheduling.class.getName());

  /**
   * Parse a property value: {@code round-robin} or {@code priority} (case-insensitive, trimmed); a
   * null or blank value is the {@link #DEFAULT}.
   *
   * @throws IllegalArgumentException for any other value
   */
  public static EgressScheduling parse(String value) {
    if (value == null || value.isBlank()) {
      return DEFAULT;
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "round-robin" -> ROUND_ROBIN;
      case "priority" -> PRIORITY;
      default ->
          throw new IllegalArgumentException(
              "-D" + PROPERTY + "=" + value + ": expected round-robin or priority");
    };
  }

  /** The property's name for this mode. */
  public String propertyValue() {
    return this == ROUND_ROBIN ? "round-robin" : "priority";
  }

  /**
   * The mode a new {@link Mux} uses: {@value #PROPERTY}, read when the mux is built. The node
   * validates the property at boot (a malformed value refuses boot there); here a malformed value
   * falls back to the {@link #DEFAULT} with a WARNING, so a per-connection construction never
   * throws.
   */
  public static EgressScheduling configured() {
    String raw = System.getProperty(PROPERTY);
    try {
      return parse(raw);
    } catch (IllegalArgumentException malformed) {
      LOG.log(System.Logger.Level.WARNING, malformed.getMessage() + "; using " + DEFAULT);
      return DEFAULT;
    }
  }
}
