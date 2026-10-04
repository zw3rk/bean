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

import com.zw3rk.bean.observability.Cdf;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

/**
 * Per-entity observability for the full Mithril signer (plan {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §5 MW1 row, §7.6): aggregator
 * response-outcome counters, shadow MATCH/MISMATCH counters, and per-attempt timers — all keyed by
 * {@link SignedEntityKind} so one entity's volume never obscures another's (the same isolation
 * principle the loop itself already applies per tick).
 *
 * <h2>Response counters</h2>
 *
 * {@link ResponseBucket} mirrors the upstream outcomes the research draft names (§0 "a signature
 * over a wrong message is accepted for authentication, then rejected with HTTP 500 ... or buffered
 * with 202 and silently dropped"; plan §5 MW1 row "per-entity counters 201/202/410/400/404/5xx"):
 * 201 (accepted), 202 (queued), 410 (already certified — a beacon-skew terminal, draft §7.5),
 * 400/404 (client-side terminal), any 5xx (the live negative signal REVIEW M8 keys auto-disable
 * on), and {@link ResponseBucket#OTHER} for anything else rather than throwing.
 *
 * <h2>Timers — default-off</h2>
 *
 * H3/REVIEW §7.6 name five per-attempt timers this instruments: {@link TimerName#TAIL_BUILD} (CTx),
 * {@link TimerName#MAP_ROOT} (CTx), {@link TimerName#DIGEST} (CDB), {@link TimerName#MARK_READ}
 * (CSD), and {@link TimerName#BEACON_VISIBLE_TO_POST} (the end-to-end latency budget every rollout
 * gate in plan §2 decision 4 is stated against, e.g. "CTx ... beacon-visible→ POST p95 ≤ 30 s").
 * Per the global "instrument first, never optimise from a code read" rule, these exist purely to
 * <i>measure</i>; nothing here draws a conclusion from a single sample. Disabled by default
 * (constructor / {@link #TIMERS_ENABLED_PROPERTY}) so the hot path pays no {@link System#nanoTime}
 * cost unless an operator asks for it — {@link #startTimer} returns a zero-cost no-op {@link
 * Timing} when disabled.
 *
 * <h2>Concurrency (REVIEW round-3 #3)</h2>
 *
 * The response and shadow counters use {@link LongAdder}, not a plain {@code long}, because plan
 * MW3 adds an event-driven arm that runs concurrently with the main loop's own tick (a tip-listener
 * thread racing the loop thread) — both can call {@link #recordResponse}/{@link #recordShadowResult}
 * for the same {@code kind} at the same time, and an unsynchronised {@code long++} can lose an
 * increment under that race. The per-timer sample rings were already correctly synchronised ({@link
 * #recordDurationNanos}/{@link #timerSnapshot}); only the counters were not.
 */
public final class MithrilMetrics {

  /** System property gating the timers (default off); {@link #resolveTimersEnabled} parses it. */
  public static final String TIMERS_ENABLED_PROPERTY =
      "cardano.bean.mithril.metrics.timers.enabled";

  /**
   * Bounded ring size per (kind, timer) — recent samples only, matching {@code LiveMetrics}' style.
   */
  private static final int MAX_TIMER_SAMPLES = 4096;

  /** The response-outcome buckets {@link #recordResponse} classifies an HTTP status into. */
  public enum ResponseBucket {
    ACCEPTED_201,
    QUEUED_202,
    ALREADY_CERTIFIED_410,
    BAD_REQUEST_400,
    NOT_FOUND_404,
    SERVER_ERROR_5XX,
    /** Anything this vocabulary does not name — counted, never thrown on. */
    OTHER
  }

  /** The five per-attempt timers H3/REVIEW §7.6 name. */
  public enum TimerName {
    /** CTx: building the volatile-chain tail for a signature. */
    TAIL_BUILD,
    /** CTx: mapping the tail's block-range roots into the signed root. */
    MAP_ROOT,
    /** CDB: the per-attempt immutable-file digest cost (H2's correctness-critical measurement). */
    DIGEST,
    /** CSD: reading the {@code mark} stake snapshot. */
    MARK_READ,
    /** The end-to-end latency every rollout gate (plan §2 decision 4) is stated against. */
    BEACON_VISIBLE_TO_POST
  }

  /** A started timer; {@link #stop} records the elapsed duration (a no-op when timers are off). */
  public interface Timing {
    void stop();

    /** The zero-cost instance {@link #startTimer} returns when timers are disabled. */
    Timing NOOP = () -> {};
  }

  private final boolean timersEnabled;
  private final Map<SignedEntityKind, EnumMap<ResponseBucket, LongAdder>> responseCounts =
      new EnumMap<>(SignedEntityKind.class);
  private final Map<SignedEntityKind, EnumMap<ShadowComparator.Verdict, LongAdder>> shadowCounts =
      new EnumMap<>(SignedEntityKind.class);
  private final Map<SignedEntityKind, EnumMap<TimerName, Deque<Long>>> timerSamples =
      new EnumMap<>(SignedEntityKind.class);

