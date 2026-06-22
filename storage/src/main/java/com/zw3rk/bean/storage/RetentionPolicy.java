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
package com.zw3rk.bean.storage;

import java.time.Duration;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Configurable history-retention window (ADR-0013). A policy is either <em>archival</em> (keep the
 * whole settled chain — the default) or a <em>window</em> of N slots: settled blocks older than the
 * window may be GC'd, so the on-disk block store stays bounded.
 *
 * <p>The window is expressed as a {@link #parse spec} in friendly units — {@code months | days |
 * hours | epochs | slots} (e.g. {@code 30d}, {@code 48h}, {@code 3mo}, {@code 5epochs}, {@code
 * 21600slots}) — and resolved to a slot count: time units via the chain's {@code slotLength} (1 s
 * Shelley-onward), epochs via the genesis epoch length, {@code mo} as a fixed 30 days (a documented
 * approximation the chunk-granularity rounding makes immaterial). A bare number with no unit is
 * rejected, to avoid ambiguity.
 *
 * <p>The policy itself is pure and immutable; it only knows the window. The actual pruning lives in
 * the storage engine ({@code ImmutableDb.pruneBelow}) and the {@code Pruner}, which read our
 * settled frontier and call {@link #horizonSlot(long)} to decide what may go.
 */
public record RetentionPolicy(OptionalLong windowSlots) {

  /** Validate the window is non-negative when present. */
  public RetentionPolicy {
    if (windowSlots.isPresent() && windowSlots.getAsLong() < 0) {
      throw new IllegalArgumentException(
          "retention window must be non-negative: " + windowSlots.getAsLong());
    }
  }

  /** Archival: never prune (keep the whole settled chain). */
  public static RetentionPolicy none() {
    return new RetentionPolicy(OptionalLong.empty());
  }

  /** A window of exactly {@code windowSlots} slots. */
  public static RetentionPolicy ofSlots(long windowSlots) {
    return new RetentionPolicy(OptionalLong.of(windowSlots));
  }

  /** True when nothing is ever pruned. */
  public boolean archival() {
    return windowSlots.isEmpty();
  }

  /**
   * The slot below which settled blocks may be pruned (everything with {@code slotNo < horizon}),
   * given our current settled {@code frontierSlot}. Empty when archival. Clamped to {@code 0} when
   * the window is wider than the chain's age, so an over-wide window prunes nothing rather than
   * underflowing.
   */
  public OptionalLong horizonSlot(long frontierSlot) {
    if (windowSlots.isEmpty()) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(Math.max(0L, frontierSlot - windowSlots.getAsLong()));
  }

  // <amount><unit>, case-insensitive; abbreviations and full words for time units.
  private static final Pattern SPEC =
      Pattern.compile("(\\d+)(mo|months?|d|days?|h|hrs?|hours?|epochs?|slots?)");

  /**
   * Parse a retention spec into a policy.
   *
   * @param spec one of {@code none|off|0} (archival), or {@code <amount><unit>} with unit in {@code
   *     mo|month(s) | d|day(s) | h|hr(s)|hour(s) | epoch(s) | slot(s)}
   * @param epochLengthSlots slots per epoch (for the {@code epochs} unit); a non-positive value
   *     means epoch units are unavailable and using one is rejected
   * @param slotLength the chain's slot length (for time units; 1 s Shelley-onward)
   * @throws IllegalArgumentException for a null/empty/malformed spec, a bare number (no unit), a
   *     negative or overflowing amount, or an epoch unit without a known epoch length
   */
  public static RetentionPolicy parse(String spec, long epochLengthSlots, Duration slotLength) {
    if (spec == null) {
      throw new IllegalArgumentException("retention spec is null");
    }
    String s = spec.trim().toLowerCase(Locale.ROOT);
    if (s.equals("none") || s.equals("off") || s.equals("0")) {
      return none();
    }
    Matcher m = SPEC.matcher(s);
    if (!m.matches()) {
      throw new IllegalArgumentException(
          "invalid retention spec '"
              + spec
              + "' — expected e.g. 30d, 48h, 3mo, 5epochs, 21600slots, or none");
    }
    long amount;
    try {
      amount = Long.parseLong(m.group(1));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("retention amount out of range in '" + spec + "'", e);
    }
    long slotSeconds = slotLength.toSeconds();
    if (slotSeconds <= 0) {
      throw new IllegalArgumentException("slot length must be a positive number of seconds");
    }
    String unit = m.group(2);
    try {
      long window =
          switch (unit) {
            case "slot", "slots" -> amount;
            case "epoch", "epochs" -> {
              if (epochLengthSlots <= 0) {
                throw new IllegalArgumentException(
                    "epoch-based retention needs the genesis epoch length");
              }
              yield Math.multiplyExact(amount, epochLengthSlots);
            }
            case "h", "hr", "hrs", "hour", "hours" ->
                Math.multiplyExact(amount, 3_600L) / slotSeconds;
            case "d", "day", "days" -> Math.multiplyExact(amount, 86_400L) / slotSeconds;
            case "mo", "month", "months" -> Math.multiplyExact(amount, 30L * 86_400L) / slotSeconds;
            default -> throw new IllegalArgumentException("unknown retention unit '" + unit + "'");
          };
      return ofSlots(window);
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("retention window overflow in '" + spec + "'", e);
    }
  }
}
