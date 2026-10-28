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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Plan item 4a: the production watcher thread (a real {@link Mempool} reconcile signal, the real
 * worker and watcher threads, a real clock), the flag-off parity with master, and the tombstone and
 * follow-up edges. Waits are latches or bounded polls on a condition; no test depends on a sleep
 * length for its verdict.
 */
final class ForgeBodyPrebuildWatcherTest {

  private static final long SLOT = 700L;

  /** The mempool's own reconcile signal, counting how often the watcher blocks. */
  private static final class CountingSignal implements ForgeBodyPrebuild.RearmSignal {
    final Mempool mempool;
    final AtomicInteger awaits = new AtomicInteger();

    CountingSignal(Mempool mempool) {
      this.mempool = mempool;
    }

    @Override
    public long version() {
      return mempool.revalidatedVersion();
    }

    @Override
    public void await(long lastSeen, Duration timeout) {
      awaits.incrementAndGet();
      mempool.awaitRevalidatedChange(lastSeen, timeout);
    }
  }

  private static final class World {
    final AtomicReference<String> tip = new AtomicReference<>("A");
    final AtomicLong generation = new AtomicLong();
    final Semaphore computed = new Semaphore(0);
    final AtomicInteger computes = new AtomicInteger();
    final AtomicReference<Runnable> duringCompute = new AtomicReference<>();
    final ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();

    ForgeBodyKey key(long slot) {
      return new ForgeBodyKey(
          slot,
          tip.get(),
          "7:" + tip.get(),
          generation.get(),
          0,
          0,
          0,
          0,
          10,
          null,
          null,
          0,
          0,
          new ForgeBodyKey.Ident(null),
          0);
    }

    ForgeBodyPrebuild.Built compute(long slot) {
      computes.incrementAndGet();
      String builtOn = tip.get();
      Runnable r = duringCompute.getAndSet(null);
      if (r != null) {
        r.run();
      }
      computed.release();
      return new ForgeBodyPrebuild.Built(List.of(), List.of(), List.of(), null, builtOn);
    }

    /** The adoption: the tip moves and the mempool's reconciled point is published. */
    void adopt(Mempool mempool, String newTip) {
      tip.set(newTip);
      generation.incrementAndGet();
      mempool.publishRevalidatedAt(new LedgerPoint(7L, new byte[32]));
    }
  }

