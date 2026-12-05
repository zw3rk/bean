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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The single-flight slot must be free once a fetch has been observed complete, even when the {@code
 * whenComplete} removal has not run yet.
 *
 * <p>{@code CompletableFuture.get} can return before dependents run, because the result is
 * published first. Releasing the slot only from {@code whenComplete} then makes the next sequential
 * body fetch on that session lose {@code add} and skip ({@code CANNOT_FETCH} / single-flight) until
 * a later tick. The success path has to release its own token after {@code get} returns and before
 * {@code budgetedSessionFetch} returns. A timeout still holds the slot; this test does not cover
 * that path.
 *
 * <p>The completion hook defers the removal so the race is not left to the scheduler. After the
 * first fetch returns, the deferred removal has not run, and the next fetch must still enter {@code
 * fetchRange}. Running that deferred removal afterwards must not drop the second fetch's token.
 */
final class Regression_fetch_inflight_success_releases_before_return {

  /** First fetch returns at once. The second parks so its token is still installed. */
  private static final class GatedFetchPeer extends SplitPeerSessionAdapter {
    final AtomicInteger calls = new AtomicInteger();
    final CountDownLatch secondEntered = new CountDownLatch(1);
    final CountDownLatch releaseSecond = new CountDownLatch(1);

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
      int n = calls.incrementAndGet();
      if (n == 2) {
        secondEntered.countDown();
        try {
          if (!releaseSecond.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("second fetch was not released");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return List.of(); // short body list: the future still completes successfully
    }

    @Override
    public void close() {}
  }

  @Test
  @Timeout(20)
  void successReleasesTheSlotBeforeReturnSoTheNextFetchIsNotSkipped(@TempDir java.nio.file.Path dir)
      throws Exception {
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

    CopyOnWriteArrayList<Runnable> deferred = new CopyOnWriteArrayList<>();
    AtomicInteger removalsRun = new AtomicInteger();
    CountDownLatch firstCaptured = new CountDownLatch(1);
    follower.setFetchSlotReleaseForTest(
        removal -> {
          deferred.add(
              () -> {
                removalsRun.incrementAndGet();
                removal.run();
              });
          firstCaptured.countDown();
        });

    GatedFetchPeer session = new GatedFetchPeer();
    ChainDbReorgExecutor.BranchBuilder builder = follower.branchBuilderFor("P", session);
    List<BlockHeader> headers =
        List.of(BlockHeader.decode(hdr(4, 400, db.tip().orElseThrow().hash(), 0x40)));

    builder.build(headers); // completes; the slot release is what this test pins
    assertTrue(
        firstCaptured.await(3, TimeUnit.SECONDS),
        "whenComplete must hand the removal to the test hook");
    assertEquals(1, session.calls.get(), "the first fetch entered fetchRange");
    assertEquals(1, deferred.size(), "only the first completion callback was captured");
    assertEquals(
        0,
        removalsRun.get(),
        "the deferred whenComplete removal must not have run after the fetch returned");

    AtomicReference<Throwable> secondFailure = new AtomicReference<>();
    Thread second =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    builder.build(headers);
                  } catch (Throwable t) {
                    secondFailure.set(t);
                  }
                });
    try {
      assertTrue(
          session.secondEntered.await(3, TimeUnit.SECONDS),
          () ->
              "next fetch was skipped (single-flight) after a completed fetch returned;"
                  + " fetchRange calls="
                  + session.calls.get()
                  + " (the slot must be free before budgetedSessionFetch returns, even though"
                  + " whenComplete has not run)");
      assertEquals(2, session.calls.get(), "the second fetch entered fetchRange");
      assertEquals(
          0, removalsRun.get(), "the second fetch is in flight before either removal runs");
      assertEquals(
          1, deferred.size(), "the second fetch has not completed, so only one removal is pending");

      deferred.get(0).run(); // first token only — must not free the second fetch

      Optional<List<ReorgCoordinator.ForkBlock>> third = builder.build(headers);
      assertTrue(third.isEmpty(), "a third build while the second fetch is in flight is skipped");
      assertEquals(
          2,
          session.calls.get(),
          "running the deferred removal of the first fetch dropped the second fetch's token");
      assertEquals(1, removalsRun.get(), "the first deferred removal ran once");
    } finally {
      session.releaseSecond.countDown();
      second.join(TimeUnit.SECONDS.toMillis(5));
    }
    assertNull(secondFailure.get(), () -> "second fetch failed: " + secondFailure.get());
  }
}
