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

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A tiny fan-out for applied {@link ChainEvent}s (ADR-0011) — the {@link IndexIngestor} publishes
 * each event after applying it, and reactive consumers (UtxoRPC {@code WatchTx}, an Ogmios chain-sync
 * firehose) subscribe. Published after the index mutation, outside the ingest lock, so a subscriber
 * may freely query the index. Thread-safe via copy-on-write subscriber list.
 */
public final class ChainEventBus {

  private final CopyOnWriteArrayList<Consumer<ChainEvent>> subscribers = new CopyOnWriteArrayList<>();

  /** Subscribe; the returned handle unsubscribes when closed. */
  public AutoCloseable subscribe(Consumer<ChainEvent> subscriber) {
    Objects.requireNonNull(subscriber, "subscriber");
    subscribers.add(subscriber);
    return () -> subscribers.remove(subscriber);
  }

  /** Deliver {@code event} to every subscriber (a subscriber throwing does not stop the others). */
  public void publish(ChainEvent event) {
    for (Consumer<ChainEvent> subscriber : subscribers) {
      try {
        subscriber.accept(event);
      } catch (RuntimeException ignored) {
        // a misbehaving watcher must not break ingest or the other watchers
      }
    }
  }

  public int subscriberCount() {
    return subscribers.size();
  }
}
