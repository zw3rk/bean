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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** AD161: close() must not wait behind a blocked requestNext(). */
final class Regression_w3_j4_nonpipelined_close {

  private static final class Blocking implements NonPipelinedFollowAdapter.Delegate {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    volatile boolean closed;

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return null;
    }

    @Override
    public ChainSyncMessage requestNext() {
      entered.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return null;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {
      closed = true;
      release.countDown(); // closing the transport aborts the blocked read
    }
  }

  // AD161 (-/regression): close() returns and aborts the blocked fetch.
  @Test
  @Timeout(10)
  void closeIsNotBlockedByAPendingReceive() throws Exception {
    Blocking d = new Blocking();
    NonPipelinedFollowAdapter a = new NonPipelinedFollowAdapter(d);
    a.sendRequestNext();
    Thread t = new Thread(a::receiveNext);
    t.start();
    assertTrue(d.entered.await(5, TimeUnit.SECONDS));
    a.close(); // would deadlock until release if the monitor were held across requestNext
    assertTrue(d.closed);
    t.join(5000);
    assertFalse(t.isAlive());
  }

  // AD161 (+): request/receive pairing is unchanged.
  @Test
  void requestReceivePairingStillEnforced() {
    Blocking d = new Blocking();
    d.release.countDown();
    NonPipelinedFollowAdapter a = new NonPipelinedFollowAdapter(d);
    assertThrows(IllegalStateException.class, a::receiveNext);
    a.sendRequestNext();
    assertThrows(IllegalStateException.class, a::sendRequestNext);
    a.receiveNext();
    assertThrows(IllegalStateException.class, a::receiveNext);
  }
}
