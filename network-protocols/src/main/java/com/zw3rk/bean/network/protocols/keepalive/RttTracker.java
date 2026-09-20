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
package com.zw3rk.bean.network.protocols.keepalive;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-peer exponentially-weighted moving average (EWMA) of KeepAlive round-trip time, fed by the
 * periodic provers ({@link KeepAliveClient#probeRtt}). It exposes both the latest sample and a
 * smoothed value, so a single jittery probe does not swing the reported latency while a sustained
 * shift still tracks. The provers probe the outbound upstreams we dial, so this is our direct RTT to
 * those peers (a per-peer latency signal); it does NOT measure the inbound reverse-SSH-forward
 * tunnel, which is on the responder path we do not probe.
 *
 * <p>The smoothing recurrence (the standard RFC 6298 / Jacobson form):
 *
 * <pre>
 *   smoothed_0    = sample_0                       (first sample seeds the average)
 *   smoothed_{n}  = alpha*sample_n + (1-alpha)*smoothed_{n-1}
 * </pre>
 *
 * Larger {@code alpha} reacts faster to recent samples; smaller is steadier. Latency is held as a
 * {@code double} of nanoseconds internally (so the average is not truncated to whole-nanosecond
 * steps) and surfaced as a {@link Duration}.
 *
 * <p><b>Thread-safety:</b> a single shared instance is safe for concurrent use by all per-peer
 * prover threads. State lives in a {@link ConcurrentHashMap} keyed by the peer's address string;
 * each peer's reading is updated atomically under {@link ConcurrentHashMap#compute}, so concurrent
 * {@link #record} calls — even for the same peer — never observe or produce a torn EWMA. This is the
 * one documented piece of mutable shared state in the KeepAlive path; it is confined behind this map
 * and the immutable {@link Reading} value it stores. This class does <em>not</em> feed peer ranking
 * ({@code PeerMetrics.quality}); that wiring is a separate concern.
 */
public final class RttTracker {

  /** A default smoothing factor: react to recent samples while damping single-probe jitter. */
  public static final double DEFAULT_ALPHA = 0.2;

  /**
   * One peer's RTT as of {@link #smoothedAll()}. Display-only: a concurrent {@link #record} may
   * make the copy inconsistent across peers.
   */
  public record Sample(Duration last, Duration smoothed) {
    public Sample {
      if (last == null || smoothed == null) {
        throw new IllegalArgumentException("last and smoothed are required");
      }
    }
  }

  /** One peer's RTT state: the latest sample and the smoothed average, both in nanoseconds. */
  private record Reading(long lastNanos, double smoothedNanos) {}

  private final double alpha;
  private final Map<String, Reading> readings = new ConcurrentHashMap<>();

  /** A tracker with the {@link #DEFAULT_ALPHA} smoothing factor. */
  public RttTracker() {
    this(DEFAULT_ALPHA);
  }

  /**
   * @param alpha the EWMA smoothing factor in {@code (0, 1]} — higher reacts faster to recent
   *     samples, lower is steadier
   */
  public RttTracker(double alpha) {
    if (!(alpha > 0.0) || alpha > 1.0) {
      throw new IllegalArgumentException("EWMA alpha must be in (0, 1], got " + alpha);
    }
    this.alpha = alpha;
  }

  /**
   * Record a measured RTT for {@code peer} (its address string, e.g. {@code "1.2.3.4:3001"}). The
   * first sample seeds the average; later samples fold in by the EWMA recurrence. Atomic per peer.
   */
  public void record(String peer, Duration rtt) {
    long sampleNanos = rtt.toNanos();
    readings.compute(
        peer,
        (k, prev) ->
            prev == null
                ? new Reading(sampleNanos, sampleNanos)
                : new Reading(
                    sampleNanos, alpha * sampleNanos + (1.0 - alpha) * prev.smoothedNanos()));
  }

  /** The most recent raw RTT sample for {@code peer}, if any has been recorded. */
  public Optional<Duration> last(String peer) {
    Reading r = readings.get(peer);
    return r == null ? Optional.empty() : Optional.of(Duration.ofNanos(r.lastNanos()));
  }

  /** The smoothed (EWMA) RTT for {@code peer}, if any sample has been recorded. */
  public Optional<Duration> smoothed(String peer) {
    Reading r = readings.get(peer);
    return r == null ? Optional.empty() : Optional.of(Duration.ofNanos(Math.round(r.smoothedNanos())));
  }

  /** Drop a peer's reading — call when its connection is gone so stale entries do not accumulate. */
  public void forget(String peer) {
    readings.remove(peer);
  }

  /**
   * Every peer with a reading, as an immutable point-in-time copy. Display-only: concurrent
   * {@link #record} calls may make the copy inconsistent across peers. No production path ranks
   * or decides from this map.
   */
  public Map<String, Sample> smoothedAll() {
    Map<String, Sample> out = new LinkedHashMap<>();
    readings.forEach(
        (peer, reading) ->
            out.put(
                peer,
                new Sample(
                    Duration.ofNanos(reading.lastNanos()),
                    Duration.ofNanos(Math.round(reading.smoothedNanos())))));
    return Map.copyOf(out);
  }
}
