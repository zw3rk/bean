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
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (L-A3, 2026-09-18 review; confirmed OPEN 2026-09-21) — a delayed local self-adoption
 * must never fold a forged block that a reorg has already orphaned.
 *
 * <p><b>The race.</b> {@code ForgeLoop} appends bean's block F (slot 400, on parent P) to the
 * ChainDb and only later runs {@code onForged}, which applies F through the shared adoption sink. A
 * reorg can land in between: chain selection switches the ChainDb to a competing C (slot 390, also
 * on P) and rolls the sinks back to P and applies C. The delayed callback then applied F on top of
 * C — UTxO, rewards, governance and nonce state all advanced by a block that is not on the selected
 * chain — and drained F's transactions from the mempool as if they had landed. Slot-only
 * idempotency guards cannot catch it: F's slot is above C's.
 *
 * <p><b>Determinism.</b> No test here sleeps. Each interleaving is forced: sequentially where the
 * order is expressible, otherwise by parking one thread on a latch at a named point and proving the
 * other thread has reached its own named point (a ChainDb tip, or a thread parked on the adoption
 * lock) before releasing it.
 */
final class Regression_l_a3_delayed_self_adopt_never_folds_an_orphan {

  private static final long WAIT_S = 30;

  /** (−) the old probe: the reorg completes before the delayed callback runs. */
  @Test
  void aCallbackDelayedPastACompletedReorgDoesNotFoldTheOrphan(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      Recording recording = new Recording();
      AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
      seedParent(db, recording);
      ForgeLoop.Forged forged = forgeOnParent(db);

      assertTrue(new ReorgCoordinator(db, adoption).reorg(P_HASH, P_POINT, List.of(competitor())));
      AtomicInteger drains = new AtomicInteger();
      boolean adopted =
          ProducerWiring.selfAdoptForged(adoption, forged, db, drains::incrementAndGet);

      assertFalse(adopted, "F is no longer on the selected chain, so it must not be adopted");
      assertEquals(
          List.of("apply 300", "rollback 300", "apply 390"),
          recording.events(),
          "ORPHAN: the sink must never see F (slot 400) after the switch to C (slot 390)");
      assertEquals(0, drains.get(), "the orphan's transactions must not be drained as landed");
    }
  }

  /**
   * (−) the reorg is mid-flight: it is parked in its first sink call. E21 order: the reorg took the
   * adoption ordering lock BEFORE it switched the ChainDb and holds it through the whole sink
   * phase, so the delayed callback cannot run in the gap between the switch and the sink rollback
   * (the old assertion ran it there and relied on the lock being taken only later). The callback is
   * started while the reorg is parked, proven to be waiting on the adoption lock, and finds F
   * displaced once the reorg completes.
   */
  @Test
  void aCallbackDuringTheReorgWaitsForItAndDoesNotFoldTheOrphan(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = open(dir)) {
      Recording recording = new Recording();
      AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
      seedParent(db, recording);
      ForgeLoop.Forged forged = forgeOnParent(db);
      CountDownLatch reorgParked = new CountDownLatch(1);
      CountDownLatch releaseReorg = new CountDownLatch(1);
      BlockSink parkOnFirstCall = new ParkingSink(adoption, reorgParked, releaseReorg);
      AtomicReference<Throwable> reorgFailure = new AtomicReference<>();
      Thread reorg =
          start(
              () ->
                  new ReorgCoordinator(db, parkOnFirstCall)
                      .reorg(P_HASH, P_POINT, List.of(competitor())),
              reorgFailure);

      assertTrue(reorgParked.await(WAIT_S, TimeUnit.SECONDS), "the reorg reaches its sink phase");
      assertArrayEquals(C_HASH, db.tip().orElseThrow().hash(), "precondition: ChainDb is on C");
      AtomicInteger drains = new AtomicInteger();
      AtomicBoolean adopted = new AtomicBoolean(true);
      AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
      Thread callback =
          start(
              () ->
                  adopted.set(
                      ProducerWiring.selfAdoptForged(
                          adoption, forged, db, drains::incrementAndGet)),
              callbackFailure);
      awaitCondition(
          () ->
              java.util.concurrent.locks.LockSupport.getBlocker(callback)
                  instanceof java.util.concurrent.locks.AbstractQueuedSynchronizer,
          "the callback is parked on the adoption lock the reorg holds");
      assertEquals(List.of("apply 300"), recording.events(), "no sink call from the callback yet");
      releaseReorg.countDown();
      reorg.join(TimeUnit.SECONDS.toMillis(WAIT_S));
      callback.join(TimeUnit.SECONDS.toMillis(WAIT_S));

      assertFalse(reorg.isAlive(), "the reorg completes");
      assertEquals(null, reorgFailure.get(), "the reorg succeeds");
      assertEquals(null, callbackFailure.get(), "the callback succeeds");
      assertFalse(adopted.get(), "F left the selected chain before the callback could apply it");
      assertFalse(
          recording.events().contains("apply 400"),
          "the sink must never see the orphan F; saw " + recording.events());
      assertEquals(List.of("apply 300", "rollback 300", "apply 390"), recording.events());
      assertEquals(0, drains.get(), "the orphan's transactions must not be drained as landed");
    }
  }

  /**
   * (−) the reorg lands DURING callback processing: F is still selected when the callback checks,
   * and the ChainDb switches while F is being applied. The reorg's sink phase must then serialize
   * strictly after the whole local adoption — F's apply and its mempool drain — and roll F back.
   * The callback is parked inside F's apply; the reorg thread is released only once the ChainDb is
   * on C and the thread is parked on the adoption lock.
   */
  @Test
  void aReorgDuringTheCallbackSerializesAfterItAndRollsTheOrphanBack(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = open(dir)) {
      CountDownLatch applyingF = new CountDownLatch(1);
      CountDownLatch releaseF = new CountDownLatch(1);
      Recording recording = new Recording(400L, applyingF, releaseF);
      AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
      seedParent(db, recording);
      ForgeLoop.Forged forged = forgeOnParent(db);
      AtomicBoolean adopted = new AtomicBoolean();
      AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
      Thread callback =
          start(
              () ->
                  adopted.set(
                      ProducerWiring.selfAdoptForged(
                          adoption, forged, db, () -> recording.record("drain 400"))),
              callbackFailure);
      assertTrue(applyingF.await(WAIT_S, TimeUnit.SECONDS), "the callback is applying F");

      AtomicReference<Throwable> reorgFailure = new AtomicReference<>();
      Thread reorg =
          start(
              () ->
                  new ReorgCoordinator(db, adoption).reorg(P_HASH, P_POINT, List.of(competitor())),
              reorgFailure);
      // E21: the reorg takes the adoption lock BEFORE it switches the ChainDb, so while F's
      // adoption holds the lock the reorg is parked on it with the ChainDb still on F.
      awaitCondition(
          () ->
              java.util.concurrent.locks.LockSupport.getBlocker(reorg)
                  instanceof java.util.concurrent.locks.AbstractQueuedSynchronizer,
          "the reorg is parked on the adoption lock");
      assertArrayEquals(
          F_HASH,
          db.tip().orElseThrow().hash(),
          "the reorg has not switched the ChainDb: it waits for the lock first");
      releaseF.countDown();
      callback.join(TimeUnit.SECONDS.toMillis(WAIT_S));
      reorg.join(TimeUnit.SECONDS.toMillis(WAIT_S));

      assertEquals(null, callbackFailure.get(), "the callback succeeds");
      assertEquals(null, reorgFailure.get(), "the reorg succeeds");
      assertTrue(adopted.get(), "F was selected when the callback checked, so it was adopted");
      assertEquals(
          List.of("apply 300", "apply 400", "drain 400", "rollback 300", "apply 390"),
          recording.events(),
          "the drain happens inside the adoption, so the reorg's rollback (which re-admits"
              + " drained transactions) always follows it, and F is rolled back");
    }
  }

  /**
   * (−) the decision itself goes stale: a reorg switches the ChainDb while the "still selected"
   * check is being answered (the check answered {@code true} a moment earlier). A check taken
   * outside the adoption lock would let the reorg's whole sink phase run before F's apply and leave
   * F folded on top of C. Under the lock the reorg (switch included, since E21) is held until the
   * adoption is done, and then unwinds F. The reorg is started from inside the check and proven
   * parked on the adoption lock before the check returns.
   */
  @Test
  void aReorgRacingTheSelectionCheckCannotSlipBetweenTheCheckAndTheApply(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = open(dir)) {
      Recording recording = new Recording();
      AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
      seedParent(db, recording);
      forgeOnParent(db);
      AtomicReference<Throwable> reorgFailure = new AtomicReference<>();
      AtomicReference<Thread> reorg = new AtomicReference<>();

      boolean adopted =
          adoption.adoptLocal(
              new LedgerPoint(400, F_HASH),
              raw(4),
              () -> {
                reorg.set(
                    start(
                        () ->
                            new ReorgCoordinator(db, adoption)
                                .reorg(P_HASH, P_POINT, List.of(competitor())),
                        reorgFailure));
                awaitCondition(
                    () ->
                        java.util.concurrent.locks.LockSupport.getBlocker(reorg.get())
                            instanceof java.util.concurrent.locks.AbstractQueuedSynchronizer,
                    "the reorg is parked on the adoption lock");
                // E21: it is parked BEFORE its ChainDb switch, so the answer "F is selected"
                // cannot go stale while the adoption holds the lock.
                return java.util.Arrays.equals(F_HASH, db.tip().orElseThrow().hash());
              },
              () -> recording.record("drain 400"));
      reorg.get().join(TimeUnit.SECONDS.toMillis(WAIT_S));

      assertEquals(null, reorgFailure.get(), "the reorg succeeds");
      assertTrue(adopted);
      assertEquals(
          List.of("apply 300", "apply 400", "drain 400", "rollback 300", "apply 390"),
          recording.events(),
          "the reorg's sink phase runs only after the adoption, and unwinds F");
    }
  }

  /** (+) no reorg: the delayed callback applies the still-canonical block and drains it. */
  @Test
  void aStillCanonicalDelayedCallbackApplies(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      Recording recording = new Recording();
      AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
      seedParent(db, recording);
      ForgeLoop.Forged forged = forgeOnParent(db);

      AtomicInteger drains = new AtomicInteger();
      assertTrue(ProducerWiring.selfAdoptForged(adoption, forged, db, drains::incrementAndGet));

      assertEquals(List.of("apply 300", "apply 400"), recording.events());
      assertEquals(1, drains.get(), "the landed block's transactions are drained once");
    }
  }

  // ── fixture: P (block 0, slot 300) ← F (block 1, slot 400, ours) | C (block 1, slot 390) ─────

  private static final byte[] P_HASH = hash(3, 0);
  private static final LedgerPoint P_POINT = new LedgerPoint(300, P_HASH);
  private static final byte[] F_HASH = hash(4, 0xF);
  private static final byte[] C_HASH = hash(4, 0xC);

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
  }

  /** P reaches both the ChainDb and the sinks, the way the follow loop delivers it. */
  private static void seedParent(ChainDb db, BlockSink sink) {
    assertTrue(db.addBlock(new ChainDb.Block(0, 300, P_HASH, new byte[0], new byte[] {3}, raw(3))));
    sink.applyBlock(P_POINT, raw(3));
  }

  /** The ForgeLoop half of a forge: F is linked into the ChainDb; the sinks have not seen it. */
  private static ForgeLoop.Forged forgeOnParent(ChainDb db) {
    assertTrue(db.addBlock(new ChainDb.Block(1, 400, F_HASH, P_HASH, new byte[] {4}, raw(4))));
    return new ForgeLoop.Forged(1, 400, F_HASH, new byte[] {4}, raw(4), new byte[] {9}, P_HASH);
  }

  private static ReorgCoordinator.ForkBlock competitor() {
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(1, 390, C_HASH, P_HASH, new byte[] {5}, raw(5)),
        new LedgerPoint(390, C_HASH),
        raw(5));
  }

  private static byte[] raw(int n) {
    return new byte[] {(byte) 0x82, (byte) n, 0x00};
  }

  private static byte[] hash(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  /** Records every sink call in order; optionally parks inside the apply of one slot. */
  private static final class Recording implements BlockSink {
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final long parkSlot;
    private final CountDownLatch parked;
    private final CountDownLatch release;

    Recording() {
      this(-1, null, null);
    }

    Recording(long parkSlot, CountDownLatch parked, CountDownLatch release) {
      this.parkSlot = parkSlot;
      this.parked = parked;
      this.release = release;
    }

    void record(String event) {
      events.add(event);
    }

    List<String> events() {
      return List.copyOf(events);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      events.add("apply " + point.slot());
      if (point.slot() == parkSlot) {
        parked.countDown();
        awaitLatch(release);
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      events.add("rollback " + point.slot());
    }
  }

  /** Delegates to the adoption sink, parking the caller on its first call only. */
  private static final class ParkingSink implements BlockSink {
    private final BlockSink delegate;
    private final CountDownLatch parked;
    private final CountDownLatch release;
    private final AtomicBoolean first = new AtomicBoolean(true);

    ParkingSink(BlockSink delegate, CountDownLatch parked, CountDownLatch release) {
      this.delegate = delegate;
      this.parked = parked;
      this.release = release;
    }

    private void parkOnce() {
      if (first.getAndSet(false)) {
        parked.countDown();
        awaitLatch(release);
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      parkOnce();
      delegate.applyBlock(point, rawBlock);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      parkOnce();
      delegate.rollbackTo(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      parkOnce();
      return delegate.appliedPoint();
    }

    @Override
    public void beginReorgBatch() {
      parkOnce();
      delegate.beginReorgBatch();
    }

    @Override
    public void endReorgBatch() {
      delegate.endReorgBatch();
    }

    @Override
    public AdoptionScope adoptionScope() {
      return delegate.adoptionScope();
    }
  }

  private static Thread start(Runnable body, AtomicReference<Throwable> failure) {
    Thread t =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable e) {
                failure.set(e);
              }
            });
    t.setDaemon(true);
    t.start();
    return t;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(WAIT_S, TimeUnit.SECONDS)) {
        throw new IllegalStateException("fixture latch never released");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** Polls a state predicate (not a timing guess): fails if it is not reached within the bound. */
  private static void awaitCondition(java.util.function.BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("never reached: " + what);
      }
      Thread.onSpinWait();
    }
  }
}
