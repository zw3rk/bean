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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.junit.jupiter.api.Test;

/**
 * ZD42: when the observation queue is full the terminal Failure marker evicts the oldest item. A
 * late emitter could refill the freed slot first, and the single retry then dropped the marker,
 * leaving the consumer polling a dead session forever.
 */
final class Regression_zd42_terminal_failure_marker_not_lost {

  private static LeiosObservationSession.Item.Failure failure() {
    return new LeiosObservationSession.Item.Failure(
        LeiosObservationSession.FailureKind.OVERFLOW, "full");
  }

  @Test
  void markerEvictsOldestWhenQueueIsFull() {
    BlockingQueue<LeiosObservationSession.Item> queue = new ArrayBlockingQueue<>(1);
    queue.add(failure());
    LeiosObservationSession.Item.Failure marker =
        new LeiosObservationSession.Item.Failure(
            LeiosObservationSession.FailureKind.DISCONNECTED, "gone");
    LeiosObservationSession.offerTerminal(queue, marker);
    assertSame(marker, queue.poll());
  }

  @Test
  void markerSurvivesARacingEmitterRefillingTheFreedSlot() {
    // Models an emitter that passed its terminal check earlier: it refills the slot freed by the
    // first eviction, exactly once, before the marker's retry.
    final boolean[] raced = {false};
    BlockingQueue<LeiosObservationSession.Item> queue =
        new ArrayBlockingQueue<>(1) {
          @Override
          public LeiosObservationSession.Item poll() {
            LeiosObservationSession.Item item = super.poll();
            if (!raced[0]) {
              raced[0] = true;
              super.offer(failure());
            }
            return item;
          }
        };
    queue.add(failure());
    LeiosObservationSession.Item.Failure marker =
        new LeiosObservationSession.Item.Failure(
            LeiosObservationSession.FailureKind.DISCONNECTED, "gone");
    LeiosObservationSession.offerTerminal(queue, marker);
    assertEquals(1, queue.size());
    assertSame(marker, queue.peek());
  }
}
