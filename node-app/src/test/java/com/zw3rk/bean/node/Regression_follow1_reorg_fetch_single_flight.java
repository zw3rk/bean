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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FOLLOW-1 (2026-07-13 deep review §A) — a budget-expired reorg body fetch must not
 * poison the peer's BlockFetch channel by letting a SECOND {@code fetchRange} run concurrently on
 * the same session.
 *
 * <p><b>The bug.</b> A reorg fetch exceeding {@code REORG_FETCH_BUDGET_MILLIS} was "abandoned to
 * its vthread", but {@code f.cancel(true)} cannot interrupt {@code MuxChannel.receive} (parked in
 * {@code awaitUninterruptibly}), so the abandoned reader stayed alive on the channel. The next
 * selection tick re-picked the same winner and issued a SECOND {@code fetchRange} on the SAME
 * {@code BlockFetchClient} — two concurrent readers stealing each other's messages (poisoned
 * channel until {@code forceReconnectAll}).
 *
 * <p><b>The fix.</b> Single-flight the fetch per session: while one fetch is in flight (the flag is
 * cleared only when the read TRULY completes, never on the mere budget timeout), a second fetch on
 * the same session is skipped and retried next tick. So {@code fetchRange} never runs concurrently
 * on one session.
 *
 * <p>This drives the real {@code branchBuilderFor} fetch path: a session whose {@code fetchRange}
 * parks in flight (mirroring the un-interruptible mux read), then a second {@code build()} on the
 * SAME session is issued while the first is still parked — and asserts it is single-flighted (no
 * concurrent {@code fetchRange}), not run as a second concurrent reader.
 */
final class Regression_follow1_reorg_fetch_single_flight {

  /** A session whose fetchRange parks (simulating an un-interruptible in-flight mux read). */
  private static final class ParkingFetchPeer extends SplitPeerSessionAdapter {
    final AtomicInteger concurrentInFetch = new AtomicInteger();
    final AtomicInteger maxConcurrentInFetch = new AtomicInteger();
    final AtomicInteger totalFetchCalls = new AtomicInteger();
    final CountDownLatch firstEnteredFetch = new CountDownLatch(1);
    final CountDownLatch releaseFetch = new CountDownLatch(1);

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.Done();
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return new ChainSyncMessage.Done();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      totalFetchCalls.incrementAndGet();
      int n = concurrentInFetch.incrementAndGet();
      maxConcurrentInFetch.accumulateAndGet(n, Math::max);
      firstEnteredFetch.countDown();
      try {
        releaseFetch.await(10, TimeUnit.SECONDS); // park in flight (un-interruptible mux read)
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      concurrentInFetch.decrementAndGet();
      return List.of(); // short fetch — we only assert on concurrency, not on the bodies
    }

    @Override
    public void close() {}
  }

  @Test
  @Timeout(30)
  void aSecondFetchOnTheSameSessionIsSingleFlightedWhileOneIsInFlight(
      @TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = ourChain(dir);
    MultiPeerFollower f =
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

    ParkingFetchPeer session = new ParkingFetchPeer();
    ChainDbReorgExecutor.BranchBuilder builder = f.branchBuilderFor("P", session);
    List<BlockHeader> headers =
        List.of(BlockHeader.decode(hdr(4, 400, db.tip().orElseThrow().hash(), 0x40)));

    // Fire the FIRST fetch on its own thread; it parks inside fetchRange (in flight on the
    // channel).
    Thread first = Thread.ofVirtual().start(() -> builder.build(headers));
    assertTrue(
        session.firstEnteredFetch.await(5, TimeUnit.SECONDS), "the first fetch entered fetchRange");

    // Now issue a SECOND build on the SAME session while the first is still parked in flight. The
    // single-flight must skip it — WITHOUT the fix this issues a second concurrent fetchRange
    // (poisoning the channel).
    Optional<List<ReorgCoordinator.ForkBlock>> second = builder.build(headers);

    assertTrue(
        second.isEmpty(),
        "a second fetch while one is in flight is single-flighted (skipped), not run concurrently");
    assertEquals(
        1,
        session.maxConcurrentInFetch.get(),
        "fetchRange must never run concurrently on the same session (FOLLOW-1)");
    assertEquals(
        1,
        session.totalFetchCalls.get(),
        "the second build did not enter fetchRange while the first was in flight (FOLLOW-1)");

    session.releaseFetch.countDown(); // let the first fetch complete
    first.join(TimeUnit.SECONDS.toMillis(10));
  }
}
