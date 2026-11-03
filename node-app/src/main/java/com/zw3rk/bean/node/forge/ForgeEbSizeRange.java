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
package com.zw3rk.bean.node.forge;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.function.Function;

/**
 * Smears the closure size of the endorser blocks we forge, so certification is sampled across
 * sizes. {@code -Dcardano.bean.forge.ebClosureBytesRange=<min>-<max>} (bytes) draws one limit
 * uniformly from {@code [min, max]} per EB; the forge applies it as a closure byte cap for that
 * EB, as the minimum with any fixed {@code ebMaxClosureBytes} or adaptive apply cap, and both it
 * and the tx cap bind. Unset (or malformed) = off, and the forge is unchanged.
 *
 * <p>The draw is keyed by slot: the prebuilt EB, the final forge and any re-forge of the same slot
 * all see the SAME limit, so a prepared EB can never have been built under another limit than the
 * one in force. {@code -Dcardano.bean.forge.ebClosureBytesSeed=<long>} seeds the RNG (tests);
 * absent, a {@link SecureRandom} is used. The range is clamped to {@link #PROTOCOL_MAX_BYTES}, the
 * S_EB-tx limit; the cap only ever lowers what the forge would otherwise place in the EB.
 */
public final class ForgeEbSizeRange {

  public static final String RANGE_PROPERTY = "cardano.bean.forge.ebClosureBytesRange";
  public static final String SEED_PROPERTY = "cardano.bean.forge.ebClosureBytesSeed";

  /**
   * Last-resort protocol EB transaction-bytes limit (S_EB-tx = 12 MB), used only when no live
   * Leios parameters are available; the live {@code sizeEbTx} of the forge epoch wins.
   */
  public static final long PROTOCOL_MAX_BYTES = 12_000_000L;

  /** Slots remembered; a prebuild runs at most a few slots ahead of the forge. */
  private static final int MEMO = 64;