  /** Production entry point: timers follow {@link #TIMERS_ENABLED_PROPERTY} (default off). */
  public MithrilMetrics() {
    this(resolveTimersEnabled(System::getProperty));
  }

  public MithrilMetrics(boolean timersEnabled) {
    this.timersEnabled = timersEnabled;
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      EnumMap<ResponseBucket, LongAdder> responses = new EnumMap<>(ResponseBucket.class);
      for (ResponseBucket bucket : ResponseBucket.values()) {
        responses.put(bucket, new LongAdder());
      }
      responseCounts.put(kind, responses);

      EnumMap<ShadowComparator.Verdict, LongAdder> shadow =
          new EnumMap<>(ShadowComparator.Verdict.class);
      for (ShadowComparator.Verdict verdict : ShadowComparator.Verdict.values()) {
        shadow.put(verdict, new LongAdder());
      }
      shadowCounts.put(kind, shadow);

      EnumMap<TimerName, Deque<Long>> timers = new EnumMap<>(TimerName.class);
      for (TimerName timer : TimerName.values()) {
        timers.put(timer, new ArrayDeque<>());
      }
      timerSamples.put(kind, timers);
    }
  }

  /**
   * Parse {@link #TIMERS_ENABLED_PROPERTY} via {@code lookup} (production: {@link
   * Boolean#parseBoolean}).
   */
  static boolean resolveTimersEnabled(Function<String, String> lookup) {
    String raw = lookup.apply(TIMERS_ENABLED_PROPERTY);
    return raw != null && Boolean.parseBoolean(raw.trim());
  }

  /**
   * Classify {@code statusCode} into a {@link ResponseBucket} and increment {@code kind}'s counter.
   */
  public void recordResponse(SignedEntityKind kind, int statusCode) {
    responseCounts.get(kind).get(bucketOf(statusCode)).increment();
  }

  static ResponseBucket bucketOf(int statusCode) {
    return switch (statusCode) {
      case 201 -> ResponseBucket.ACCEPTED_201;
      case 202 -> ResponseBucket.QUEUED_202;
      case 410 -> ResponseBucket.ALREADY_CERTIFIED_410;
      case 400 -> ResponseBucket.BAD_REQUEST_400;
      case 404 -> ResponseBucket.NOT_FOUND_404;
      default ->
          statusCode >= 500 && statusCode < 600
              ? ResponseBucket.SERVER_ERROR_5XX
              : ResponseBucket.OTHER;
    };
  }

  /** The current count for {@code (kind, bucket)}. */
  public long responseCount(SignedEntityKind kind, ResponseBucket bucket) {
    return responseCounts.get(kind).get(bucket).sum();
  }

  /**
   * Increment {@code kind}'s MATCH/MISMATCH counter (plan §7.6 "shadow_match / shadow_mismatch").
   */
  public void recordShadowResult(SignedEntityKind kind, ShadowComparator.Verdict verdict) {
    shadowCounts.get(kind).get(verdict).increment();
  }

  /** The current shadow-verdict count for {@code (kind, verdict)}. */
  public long shadowCount(SignedEntityKind kind, ShadowComparator.Verdict verdict) {
    return shadowCounts.get(kind).get(verdict).sum();
  }

  /**
   * Start timing one attempt of {@code timer} for {@code kind}; {@link Timing#stop} records the
   * elapsed nanoseconds. Returns {@link Timing#NOOP} with zero overhead when timers are disabled.
   */
  public Timing startTimer(SignedEntityKind kind, TimerName timer) {
    if (!timersEnabled) {
      return Timing.NOOP;
    }
    long startNanos = System.nanoTime();
    return () -> recordDurationNanos(kind, timer, System.nanoTime() - startNanos);
  }

  /** Record one already-measured duration directly (tests; {@link #startTimer} uses this too). */
  void recordDurationNanos(SignedEntityKind kind, TimerName timer, long nanos) {
    if (!timersEnabled) {
      return;
    }
    Deque<Long> ring = timerSamples.get(kind).get(timer);
    synchronized (ring) {
      ring.addLast(nanos);
      while (ring.size() > MAX_TIMER_SAMPLES) {
        ring.removeFirst();
      }
    }
  }

  /**
   * A dispersion summary of {@code (kind, timer)}'s recent samples (nanoseconds); empty if none.
   */
  public Cdf timerSnapshot(SignedEntityKind kind, TimerName timer) {
    Deque<Long> ring = timerSamples.get(kind).get(timer);
    synchronized (ring) {
      return Cdf.of(ring);
    }
  }
}
