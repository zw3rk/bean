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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Tracks the peers currently <b>consuming our chain</b> — who is following/pulling, how often, and
 * how many are "ready" (parked at our tip) at any instant. This makes our diffusion <em>fan-in</em>
 * observable: the {@link DiffusionTracker} already times how fast a forged block reaches the network
 * once a peer pulls it; this answers the upstream question of <em>how many consumers there are to
 * pull it</em> — the suspected propagation bottleneck. It is observability only: nothing here changes
 * diffusion behaviour.
 *
 * <p><b>Keyed by connection/session id, never by source IP.</b> Our node is reached through a reverse
 * {@code ssh -R} forward, so <em>every</em> inbound peer terminates on {@code 127.0.0.1} — the source
 * IP cannot distinguish consumers. The id is the per-connection peer label the serve paths already
 * use ({@code inbound:<remoteSocketAddress>} / {@code outbound:<address>}), whose ephemeral port
 * keeps two tunnelled peers distinct even though both look like loopback.
 *
 * <p>A consumer is registered when a connection finishes the handshake and starts serving ChainSync,
 * and unregistered when that connection drops. While connected the serve path reports activity:
 * {@link #markRequestNext} on each ChainSync RequestNext (the poll cadence), {@link #setParked} as
 * the peer parks at / wakes from our tip, and {@link #recordServed} as blocks are served over
 * BlockFetch.
 *
 * <p><b>Thread-safety (documented mutable state).</b> The per-connection counters are genuinely
 * mutable shared state updated concurrently from many peer-serving virtual threads, so — like the
 * mempool/KES class of state, where mutation is inherent and the lock can stay fine-grained — each
 * connection's fields are confined behind that connection's own monitor (a per-connection lock,
 * never a global one). The
 * connection table is a {@link ConcurrentHashMap}; updates use {@code computeIfPresent} so an update
 * racing an {@link #unregister} (a peer disconnecting mid-serve) is a clean no-op and never
 * resurrects a gone consumer. This is a documented thread-safe <em>instance</em>, injected from the
 * wiring root — not mutable static state.
 */
public final class ConsumerRegistry {

  private final ConcurrentHashMap<String, Consumer> consumers = new ConcurrentHashMap<>();
  // Monotonic count of blocks served to ALL consumers ever (never decremented when one
  // disconnects), so a "served this window" delta between two snapshots is always non-negative even
  // across churn. The periodic summary uses it.
  private final AtomicLong totalBlocksServed = new AtomicLong();
  private final Supplier<Instant> clock;

  /** Production: wall-clock timestamps. */
  public ConsumerRegistry() {
    this(Instant::now);
  }

  /** Test seam: inject the clock so timestamps and intervals are deterministic. */
  ConsumerRegistry(Supplier<Instant> clock) {
    this.clock = clock;
  }

  /** Begin tracking a consumer connection (handshake done, ChainSync starting). Idempotent. */
  public void register(String id) {
    consumers.putIfAbsent(id, new Consumer(clock.get()));
  }

  /** Stop tracking a consumer connection (it disconnected). Idempotent. */
  public void unregister(String id) {
    consumers.remove(id);
  }

  /** Record a ChainSync RequestNext from {@code id} (the poll cadence). No-op if gone. */
  public void markRequestNext(String id) {
    Instant t = clock.get();
    consumers.computeIfPresent(
        id,
        (k, c) -> {
          c.onRequestNext(t);
          return c;
        });
  }

  /**
   * Record that we just rolled the header at {@code slot} forward to {@code id} (a ChainSync
   * announce). Paired with the matching {@link #recordServed} (the BlockFetch pull of the same
   * slot) to derive a per-consumer announce→pull latency. No-op if {@code id} is gone.
   */
  public void markAnnounced(String id, long slot) {
    Instant t = clock.get();
    consumers.computeIfPresent(
        id,
        (k, c) -> {
          c.onAnnounced(slot, t);
          return c;
        });
  }

  /** Set whether {@code id} is parked waiting at our tip (true) or actively serving (false). */
  public void setParked(String id, boolean parked) {
    consumers.computeIfPresent(
        id,
        (k, c) -> {
          c.setParked(parked);
          return c;
        });
  }

  /** Record {@code count} blocks served to {@code id}, the latest at {@code slot}. No-op if gone. */
  public void recordServed(String id, long slot, long count) {
    Instant t = clock.get();
    consumers.computeIfPresent(
        id,
        (k, c) -> {
          c.recordServed(slot, count, t);
          // Bump the monotonic total inside the remap (runs only when present), so it stays in step
          // with the per-consumer count and a concurrent unregister can never double-count.
          totalBlocksServed.addAndGet(count);
          return c;
        });
  }

  /**
   * Total blocks served to all consumers since this registry was created — monotonic across
   * connect/disconnect churn, so the periodic summary derives a non-negative "served this window"
   * by differencing successive reads.
   */
  public long totalBlocksServed() {
    return totalBlocksServed.get();
  }

  /** How many consumers are parked at our tip right now (the forge-time readiness figure). */
  public int parkedAtTipCount() {
    int parked = 0;
    for (Consumer c : consumers.values()) {
      if (c.isParked()) {
        parked++;
      }
    }
    return parked;
  }

  /** Number of consumers currently connected. */
  public int size() {
    return consumers.size();
  }

  /**
   * The median, across all consumers that have one, of each consumer's most-recent RequestNext
   * interval — a single cadence figure for the periodic summary. Empty when no consumer has yet sent
   * a second RequestNext (so no interval is known).
   */
  public Optional<Duration> medianRequestNextInterval() {
    List<Long> intervals = new ArrayList<>();
    for (Consumer c : consumers.values()) {
      c.lastIntervalMillis().ifPresent(intervals::add);
    }
    if (intervals.isEmpty()) {
      return Optional.empty();
    }
    intervals.sort(null);
    int n = intervals.size();
    long medianMs =
        n % 2 == 1
            ? intervals.get(n / 2)
            : (intervals.get(n / 2 - 1) + intervals.get(n / 2)) / 2;
    return Optional.of(Duration.ofMillis(medianMs));
  }

  /** An immutable point-in-time view of every connected consumer, ordered by connection time. */
  public List<ConsumerSnapshot> snapshot() {
    List<ConsumerSnapshot> out = new ArrayList<>(consumers.size());
    for (var e : consumers.entrySet()) {
      out.add(e.getValue().snapshot(e.getKey()));
    }
    out.sort((a, b) -> a.connectedAt().compareTo(b.connectedAt()));
    return List.copyOf(out);
  }

  /**
   * An immutable per-consumer view. {@code id} is the connection/session id (never an IP). {@code
   * lastRequestNextAt} / {@code lastRequestNextIntervalMillis} are absent until the relevant
   * RequestNext(s) have arrived; {@code lastServedSlot} is absent until a block has been served.
   */
  public record ConsumerSnapshot(
      String id,
      Instant connectedAt,
      Optional<Instant> lastRequestNextAt,
      long requestNextCount,
      boolean parked,
      long blocksServed,
      Optional<Long> lastServedSlot,
      Optional<Long> lastRequestNextIntervalMillis,
      Optional<Long> lastAnnounceToPullMillis) {}

  /**
   * Per-connection mutable state, confined behind its own monitor (see the class Javadoc). Small and
   * private; all access here synchronizes on {@code this}, so concurrent serve-thread updates and
   * snapshot reads are consistent without any global lock.
   */
  private static final class Consumer {
    private final Instant connectedAt;
    private Instant lastRequestNextAt; // null until the first RequestNext
    private long requestNextCount;
    private long lastIntervalMillis = -1; // -1 = no interval yet (fewer than 2 RequestNexts)
    private boolean parked;
    private long blocksServed;
    private long lastServedSlot = Long.MIN_VALUE; // sentinel: nothing served yet
    // Step 5 (#48): announce→pull correlation. The slot/time we last announced to this consumer,
    // and the latency to the matching pull (the block of the same slot). -1 = no match yet.
    private long lastAnnouncedSlot = Long.MIN_VALUE;
    private Instant lastAnnouncedAt;
    private long lastAnnounceToPullMillis = -1;

    Consumer(Instant connectedAt) {
      this.connectedAt = connectedAt;
    }

    synchronized void onAnnounced(long slot, Instant t) {
      lastAnnouncedSlot = slot;
      lastAnnouncedAt = t;
    }

    synchronized void onRequestNext(Instant t) {
      if (lastRequestNextAt != null) {
        lastIntervalMillis = Duration.between(lastRequestNextAt, t).toMillis();
      }
      lastRequestNextAt = t;
      requestNextCount++;
    }

    synchronized void setParked(boolean p) {
      this.parked = p;
    }

    synchronized boolean isParked() {
      return parked;
    }

    synchronized void recordServed(long slot, long count, Instant t) {
      blocksServed += count;
      lastServedSlot = slot;
      // Announce→pull latency: if this pull is for the slot we last announced to this consumer,
      // record how long it took it to fetch what we offered.
      if (lastAnnouncedAt != null && slot == lastAnnouncedSlot) {
        lastAnnounceToPullMillis = Duration.between(lastAnnouncedAt, t).toMillis();
      }
    }

    synchronized Optional<Long> lastIntervalMillis() {
      return lastIntervalMillis < 0 ? Optional.empty() : Optional.of(lastIntervalMillis);
    }

    synchronized ConsumerSnapshot snapshot(String id) {
      return new ConsumerSnapshot(
          id,
          connectedAt,
          Optional.ofNullable(lastRequestNextAt),
          requestNextCount,
          parked,
          blocksServed,
          lastServedSlot == Long.MIN_VALUE ? Optional.empty() : Optional.of(lastServedSlot),
          lastIntervalMillis < 0 ? Optional.empty() : Optional.of(lastIntervalMillis),
          lastAnnounceToPullMillis < 0
              ? Optional.empty()
              : Optional.of(lastAnnounceToPullMillis));
    }
  }
}
