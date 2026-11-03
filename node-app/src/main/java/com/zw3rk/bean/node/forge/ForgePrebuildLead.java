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

/**
 * The adaptive pre-build lead of one build variant (plain body, or the certifying RB's EB): how
 * long before the slot boundary its pre-build must start so it is done at the boundary.
 *
 * <p>The lead is the configured base ({@code -Dcardano.bean.forge.prebuildMs}, default 400) or,
 * when the recent builds need more, the {@value #PERCENTILE}th percentile of the last {@value
 * #WINDOW} measured builds plus a {@value #MARGIN_PCT}% and {@value #MARGIN_MS} ms margin, never
 * more than {@code -Dcardano.bean.forge.prebuildMaxLeadMs} (default {@value #DEFAULT_MAX_LEAD_MS};
 * the trigger also caps it below one slot, see {@code ProducerService.prebuildNextLeaderSlot}).
 * Fewer than {@value #MIN_SAMPLES} builds keep the base. A percentile, not the maximum: one slow
 * build (a GC pause) leaves the lead alone, where the maximum held it at the cap for the next
 * {@value #WINDOW} builds of the variant (hours, for the certifying one). It only ever starts a
 * build earlier; a build is still invalidated by every key component (tip, mempool, epoch, ...)
 * that moves while or after it runs, so a longer lead trades one failure (a build still running at
 * the boundary, {@code miss(inflight)}) for more exposure to the other (the world moving while it
 * runs, {@code cached nothing: moved while building}).
 *
 * <p>Derivation (darwin-2, r26, 18:49-22:46Z on 2026-11-03, 20,000-tx mempool): 60 plain pre-builds
 * took 201-421 ms (median 327), so the 400 ms lead let the slowest one run past the boundary; the
 * certifying EB builds took 234-324 ms. With the default window and margins the plain lead settles
 * near p75 (~360 ms) x 1.2 + 50 = ~480 ms.
 *
 * <p>Thread-safe; recording and reading are lock-free (one synchronized ring update per build).
 */
public final class ForgePrebuildLead {

  /** System property: the largest lead in ms (default {@value #DEFAULT_MAX_LEAD_MS}). */
  public static final String MAX_LEAD_PROPERTY = "cardano.bean.forge.prebuildMaxLeadMs";

  /** System property: {@code false} keeps the lead at the base (default {@code true}). */
  public static final String ADAPTIVE_PROPERTY = "cardano.bean.forge.prebuildAdaptiveLead";

  public static final long DEFAULT_MAX_LEAD_MS = 1000L;

  /** How many recent builds the lead is sized from. */
  public static final int WINDOW = 8;

  /** The percentile of the window the lead is sized from. */
  public static final int PERCENTILE = 75;

  /** Fewer recent builds than this keep the base lead. */
  public static final int MIN_SAMPLES = 4;

  /** Relative margin on the slowest recent build. */
  public static final int MARGIN_PCT = 20;

  /** Absolute margin on the slowest recent build: the trigger's own sleep and scheduling. */
  public static final long MARGIN_MS = 50L;

  private final long baseMs;
  private final long maxLeadMs;
  private final boolean adaptive;
  private final long[] ring = new long[WINDOW];
  private int filled;
  private int next;
  private volatile long leadMs;

  /** A lead with the configured cap and adaptivity. */
  public ForgePrebuildLead(long baseMs) {
    this(baseMs, configuredMaxLeadMs(), adaptiveConfigured());
  }

  /** A lead with an explicit cap and adaptivity (tests). */
  public ForgePrebuildLead(long baseMs, long maxLeadMs, boolean adaptive) {
    this.baseMs = Math.max(0L, baseMs);
    this.maxLeadMs = Math.max(this.baseMs, maxLeadMs);
    this.adaptive = adaptive;
    this.leadMs = this.baseMs;
  }

  /** The configured cap (ms), never below 0; non-numeric keeps the default. */
  public static long configuredMaxLeadMs() {
    try {
      return Math.max(
          0L,
          Long.parseLong(
              System.getProperty(MAX_LEAD_PROPERTY, Long.toString(DEFAULT_MAX_LEAD_MS)).trim()));
    } catch (NumberFormatException e) {
      return DEFAULT_MAX_LEAD_MS;
    }
  }

  /** Whether {@link #ADAPTIVE_PROPERTY} leaves the adaptive lead on (default true). */
  public static boolean adaptiveConfigured() {
    return !"false".equalsIgnoreCase(System.getProperty(ADAPTIVE_PROPERTY, "true").trim());
  }

  /** Record one finished build of {@code nanos} (any outcome: a discarded build ran as long). */
  public synchronized void record(long nanos) {
    if (nanos < 0) {
      return;
    }
    ring[next] = nanos;
    next = (next + 1) % WINDOW;
    filled = Math.min(WINDOW, filled + 1);
    if (filled < MIN_SAMPLES) {
      leadMs = baseMs;
      return;
    }
    long[] sorted = java.util.Arrays.copyOf(ring, filled);
    java.util.Arrays.sort(sorted);
    int idx = Math.max(0, (filled * PERCENTILE + 99) / 100 - 1);
    leadMs = leadFor(sorted[idx] / 1_000_000L);
  }

  /** The lead a recent build time of {@code slowestMs} asks for, bounded to [base, cap]. */
  long leadFor(long slowestMs) {
    if (!adaptive) {
      return baseMs;
    }
    long need = slowestMs + (slowestMs * MARGIN_PCT + 99) / 100 + MARGIN_MS;
    return Math.max(baseMs, Math.min(maxLeadMs, need));
  }

  /** The lead to start the next pre-build with (ms). */
  public long leadMs() {
    return leadMs;
  }

  /** The base lead (ms). */
  public long baseMs() {
    return baseMs;
  }

  /** The cap (ms). */
  public long maxLeadMs() {
    return maxLeadMs;
  }
}
