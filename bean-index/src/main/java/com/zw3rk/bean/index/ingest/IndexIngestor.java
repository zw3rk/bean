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

import com.zw3rk.bean.index.InMemoryIndex;
import java.util.Objects;

/**
 * Applies a stream of {@link ChainEvent}s to the index (ADR-0011, Tier&nbsp;0). The single point
 * through which all block sources mutate the index — both the offline {@link ImmutableDbBackfill}
 * and a live chain-sync follower call {@link #ingest}. Every mutation runs under {@code
 * synchronized(index)}, the same monitor the HTTP/gRPC read surfaces hold, so the single-writer
 * index stays consistent under concurrent reads.
 */
public final class IndexIngestor {

  private final InMemoryIndex index;
  private final ChainEventBus bus; // nullable: republishes applied events to reactive consumers

  public IndexIngestor(InMemoryIndex index) {
    this(index, null);
  }

  public IndexIngestor(InMemoryIndex index, ChainEventBus bus) {
    this.index = Objects.requireNonNull(index, "index");
    this.bus = bus;
  }

  /** Apply one chain event (roll forward / roll back / roll back to origin). */
  public void ingest(ChainEvent event) {
    synchronized (index) {
      switch (event) {
        case ChainEvent.RollForward f -> index.apply(f.block());
        case ChainEvent.RollBackward b -> index.rollbackTo(b.target());
        case ChainEvent.RollBackwardToOrigin ignored -> index.rollbackToOrigin();
      }
    }
    // Publish outside the lock: a watcher may query the index, which takes the same monitor.
    if (bus != null) {
      bus.publish(event);
    }
  }

  public InMemoryIndex index() {
    return index;
  }
}
