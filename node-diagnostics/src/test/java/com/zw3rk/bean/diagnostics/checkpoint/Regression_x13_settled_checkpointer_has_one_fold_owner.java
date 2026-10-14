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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X13: the settled ledger checkpointer has one owner of its fold at a time.
 *
 * <p>The node drives {@link SettledLedgerCheckpointer#advance} from two threads: the 60 s {@code
 * overlay-checkpoint} loop and the {@code node-shutdown} hook. A stop that arrived while a periodic
 * pass was folding put the second thread into the same settled σ + governance pair: both walked
 * from the same cursor, so the pair was told one block twice, and the cursor of the slower pass
 * moved back behind the faster one.
 *
 * <p>The rule the settled pair keeps: a ledger state is the fold of the chain, each block applied
 * once to the state its predecessor left. cardano-ledger {@code a8202cd7f3} {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:127-128} ({@code applyBlock} maps
 * the given {@code NewEpochState} and the block to the next one) and {@code :173-176} (a
 * re-application is valid only against the same state the block was applied to before); the same in
 * cardano-ledger-conway-1.22.1.0, {@code :80-81} and {@code :158-161}.
 *
 * <p>The overlap is deterministic, without sleeps: a gate around the settled pair (the existing
 * certified-closure seam) holds the periodic pass inside one block's fold until the stop has either
 * entered the fold as well (the defect) or is parked inside the checkpointer waiting for it.
 *
 * <p>The shutdown hook's pass ({@link SettledLedgerCheckpointer#advanceAtShutdown}) waits for a
 * running pass and then writes the final checkpoint; a running pass that outlasts the bound leaves
 * the stop to go on with a WARNING and without a fold of its own.
 */
final class Regression_x13_settled_checkpointer_has_one_fold_owner {

  /** Block 1 of the fixture chain: the periodic pass is held inside its fold. */
  private static final long HOLD_SLOT = 102;

  /** The trackers' seed: the unstored snapshot base just below block 0. */
  private static final LedgerPoint SEED = new LedgerPoint(100, hashFor(0));

  private static final long WAIT_MINUTES = 2;

