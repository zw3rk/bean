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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ZD179: {@code PendingParentFeed.offer} caught {@link Throwable}, silently swallowing Errors
 * (OutOfMemoryError, StackOverflowError) from speculative subscribers, below the WS78 fail-fast
 * bar. A RuntimeException from a speculative consumer is still contained; an Error propagates.
 */
final class Regression_zd179_pending_parent_feed_errors {

  private static PendingParent parent() {
    return new PendingParent(new byte[32], new byte[32], 9, 1, 0, false, false, () -> List.of());
  }

  /** (-) an Error from a subscriber is not swallowed. */
  @Test
  void anErrorFromASubscriberPropagates() {
    PendingParentFeed feed = new PendingParentFeed();
    feed.subscribe(
        p -> {
          throw new StackOverflowError("speculative build");
        });
    assertThrows(StackOverflowError.class, () -> feed.offer(parent()));
  }

  /** (+) a RuntimeException is still contained and the other subscribers still see the offer. */
  @Test
  void aRuntimeExceptionIsStillContained() {
    PendingParentFeed feed = new PendingParentFeed();
    AtomicInteger seen = new AtomicInteger();
    feed.subscribe(
        p -> {
          throw new IllegalStateException("consumer bug");
        });
    feed.subscribe(p -> seen.incrementAndGet());
    feed.offer(parent());
    assertEquals(1, seen.get());
  }
}