  private final long min;
  private final long max;
  private final Random rng;
  /** slot to {drawn, effective cap}; guarded by {@code this}. */
  private final Map<Long, long[]> bySlot =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, long[]> eldest) {
          return size() > MEMO;
        }
      };

  /** slot to the live sizeEbTx of its epoch; null until the producer installs it. */
  private static volatile java.util.function.LongUnaryOperator protocolMaxSource;

  /** Install the live source of the protocol EB tx-bytes limit per slot (null removes it). */
  public static void setProtocolMaxSource(java.util.function.LongUnaryOperator source) {
    protocolMaxSource = source;
  }

  /** The limit a draw for {@code slot} is clamped to: live sizeEbTx, else the fallback. */
  static long protocolMaxAt(long slot) {
    java.util.function.LongUnaryOperator src = protocolMaxSource;
    if (src != null) {
      try {
        long v = src.applyAsLong(slot);
        if (v > 0) {
          return v;
        }
      } catch (RuntimeException e) {
        // params unavailable: fall back
      }
    }
    return PROTOCOL_MAX_BYTES;
  }

  private static final java.util.concurrent.atomic.AtomicBoolean CLAMP_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** The boot-line spelling of the configured range: {@code off} or {@code min-max}. */
  public static String describeConfigured() {
    ForgeEbSizeRange r = shared();
    return r == null ? "off" : r.min + "-" + r.max;
  }

  /** The limit drawn for {@code slot} (before any other cap), or 0 when none. */
  public synchronized long drawnAt(long slot) {
    long[] e = bySlot.get(slot);
    return e == null ? 0L : e[0];
  }

  private volatile long lastDrawn;
  private volatile long draws;

  ForgeEbSizeRange(long min, long max, Random rng) {
    this.min = min;
    this.max = max;
    this.rng = rng;
  }

  /** Parse {@code min-max}; null when absent or invalid (min below 1, or max below min). */
  public static ForgeEbSizeRange parse(String range, String seed) {
    if (range == null || range.isBlank()) {
      return null;
    }
    String[] parts = range.trim().split("-", -1);
    if (parts.length != 2) {
      return null;
    }
    try {
      long lo = Long.parseLong(parts[0].trim());
      long hi = Long.parseLong(parts[1].trim());
      if (lo < 1 || hi < lo) {
        return null;
      }
      Random r =
          seed != null && !seed.isBlank()
              ? new Random(Long.parseLong(seed.trim()))
              : new SecureRandom();
      return new ForgeEbSizeRange(lo, hi, r);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  // The process instance is rebuilt whenever the properties change (tests), so no reset hook.
  private static String cachedRange;
  private static String cachedSeed;
  private static ForgeEbSizeRange cached;

  /** The process range from the system properties, or null (off). */
  public static synchronized ForgeEbSizeRange shared() {
    return shared(System::getProperty);
  }

  static synchronized ForgeEbSizeRange shared(Function<String, String> props) {
    String range = props.apply(RANGE_PROPERTY);
    String seed = props.apply(SEED_PROPERTY);
    if (!Objects.equals(range, cachedRange) || !Objects.equals(seed, cachedSeed)) {
      cached = parse(range, seed);
      cachedRange = range;
      cachedSeed = seed;
    }
    return cached;
  }

  public long min() {
    return min;
  }

  public long max() {
    return max;
  }

  /** The limit for {@code slot}: drawn on first use, the same value afterwards. */
  public long drawFor(long slot) {
    final long cap = protocolMaxAt(slot); // before the lock: it calls into the producer's params
    return drawFor(slot, cap);
  }

  private synchronized long drawFor(long slot, long cap) {
    long[] e = bySlot.get(slot);
    if (e == null) {
      if (cap < max && CLAMP_WARNED.compareAndSet(false, true)) {
        System.getLogger(ForgeEbSizeRange.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "📏 eb-size: ebClosureBytesRange "
                    + min
                    + "-"
                    + max
                    + " is clamped to the live sizeEbTx="
                    + cap
                    + " at slot "
                    + slot);
      }
      long hi = Math.min(max, cap);
      long lo = Math.min(min, hi);
      long drawn = rng.nextLong(lo, hi + 1);
      e = new long[] {drawn, drawn};
      bySlot.put(slot, e);
      lastDrawn = drawn;
      draws++;
    }
    return e[0];
  }

  /** True when {@code slot} already has a draw. */
  public synchronized boolean hasDraw(long slot) {
    return bySlot.containsKey(slot);
  }

  /** Record the byte cap actually applied to {@code slot}'s EB (the minimum of all caps). */
  public synchronized void noteApplied(long slot, long effectiveBytes) {
    long[] e = bySlot.get(slot);
    if (e != null) {
      e[1] = effectiveBytes;
    }
  }

  /** The byte cap applied to {@code slot}'s EB, or 0 when unknown. */
  public synchronized long appliedAt(long slot) {
    long[] e = bySlot.get(slot);
    return e == null ? 0L : e[1];
  }

  public long lastDrawn() {
    return lastDrawn;
  }

  public long draws() {
    return draws;
  }

  /** The smaller of two caps where 0 means off. */
  public static long minCap(long a, long b) {
    if (a <= 0) {
      return Math.max(0L, b);
    }
    return b <= 0 ? a : Math.min(a, b);
  }

  /** Prometheus text. */
  public String prometheus() {
    return "# HELP bean_forge_eb_drawn_limit_bytes The last drawn EB closure byte limit"
        + " (ebClosureBytesRange; not drawn under ebComposition=joint, see"
        + " bean_forge_eb_target_bytes)\n"
        + "# TYPE bean_forge_eb_drawn_limit_bytes gauge\n"
        + "bean_forge_eb_drawn_limit_bytes "
        + lastDrawn
        + "\n# HELP bean_forge_eb_size_draws_total EB closure byte limits drawn\n"
        + "# TYPE bean_forge_eb_size_draws_total counter\n"
        + "bean_forge_eb_size_draws_total "
        + draws
        + "\n";
  }
}
