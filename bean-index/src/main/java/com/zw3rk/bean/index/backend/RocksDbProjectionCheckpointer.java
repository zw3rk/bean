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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.index.IndexPoint;
import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Periodically checkpoints the RocksDB projection bundle during live operation (Part B of the
 * projection-bundle crash-loop fix).
 *
 * <p>The RocksDB index tip is persisted continuously (on every applied block) while the projection
 * bundle historically persisted only at backfill-complete and graceful shutdown. So a long uptime
 * plus an unclean shutdown left the bundle lagging the index by more than the retained rollback
 * window — forcing the reopen reconcile ({@code RocksDbBackendFactory.reconcileIndexToBundle}) down
 * its expensive reset-and-re-fold path. Re-persisting the bundle on a bounded cadence keeps its tip
 * within a few blocks of the index tip, so the reconcile's cheap in-window roll-back is the norm.
 *
 * <p>This is deliberately decoupled from the ingest/projection types: the caller supplies a {@link
 * Source} that captures a consistent {@code (tip, bundle)} pair (e.g. under the ingest monitor via
 * {@code IndexIngestor.computeExclusively}) and a {@link Sink} that writes it (the existing {@code
 * RocksDbBackendFactory.writeProjectionBundle} path). The capture runs briefly on the caller's
 * synchronization; the write runs on this checkpointer's own single daemon thread, off the hot
 * path.
 */
public final class RocksDbProjectionCheckpointer implements AutoCloseable {

  /** A consistent snapshot: the index tip and the projection bundle captured at that same tip. */
  public record Checkpoint(IndexPoint tip, ProjectionBundleStore.Bundle bundle) {
    public Checkpoint {
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(bundle, "bundle");
      if (!tip.equals(bundle.tip())) {
        throw new IllegalArgumentException(
            "checkpoint tip " + tip + " does not match bundle tip " + bundle.tip());
      }
    }
  }

  /** Captures a consistent checkpoint, or empty when there is nothing to persist yet (no tip). */
  @FunctionalInterface
  public interface Source {
    Optional<Checkpoint> capture();
  }

  /** Writes a captured checkpoint to durable storage (reuses the existing bundle-write path). */
  @FunctionalInterface
  public interface Sink {
    void write(Checkpoint checkpoint) throws IOException;
  }

  private final long intervalSeconds;
  private final Source source;
  private final Sink sink;
  private final AtomicLong persisted = new AtomicLong();
  private ScheduledExecutorService scheduler;

  public RocksDbProjectionCheckpointer(long intervalSeconds, Source source, Sink sink) {
    if (intervalSeconds <= 0) {
      throw new IllegalArgumentException("intervalSeconds must be positive: " + intervalSeconds);
    }
    this.intervalSeconds = intervalSeconds;
    this.source = Objects.requireNonNull(source, "source");
    this.sink = Objects.requireNonNull(sink, "sink");
  }

  /** Start the background checkpoint loop (fixed delay between completions). Idempotent. */
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "bean-index-rocksdb-projection-checkpoint");
              t.setDaemon(true);
              return t;
            });
    scheduler.scheduleWithFixedDelay(
        this::persistOnce, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
  }

  /**
   * Capture and write one checkpoint. Best-effort: any failure (a transient tip inconsistency, an
   * I/O error) is logged and swallowed so a missed checkpoint never disturbs ingest — the next tick
   * (or graceful shutdown) simply persists a fresher bundle.
   */
  public void persistOnce() {
    try {
      Optional<Checkpoint> checkpoint = source.capture();
      if (checkpoint.isEmpty()) {
        return;
      }
      sink.write(checkpoint.get());
      long n = persisted.incrementAndGet();
      // Log sparingly: the first persist, then roughly once every ~50 to confirm liveness.
      if (n == 1 || n % 50 == 0) {
        System.out.println(
            "[bean-index] periodic RocksDB projection checkpoint #"
                + n
                + " at tip "
                + checkpoint.get().tip());
      }
    } catch (IOException | RuntimeException e) {
      System.err.println(
          "[bean-index] WARNING: periodic RocksDB projection checkpoint failed: " + e.getMessage());
    }
  }

  /** Number of checkpoints successfully written since start (for tests / metrics). */
  public long persistedCount() {
    return persisted.get();
  }

  @Override
  public synchronized void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
  }
}
