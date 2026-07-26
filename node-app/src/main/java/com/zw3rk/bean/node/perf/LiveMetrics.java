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
package com.zw3rk.bean.node.perf;

import com.zw3rk.bean.observability.Cdf;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;

/**
 * In-process live aggregation of the {@code bean.block.*} JFR events via a {@link RecordingStream}
 * — the live counterpart to the offline {@code bean-perf} analyser
 * (lode/plan/live-performance-framework.md §4). It joins each block's {@code Noticed → Fetched →
 * Adopted} timeline as the events arrive and keeps rolling propagation-latency windows, which the
 * {@code /metrics} endpoint and the periodic log summary read via {@link #snapshot()}.
 *
 * <p>The event-handling math ({@link #onNoticed}/{@link #onFetched}/{@link #onAdopted}) is
 * separated from the JFR plumbing ({@link #accept}/{@link #start}) so it is unit-testable with
 * exact timestamps. All state is guarded by {@code this}: {@code accept} runs on the JFR stream
 * thread, {@code snapshot} on the HTTP/summary thread.
 */
public final class LiveMetrics implements AutoCloseable {

  private static final int MAX_PENDING = 8192; // cap unmatched Noticed/Fetched (reorgs never adopt)

  private final int window;
  private final Map<String, Instant> noticedAt = boundedMap();
  private final Map<String, Instant> fetchedAt = boundedMap();
  private final ArrayDeque<Long> noticedToAdoptedNs = new ArrayDeque<>();
  private final ArrayDeque<Long> fetchedToAdoptedNs = new ArrayDeque<>();
  private long noticedCount;
  private long adoptedCount;
  private long lastAdoptedSlot = -1;
  private RecordingStream stream;

  public LiveMetrics(int window) {
    this.window = Math.max(1, window);
  }

  private static Map<String, Instant> boundedMap() {
    return new LinkedHashMap<>(256, 0.75f, false) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
        return size() > MAX_PENDING;
      }
    };
  }

  // --- event handlers (pure state updates; unit-testable with exact instants) ---

  public synchronized void onNoticed(String hash, Instant t) {
    noticedAt.put(hash, t);
    noticedCount++;
  }

  public synchronized void onFetched(String hash, Instant t) {
    fetchedAt.put(hash, t);
  }

  public synchronized void onAdopted(String hash, Instant t, long slot) {
    adoptedCount++;
    lastAdoptedSlot = slot;
    Instant n = noticedAt.remove(hash);
    if (n != null) {
      push(noticedToAdoptedNs, Duration.between(n, t).toNanos());
    }
    Instant f = fetchedAt.remove(hash);
    if (f != null) {
      push(fetchedToAdoptedNs, Duration.between(f, t).toNanos());
    }
  }

  private void push(ArrayDeque<Long> ring, long v) {
    if (v < 0) {
      return; // ignore a negative interval (clock step-back / out-of-order delivery) — not a
              // latency
    }
    ring.addLast(v);
    while (ring.size() > window) {
      ring.removeFirst();
    }
  }

  /** Dispatch one recorded {@code bean.block.*} event into the aggregator. */
  public synchronized void accept(RecordedEvent e) {
    String name = e.getEventType().getName();
    if (name.equals(BeanEventNames.BLOCK_NOTICED)) {
      onNoticed(e.getString("blockHash"), e.getStartTime());
    } else if (name.equals(BeanEventNames.BLOCK_FETCHED)) {
      onFetched(e.getString("blockHash"), e.getStartTime());
    } else if (name.equals(BeanEventNames.BLOCK_ADOPTED)) {
      onAdopted(e.getString("blockHash"), e.getStartTime(), e.getLong("slot"));
    }
  }

  /** A consistent read of the current aggregates. */
  public synchronized Snapshot snapshot() {
    Runtime r = Runtime.getRuntime();
    return new Snapshot(
        noticedCount,
        adoptedCount,
        lastAdoptedSlot,
        Cdf.of(noticedToAdoptedNs),
        Cdf.of(fetchedToAdoptedNs),
        r.totalMemory() - r.freeMemory());
  }

  /**
   * Start consuming the live recording stream on its own (JFR) thread, enabling the block events it
   * needs. Idempotent-ish: call once. {@link #close()} stops it.
   */
  public synchronized void start() {
    if (stream != null) {
      return;
    }
    RecordingStream rs = new RecordingStream();
    rs.enable(BeanEventNames.BLOCK_NOTICED);
    rs.enable(BeanEventNames.BLOCK_FETCHED);
    rs.enable(BeanEventNames.BLOCK_ADOPTED);
    rs.onEvent(this::accept);
    rs.startAsync();
    this.stream = rs;
  }

  @Override
  public void close() {
    // Detach the stream under the lock, but call its (possibly thread-joining) close() OUTSIDE the
    // lock: close() can block until the JFR dispatch thread finishes an in-flight accept(), which
    // itself needs this monitor — holding it across stream.close() would deadlock shutdown.
    RecordingStream s;
    synchronized (this) {
      s = stream;
      stream = null;
    }
    if (s != null) {
      s.close();
    }
  }

  /** An immutable read of the live aggregates (latency CDFs in nanoseconds). */
  public record Snapshot(
      long noticedCount,
      long adoptedCount,
      long lastAdoptedSlot,
      Cdf noticedToAdoptedNs,
      Cdf fetchedToAdoptedNs,
      long heapUsedBytes) {}
}
