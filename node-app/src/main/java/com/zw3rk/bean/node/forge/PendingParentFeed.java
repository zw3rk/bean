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
package com.zw3rk.bean.node.forge;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The seam that hands the verified-but-unadopted body of H to the speculative pre-build (plan item
 * 3). The block-fetch side calls {@link #offer} the moment H's body is hash-verified; the
 * speculative build subscribes with {@link #subscribe}. Holds at most the latest offer (I6).
 *
 * <p>Nothing in the live follow path offers yet: {@link #attached()} stays false until a producer
 * of offers is registered, and the boot line says so ({@code shadow(no-feed)}).
 */
public final class PendingParentFeed {

  private final AtomicReference<PendingParent> latest = new AtomicReference<>();
  private final AtomicReference<Consumer<PendingParent>> subscriber = new AtomicReference<>();
  private final AtomicBoolean attached = new AtomicBoolean();

  /** A fetcher announces that it will call {@link #offer}. */
  public void attachProducer() {
    attached.set(true);
  }

  public boolean attached() {
    return attached.get();
  }

  public void subscribe(Consumer<PendingParent> consumer) {
    subscriber.set(consumer);
  }

  /** H's body was fetched and hash-verified; never throws into the fetch path. */
  public void offer(PendingParent parent) {
    latest.set(parent);
    Consumer<PendingParent> s = subscriber.get();
    if (s != null) {
      try {
        s.accept(parent);
      } catch (RuntimeException e) {
        // a speculative consumer must never disturb the fetch path
      }
    }
  }

  /** The latest offer, or null. */
  public PendingParent latest() {
    return latest.get();
  }
}
