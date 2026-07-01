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
package com.zw3rk.bean.node.p2p;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Per-peer exponentially-weighted moving average (EWMA) of <b>tip-delivery latency</b> — how far
 * behind the FIRST peer to deliver each new block height a given peer hands us that same height
 * (lode/plan/adoption-latency.md Part B, Increment 1). It is the signal the multi-peer follow
 * lacked: the existing {@code lastServedAtMillis} / {@code PeerMetrics} rank peers by
 * <em>adoption-recency</em> (who won the cross-peer fork-choice + we fetched from), so a peer that
 * is consistently 1–2 blocks/seconds slow — but always on the right chain — is indistinguishable
 * from a fast one, yet it is exactly what drags the producer's tip back and loses the propagation
 * race (the ~33 % forge-on- stale-fork loss). This tracker measures each peer's header-arrival lag
 * directly.
 *
 * <p><b>Design.</b> A shared "first-seen at height" map records the earliest wall-clock any peer
 * delivered a header at each block height. When a peer delivers height {@code h} at {@code now},
 * its lag sample is {@code max(0, now − firstSeen(h))}: the fastest deliverer of {@code h} scores
 * 0, the rest score how far behind the field they were. Samples fold into a per-peer EWMA (the
 * standard RFC-6298 / Jacobson recurrence, mirroring {@link
 * com.zw3rk.bean.network.protocols.keepalive.RttTracker}). A reading is <b>withheld until
 * {@code minSamples}</b> deliveries so a single slow header cannot deprioritise a peer
 * (hysteresis).
 *
 * <p>The first-seen map is pruned to a recent window of heights so a catch-up peer replaying
 * long-settled blocks does not carry an ancient reference (which would inflate its lag by hours) —
 * an ancient height is simply re-seeded and scores lag 0. Steady-state near the tip is what the
 * signal is for.
 *
 * <p><b>Thread-safety.</b> One shared instance is safe for concurrent use by all per-peer follow
 * threads. The first-seen map is a {@link ConcurrentSkipListMap} (its {@code merge} is atomic);
 * each peer's EWMA is updated under {@link ConcurrentHashMap#compute}, so concurrent {@link
 * #record} calls — even for the same peer — never observe or produce a torn reading. This is
 * measurement-only (Increment 1): recording is always on; whether the reading drives selection is
 * the caller's (flag-gated) choice.
 */
public final class TipDeliveryTracker {

  /** A default smoothing factor: react to recent samples while damping single-delivery jitter. */
  public static final double DEFAULT_ALPHA = 0.2;

  /**
   * Withhold a peer's reading until it has delivered this many tips (hysteresis vs one-off noise).
   */
  public static final int DEFAULT_MIN_SAMPLES = 3;

  /**
   * Retain first-seen references for at most this many recent heights (memory + catch-up bound).
   */
  public static final int DEFAULT_HEIGHT_WINDOW = 512;

  /** One peer's tip-delivery state: the smoothed lag (millis) and how many samples folded it. */
  private record Reading(double smoothedMillis, int samples) {}

  /** A compact summary of the field's tip-delivery lag for the periodic log line. */
  public record Percentiles(int peers, double p50Millis, double p95Millis) {
    public static final Percentiles EMPTY = new Percentiles(0, 0.0, 0.0);
  }

  private final double alpha;
  private final int minSamples;
  private final int heightWindow;

  // Earliest wall-clock millis any peer delivered a header at this block height (bounded to a
  // recent
  // window). Skip-list so pruning the ancient head is O(log n) and structurally concurrent-safe.
  private final ConcurrentSkipListMap<Long, Long> firstSeenAtHeight = new ConcurrentSkipListMap<>();
  private final Map<String, Reading> readings = new ConcurrentHashMap<>();
  // Last wall-clock a peer delivered any tracked height — lets a stale-but-connected peer be told
  // apart from a currently-active one when the reading is mapped into a stickiness signal.
  private final Map<String, Long> lastDeliveryMillis = new ConcurrentHashMap<>();

