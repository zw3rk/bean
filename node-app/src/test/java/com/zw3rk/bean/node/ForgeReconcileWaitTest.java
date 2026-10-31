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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.forge.ForgePendingWait;
import com.zw3rk.bean.node.forge.ForgeReconcileWait;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E27: the bounded wait for the mempool's reconcile before the #204 readiness veto, driven on a
 * simulated clock. The scenario is the live one: the parent is adopted 300 ms before the led slot,
 * the mempool reconcile for it finishes some time after the slot has started.
 */
final class ForgeReconcileWaitTest {

  private static final long LED_SLOT = 111;
  private static final long NEW_TIP_SLOT = 110;
  private static final long MS = 1_000_000L;

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(1), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  /** A chain whose tip is the freshly adopted block B0 (slot 110) on top of A0 (slot 100). */
  private static ChainDb chainWithNewTip(Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    assertTrue(
        db.addBlock(
            new ChainDb.Block(0, 100, filled(0xA0), filled(0), new byte[] {1}, new byte[] {2})));
    assertTrue(
        db.addBlock(
            new ChainDb.Block(
                1, NEW_TIP_SLOT, filled(0xB0), filled(0xA0), new byte[] {1}, new byte[] {2})));
    return db;
  }

  /**
   * A clock that only moves when the wait blocks: {@code block} jumps to the next scheduled event
   * inside the timeout (firing it) or to the timeout. Slot start is simulated time zero.
   */
  private static final class SimClock {
    long now; // nanos since slot start; negative = before the slot
    final List<Long> eventAt = new ArrayList<>();
    final List<Runnable> events = new ArrayList<>();
    final AtomicInteger awaits = new AtomicInteger();

    void schedule(long atNanos, Runnable r) {
      eventAt.add(atNanos);
      events.add(r);
    }

    void block(long timeoutNanos) {
      awaits.incrementAndGet();
      int next = -1;
      for (int i = 0; i < events.size(); i++) {
        long at = eventAt.get(i);
        if (at <= now + timeoutNanos && (next < 0 || at < eventAt.get(next))) {
          next = i;
        }
      }
      if (next < 0) {
        now += timeoutNanos;
        return;
      }
      now = Math.max(now, eventAt.get(next));
      eventAt.remove(next);
      events.remove(next).run();
    }
  }

  /** The production readiness, but blocking on the simulated clock instead of real time. */
  private static ForgePendingWait.Readiness simReadiness(Mempool mempool, SimClock clock) {
    ForgePendingWait.Readiness real = ProducerWiring.mempoolReadiness(mempool);
    return new ForgePendingWait.Readiness() {
      @Override
      public boolean ready(Optional<StoredBlock> tip) {
        return real.ready(tip);
      }

      @Override
      public long version() {
        return real.version();
      }

      @Override
      public void await(long lastSeen, Duration timeout) {
        if (real.version() != lastSeen) {
          return; // a publication landed since the version was read: no block
        }
        clock.block(timeout.toNanos());
      }
    };
  }

  private static ForgeReconcileWait.Config config(
      ChainDb db, Mempool mempool, SimClock clock, long waitMs, ForgeReconcileWait.Stats stats) {
    return config(db, mempool, clock, waitMs, s -> Long.MAX_VALUE / 4, 0L, stats);
  }

  private static ForgeReconcileWait.Config config(
      ChainDb db,
      Mempool mempool,
      SimClock clock,
      long waitMs,
      java.util.function.LongUnaryOperator remaining,
      long buildNanos,
      ForgeReconcileWait.Stats stats) {
    return new ForgeReconcileWait.Config(
        simReadiness(mempool, clock),
        waitMs,
        s -> clock.now,
        remaining,
        () -> buildNanos,
        () -> clock.now,
        db::tip,
        stats);
  }

  private static void publish(Mempool mempool, int hash, long slot) {
    mempool.publishRevalidatedAt(new LedgerPoint(slot, filled(hash)));
  }

  /** Parent adopted before the slot; the mempool is still reconciled at the grandparent. */
  private static SimClock adoptedBeforeSlot(Mempool mempool) {
    publish(mempool, 0xA0, 100);
    return new SimClock(); // the gate runs at the slot start
  }

