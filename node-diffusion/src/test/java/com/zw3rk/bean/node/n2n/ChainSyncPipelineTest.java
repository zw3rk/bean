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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Offline contract for the neutral pipelined ChainSync window. */
final class ChainSyncPipelineTest {

  private static final long UNKNOWN = Long.MIN_VALUE;

  @Test
  void depthOneNeverKeepsMoreThanOneInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(1);
    pipe.observePeerTip(1000);
    assertEquals(1, pipe.topUp(0));
    assertEquals(0, pipe.topUp(0));
    pipe.onFinalReply();
    assertEquals(1, pipe.topUp(1));
    assertEquals(1, pipe.inFlight());
  }

  @Test
  void depthClampedToAtLeastOne() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(0);
    assertEquals(1, pipe.depth());
    assertEquals(1, pipe.topUp(UNKNOWN));
  }

  @Test
  void windowFillsToDepthDuringCatchUpButNeverExceedsIt() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(100);
    assertEquals(8, pipe.topUp(0));
    assertEquals(0, pipe.topUp(0));
    assertTrue(pipe.inFlight() <= pipe.depth());
  }

  @Test
  void windowIsCappedByPeerTipDistance() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(16);
    pipe.observePeerTip(5);
    assertEquals(5, pipe.topUp(0));
  }

  @Test
  void unknownPeerTipStillFillsWindow() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    assertEquals(8, pipe.topUp(UNKNOWN));
  }

  @Test
  void awaitReplyKeepsItsRequestInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(8);
    pipe.topUp(0);
    pipe.onAwaitReply();
    assertEquals(8, pipe.inFlight());
  }

  @Test
  void finalReplyFreesExactlyOneSlotAndNeverUnderflows() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(100);
    pipe.topUp(0);
    pipe.onFinalReply();
    assertEquals(7, pipe.inFlight());
    assertEquals(1, pipe.topUp(1));
    for (int i = 0; i < 20; i++) {
      pipe.onFinalReply();
    }
    assertEquals(0, pipe.inFlight());
  }

  @Test
  void atTipKeepsExactlyOneInFlight() {
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    pipe.observePeerTip(50);
    assertEquals(1, pipe.topUp(50));
    assertEquals(1, pipe.inFlight());
  }

  @Test
  void pipelinedDrainUsesFewerRoundTripsThanSynchronous() {
    int synchronous = drainRoundTrips(1, 40);
    int pipelined = drainRoundTrips(8, 40);
    assertEquals(40, synchronous);
    assertTrue(pipelined <= synchronous / 4);
  }

  private static int drainRoundTrips(int depth, long tip) {
    ChainSyncPipeline pipe = new ChainSyncPipeline(depth);
    pipe.observePeerTip(tip);
    long received = 0;
    int rounds = 0;
    while (received < tip) {
      pipe.topUp(received);
      int batch = pipe.inFlight();
      for (int i = 0; i < batch && received < tip; i++) {
        pipe.onFinalReply();
        received++;
      }
      rounds++;
    }
    return rounds;
  }
}
