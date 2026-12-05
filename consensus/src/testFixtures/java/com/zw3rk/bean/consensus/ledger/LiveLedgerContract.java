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
package com.zw3rk.bean.consensus.ledger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * The contract every {@link LiveLedger} implementation must pass (fold-l0 S1).
 *
 * <p>A subclass supplies {@link #fixture(int)}. The kit drives a linear chain of one block per
 * slot: slot {@code s} has the point {@link #pointAt(long)} and the seed is {@code pointAt(0)}. It
 * checks the interface's own promises: one frame per block, the check-first rollback, the lock-free
 * tip (M1) and the point-consistent views (B5).
 *
 * <p>The test methods are package-private and self-contained, so the kit's own negative tests can
 * call them on a deliberately broken implementation and expect an {@link AssertionError}.
 */
public abstract class LiveLedgerContract {

  /** Rollback window of every fixture the kit asks for. */
  static final int K = 8;

  /** What an implementation gives the kit. */
  public interface Fixture {
    /** A fresh ledger at {@link #pointAt(long) pointAt(0)} that keeps {@code k} frames. */
    LiveLedger ledger();

    /**
     * The chain point for kit slot {@code s}. The default is the S1 fake-block convention (the
     * slot with its big-endian bytes as the hash); a fixture over real blocks returns the real
     * block's point.
     */
    default LedgerPoint pointAt(long slot) {
      return LiveLedgerContract.pointAt(slot);
    }

    /**
     * The block the kit applies at kit slot {@code s}. The default is the S1 fake block (one
     * garbage byte the fakes accept without decoding); a fixture over a real stack returns a real
     * block at {@link #pointAt(long) pointAt(s)}. Called on the writer thread, in chain order, so
     * a fixture may fold the block's header alongside (mirroring the header-before-body order) as
     * long as the fold is idempotent on re-delivery.
     */
    default PreDecodedBlock blockAt(long slot) {
      return LiveLedgerContract.blockAt(slot);
    }

    /**
     * A view at a recent retained point for the concurrent kit test (odd salts; even salts take
     * {@link LiveLedger#atTip()}). The default replays the S1 convention off the live tip's slot;
     * a fixture whose chain slots differ from kit slots overrides the mapping.
     */
    default LedgerView viewAtRecent(LiveLedger l, int salt) {
      long tipSlot = l.tip().point().slot();
      long slot = Math.max(0, tipSlot - (salt % 3));
      return l.viewAt(pointAt(slot)).orElse(null);
    }

    /**
     * Runs {@code body} while the writer-side ordering lock is held, as the follow thread does
     * during an adoption. An implementation without such a lock just runs {@code body}.
     */
    default <T> T underWriterLock(Supplier<T> body) {
      return body.get();
    }

    /**
     * The slot each component of {@code view} answers for, read now. At least the UTxO handle and
     * the header state; an implementation adds the core, governance and treasury components. The
     * contract demands every slot equals {@code view.point().slot()}.
     */
    List<Long> componentSlots(LedgerView view);

    /** Whether {@link LedgerView#header()} is available (false on {@code --peers} in L0, M3). */
    default boolean headerAvailable() {
      return true;
    }
  }

  /** The implementation under test. */
  public abstract Fixture fixture(int k);

  // ---- the kit's chain convention ----

  static LedgerPoint pointAt(long slot) {
    return new LedgerPoint(slot, ByteBuffer.allocate(32).putLong(slot).array());
  }

  static PreDecodedBlock blockAt(long slot) {
    return PreDecodedBlock.reDecode(pointAt(slot), new byte[] {(byte) slot}, List.of());
  }

  private static void applyThrough(Fixture f, LiveLedger l, long fromExclusive, long toInclusive) {
    for (long s = fromExclusive + 1; s <= toInclusive; s++) {
      l.apply(f.blockAt(s));
    }
  }

  // ---- tip and apply ----

  @Test
  void startsAtTheSeed() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    assertEquals(f.pointAt(0), l.tip().point());
    try (LedgerView v = l.atTip()) {
      assertEquals(f.pointAt(0), v.point());
    }
  }

  @Test
  void applyAdvancesTheTipByOneFrame() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    LiveLedger.Applied a = l.apply(f.blockAt(1));
    assertEquals(f.pointAt(1), l.tip().point());
    assertEquals(l.tip(), a.tip());
    assertEquals(l.tip().epoch(), l.currentEpoch());
    assertTrue(l.canRollbackTo(f.pointAt(0)), "one frame back is the seed");
  }

  @Test
  void applyCertifiedAdvancesLikeApply() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    l.applyCertified(f.blockAt(1), List.of(new byte[] {1}));
    assertEquals(f.pointAt(1), l.tip().point());
  }

  // ---- rollback ----

  @Test
  void rollbackToARetainedPointRestoresItsTip() throws Exception {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 5);
    try (LedgerView v = l.viewAt(f.pointAt(3)).orElseThrow()) {
      assertEquals(f.pointAt(3), v.point());
    }
    l.rollbackTo(f.pointAt(3));
    assertEquals(f.pointAt(3), l.tip().point());
    assertFalse(l.canRollbackTo(f.pointAt(4)), "the popped frames are gone");
    l.apply(f.blockAt(4));
    assertEquals(f.pointAt(4), l.tip().point(), "the chain continues from the rollback point");
  }

  @Test
  void canRollbackToIsTheRetainedWindow() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, K + 3);
    long floor = 3; // the oldest frame's parent
    assertFalse(l.canRollbackTo(f.pointAt(floor - 1)), "below the floor");
    assertTrue(l.canRollbackTo(f.pointAt(floor)), "the floor itself");
    assertTrue(l.canRollbackTo(f.pointAt(K + 3)), "the tip");
    assertFalse(l.canRollbackTo(f.pointAt(K + 4)), "ahead of the tip");
    assertFalse(l.canRollbackTo(new LedgerPoint(5, new byte[32])), "right slot, wrong hash");
  }

  @Test
  void rollbackPastTheFloorLeavesTheTipUnchanged() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, K + 3);
    Tip before = l.tip();
    LedgerPoint refused = f.pointAt(1);
    assertThrows(LiveLedger.RollbackBeyondRetention.class, () -> l.rollbackTo(refused));
    assertEquals(before, l.tip(), "a refused rollback changes nothing");
    try (LedgerView v = l.atTip()) {
      assertEquals(f.pointAt(K + 3), v.point());
    }
    assertTrue(l.canRollbackTo(f.pointAt(3)), "the retained window is intact");
    assertTrue(l.viewAt(f.pointAt(5)).isPresent(), "retained views are intact");
  }

  @Test
  void rollbackToAPointOffTheChainIsRefusedWithoutMutation() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 4);
    Tip before = l.tip();
    LedgerPoint fork = new LedgerPoint(2, new byte[32]);
    assertThrows(LiveLedger.RollbackBeyondRetention.class, () -> l.rollbackTo(fork));
    assertEquals(before, l.tip());
  }

  // ---- views ----

  @Test
  void viewAtAnswersForItsPointAndNothingElse() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, K + 3);
    try (LedgerView v = l.viewAt(f.pointAt(6)).orElseThrow()) {
      assertEquals(f.pointAt(6), v.point());
    }
    assertTrue(l.viewAt(f.pointAt(K + 4)).isEmpty(), "ahead of the tip");
    assertTrue(l.viewAt(f.pointAt(1)).isEmpty(), "evicted: STATE_UNAVAILABLE");
    assertTrue(l.viewAt(new LedgerPoint(6, new byte[32])).isEmpty(), "wrong hash");
  }

  @Test
  void aViewKeepsItsPointWhileTheLedgerMovesOn() throws Exception {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 4);
    try (LedgerView v = l.atTip()) {
      applyThrough(f, l, 4, 7);
      l.rollbackTo(f.pointAt(2));
      assertEquals(f.pointAt(4), v.point());
      assertAllComponentsAt(f, v);
    }
  }

  @Test
  void aClosedViewRefusesReadsAndCloseIsIdempotent() {
    LiveLedger l = fixture(K).ledger();
    LedgerView v = l.atTip();
    v.close();
    v.close();
    assertThrows(IllegalStateException.class, v::utxo);
  }

  @Test
  void headerFollowsTheAvailabilityTheFixtureDeclares() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 2);
    try (LedgerView v = l.atTip()) {
      if (f.headerAvailable()) {
        assertEquals(f.pointAt(2).slot(), v.header().lastFoldedSlot());
      } else {
        // M3: a point-keyed history lookup, unavailable on --peers in L0.
        assertThrows(LiveLedger.StateUnavailable.class, v::header);
      }
    }
  }

  @Test
  void viewsAnswerAtPastPointsAndAtTheTip() {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 6);
    for (long s = 0; s <= 6; s++) {
      Optional<LedgerView> v = l.viewAt(f.pointAt(s));
      assertTrue(v.isPresent(), "slot " + s);
      try (LedgerView view = v.get()) {
        assertAllComponentsAt(f, view);
        assertArrayEquals(view.digest(), digestAt(f, l, s), "digest is a function of the point");
      }
    }
  }

  private static byte[] digestAt(Fixture f, LiveLedger l, long slot) {
    try (LedgerView v = l.viewAt(f.pointAt(slot)).orElseThrow()) {
      return v.digest();
    }
  }

  // ---- M1: the tip reads take no ordering lock ----

  @Test
  void tipAndAtTipDoNotWaitForTheWriter() throws Exception {
    Fixture f = fixture(K);
    LiveLedger l = f.ledger();
    applyThrough(f, l, 0, 2);
    f.underWriterLock(
        () -> {
          CompletableFuture<Void> reads =
              CompletableFuture.runAsync(
                  () -> {
                    assertEquals(f.pointAt(2), l.tip().point());
                    try (LedgerView v = l.atTip()) {
                      assertEquals(f.pointAt(2), v.point());
                    }
                  });
          try {
            reads.get(3, TimeUnit.SECONDS);
          } catch (TimeoutException e) {
            fail("tip()/atTip() blocked behind the writer's ordering lock (M1)");
          } catch (InterruptedException | ExecutionException e) {
            throw new AssertionError(e);
          }
          return null;
        });
  }

  // ---- B5: a view is point-consistent while another thread applies and rolls back ----

  /**
   * One writer thread applies four blocks, then rolls two back, without pause. Two reader threads
   * take a view ({@code atTip} or {@code viewAt} of a recent point), wait until the writer has
   * moved on at least one more step, then read every component. All of them must answer for the
   * view's own point.
   */
  @Test
  void concurrentViewsAnswerForTheirPointWhileTheWriterMoves() throws Exception {
    final Fixture f = fixture(K);
    final LiveLedger l = f.ledger();
    final AtomicBoolean stop = new AtomicBoolean();
    final AtomicLong writerSteps = new AtomicLong();
    final AtomicReference<Throwable> failure = new AtomicReference<>();

    Thread writer =
        new Thread(
            () -> {
              try {
                long slot = 0;
                while (!stop.get()) {
                  for (int i = 0; i < 4 && !stop.get(); i++) {
                    l.apply(f.blockAt(++slot));
                    writerSteps.incrementAndGet();
                  }
                  if (stop.get()) {
                    break;
                  }
                  slot -= 2;
                  l.rollbackTo(f.pointAt(slot));
                  writerSteps.incrementAndGet();
                }
              } catch (Throwable t) {
                failure.compareAndSet(null, t);
              }
            },
            "contract-writer");
    writer.setDaemon(true);

    final int iterations = 200;
    List<Thread> readers = new ArrayList<>();
    for (int r = 0; r < 2; r++) {
      final int id = r;
      Thread t =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < iterations && failure.get() == null; i++) {
                    LedgerView v = captureView(f, l, id + i);
                    if (v == null) {
                      continue;
                    }
                    try (v) {
                      long seen = writerSteps.get();
                      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                      while (writerSteps.get() == seen && failure.get() == null) {
                        if (System.nanoTime() > deadline) {
                          throw new AssertionError("the writer stalled");
                        }
                        Thread.onSpinWait();
                      }
                      assertAllComponentsAt(f, v);
                    }
                  }
                } catch (Throwable e) {
                  failure.compareAndSet(null, e);
                }
              },
              "contract-reader-" + r);
      t.setDaemon(true);
      readers.add(t);
    }

    writer.start();
    readers.forEach(Thread::start);
    for (Thread t : readers) {
      t.join(TimeUnit.SECONDS.toMillis(60));
    }
    stop.set(true);
    writer.join(TimeUnit.SECONDS.toMillis(10));
    Throwable t = failure.get();
    if (t instanceof AssertionError ae) {
      throw ae;
    }
    if (t != null) {
      throw new AssertionError("a contract thread failed", t);
    }
    assertFalse(writer.isAlive(), "the writer must finish");
  }

  /** A view at the tip or at a recent retained point; null when that point was just evicted. */
  private static LedgerView captureView(Fixture f, LiveLedger l, int salt) {
    if (salt % 2 == 0) {
      return l.atTip();
    }
    return f.viewAtRecent(l, salt);
  }

  private static void assertAllComponentsAt(Fixture f, LedgerView v) {
    long slot = v.point().slot();
    List<Long> slots = f.componentSlots(v);
    assertTrue(slots.size() >= 2, "a fixture reports at least the header and the UTxO handle");
    for (int i = 0; i < slots.size(); i++) {
      assertEquals(
          slot,
          slots.get(i).longValue(),
          "component " + i + " answers for another point: " + slots);
    }
  }
}
