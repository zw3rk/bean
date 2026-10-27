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
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * T129: {@code follow()}'s epilogue must join the selection ticker, not merely interrupt it. With a
 * tick in flight, {@code follow()} must not return (and must not retire the other threads) until
 * the ticker is done; otherwise the next follow/forge pass overlaps the still-running selection for
 * a tick.
 */
final class Regression_t129_follow_epilogue_joins_selection_ticker {

  private static MultiPeerFollower.PeerSession blockingSession(
      CountDownLatch entered, CountDownLatch release) {
    return new MultiPeerFollower.PeerSession() {
      private void park() {
        entered.countDown();
        try {
          release.await();
        } catch (InterruptedException e) {
          // An in-flight tick ignores the shutdown poke and finishes its work; the
          // epilogue join (not the interrupt) is what retires it.
          Thread.currentThread().interrupt();
          try {
            release.await();
          } catch (InterruptedException neglected) {
            Thread.currentThread().interrupt();
          }
        }
      }

      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        park();
        throw new UnsupportedOperationException("test session never intersects");
      }

      @Override
      public void sendRequestNext() {
        throw new UnsupportedOperationException("test session never syncs");
      }

      @Override
      public ChainSyncMessage receiveNext() {
        throw new UnsupportedOperationException("test session never syncs");
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        park();
        throw new UnsupportedOperationException("test session never serves bodies");
      }

      @Override
      public void close() {}
    };
  }

  private static boolean chainSelectThreadAlive() {
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.isAlive() && t.getName().contains("chain-select")) {
        return true;
      }
    }
    return false;
  }

  @Test
  @Timeout(90)
  void followWaitsForAnInflightTick(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = ourChain(dir);
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(true),
            8,
            addr -> {
              throw new IllegalStateException("no live connect in this unit test");
            },
            Point.ORIGIN,
            0L);

    byte[] tipHash = db.tip().orElseThrow().hash();
    CandidateFragment fragment = new CandidateFragment(tipHash, header -> true, 10);
    byte[] h4 = hdr(4, 400, tipHash, 0x40);
    assertTrue(fragment.extend(BlockHeader.decode(h4)));
    assertTrue(
        fragment.extend(BlockHeader.decode(hdr(5, 500, FollowRegressionSupport.hashOf(h4), 0x40))));
    follower.registry().register("peer0", fragment);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    follower.putSessionForTest("peer0", blockingSession(entered, release));

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = Thread.ofVirtual().start(() -> follower.follow(List.of(), running::get));
    assertTrue(entered.await(15, TimeUnit.SECONDS), "a selection tick must go in flight");
    running.set(false);
    Thread.sleep(1_000);
    assertTrue(
        follow.isAlive(),
        "follow() must still be joining the in-flight ticker, not have returned already");
    release.countDown();
    follow.join(TimeUnit.SECONDS.toMillis(30));
    assertFalse(follow.isAlive(), "follow() must return once the tick finishes");
    assertFalse(chainSelectThreadAlive(), "no chain-select thread may outlive follow()");
  }
}