  /** A tracker with the default smoothing, sample floor, and height window. */
  public TipDeliveryTracker() {
    this(DEFAULT_ALPHA, DEFAULT_MIN_SAMPLES, DEFAULT_HEIGHT_WINDOW);
  }

  public TipDeliveryTracker(double alpha, int minSamples) {
    this(alpha, minSamples, DEFAULT_HEIGHT_WINDOW);
  }

  /**
   * @param alpha EWMA smoothing factor in {@code (0, 1]} — higher reacts faster, lower is steadier
   * @param minSamples deliveries required before a reading is reported (hysteresis)
   * @param heightWindow how many recent heights keep a first-seen reference (memory + catch-up
   *     bound)
   */
  public TipDeliveryTracker(double alpha, int minSamples, int heightWindow) {
    if (!(alpha > 0.0) || alpha > 1.0) {
      throw new IllegalArgumentException("EWMA alpha must be in (0, 1], got " + alpha);
    }
    this.alpha = alpha;
    this.minSamples = Math.max(1, minSamples);
    this.heightWindow = Math.max(1, heightWindow);
  }

  /**
   * Record that {@code peer} delivered a header at {@code blockNo} at {@code nowMillis}, folding
   * its lag behind the first peer to deliver that height into the peer's EWMA. Returns the lag
   * sample (millis) for logging/testing; the first deliverer of a height returns 0.
   */
  public long record(String peer, long blockNo, long nowMillis) {
    long firstSeen = firstSeenAtHeight.merge(blockNo, nowMillis, Math::min);
    long lag = Math.max(0L, nowMillis - firstSeen);
    readings.compute(
        peer,
        (k, prev) ->
            prev == null
                ? new Reading(lag, 1)
                : new Reading(
                    alpha * lag + (1.0 - alpha) * prev.smoothedMillis(), prev.samples() + 1));
    lastDeliveryMillis.put(peer, nowMillis);
    pruneHeights();
    return lag;
  }

  /** The smoothed tip-delivery lag (millis) for {@code peer}, empty until {@code minSamples}. */
  public OptionalDouble smoothedMillis(String peer) {
    Reading r = readings.get(peer);
    return (r == null || r.samples() < minSamples)
        ? OptionalDouble.empty()
        : OptionalDouble.of(r.smoothedMillis());
  }

  /** The wall-clock millis {@code peer} last delivered a tracked height, if it ever has. */
  public OptionalLong lastDeliveryMillis(String peer) {
    Long v = lastDeliveryMillis.get(peer);
    return v == null ? OptionalLong.empty() : OptionalLong.of(v);
  }

  /** Drop a peer's state — call on teardown so a gone peer does not linger in the field summary. */
  public void forget(String peer) {
    readings.remove(peer);
    lastDeliveryMillis.remove(peer);
  }

  /** p50/p95 of the reported per-peer EWMAs (only peers past {@code minSamples} count). */
  public Percentiles percentiles() {
    List<Double> lags = new ArrayList<>();
    for (Reading r : readings.values()) {
      if (r.samples() >= minSamples) {
        lags.add(r.smoothedMillis());
      }
    }
    if (lags.isEmpty()) {
      return Percentiles.EMPTY;
    }
    lags.sort(null);
    return new Percentiles(lags.size(), quantile(lags, 0.50), quantile(lags, 0.95));
  }

  /** Nearest-rank quantile over a pre-sorted ascending list (never indexes out of bounds). */
  private static double quantile(List<Double> sorted, double q) {
    int idx = (int) Math.ceil(q * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
  }

  /**
   * Bound memory + keep the reference near the live edge: once the first-seen map exceeds the
   * window drop every height below {@code (highest − heightWindow)}. A later re-delivery of a
   * pruned height simply re-seeds it (scoring lag 0), which is correct — we no longer know when the
   * field first saw a long-settled block, and steady-state near the tip is the only regime the
   * signal serves.
   */
  private void pruneHeights() {
    if (firstSeenAtHeight.size() <= heightWindow) {
      return;
    }
    Long highest = firstSeenAtHeight.lastKey();
    if (highest == null) {
      return;
    }
    firstSeenAtHeight.headMap(highest - heightWindow, false).clear();
  }
}
