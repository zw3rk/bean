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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LiveIndex;
import com.zw3rk.bean.index.SettledBackfillIndex;
import java.util.Objects;

/**
 * Applies a stream of {@link ChainEvent}s to the index (ADR-0011, Tier&nbsp;0). The single point
 * through which all block sources mutate the index — both the offline {@link ImmutableDbBackfill}
 * and a live chain-sync follower call {@link #ingest}. Every mutation runs under the index
 * <em>write</em> lock ({@code index.write(...)}, see {@link com.zw3rk.bean.index.IndexLock});
 * the HTTP/gRPC read surfaces take the <em>read</em> lock, so reads run concurrently and are
 * blocked only for the duration of an apply/rollback. There is exactly one writer thread. The
 * ingestor's own monitor ({@code synchronized(this)}) is a separate lifecycle lock guarding {@link
 * #accepting} so {@link #stopAndDrain} can fence the last accepted event.
 */
public final class IndexIngestor {

  private final LiveIndex index;
  private final ChainEventBus bus; // nullable: republishes applied events to reactive consumers
  private boolean accepting = true;

  public IndexIngestor(LiveIndex index) {
    this(index, null);
  }

  public IndexIngestor(LiveIndex index, ChainEventBus bus) {
    this.index = Objects.requireNonNull(index, "index");
    this.bus = bus;
  }

  /** Apply one chain event (roll forward / roll back / roll back to origin). */
  public void ingest(ChainEvent event) {
    synchronized (this) {
      if (!accepting) {
        return;
      }
      // Exclusive write lock (IndexLock): excludes all concurrent readers for the apply/rollback.
      index.write(
          () -> {
            switch (event) {
              case ChainEvent.RollForward f -> index.apply(f.block());
              case ChainEvent.RollBackward b -> index.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> index.rollbackToOrigin();
            }
          });
      // Publish outside the write lock. Subscribers run synchronously on this single writer thread,
      // so their index reads cannot race an apply (no read lock needed by construction); external
      // readers take the read lock and are not blocked by this publish. Kept inside the ingestor
      // lifecycle lock so stopAndDrain observes projection subscribers.
      if (bus != null) {
        bus.publish(event);
      }
    }
  }

  /** Apply one settled immutable-db backfill block. */
  public void ingestBackfill(IngestBlock block) {
    synchronized (this) {
      if (!accepting) {
        return;
      }
      // Exclusive write lock (IndexLock): the settled backfill apply mutates the index.
      index.write(
          () -> {
            if (index instanceof SettledBackfillIndex settled) {
              settled.applySettled(block);
            } else {
              index.apply(block);
            }
          });
      if (bus != null) {
        bus.publish(new ChainEvent.RollForward(block));
      }
    }
  }

  /** Finish any backend-specific settled-backfill work before serving or live-following. */
  public void finishBackfill() {
    synchronized (this) {
      // Exclusive write lock (IndexLock): finishSettledBackfill mutates the index (warms caches).
      index.write(
          () -> {
            if (index instanceof SettledBackfillIndex settled) {
              settled.finishSettledBackfill();
            }
          });
    }
  }

  /**
   * Stop accepting new events and wait until any in-flight publish has completed.
   *
   * <p>Used during shutdown before persisting side projections: the RocksDB index tip and the
   * projection bundle must be observed after the same last accepted event.
   */
  public synchronized void stopAndDrain() {
    accepting = false;
  }

  /**
   * Run {@code capture} under the ingest monitor, so it observes the index and the side projections
   * the bus drives after the <em>same</em> last-applied event — no apply/publish can interleave.
   * The periodic RocksDB projection checkpoint uses this to grab a consistent {@code (index tip,
   * bundle)} pair (whose tips are equal by construction). Keep {@code capture} cheap (an in-memory
   * snapshot copy) — it briefly blocks ingest; do any file I/O with the returned value
   * <em>outside</em> this call, off the hot path.
   */
  public synchronized <T> T computeExclusively(java.util.function.Supplier<T> capture) {
    return capture.get();
  }

  public LiveIndex index() {
    return index;
  }
}