  private static Mempool mempool() {
    return new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      Thread.sleep(2);
    }
  }

  private String savedRearm;
  private String savedMin;

  @BeforeEach
  void flags() {
    savedRearm = System.getProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    savedMin = System.getProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY);
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    System.setProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, "10");
  }

  @AfterEach
  void restore() {
    restoreProperty(ForgeBodyPrebuild.REARM_PROPERTY, savedRearm);
    restoreProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, savedMin);
  }

  private static void restoreProperty(String k, String v) {
    if (v == null) {
      System.clearProperty(k);
    } else {
      System.setProperty(k, v);
    }
  }

  // ---- the production watcher thread
  // -------------------------------------------------------------

  @Test
  void theWatcherThreadRebuildsOnAPublishThenLeavesOnceTheBoundaryPassesWithoutSpinning()
      throws Exception {
    Mempool mempool = mempool();
    CountingSignal signal = new CountingSignal(mempool);
    World w = new World();
    ForgeBodyPrebuild pb =
        new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, null); // real worker + watcher
    pb.armRearm(signal);
    // The boundary is a fake clock's, an hour away: nothing here depends on real time passing.
    Instant base = Instant.parse("2026-01-01T00:00:00Z");
    Instant start = base.plus(Duration.ofHours(1));
    AtomicReference<Instant> now = new AtomicReference<>(base);

    pb.prebuild(SLOT, start, now::get);
    assertTrue(w.computed.tryAcquire(10, TimeUnit.SECONDS), "the first build ran");
    await(() -> pb.watchingForTest() == 1, "the watcher blocks on the reconcile signal");

    w.adopt(mempool, "B"); // wakes the blocked watcher, which requests the rebuild
    assertTrue(w.computed.tryAcquire(10, TimeUnit.SECONDS), "the publish triggered a rebuild");
    assertEquals(2, w.computes.get());
    await(() -> pb.watchingForTest() == 1, "the watcher blocks again after the publish");

    // The boundary passes (fake clock); one more publish wakes the watcher, which leaves.
    now.set(start.plusSeconds(1));
    mempool.publishRevalidatedAt(new LedgerPoint(9L, new byte[32]));
    await(() -> pb.watchingForTest() == 0, "the watcher leaves once the boundary has passed");
    int awaitsAtExit = signal.awaits.get();
    assertTrue(awaitsAtExit <= 4, "woken by the two publishes, not spinning: " + awaitsAtExit);
    Thread.sleep(50);
    assertEquals(awaitsAtExit, signal.awaits.get(), "no busy loop after the boundary");

    now.set(base); // the slot is consulted: the rebuilt body is served
    ForgeBodyPrebuild.Take take = pb.take(SLOT);
    assertEquals("hit", take.status());
    assertEquals("B", take.built().preparedEb(), "the rebuilt body is on the new tip");
    pb.close();
  }

  @Test
  void closeEndsABlockedWatcher() throws Exception {
    Mempool mempool = mempool();
    CountingSignal signal = new CountingSignal(mempool);
    World w = new World();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, null);
    pb.armRearm(signal);

    pb.prebuild(SLOT, Instant.now().plus(Duration.ofHours(1)), Instant::now);
    await(() -> pb.watchingForTest() == 1, "the watcher is blocked far from the boundary");

    pb.close(); // shutdownNow interrupts the blocked await

    await(() -> pb.watchingForTest() == 0, "close() ends the watcher");
    assertTrue(signal.awaits.get() <= 2, "it did not spin before or after: " + signal.awaits);
  }

  @Test
  void aTakeEndsTheWatcherAtItsNextWake() throws Exception {
    Mempool mempool = mempool();
    World w = new World();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, null);
    pb.armRearm(new CountingSignal(mempool));
    pb.prebuild(SLOT, Instant.now().plus(Duration.ofHours(1)), Instant::now);
    assertTrue(w.computed.tryAcquire(10, TimeUnit.SECONDS));
    await(() -> pb.watchingForTest() == 1, "watching");

    pb.take(SLOT); // consumed
    mempool.publishRevalidatedAt(new LedgerPoint(8L, new byte[32])); // wakes the watcher

    await(() -> pb.watchingForTest() == 0, "a consumed slot ends the watch");
    assertEquals(1, w.computes.get(), "nothing re-armed for the consumed slot");
    pb.close();
  }

  // ---- flag off is master's behaviour
  // ------------------------------------------------------------

  @Test
  void withTheFlagOffAPrebuildAfterATakeStillBuildsAndNothingIsTombstoned() {
    System.clearProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    World w = new World();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    pb.armRearm(new CountingSignal(mempool()));

    pb.take(SLOT);
    pb.prebuild(SLOT);
    assertEquals(1, w.computes.get(), "master builds for a slot already consulted");
    pb.prebuild(SLOT, Instant.now().plus(Duration.ofHours(1)), Instant::now);
    assertEquals(2, w.computes.get());
    assertEquals("hit", pb.take(SLOT).status());
  }

  @Test
  void withTheFlagOffALateWorkerStillPublishesAsOnMaster() {
    System.clearProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    World w = new World();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    AtomicReference<String> during = new AtomicReference<>();
    w.duringCompute.set(() -> during.set(pb.take(SLOT).status()));

    pb.prebuild(SLOT);

    assertEquals("miss(inflight)", during.get());
    assertEquals("hit", pb.take(SLOT).status(), "master's re-forge label, entry kept");
    assertEquals(0L, w.stats.rearms("started") + w.stats.rearms("late"));
  }

  // ---- the tombstone has no hole, dropped follow-ups are counted
  // ------------------------------------

  @Test
  void aTakeBetweenTheRequestAndTheBuildStartStillStopsThePublish() {
    World w = new World();
    List<Runnable> queued = new ArrayList<>();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, queued::add);
    pb.armRearm(new CountingSignal(mempool()));

    pb.prebuild(
        SLOT, Instant.now().plus(Duration.ofHours(1)), Instant::now); // accepted, not yet running
    assertEquals(1, queued.size());
    assertEquals("miss(inflight)", pb.take(SLOT).status()); // the slot fires first
    queued.get(0).run(); // the worker now starts: it must not publish for the consumed slot

    assertEquals("miss(none)", pb.take(SLOT).status());
  }

  @Test
  void aFollowUpThatCannotFinishInTimeIsCountedLateAndNeverRuns() {
    World w = new World();
    AtomicLong msLeft = new AtomicLong(400);
    Instant start = Instant.now().plus(Duration.ofHours(1));
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    Mempool mempool = mempool();
    pb.armRearm(new CountingSignal(mempool));
    w.duringCompute.set(
        () -> {
          w.adopt(mempool, "B"); // queues the follow-up
          pb.pumpRearm();
          msLeft.set(5); // by the time the first build ends, only 5 ms remain
        });

    pb.prebuild(SLOT, start, () -> start.minusMillis(msLeft.get()));

    assertEquals(1, w.computes.get(), "the follow-up never started");
    assertEquals(1L, w.stats.rearms("started"));
    assertEquals(1L, w.stats.rearms("late"));
  }

  @Test
  void aFollowUpDroppedByCloseIsCountedDropped() {
    World w = new World();
    Mempool mempool = mempool();
    ForgeBodyPrebuild pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    pb.armRearm(new CountingSignal(mempool));
    w.duringCompute.set(
        () -> {
          w.adopt(mempool, "B");
          pb.pumpRearm();
          pb.close();
        });

    pb.prebuild(SLOT, Instant.now().plus(Duration.ofHours(1)), Instant::now);

    assertEquals(1, w.computes.get());
    assertEquals(1L, w.stats.rearms("dropped"));
  }
}
