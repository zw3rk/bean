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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.node.leios.LeiosFollowMain.FetchJob;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Test;

/** AD45: the follower's EB fetch queue is bounded; surplus offers are dropped, not queued. */
final class LeiosFollowMainFetchQueueAd45Test {

  private static FetchJob job(long slot) {
    return new FetchJob(new DemoPoint(slot, new byte[32]), false);
  }

  /** (+) below the cap every offer is queued. */
  @Test
  void ad45OffersBelowTheCapAreQueued() {
    LinkedBlockingQueue<FetchJob> q = new LinkedBlockingQueue<>(LeiosFollowMain.MAX_FETCH_QUEUE);
    for (int i = 0; i < 10; i++) {
      assertTrue(LeiosFollowMain.enqueueFetch(q, job(i)));
    }
    assertEquals(10, q.size());
  }

  /** (-) and regression: a flood cannot grow the queue past the cap; the drops are counted. */
  @Test
  void ad45FloodStaysBounded() {
    LinkedBlockingQueue<FetchJob> q = new LinkedBlockingQueue<>(LeiosFollowMain.MAX_FETCH_QUEUE);
    long before = LeiosFollowMain.fetchQueueDropped();
    for (int i = 0; i < LeiosFollowMain.MAX_FETCH_QUEUE + 500; i++) {
      LeiosFollowMain.enqueueFetch(q, job(i));
    }
    assertEquals(LeiosFollowMain.MAX_FETCH_QUEUE, q.size());
    assertEquals(500, LeiosFollowMain.fetchQueueDropped() - before);
    assertFalse(LeiosFollowMain.enqueueFetch(q, job(0)));
  }
}
