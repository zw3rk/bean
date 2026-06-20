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
package com.zw3rk.bean.sentry.ingest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A bounded LRU of recently-seen {@code event_id}s, so a retried batch (the edge re-sends until it
 * gets a durable 200) does not double-write its events. Bounded for memory; a restart loses the set,
 * after which a cross-restart retry may re-append — harmless because the analytics layer dedups on
 * {@code event_id} too (e.g. ClickHouse ReplacingMergeTree). Thread-safe.
 */
public final class EventIdDedup {

  private final int maxSize;
  private final LinkedHashMap<String, Boolean> seen;

  public EventIdDedup(int maxSize) {
    this.maxSize = maxSize;
    this.seen =
        new LinkedHashMap<>(1024, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > EventIdDedup.this.maxSize;
          }
        };
  }

  /**
   * Whether {@code eventId} is already recorded as durable — a pure check that does <b>not</b> mark
   * it. The ingest checks this while accepting a batch and only {@link #record}s after a successful
   * flush, so a flush failure never deduplicates an event away before it is persisted.
   */
  public synchronized boolean contains(String eventId) {
    return seen.containsKey(eventId);
  }

  /** Mark {@code eventId} durable. Call only <b>after</b> the event has been flushed. */
  public synchronized void record(String eventId) {
    seen.put(eventId, Boolean.TRUE);
  }
}