  @Test
  void flagOffSkipsExactlyAsToday(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    adoptedBeforeSlot(mempool);

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(null, mempool, false, null)
            .decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "no wait configured: the #204 skip is unchanged");
  }

  @Test
  void flagOnForgesOnTheNewTipOnceTheReconcilePublishes(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    clock.schedule(200 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT)); // 200 ms after slot
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    AtomicInteger innerCalls = new AtomicInteger();
    ForgeLoop.ForgeableGate inner =
        (slot, tip) -> {
          innerCalls.incrementAndGet();
          return ForgeLoop.Verdict.forgeOn(tip);
        };

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                inner, mempool, false, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge(), "the reconcile landed inside the budget: forge");
    assertFalse(v.emptyBody(), "with the reconciled mempool, not an empty body");
    assertArrayEquals(filled(0xB0), v.tip().orElseThrow().hash(), "on the new tip");
    assertTrue(
        mempool.revalidatedAtMatches(new LedgerPoint(NEW_TIP_SLOT, filled(0xB0))),
        "the body would be drawn from a mempool reconciled at exactly the selected tip");
    assertEquals(200 * MS, clock.now, "woken by the publish, not by the budget");
    assertEquals(1, stats.passed());
    assertEquals(0, stats.timeout());
    assertEquals(
        1, innerCalls.get(), "the tip did not move: the inner verdict is reused, not re-run");
  }

  @Test
  void aReconcileAfterTheBudgetStillSkips(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    clock.schedule(700 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, false, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "published 100 ms past the budget: skipped as today");
    assertEquals(600 * MS, clock.now, "waited exactly the budget, no longer");
    assertEquals(0, stats.passed());
    assertEquals(1, stats.timeout());
  }

  @Test
  void aTimedOutWaitFallsBackToTheEmptyBodyWhenThatFlagIsOn(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, true, config(db, mempool, clock, 300, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertTrue(v.emptyBody(), "never a body from state that predates the tip");
    assertEquals(1, stats.timeout());
  }

  @Test
  void theBudgetIsMeasuredFromSlotStartNotFromTheConsult(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    clock.now = 500 * MS; // the gate is consulted 500 ms into the slot
    clock.schedule(650 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, false, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "only 100 ms of the 600 ms budget were left; 650 ms is past it");
    assertEquals(600 * MS, clock.now);
  }

  @Test
  void anotherVetoReasonNeverWaits(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    clock.schedule(100 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    ForgeLoop.ForgeableGate vetoing = (slot, tip) -> ForgeLoop.Verdict.skip();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                vetoing, mempool, true, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "the inner veto stands");
    assertEquals(0, clock.awaits.get(), "no wait for a veto that is not about the mempool");
    assertEquals(0, clock.now);
    assertEquals(1, stats.notApplicable());
    assertEquals(0, stats.passed() + stats.timeout());
  }

  @Test
  void aReadyMempoolNeverWaits(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    publish(mempool, 0xB0, NEW_TIP_SLOT);
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, false, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertFalse(v.emptyBody());
    assertEquals(0, clock.awaits.get());
    assertEquals(1, stats.notApplicable());
  }

  @Test
  void theBuildReserveShortensTheBudget(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    // 700 ms left in the slot and a 250 ms build: only 450 ms may be spent waiting, not 600.
    clock.schedule(500 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null,
                mempool,
                false,
                config(db, mempool, clock, 600, s -> 700 * MS - clock.now, 250 * MS, stats))
            .decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "published at 500 ms, after the 450 ms the build reserve leaves");
    assertEquals(450 * MS, clock.now);
    assertEquals(1, stats.timeout());
  }

  @Test
  void nothingPendingToPublishMeansNoWait(@TempDir Path dir) throws Exception {
    // Never seeded (point null) and no bracket open: no publication is coming, so waiting would
    // burn the whole budget every slot. Today's empty-body fallback must be reached at once.
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = new SimClock();
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, true, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertTrue(v.emptyBody(), "emptyOnUnreconciled is not regressed");
    assertEquals(0, clock.awaits.get());
    assertEquals(0, clock.now);
    assertEquals(1, stats.notApplicable());
  }

  @Test
  void anOpenBracketWithNoPointStillWaits(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = new SimClock();
    mempool.publishReorgInFlight(true);
    mempool.publishRevalidatedAt(null); // the batch withdrew readiness
    clock.schedule(100 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, true, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertFalse(v.emptyBody());
    assertEquals(1, stats.passed());
  }

  @Test
  void theWaitRunsOncePerSlotNotPerConsult(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = adoptedBeforeSlot(mempool);
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    ForgeLoop.ForgeableGate gate =
        ProducerWiring.composeMempoolReadiness(
            null, mempool, false, config(db, mempool, clock, 600, stats));

    assertFalse(gate.decide(LED_SLOT, db.tip()).forge());
    long after = clock.now;
    assertFalse(gate.decide(LED_SLOT, db.tip()).forge(), "second pool / the TIP_MOVED retry");

    assertEquals(after, clock.now, "no second wait for the same slot");
    assertEquals(1, stats.timeout(), "counted once per slot");
  }

  /** A forward-only adoption bracket: open, readiness withdrawn, known not to roll back. */
  private static void forwardAdoptionInFlight(Mempool mempool) {
    mempool.publishReorgInFlight(true);
    mempool.publishForwardAdoptionInFlight(true);
    mempool.publishRevalidatedAt(null);
  }

  @Test
  void aForwardAdoptionStillWaitsForTheFullBody(@TempDir Path dir) throws Exception {
    // The forward-only escape must not cut the E27 wait short: inside the budget a reconcile still
    // wins over an empty body.
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = new SimClock();
    forwardAdoptionInFlight(mempool);
    clock.schedule(150 * MS, () -> publish(mempool, 0xB0, NEW_TIP_SLOT));
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, true, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertFalse(v.emptyBody(), "the reconcile landed in the budget: the full body");
    assertEquals(150 * MS, clock.now, "it waited, as before");
    assertEquals(1, stats.passed());
  }

  @Test
  void aForwardAdoptionTimedOutForgesEmptyWhereARollbackSkips(@TempDir Path dir) throws Exception {
    // The live 2026-10-31 shape: the wait times out inside a forward adopted run.
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    SimClock clock = new SimClock();
    forwardAdoptionInFlight(mempool);
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();

    ForgeLoop.Verdict v =
        ProducerWiring.composeMempoolReadiness(
                null, mempool, true, config(db, mempool, clock, 600, stats))
            .decide(LED_SLOT, db.tip());

    assertTrue(v.forge(), "the slot is taken, not skipped");
    assertTrue(v.emptyBody(), "never a body from state that predates the tip");
    assertEquals(600 * MS, clock.now);
    assertEquals(1, stats.timeout());

    // The same, but the bracket rolls back: still the skip.
    Mempool rolling = armed();
    SimClock clock2 = new SimClock();
    rolling.publishReorgInFlight(true);
    rolling.publishRevalidatedAt(null);
    ForgeLoop.Verdict r =
        ProducerWiring.composeMempoolReadiness(
                null,
                rolling,
                true,
                config(db, rolling, clock2, 600, new ForgeReconcileWait.Stats()))
            .decide(LED_SLOT, db.tip());
    assertFalse(r.forge(), "a reorg bracket that is not forward-only still skips");
  }

  /**
   * Real threads: the wait must hold no lock the reconcile path needs. While the gate waits, the
   * mempool's monitor (what a validating writer takes) and the publish path stay available, and
   * the publish wakes the waiter promptly.
   */
  @Test
  void theWaitHoldsNoLockTheReconcilePathNeeds(@TempDir Path dir) throws Exception {
    ChainDb db = chainWithNewTip(dir);
    Mempool mempool = armed();
    publish(mempool, 0xA0, 100);
    ForgePendingWait.Readiness real = ProducerWiring.mempoolReadiness(mempool);
    CountDownLatch waiting = new CountDownLatch(1);
    AtomicBoolean heldMonitor = new AtomicBoolean();
    ForgePendingWait.Readiness probing =
        new ForgePendingWait.Readiness() {
          @Override
          public boolean ready(Optional<StoredBlock> tip) {
            return real.ready(tip);
          }

          @Override
          public long version() {
            return real.version();
          }

          @Override
          public void await(long lastSeen, Duration timeout) {
            heldMonitor.set(Thread.holdsLock(mempool) || Thread.holdsLock(db));
            waiting.countDown();
            real.await(lastSeen, timeout);
          }
        };
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    ForgeReconcileWait.Config cfg =
        new ForgeReconcileWait.Config(
            probing,
            10_000,
            s -> 0L,
            s -> Long.MAX_VALUE / 4,
            () -> 0L,
            System::nanoTime,
            db::tip,
            stats);
    AtomicReference<ForgeLoop.Verdict> verdict = new AtomicReference<>();
    Thread gate =
        Thread.ofPlatform()
            .start(
                () ->
                    verdict.set(
                        ProducerWiring.composeMempoolReadiness(null, mempool, false, cfg)
                            .decide(LED_SLOT, db.tip())));
    try {
      assertTrue(waiting.await(10, TimeUnit.SECONDS), "the gate reached its wait");
      assertFalse(heldMonitor.get(), "the waiter holds neither the mempool nor the chain store");

      // The reconcile side can take the mempool monitor and publish while the gate waits.
      CountDownLatch reconciled = new CountDownLatch(1);
      Thread reconcile =
          Thread.ofPlatform()
              .start(
                  () -> {
                    synchronized (mempool) {
                      publish(mempool, 0xB0, NEW_TIP_SLOT);
                    }
                    reconciled.countDown();
                  });
      assertTrue(reconciled.await(10, TimeUnit.SECONDS), "the reconcile path is not blocked");
      reconcile.join(10_000);
      gate.join(10_000);
      assertFalse(gate.isAlive(), "the publish woke the waiter well inside its 10 s budget");
      assertTrue(verdict.get().forge());
      assertEquals(1, stats.passed());
    } finally {
      gate.interrupt();
    }
  }
}