  /** The defect: a stop mid-pass folds the settled pair alongside the periodic pass. */
  @Test
  void aStopThatArrivesMidPassDoesNotFoldTheSettledPairAlongsideTheRunningPass(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = chain(dir.resolve("chain"))) {
      StoredBlock settled = db.settledTip().orElseThrow();
      writeEta(dir, settled.slotNo(), settled.hash());
      Gate gate = new Gate(HOLD_SLOT);
      SettledLedgerCheckpointer ck = checkpointer(dir, gate);

      Pass periodic = Pass.start("overlay-checkpoint", () -> ck.advance(db));
      gate.awaitHeld();
      Pass stop = Pass.start("node-shutdown", () -> ck.advance(db));
      gate.awaitInsideOrParked(stop.thread);
      gate.release();
      periodic.join();
      stop.join();

      assertEquals(1, gate.maxFolding(), "two threads were inside the settled fold at once");
      assertEquals(
          Map.of(101L, 1, 102L, 1, 103L, 1),
          gate.foldsBySlot(),
          "each settled block is told to the settled pair exactly once");
      assertEquals(Optional.of(103L), checkpointSlot(dir), "the bundle covers the settled tip");
    }
  }

  /** The valid neighbour: passes that do not overlap behave as before. */
  @Test
  void passesOneAfterTheOtherFoldEachSettledBlockOnceAndWriteAtTheSettledTip(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = chain(dir.resolve("chain"))) {
      StoredBlock settled = db.settledTip().orElseThrow();
      writeEta(dir, settled.slotNo(), settled.hash());
      Gate gate = new Gate(Long.MIN_VALUE); // never holds
      SettledLedgerCheckpointer ck = checkpointer(dir, gate);

      assertEquals(
          Optional.of(103L),
          Pass.start("overlay-checkpoint", () -> ck.advance(db)).join(),
          "the periodic pass folds to the settled tip and writes there");
      assertEquals(
          Optional.empty(),
          Pass.start("node-shutdown", () -> ck.advance(db)).join(),
          "nothing new settled: the stop's pass has nothing to write");

      settleOneMore(db);
      StoredBlock next = db.settledTip().orElseThrow();
      writeEta(dir, next.slotNo(), next.hash());
      assertEquals(Optional.of(104L), ck.advance(db), "the next pass folds only the new block");

      assertEquals(1, gate.maxFolding());
      assertEquals(Map.of(101L, 1, 102L, 1, 103L, 1, 104L, 1), gate.foldsBySlot());
      assertEquals(Optional.of(104L), checkpointSlot(dir));
    }
  }

  /** The shutdown pass waits for the running pass, then writes the final checkpoint itself. */
  @Test
  void theShutdownPassWaitsForTheRunningPassAndThenWritesTheFinalCheckpoint(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = chain(dir.resolve("chain"))) {
      StoredBlock settled = db.settledTip().orElseThrow();
      writeEta(dir, settled.slotNo(), settled.hash());
      Gate gate = new Gate(HOLD_SLOT);
      SettledLedgerCheckpointer ck = checkpointer(dir, gate);

      Pass periodic = Pass.start("overlay-checkpoint", () -> ck.advance(db));
      gate.awaitHeld();
      Pass stop =
          Pass.start(
              "node-shutdown", () -> ck.advanceAtShutdown(db, Duration.ofMinutes(WAIT_MINUTES)));
      gate.awaitInsideOrParked(stop.thread);
      // While both wait, block 3 settles and the η checkpoint moves to it: the running pass, bound
      // to the settled tip it read (block 2), no longer aligns with η; the stop's pass does.
      settleOneMore(db);
      StoredBlock next = db.settledTip().orElseThrow();
      writeEta(dir, next.slotNo(), next.hash());
      gate.release();

      assertEquals(Optional.empty(), periodic.join(), "the running pass no longer aligns with η");
      assertEquals(Optional.of(104L), stop.join(), "the stop writes the final checkpoint after it");
      assertEquals(1, gate.maxFolding(), "two threads were inside the settled fold at once");
      assertEquals(Map.of(101L, 1, 102L, 1, 103L, 1, 104L, 1), gate.foldsBySlot());
      assertEquals(Optional.of(104L), checkpointSlot(dir));
    }
  }

  /** A running pass that outlasts the bound does not hang the stop, and the stop folds nothing. */
  @Test
  void aRunningPassThatOutlastsTheBoundLetsTheStopGoOnWithoutTheFinalCheckpoint(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = chain(dir.resolve("chain"))) {
      StoredBlock settled = db.settledTip().orElseThrow();
      writeEta(dir, settled.slotNo(), settled.hash());
      Gate gate = new Gate(HOLD_SLOT);
      SettledLedgerCheckpointer ck = checkpointer(dir, gate);

      Pass periodic = Pass.start("overlay-checkpoint", () -> ck.advance(db));
      gate.awaitHeld();
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      PrintStream savedErr = System.err;
      Optional<Long> stop;
      try {
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        stop = ck.advanceAtShutdown(db, Duration.ofMillis(50));
      } finally {
        System.setErr(savedErr);
      }

      assertEquals(Optional.empty(), stop, "the stop gives up the final checkpoint");
      String log = err.toString(StandardCharsets.UTF_8);
      assertTrue(log.contains("final settled checkpoint skipped"), log);
      assertFalse(gate.entered(Thread.currentThread()), "the stop never entered the fold");
      assertEquals(Optional.empty(), checkpointSlot(dir), "the stop wrote nothing");

      gate.release();
      assertEquals(Optional.of(103L), periodic.join(), "the running pass still finishes");
      assertEquals(1, gate.maxFolding());
      assertEquals(Map.of(101L, 1, 102L, 1, 103L, 1), gate.foldsBySlot());
    }
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static SettledLedgerCheckpointer checkpointer(Path dir, Gate gate) {
    return new SettledLedgerCheckpointer(
        seededTracker(), trackedGov(), dir, SEED, null, gate.seam());
  }

  private static Optional<Long> checkpointSlot(Path dir) {
    return LedgerCheckpointStore.load(dir).map(c -> c.settledPoint().slotNo());
  }

  /** One checkpointer pass on its own platform thread, named as the node's caller is. */
  private static final class Pass {
    final Thread thread;
    private final AtomicReference<Optional<Long>> result = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private Pass(String name, Supplier<Optional<Long>> body) {
      this.thread =
          Thread.ofPlatform()
              .name(name)
              .unstarted(
                  () -> {
                    try {
                      result.set(body.get());
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });
    }

    static Pass start(String name, Supplier<Optional<Long>> body) {
      Pass p = new Pass(name, body);
      p.thread.start();
      return p;
    }

    Optional<Long> join() throws InterruptedException {
      thread.join(TimeUnit.MINUTES.toMillis(WAIT_MINUTES));
      assertFalse(thread.isAlive(), thread.getName() + " did not finish");
      if (failure.get() != null) {
        throw new AssertionError(thread.getName() + " failed", failure.get());
      }
      return result.get();
    }
  }

  /**
   * Wraps the settled pair: counts how many threads are inside a block's fold at once and how often
   * each settled block reaches the pair, and holds the first pass that reaches {@code holdSlot}
   * until {@link #release}.
   */
  private static final class Gate {
    private final long holdSlot;
    private final AtomicBoolean holdTaken = new AtomicBoolean();
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicInteger folding = new AtomicInteger();
    private final AtomicInteger maxFolding = new AtomicInteger();
    private final Map<Long, Integer> foldsBySlot = new ConcurrentHashMap<>();
    private final Set<Thread> entered = ConcurrentHashMap.newKeySet();

    Gate(long holdSlot) {
      this.holdSlot = holdSlot;
    }

    UnaryOperator<BlockSink> seam() {
      return pair ->
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              fold(point, () -> pair.applyBlock(point, rawBlock));
            }

            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxs) {
              fold(point, () -> pair.applyBlock(point, rawBlock, ebTxs));
            }

            @Override
            public void applyCertifiedBlock(
                LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
              fold(point, () -> pair.applyCertifiedBlock(point, rawBlock, certifiedClosure));
            }

            @Override
            public void rollbackTo(LedgerPoint point) {
              pair.rollbackTo(point);
            }
          };
    }

    private void fold(LedgerPoint point, Runnable body) {
      entered.add(Thread.currentThread());
      maxFolding.accumulateAndGet(folding.incrementAndGet(), Math::max);
      try {
        if (point.slot() == holdSlot && holdTaken.compareAndSet(false, true)) {
          held.countDown();
          await(released, "the held pass was never released");
        }
        foldsBySlot.merge(point.slot(), 1, Integer::sum);
        body.run();
      } finally {
        folding.decrementAndGet();
      }
    }

    void awaitHeld() {
      await(held, "the periodic pass never reached the held block");
    }

    void release() {
      released.countDown();
    }

    /**
     * Returns once {@code t} has entered the settled fold or is parked inside the checkpointer (a
     * thread state, read in a bounded poll: no sleep decides the order).
     */
    void awaitInsideOrParked(Thread t) {
      long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(WAIT_MINUTES);
      while (!entered.contains(t) && !parkedInCheckpointer(t) && t.isAlive()) {
        if (System.nanoTime() - deadline > 0) {
          fail(t.getName() + " neither entered the fold nor waited for it");
        }
        Thread.yield();
      }
    }

    boolean entered(Thread t) {
      return entered.contains(t);
    }

    int maxFolding() {
      return maxFolding.get();
    }

    Map<Long, Integer> foldsBySlot() {
      return new TreeMap<>(foldsBySlot);
    }

    private static void await(CountDownLatch latch, String why) {
      try {
        if (!latch.await(WAIT_MINUTES, TimeUnit.MINUTES)) {
          throw new AssertionError(why);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(why, e);
      }
    }
  }

  /** {@code t} is parked, and the first frame outside the JDK is the checkpointer's own. */
  private static boolean parkedInCheckpointer(Thread t) {
    Thread.State state = t.getState();
    if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
      return false;
    }
    for (StackTraceElement frame : t.getStackTrace()) {
      String owner = frame.getClassName();
      if (owner.startsWith("java.") || owner.startsWith("jdk.") || owner.startsWith("sun.")) {
        continue;
      }
      return owner.equals(SettledLedgerCheckpointer.class.getName());
    }
    return false;
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────

  /** A k=1 chain of four empty Conway blocks (slots 101..104): blocks 0..2 settle. */
  private static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    for (int i = 0; i < 4; i++) {
      db.addBlock(block(i));
    }
    db.awaitSettled();
    return db;
  }

  /** Adds block 4: block 3 (slot 104) settles. */
  private static void settleOneMore(ChainDb db) {
    db.addBlock(block(4));
    db.awaitSettled();
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(n, 101 + n, hashFor(n + 1), hashFor(n), bareHeader(), emptyBlock());
  }

  private static void writeEta(Path dir, long slot, byte[] hash) {
    Nonce n = Nonce.NEUTRAL;
    new PraosNonceCheckpoint(slot, hash, 0L, new PraosNonces(n, n, n, n, n), Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(dir));
  }

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static GovernanceTracker trackedGov() {
    return new GovernanceTracker(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static byte[] emptyBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
