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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ChainDB glue: recent blocks live in a volatile, rollback-able fragment; blocks more than
 * {@code k} deep settle into the ImmutableDb. The unified read API (tip / get / next /
 * findIntersect) spans both stores so the relay sees one chain.
 */
final class ChainDbTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void extendsAndReportsTip(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      assertTrue(db.tip().isEmpty());
      db.addBlock(block(0));
      db.addBlock(block(1));
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertEquals(2, db.size());
    }
  }

  @Test
  void rejectsABlockThatDoesNotLinkToTheTip(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      db.addBlock(block(0));
      // a block whose prevHash isn't the current tip is not a valid extension
      ChainDb.Block forked =
          new ChainDb.Block(1, 100, hash(1), hash(99), new byte[] {101}, new byte[] {1});
      assertFalse(db.addBlock(forked), "non-linking block must be rejected");
      assertEquals(0, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void rejectsALinkingChildAtTheSameOrEarlierSlot(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      ChainDb.Block parent =
          new ChainDb.Block(1, 100, hash(1), new byte[0], new byte[] {101}, new byte[] {1});
      assertTrue(db.addBlock(parent));

      ChainDb.Block sameSlot =
          new ChainDb.Block(2, 100, hash(2), hash(1), new byte[] {102}, new byte[] {2});
      ChainDb.Block earlierSlot =
          new ChainDb.Block(2, 99, hash(3), hash(1), new byte[] {103}, new byte[] {3});

      assertFalse(db.addBlock(sameSlot), "a child must not share its parent's slot");
      assertFalse(db.addBlock(earlierSlot), "a child must not precede its parent's slot");
      assertArrayEquals(
          hash(1), db.tip().orElseThrow().hash(), "the rejected child changes nothing");
    }
  }

  @Test
  void acceptsALinkingChildAtTheNextSlot(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      ChainDb.Block parent =
          new ChainDb.Block(1, 100, hash(1), new byte[0], new byte[] {101}, new byte[] {1});
      assertTrue(db.addBlock(parent));
      ChainDb.Block later =
          new ChainDb.Block(2, 101, hash(2), hash(1), new byte[] {102}, new byte[] {2});

      assertTrue(db.addBlock(later));
      assertEquals(101, db.tip().orElseThrow().slotNo());
    }
  }

  @Test
  void settlesBlocksDeeperThanK(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // k = 2: the last two blocks (3,4) stay volatile; 0,1,2 settle ASYNC — wait for the settler.
      db.awaitSettled();
      assertEquals(2, db.immutable().tip().orElseThrow().blockNo());
      assertEquals(5, db.size(), "size spans both stores");
      assertEquals(4, db.tip().orElseThrow().blockNo());
      // a settled block is still readable through the unified view
      assertArrayEquals(hash(0), db.get(hash(0)).orElseThrow().hash());
    }
  }

  @Test
  void readsAndStreamsAcrossTheVolatileImmutableBoundary(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // next() crosses from the settled chain (2) into the volatile fragment (3)
      assertEquals(0, db.next(null).orElseThrow().blockNo());
      assertEquals(3, db.next(hash(2)).orElseThrow().blockNo());
      assertEquals(4, db.next(hash(3)).orElseThrow().blockNo());
      assertTrue(db.next(hash(4)).isEmpty());
      // findIntersect picks the latest shared hash regardless of which store holds it
      assertArrayEquals(hash(4), db.findIntersect(List.of(hash(1), hash(4))).orElseThrow());
    }
  }

  @Test
  void rollsBackWithinTheVolatileFragment(@TempDir Path dir) {
    try (ChainDb db = open(dir, 3)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // settled: 0,1 (k=3 keeps 2,3,4 volatile). Roll back to block 2.
      assertTrue(db.rollbackTo(hash(2)));
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertEquals(3, db.size());
      assertTrue(db.get(hash(3)).isEmpty(), "rolled-back blocks are gone");
      // we can re-extend from the rolled-back tip
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  3, 333, hash(33), hash(2), new byte[] {(byte) 133}, new byte[] {33})));
      assertArrayEquals(hash(33), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void refusesToRollBackIntoTheSettledChain(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // Block 1 is >k deep (depth 3 from tip 4) — rolling there is refused on DEPTH alone, with no
      // need to wait for the async settle: a >k-deep block is logically immutable, settled or not.
      assertFalse(db.rollbackTo(hash(1)), "cannot roll back into the settled chain");
      assertEquals(4, db.tip().orElseThrow().blockNo(), "tip unchanged after a refused rollback");
    }
  }

  @Test
  void rollbackWithEmptyVolatileFragment(@TempDir Path dir) {
    try (ChainDb db = open(dir, 1)) {
      db.addBlock(block(0)); // block 0 settles immediately (k=1)
      // The volatile fragment is empty, and we try to roll back to an unknown hash.
      assertFalse(db.rollbackTo(hash(99)), "unknown hash with empty volatile fails");
      // The settled tip is still intact.
      assertEquals(0, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void rollbackToUnknownHash(@TempDir Path dir) {
    try (ChainDb db = open(dir, 3)) {
      db.addBlock(block(0));
      db.addBlock(block(1));
      // hash(99) is neither in volatile nor settled.
      assertFalse(db.rollbackTo(hash(99)));
      assertEquals(1, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void rollbackToSettledTipClearsVolatile(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 4; i++) {
        db.addBlock(block(i));
      }
      db.awaitSettled(); // quiesce so hash(1) is the durable tip (exercises the settled-tip path)
      // Volatile: 2,3 (k=2, blocks 0,1 settled). Roll back to hash(1), which is the settled tip.
      assertTrue(db.rollbackTo(hash(1)), "rollback to settled tip clears volatile");
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertEquals(2, db.size()); // only settled blocks 0,1
    }
  }

  @Test
  void addBlockTimedSplitsTheStagesAndShowsAMonitorWait(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 5)) {
      long[] out = new long[ChainDb.TIMED_LEN];
      long t0 = System.nanoTime();
      assertTrue(db.addBlockTimed(block(0), out));
      long total = System.nanoTime() - t0;
      for (long v : out) {
        assertTrue(v >= 0, "components are non-negative");
      }
      assertTrue(out[0] + out[1] + out[2] <= total, "components sum to at most the total");
      assertEquals(0, db.tip().orElseThrow().blockNo());

      // Another thread holds the monitor ~200 ms: the wait lands in the monitor component.
      java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                synchronized (db) {
                  held.countDown();
                  try {
                    Thread.sleep(200);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
              });
      holder.start();
      assertTrue(held.await(5, java.util.concurrent.TimeUnit.SECONDS));
      t0 = System.nanoTime();
      assertTrue(db.addBlockTimed(block(1), out));
      total = System.nanoTime() - t0;
      holder.join();
      assertTrue(out[ChainDb.TIMED_MONITOR] >= 100_000_000L, "monitor wait: " + out[1]);
      assertTrue(out[0] + out[1] + out[2] <= total);
      assertTrue(out[ChainDb.TIMED_LOCKED] < out[ChainDb.TIMED_MONITOR]);
    }
  }

  @Test
  void concurrentAppendAndRead(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 5)) {
      int n = 100;
      java.util.concurrent.atomic.AtomicBoolean done =
          new java.util.concurrent.atomic.AtomicBoolean(false);
      java.util.concurrent.atomic.AtomicReference<Throwable> failure =
          new java.util.concurrent.atomic.AtomicReference<>();

      // Writer thread appends blocks.
      Thread writer =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < n; i++) {
                    db.addBlock(block(i));
                  }
                } catch (Throwable e) {
                  failure.set(e);
                } finally {
                  done.set(true);
                }
              });
      writer.start();

      // Reader threads continuously read the tip while appending.
      Thread[] readers = new Thread[3];
      for (int r = 0; r < readers.length; r++) {
        readers[r] =
            new Thread(
                () -> {
                  try {
                    while (!done.get()) {
                      db.tip()
                          .ifPresent(
                              tip -> {
                                // Verify the block can be read back by hash.
                                assertTrue(
                                    db.get(tip.hash()).isPresent(), "tip must be readable by hash");
                              });
                    }
                  } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                  }
                });
        readers[r].start();
      }

      writer.join();
      for (Thread reader : readers) {
        reader.join();
      }

      if (failure.get() != null) {
        throw new AssertionError("concurrent access failed", failure.get());
      }

      assertEquals(n, db.size());
      assertEquals(n - 1, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void tipVersionBumpsOnAppendAndAwaitTipChangeWakesPromptly(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 4)) {
      long v0 = db.tipVersion();
      db.addBlock(block(0));
      assertNotEquals(v0, db.tipVersion(), "addBlock must bump the tip version");
      long v1 = db.tipVersion();

      // A waiter parks on the tip-change event; it must stay blocked until the chain actually
      // grows,
      // then wake on the very next append (event-driven, not a poll tick).
      var woke = new java.util.concurrent.CompletableFuture<Long>();
      Thread waiter =
          Thread.ofVirtual()
              .start(
                  () -> {
                    db.awaitTipChange(v1, java.time.Duration.ofSeconds(5));
                    woke.complete(db.tipVersion());
                  });
      Thread.sleep(50);
      assertFalse(woke.isDone(), "must still be blocked before the chain grows");

      db.addBlock(block(1));
      assertEquals(
          v1 + 1,
          woke.get(2, java.util.concurrent.TimeUnit.SECONDS),
          "the waiter wakes on the new tip");
      waiter.join();
    }
  }

  @Test
  void awaitTipChangeReturnsOnTimeoutWhenIdle(@TempDir Path dir) {
    try (ChainDb db = open(dir, 4)) {
      db.addBlock(block(0));
      long v = db.tipVersion();
      long startNanos = System.nanoTime();
      db.awaitTipChange(v, java.time.Duration.ofMillis(120)); // nothing else appended → times out
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
      assertTrue(elapsedMs >= 100, "must block ~the timeout, got " + elapsedMs + "ms");
      assertEquals(v, db.tipVersion(), "an idle wait leaves the version unchanged");
    }
  }

  @Test
  void closeReleasesAParkedWaiter(@TempDir Path dir) throws Exception {
    ChainDb db = open(dir, 4);
    db.addBlock(block(0));
    long v = db.tipVersion();
    var returned = new java.util.concurrent.CompletableFuture<Boolean>();
    Thread waiter =
        Thread.ofVirtual()
            .start(
                () -> {
                  db.awaitTipChange(v, java.time.Duration.ofSeconds(10));
                  returned.complete(true);
                });
    Thread.sleep(50);
    assertFalse(returned.isDone(), "blocked until close");
    db.close();
    assertTrue(
        returned.get(2, java.util.concurrent.TimeUnit.SECONDS), "close must release the waiter");
    waiter.join();
  }

  // ---- #67: multi-point findIntersect checkpoints (recover an off-chain tip) -------------------

  private static List<Long> blockNos(List<ImmutableDb.StoredBlock> blocks) {
    return blocks.stream().map(ImmutableDb.StoredBlock::blockNo).toList();
  }

  @Test
  void recentCheckpointsAreExponentiallySpacedNewestFirst(@TempDir Path dir) {
    try (ChainDb db = open(dir, 100)) { // k=100 keeps the whole chain volatile
      for (int n = 0; n <= 20; n++) {
        db.addBlock(block(n));
      }
      // From tip blockNo 20, offsets 0,1,2,4,8,16 ⇒ 20,19,18,16,12,4 (offset 32 underflows ⇒ stop).
      assertEquals(
          List.of(20L, 19L, 18L, 16L, 12L, 4L),
          blockNos(db.recentCheckpoints(8)),
          "tip first, then ancestors at 1,2,4,8,16 back");
    }
  }

  @Test
  void recentCheckpointsSpanTheSettleBoundary(@TempDir Path dir) {
    try (ChainDb db = open(dir, 3)) { // k=3: only the last 3 stay volatile, 0..7 settle
      for (int n = 0; n <= 10; n++) {
        db.addBlock(block(n));
      }
      // offsets 0,1,2,4,8 ⇒ 10,9,8,6,2 — 6 and 2 are SETTLED yet still reachable for the intersect.
      assertEquals(
          List.of(10L, 9L, 8L, 6L, 2L),
          blockNos(db.recentCheckpoints(8)),
          "checkpoints reach across the volatile/immutable boundary");
    }
  }

  @Test
  void recentCheckpointsRespectMaxAndEmptyChain(@TempDir Path dir) {
    try (ChainDb db = open(dir, 100)) {
      assertTrue(db.recentCheckpoints(8).isEmpty(), "empty chain ⇒ no checkpoints");
      assertTrue(db.recentCheckpoints(0).isEmpty(), "max 0 ⇒ no checkpoints");
      for (int n = 0; n <= 20; n++) {
        db.addBlock(block(n));
      }
      assertEquals(
          List.of(20L, 19L, 18L), blockNos(db.recentCheckpoints(3)), "respects max=3 (the newest)");
    }
  }

  // ---- retention accessors + prune delegation (ADR-0020) ---------------------------------------

  @Test
  void holdsGenesisAndFirstSlotAcrossTheBoundary(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      assertFalse(db.holdsGenesis(), "an empty chain does not hold genesis");
      assertTrue(db.firstSlot().isEmpty());
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i)); // 0,1,2 settle; 3,4 volatile
      }
      assertTrue(db.holdsGenesis(), "chain rooted at block 0");
      assertEquals(java.util.OptionalLong.of(0), db.firstSlot(), "block 0 sits at slot 0");
    }
  }

  @Test
  void doesNotHoldGenesisWhenRootedAboveBlockZero(@TempDir Path dir) {
    try (ChainDb db = open(dir, 5)) {
      assertTrue(
          db.addBlock(
              new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10})));
      assertFalse(db.holdsGenesis(), "volatile-only chain rooted at block 10");
      assertEquals(java.util.OptionalLong.of(1000), db.firstSlot());
    }
  }

  @Test
  void pruneBelowDelegatesToTheSettledStore(@TempDir Path dir) {
    // k=1 settles everything but the tip into the immutable store; a tiny seal makes each block its
    // own segment, so a horizon above the settled slots prunes them.
    try (ChainDb db =
        new ChainDb(new ImmutableDb(dir.resolve("immutable"), new SealPolicy(40, 0, 0)), 1)) {
      for (int i = 0; i < 6; i++) {
        db.addBlock(block(i)); // slots 0..500; 0..4 settle, 5 volatile
      }
      db.awaitSettled(); // pruning touches only the settled store — wait for 0..4 to settle
      assertEquals(3, db.pruneBelow(300), "settled blocks with slot < 300 (0,1,2) are dropped");
      assertTrue(db.get(hash(0)).isEmpty());
      assertTrue(db.get(hash(5)).isPresent(), "the tip is retained");
    }
  }

  @Test
  void deepReanchorInterruptedWhileSettleInFlightRefusesAndUnpausesSettler(@TempDir Path dir) {
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(10),
        () -> {
          var settleStarted = new java.util.concurrent.CountDownLatch(1);
          var releaseSettle = new java.util.concurrent.CountDownLatch(1);
          ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
          ChainDb.SettleAppender latchedAppender =
              (bn, sn, h, hd, b) -> {
                if (bn == 0) {
                  settleStarted.countDown();
                  try {
                    releaseSettle.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                immutable.append(bn, sn, h, hd, b, false);
              };
          try (ChainDb db = new ChainDb(immutable, 1, latchedAppender)) {
            try {
              db.addBlock(block(0));
              db.addBlock(block(1)); // triggers settle of block 0
              settleStarted.await();

              var enteredReanchor = new java.util.concurrent.CountDownLatch(1);
              var outcome = new java.util.concurrent.atomic.AtomicBoolean(true);
              var interruptPreserved = new java.util.concurrent.atomic.AtomicBoolean(false);
              Thread reanchorThread =
                  new Thread(
                      () -> {
                        enteredReanchor.countDown();
                        outcome.set(db.rollbackTo(hash(0), true));
                        interruptPreserved.set(Thread.currentThread().isInterrupted());
                      });
              reanchorThread.start();
              enteredReanchor.await();
              while (reanchorThread.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
              }
              reanchorThread.interrupt();
              reanchorThread.join();
              assertFalse(
                  outcome.get(),
                  "deep rollback interrupted while settle is in flight must refuse without"
                      + " mutating");
              assertTrue(interruptPreserved.get(), "interrupt status must be preserved");
              assertEquals(
                  1L,
                  db.tip().orElseThrow().blockNo(),
                  "refused deep rollback must leave the volatile tip untouched");

              releaseSettle.countDown();
              db.addBlock(block(2));
              db.awaitSettled();
              assertEquals(
                  1L,
                  db.immutable().tip().orElseThrow().blockNo(),
                  "subsequent settlements must proceed after refused beginDeepReanchor");
            } finally {
              releaseSettle.countDown();
            }
          }
        });
  }

  @Test
  void deepReanchorClosedWhileSettleInFlightOrAfterCloseRefusesWithoutMutating(@TempDir Path dir) {
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(10),
        () -> {
          var settleStarted = new java.util.concurrent.CountDownLatch(1);
          var releaseSettle = new java.util.concurrent.CountDownLatch(1);
          ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
          ChainDb.SettleAppender latchedAppender =
              (bn, sn, h, hd, b) -> {
                if (bn == 0) {
                  settleStarted.countDown();
                  try {
                    releaseSettle.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                immutable.append(bn, sn, h, hd, b, false);
              };
          ChainDb db = new ChainDb(immutable, 1, latchedAppender);
          try {
            db.addBlock(block(0));
            db.addBlock(block(1));
            settleStarted.await();

            var enteredReanchor = new java.util.concurrent.CountDownLatch(1);
            var outcome = new java.util.concurrent.atomic.AtomicBoolean(true);
            Thread reanchorThread =
                new Thread(
                    () -> {
                      enteredReanchor.countDown();
                      outcome.set(db.rollbackTo(hash(0), true));
                    });
            reanchorThread.start();
            enteredReanchor.await();
            while (reanchorThread.getState() != Thread.State.WAITING) {
              Thread.onSpinWait();
            }

            Thread closeThread = new Thread(db::close);
            closeThread.start();
            reanchorThread.join();
            releaseSettle.countDown();
            closeThread.join();
            assertFalse(
                outcome.get(),
                "deep rollback woken by close while settle is in flight must refuse");

            // Calling deep rollback / switchToFork after close (with no settle in flight) must also
            // refuse without mutating or reopening a segment channel.
            assertFalse(
                db.rollbackTo(hash(0), true), "deep rollback on closed ChainDb must refuse");
            assertFalse(
                db.switchToFork(hash(0), java.util.List.of(block(1)), true),
                "deep switchToFork on closed ChainDb must refuse");
            assertEquals(
                0L,
                immutable.heldSegmentDescriptorCountForTest(),
                "refused deep re-anchor on closed ChainDb must not reopen a segment channel");
          } finally {
            releaseSettle.countDown();
            db.close();
          }
        });
  }

  /**
   * L1 (round-9 review): the Origin branch of {@code rollbackToLocked} omitted the {@code k} depth
   * bound its fragment and settled-tip siblings apply. Past {@code k}, an origin rollback is
   * refused like any other — defence in depth (callers check first today); a trusted deep
   * rollback still clears.
   *
   * <p>The appender always fails, so nothing ever settles however deep the fragment grows: the
   * origin branch is the one judged, deterministically (the production settler is event-driven
   * and would otherwise settle the fragment out from under the test).
   */
  @Test
  void originRollbackPastKIsRefused(@TempDir Path dir) {
    ChainDb.SettleAppender neverSettles =
        (bn, sn, h, hd, b) -> {
          throw new RuntimeException("test: nothing settles");
        };
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            3,
            neverSettles,
            new ChainExtension.Parent(-1, -1, new byte[0]));
    try {
      for (int n = 0; n <= 4; n++) {
        assertTrue(db.addBlock(block(n)), "block " + n + " extends");
      }
      assertTrue(
          db.settledTip().isEmpty(), "nothing settled yet: the origin branch is the one judged");
      // Depth measured from block -1 is 5 > k=3.
      assertFalse(db.rollbackTo(new byte[0]), "an origin rollback past k is refused");
      assertEquals(4, db.tip().orElseThrow().blockNo(), "the chain is untouched");
      assertTrue(
          db.rollbackTo(new byte[0], true), "a trusted deep rollback still clears to origin");
      assertTrue(db.tip().isEmpty(), "the fragment is cleared back to genesis");
    } finally {
      // The failing appender also fails the close drain (recorded, then rethrown): absorb it.
      try {
        db.close();
      } catch (RuntimeException expected) {
        assertEquals("test: nothing settles", expected.getMessage());
      }
    }
  }

  /**
   * CN193: an already-stored block is ALREADY_PRESENT, a genuinely unlinked one REJECTED; the
   * boolean {@code addBlock} stays false for both (nothing changes), and a fresh block is ADDED.
   */
  @Test
  void cn193_addBlockOutcomeDistinguishesDuplicateFromUnlinked(@TempDir Path dir) {
    try (ChainDb db = open(dir, 5)) {
      assertEquals(ChainDb.AddOutcome.ADDED, db.addBlockOutcome(block(0))); // (+)
      assertEquals(ChainDb.AddOutcome.ADDED, db.addBlockOutcome(block(1)));
      assertEquals(ChainDb.AddOutcome.ALREADY_PRESENT, db.addBlockOutcome(block(1))); // (-)
      assertEquals(ChainDb.AddOutcome.ALREADY_PRESENT, db.addBlockOutcome(block(0)));
      assertFalse(db.addBlock(block(1)), "addBlock stays false for a duplicate");
      ChainDb.Block unlinked =
          new ChainDb.Block(2, 200, hash(2), hash(99), new byte[] {102}, new byte[] {2});
      assertEquals(ChainDb.AddOutcome.REJECTED, db.addBlockOutcome(unlinked));
      assertEquals(1, db.tip().orElseThrow().blockNo(), "tip unchanged by both refusals");
    }
  }

  /** AD144: a negative k is refused; a huge k does not overflow the settle-backlog valve. */
  @Test
  void ad144_kIsValidatedAndTheBacklogValveDoesNotOverflow(@TempDir Path dir) {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> open(dir.resolve("neg"), -1)); // (-)
    try (ChainDb db = open(dir.resolve("big"), Integer.MAX_VALUE)) { // regression: k+4096 wrapped
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
          java.time.Duration.ofSeconds(20),
          () -> {
            assertTrue(db.addBlock(block(0))); // (+) would park forever before the fix
            assertTrue(db.addBlock(block(1)));
          });
    }
    try (ChainDb db = open(dir.resolve("zero"), 0)) {
      assertTrue(db.addBlock(block(0)));
    }
  }
}
