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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool;
import com.zw3rk.bean.node.leios.LeiosSharedClosureBudget;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS97 — reproduces, then fixes, the WS93 finding: the certifying fetch re-dials an EB whose WS85
 * prefetch is still in flight ("both attempt #1 and attempt #2 SERVED for the same EB"). Composes
 * {@link EbFoldingBlockSink} + {@link LeiosClosurePrefetchPool} + {@link LeiosSharedClosureBudget}
 * exactly as {@code FoldSinkStage} wires them in production (no network): applying the announcing
 * RB schedules a prefetch whose dial is held open by a latch; applying the certifying RB
 * immediately after (the "back to back" case WS93 measured — announce and certify handed to the
 * fold with zero gap) must dial the raw fetcher only ONCE when the certifying fetch is wrapped to
 * join an in-flight prefetch ({@link LeiosClosurePrefetchPool#joinInFlight}) — and dials it TWICE
 * (the pre-WS97 bug) when it is not, proving the join is load-bearing rather than redundant.
 */
final class Regression_ws97_certifying_fetch_joins_inflight_prefetch {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint at(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitCondition(
      java.util.function.BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + "ms");
      }
      Thread.sleep(10);
    }
  }

  /** Records every certified-closure fold the delegate sees. */
  private static final class Recording implements BlockSink {
    final List<LedgerPoint> certifiedApplies = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      certifiedApplies.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(0, new byte[32]));
    }
  }

  /** Stands in for the production EB tx store: what a dial deposits into, obtainClosure reads. */
  private static final class FakeStore implements EbFoldingBlockSink.ClosureResolver {
    private final ConcurrentHashMap<String, List<byte[]>> held = new ConcurrentHashMap<>();

    private static String key(long slot, byte[] ebHash) {
      return slot + ":" + java.util.HexFormat.of().formatHex(ebHash);
    }

    void deposit(long slot, byte[] ebHash) {
      held.put(key(slot, ebHash), List.of(new byte[] {1}));
    }

    @Override
    public Optional<List<byte[]>> resolve(long announceSlot, byte[] ebHash) {
      return Optional.ofNullable(held.get(key(announceSlot, ebHash)));
    }
  }

  @Test
  @Timeout(15)
  void minusWithoutTheJoinTheCertifyingFetchRedialsAnInFlightPrefetch()
      throws InterruptedException {
    AtomicInteger dials = new AtomicInteger();
    CountDownLatch dialStarted = new CountDownLatch(1);
    CountDownLatch releaseDial = new CountDownLatch(1);
    FakeStore store = new FakeStore();
    byte[] ebHash = filled(32, 0x0E);

    LeiosClosurePrefetchPool.Dial rawDial =
        (slot, hash) -> {
          dials.incrementAndGet();
          dialStarted.countDown();
          awaitUninterruptibly(releaseDial);
          store.deposit(slot, hash);
          return true;
        };
    LeiosClosurePrefetchPool pool = new LeiosClosurePrefetchPool(rawDial, store, null);
    // Pre-WS97: the certifying fetch dials the raw fetcher directly, unaware of the pool.
    EbFoldingBlockSink.ClosureFetcher closureFetcher =
        new LeiosSharedClosureBudget((slot, hash) -> rawDial.fetch(slot, hash));

    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new Recording(), store, null, 5_000, closureFetcher);
    sink.setClosurePrefetcher(pool);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    assertTrue(dialStarted.await(5, TimeUnit.SECONDS), "the prefetch's dial must start");

    // Back to back (WS93): the certifying RB applies immediately, while the prefetch is still
    // holding its dial open.
    SyntheticLeiosBlocks.Built certifier =
        SyntheticLeiosBlocks.v2Block(
            2,
            110,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    Thread certifying =
        Thread.ofVirtual()
            .start(() -> sink.applyBlock(at(110, certifier.headerHash()), certifier.block()));
    try {
      awaitCondition(() -> dials.get() >= 2, 2_000);
      assertEquals(
          2, dials.get(), "WITHOUT the join, the certifying fetch re-dials the in-flight prefetch");
    } finally {
      releaseDial.countDown();
      certifying.join(5_000);
    }
  }

  @Test
  @Timeout(15)
  void plusWithTheJoinTheCertifyingFetchNeverRedialsAnInFlightPrefetch()
      throws InterruptedException {
    AtomicInteger dials = new AtomicInteger();
    CountDownLatch dialStarted = new CountDownLatch(1);
    CountDownLatch releaseDial = new CountDownLatch(1);
    FakeStore store = new FakeStore();
    byte[] ebHash = filled(32, 0x0E);

    LeiosClosurePrefetchPool.Dial rawDial =
        (slot, hash) -> {
          dials.incrementAndGet();
          dialStarted.countDown();
          awaitUninterruptibly(releaseDial);
          store.deposit(slot, hash);
          return true;
        };
    LeiosClosurePrefetchPool pool = new LeiosClosurePrefetchPool(rawDial, store, null);
    // WS97: the certifying fetch asks the pool first — exactly FoldSinkStage's
    // targetDialJoiningPrefetch.
    EbFoldingBlockSink.ClosureFetcher joinAwareDial =
        (slot, hash) -> !pool.joinInFlight(hash) && rawDial.fetch(slot, hash);
    EbFoldingBlockSink.ClosureFetcher closureFetcher = new LeiosSharedClosureBudget(joinAwareDial);

    Recording recording = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(recording, store, null, 5_000, closureFetcher);
    sink.setClosurePrefetcher(pool);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    assertTrue(dialStarted.await(5, TimeUnit.SECONDS));

    SyntheticLeiosBlocks.Built certifier =
        SyntheticLeiosBlocks.v2Block(
            2,
            110,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    Thread certifying =
        Thread.ofVirtual()
            .start(() -> sink.applyBlock(at(110, certifier.headerHash()), certifier.block()));
    try {
      Thread.sleep(300); // give the certifying fetch every chance to (wrongly) dial a second time
      assertEquals(1, dials.get(), "WITH the join, the certifying fetch must never re-dial");
      assertTrue(pool.joined() >= 1, "the join must be counted");
    } finally {
      releaseDial.countDown();
      certifying.join(5_000);
    }
    awaitCondition(() -> recording.certifiedApplies.size() == 1, 5_000);
  }
}
