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
package com.zw3rk.bean.node.sync;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turbo-sync peer scoreboard (turbo-p2p #1, {@link com.zw3rk.bean.node.sync.FromGenesisSync
 * the from-genesis sync}'s adaptive layer): an exponentially-weighted moving average of each peer's
 * <b>fetch throughput</b> (bytes/s on delivered BlockFetch ranges) plus a failure count, so the
 * work-stealing scheduler can prefer fast peers and the adaptive pool can drop the slow tail and
 * promote fast newcomers. See {@code lode/plan/turbo-p2p-sync.md}.
 *
 * <p>This is deliberately separate from the peer-selection {@code PeerMetrics}: that scores
 * <em>churn quality</em> (failures/tepid) for hot/warm/cold connection management; this scores
 * <em>download speed</em> for range assignment. The two answer different questions.
 *
 * <p>Generic over the peer key {@code P} (the from-genesis sync uses {@code FromGenesisSync.Peer};
 * tests use a simple key) so it carries no networking dependency and is unit-testable in isolation.
 *
 * <p>Thread-safety through immutability: each peer's {@link Stats} is an immutable record held in a
 * per-peer {@link AtomicReference} and advanced with a lock-free CAS ({@code getAndUpdate}), so
 * many fetch workers can record concurrently with no lost updates and readers always see a
 * consistent snapshot.
 */
public final class PeerScoreboard<P> {

  /** An immutable per-peer snapshot: EWMA throughput, the sample count, and total failures. */
  public record Stats(double throughputBytesPerSec, long samples, long failures) {}

  /** EWMA smoothing factor in (0, 1]: higher reacts faster to recent samples. */
  private final double alpha;

  private final ConcurrentHashMap<P, AtomicReference<Stats>> board = new ConcurrentHashMap<>();

  public PeerScoreboard(double alpha) {
    if (!(alpha > 0.0 && alpha <= 1.0)) {
      throw new IllegalArgumentException("alpha must be in (0, 1]: " + alpha);
    }
    this.alpha = alpha;
  }

  /** A scoreboard with a sensible default smoothing (0.3). */
  public static <P> PeerScoreboard<P> withDefaultAlpha() {
    return new PeerScoreboard<>(0.3);
  }

  /**
   * Record a completed range fetch: {@code bytes} delivered in {@code elapsedNanos}. Invalid
   * samples (non-positive elapsed, negative bytes) are ignored so a stalled/garbled measurement can
   * never inject a NaN/∞ throughput or divide by zero.
   */
  public void recordFetch(P peer, long bytes, long elapsedNanos) {
    if (elapsedNanos <= 0 || bytes < 0) {
      return;
    }
    double sample = bytes / (elapsedNanos / 1e9);
    ref(peer)
        .getAndUpdate(
            prev ->
                prev == null
                    ? new Stats(sample, 1, 0)
                    : new Stats(
                        alpha * sample + (1 - alpha) * prev.throughputBytesPerSec(),
                        prev.samples() + 1,
                        prev.failures()));
  }

  /** Record a failed/timed-out fetch against a peer (lowers its score, drives eviction). */
  public void recordFailure(P peer) {
    ref(peer)
        .getAndUpdate(
            prev ->
                prev == null
                    ? new Stats(0.0, 0, 1)
                    : new Stats(prev.throughputBytesPerSec(), prev.samples(), prev.failures() + 1));
  }

  /** The peer's current stats, or empty if it has never been recorded. */
  public Optional<Stats> stats(P peer) {
    AtomicReference<Stats> r = board.get(peer);
    return r == null ? Optional.empty() : Optional.ofNullable(r.get());
  }

  /**
   * The peer's score (higher = prefer): EWMA throughput discounted by failures ({@code throughput /
   * (1 + failures)}). An unknown peer scores 0 — neutral, below any peer that has delivered.
   */
  public double score(P peer) {
    return stats(peer).map(s -> s.throughputBytesPerSec() / (1.0 + s.failures())).orElse(0.0);
  }

  /** All known peers, best score first. */
  public List<P> ranked() {
    return board.keySet().stream()
        .sorted(Comparator.comparingDouble(this::score).reversed())
        .toList();
  }

  /** The {@code n} highest-scoring peers (≤ n if fewer are known). */
  public List<P> fastest(int n) {
    return ranked().stream().limit(Math.max(0, n)).toList();
  }

  /** The {@code n} lowest-scoring peers (eviction candidates). */
  public List<P> slowest(int n) {
    List<P> r = ranked();
    int from = Math.max(0, r.size() - Math.max(0, n));
    return List.copyOf(r.subList(from, r.size())).reversed();
  }

  /** Number of peers with recorded history. */
  public int size() {
    return board.size();
  }

  private AtomicReference<Stats> ref(P peer) {
    return board.computeIfAbsent(peer, k -> new AtomicReference<>());
  }
}
