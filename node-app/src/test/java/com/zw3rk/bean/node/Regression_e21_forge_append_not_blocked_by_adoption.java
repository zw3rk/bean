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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * E21 — a forge append (the header announcement) never waits for the sink fan-out of an adoption,
 * while the sinks still see every block exactly once, in chain order, one caller at a time.
 *
 * <p>Lock order under test: reorg coordinator, then the adoption ordering scope ({@code
 * AdoptionSinkCoordinator.lock}, opened BEFORE the store switch in EVERY reorg overload), then the
 * chain-store monitor, which is held only for guard + displaced probe + switch.
 *
 * <p>Nothing here sleeps to order events: each interleaving is forced with latches, and "blocked"
 * is established by observing the thread parked on the ordering lock.
 */
final class Regression_e21_forge_append_not_blocked_by_adoption {

  private static final long WAIT_S = 30;

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] hash(long slot, int variant) {
    byte[] h = new byte[32];
    h[28] = (byte) (slot >> 8);
    h[29] = (byte) slot;
    h[30] = (byte) variant;
    h[31] = (byte) 0xE2;
    return h;
  }

  private static byte[] raw(long slot) {
    return new byte[] {(byte) 0x82, (byte) slot, (byte) (slot >> 8)};
  }

  private static ChainDb.Block blk(long blockNo, long slot, int variant, byte[] prev) {
    return new ChainDb.Block(
        blockNo, slot, hash(slot, variant), prev, new byte[] {(byte) blockNo}, raw(slot));
  }

  private static ReorgCoordinator.ForkBlock fork(ChainDb.Block b) {
    return new ReorgCoordinator.ForkBlock(
        b, new LedgerPoint(b.slotNo(), b.hash()), raw(b.slotNo()));
  }

  private static ForgeLoop.Forged forged(ChainDb.Block b) {
    return new ForgeLoop.Forged(
        b.blockNo(),
        b.slotNo(),
        b.hash(),
        b.header(),
        raw(b.slotNo()),
        new byte[] {9},
        b.prevHash());
  }

  private static final ChainDb.Block P = blk(0, 300, 0, new byte[0]);
  private static final byte[] P_HASH = P.hash();
  private static final LedgerPoint P_POINT = new LedgerPoint(300, P_HASH);

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
  }

  /** A latch pair: the sink announces it is parked, then waits to be released. */
  private static final class Park {
    final CountDownLatch parked = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    void hit() {
      parked.countDown();
      try {
        if (!release.await(WAIT_S, TimeUnit.SECONDS)) {
          throw new IllegalStateException("fixture latch never released");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    void awaitParked() throws InterruptedException {
      assertTrue(parked.await(WAIT_S, TimeUnit.SECONDS), "the sink reached the park point");
    }
  }

  /**
   * Records every call in order, asserts single occupancy, tracks the applied point (a slot at or
   * below it is skipped, like the real per-sink idempotency guard), and can park or fail at a named
   * event.
   */
  private static class Probe implements BlockSink {
    final List<String> events = Collections.synchronizedList(new ArrayList<>());
    final Map<String, Park> parks = new ConcurrentHashMap<>();
    final Map<String, Throwable> failures = new ConcurrentHashMap<>();
    final AtomicInteger occupancy = new AtomicInteger();
    final AtomicInteger maxOccupancy = new AtomicInteger();
    volatile LedgerPoint applied;
    volatile Consumer<String> observer = ev -> {};

    Park park(String event) {
      Park p = new Park();
      parks.put(event, p);
      return p;
    }

    private void enter(String event) {
      events.add(event);
      maxOccupancy.accumulateAndGet(occupancy.incrementAndGet(), Math::max);
      try {
        observer.accept(event);
        Park p = parks.get(event);
        if (p != null) {
          p.hit();
        }
        Throwable t = failures.get(event);
        if (t instanceof Error e) {
          throw e;
        }
        if (t instanceof RuntimeException e) {
          throw e;
        }
      } finally {
        occupancy.decrementAndGet();
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      LedgerPoint at = applied;
      boolean skip = at != null && point.slot() <= at.slot();
      enter((skip ? "skip " : "apply ") + point.slot());
      if (!skip) {
        applied = point;
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      enter("rollback " + point.slot());
      applied = point;
    }

    @Override
    public void beginReorgBatch() {
      enter("begin");
    }

    @Override
    public void endReorgBatch() {
      enter("end");
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      observer.accept("appliedPoint");
      return Optional.ofNullable(applied);
    }

    List<String> snapshot() {
      return List.copyOf(events);
    }
  }

  /** One store + sink + coordinator, seeded with P in both. */
  private static final class Scenario implements AutoCloseable {
    final ChainDb db;
    final Probe probe = new Probe();
    final AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(probe);
    final ReorgCoordinator coordinator;

    /** Set when a deadlock is being reported: the store cannot be closed then. */
    volatile boolean abandoned;

    Scenario(Path dir) {
      this(dir, null);
    }

    Scenario(Path dir, java.util.function.Function<BlockSink, BlockSink> wrap) {
      db = open(dir);
      assertTrue(db.addBlock(P));
      probe.applyBlock(P_POINT, raw(300));
      probe.events.clear();
      coordinator = new ReorgCoordinator(db, wrap == null ? adoption : wrap.apply(adoption));
    }

    void releaseAll() {
      probe.parks.values().forEach(p -> p.release.countDown());
    }

    @Override
    public void close() {
      releaseAll();
      if (!abandoned) {
        db.close();
      }
    }

    /** Our chain strictly above {@code ancestor}, oldest first (the executor's displaced probe). */
    List<StoredBlock> above(byte[] ancestor) {
      List<StoredBlock> out = new ArrayList<>();
      Optional<StoredBlock> n = db.next(ancestor);
      while (n.isPresent()) {
        out.add(n.get());
        n = db.next(n.get().hash());
      }
      return out;
    }

    ReorgCoordinator.GuardedSwitch guarded(
        byte[] ancestor, LedgerPoint point, List<ReorgCoordinator.ForkBlock> branch) {
      return coordinator.reorgReportingGuarded(
          ancestor, point, branch, false, () -> true, () -> above(ancestor));
    }
  }

  // ── thread helpers ────────────────────────────────────────────────────────────────────────────

  private static <T> CompletableFuture<T> async(Callable<T> body, String name) {
    CompletableFuture<T> f = new CompletableFuture<>();
    Thread t =
        new Thread(
            () -> {
              try {
                f.complete(body.call());
              } catch (Throwable e) {
                f.completeExceptionally(e);
              }
            },
            name);
    t.setDaemon(true);
    t.start();
    return f;
  }

  private static <T> T await(CompletableFuture<T> f, String what) throws Exception {
    try {
      return f.get(WAIT_S, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      return fail(what + " did not finish: it is blocked");
    }
  }

  /** Waits (state, not timing) until {@code t} is parked on the adoption ordering lock. */
  private static void awaitParkedOnOrderingLock(Thread t) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S);
    while (System.nanoTime() < deadline) {
      if (!t.isAlive()) {
        fail("the thread finished instead of waiting for the ordering lock");
      }
      if (java.util.concurrent.locks.LockSupport.getBlocker(t)
          instanceof java.util.concurrent.locks.AbstractQueuedSynchronizer) {
        return;
      }
      Thread.onSpinWait();
    }
    fail("the thread never parked on the ordering lock");
  }

  private static Thread threadOf(String name) {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no thread named " + name));
  }

  // ── T1 / T2 ───────────────────────────────────────────────────────────────────────────────────

  /**
   * T1 — a forge append on the NEW tip returns while a sink is parked mid-fan-out. Before the fix
   * the guarded reorg held the store monitor across the whole fan-out and the append waited for it
   * (live: {@code append=552 ms (monitor=552.0)}).
   */
  @Test
  @Timeout(120)
  void t1_aForgeAppendReturnsWhileASinkIsParked(@TempDir Path dir) throws Exception {
    try (Scenario sc = new Scenario(dir)) {
      Park park = sc.probe.park("apply 310");
      ChainDb.Block b1 = blk(1, 310, 0, P_HASH);
      ChainDb.Block f = blk(2, 320, 5, b1.hash());
      CompletableFuture<ReorgCoordinator.GuardedSwitch> reorg =
          async(() -> sc.guarded(P_HASH, P_POINT, List.of(fork(b1))), "e21-reorg");
      park.awaitParked();
      assertEquals(310, sc.db.tip().orElseThrow().slotNo(), "precondition: the store is switched");

      long[] split = new long[ChainDb.TIMED_LEN];
      CompletableFuture<long[]> append =
          async(
              () -> {
                long t0 = System.nanoTime();
                boolean ok = sc.db.addBlockTimed(f, split);
                return new long[] {ok ? 1 : 0, System.nanoTime() - t0};
              },
              "e21-forge");
      long[] done = await(append, "the forge append (blocked behind the sink fan-out)");
      assertEquals(1, done[0], "the forged block links onto the new tip");
      assertTrue(done[1] < TimeUnit.MILLISECONDS.toNanos(200), "append took " + done[1] + " ns");
      assertTrue(
          split[ChainDb.TIMED_MONITOR] < TimeUnit.MILLISECONDS.toNanos(50),
          "monitor wait " + split[ChainDb.TIMED_MONITOR] + " ns");
      assertEquals(1, park.release.getCount(), "the sink is STILL parked: the append did not wait");

      park.release.countDown();
      ReorgCoordinator.GuardedSwitch result = await(reorg, "the reorg");
      assertTrue(result.result().switched());
      assertFalse(result.guardAborted());
    }
  }

  /**
   * T2 — sinks see the blocks in chain order with a forge racing an adoption: the self-adopt of a
   * block appended on the new tip waits for the whole batch, then applies after it. Nothing runs
   * concurrently in the sink.
   */
  @Test
  @Timeout(120)
  void t2_sinksSeeBlocksInChainOrderWithAForgeRacingAnAdoption(@TempDir Path dir) throws Exception {
    try (Scenario sc = new Scenario(dir)) {
      Park park = sc.probe.park("apply 310");
      ChainDb.Block b1 = blk(1, 310, 0, P_HASH);
      ChainDb.Block f = blk(2, 320, 5, b1.hash());
      CompletableFuture<ReorgCoordinator.GuardedSwitch> reorg =
          async(() -> sc.guarded(P_HASH, P_POINT, List.of(fork(b1))), "e21-reorg");
      park.awaitParked();
      assertTrue(await(async(() -> sc.db.addBlock(f), "e21-forge"), "the forge append"));

      CompletableFuture<Boolean> adopt =
          async(
              () ->
                  ProducerWiring.selfAdoptForged(
                      sc.adoption, forged(f), sc.db, () -> sc.probe.events.add("drain")),
              "e21-selfadopt");
      awaitParkedOnOrderingLock(threadOf("e21-selfadopt"));
      assertFalse(
          sc.probe.snapshot().contains("apply 320"), "the self-adopt must wait for endReorgBatch");

      park.release.countDown();
      assertTrue(await(reorg, "the reorg").result().switched());
      assertTrue(await(adopt, "the self-adopt"), "F is on the selected chain, so it is adopted");
      assertEquals(
          List.of("rollback 300", "begin", "apply 310", "end", "apply 320", "drain"),
          sc.probe.snapshot(),
          "chain order: the branch, the batch close, then the forged child");
      assertEquals(1, sc.probe.maxOccupancy.get(), "sink calls never overlap");
    }
  }

  // ── T3 ────────────────────────────────────────────────────────────────────────────────────────

  /** T3a — a reorg displacing a fresh, not yet self-adopted forge rolls it back as before. */
  @Test
  void t3a_aReorgDisplacingAFreshForgeRollsItBack(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      ChainDb.Block f = blk(1, 400, 5, P_HASH);
      ChainDb.Block c = blk(1, 390, 0, P_HASH);
      assertTrue(sc.db.addBlock(f));

      ReorgCoordinator.GuardedSwitch g = sc.guarded(P_HASH, P_POINT, List.of(fork(c)));

      assertTrue(g.result().switched());
      assertEquals(1, g.displaced().size(), "the fresh forge is in the displaced suffix");
      assertTrue(Arrays.equals(f.hash(), g.displaced().get(0).hash()));
      assertTrue(Arrays.equals(c.hash(), sc.db.tip().orElseThrow().hash()));
      AtomicInteger drains = new AtomicInteger();
      assertFalse(
          ProducerWiring.selfAdoptForged(sc.adoption, forged(f), sc.db, drains::incrementAndGet),
          "L-A3: the displaced forge is never adopted");
      assertEquals(0, drains.get());
      assertEquals(List.of("rollback 300", "begin", "apply 390", "end"), sc.probe.snapshot());
    }
  }

  /** T3b — F already self-adopted: the sinks see apply F, rollback, the branch. */
  @Test
  void t3b_aReorgDisplacingAnAdoptedForgeUnwindsIt(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      ChainDb.Block f = blk(1, 400, 5, P_HASH);
      ChainDb.Block c = blk(1, 390, 0, P_HASH);
      assertTrue(sc.db.addBlock(f));
      assertTrue(ProducerWiring.selfAdoptForged(sc.adoption, forged(f), sc.db, () -> {}));

      assertTrue(sc.guarded(P_HASH, P_POINT, List.of(fork(c))).result().switched());

      assertEquals(
          List.of("apply 400", "rollback 300", "begin", "apply 390", "end"), sc.probe.snapshot());
    }
  }

  /** T3c — ancestor == F: the heal applies F, the self-adopt afterwards is idempotent. */
  @Test
  void t3c_aBranchOnTopOfAnUnappliedForgeHealsItAndTheLateSelfAdoptIsIdempotent(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      ChainDb.Block f = blk(1, 400, 5, P_HASH);
      ChainDb.Block d = blk(2, 410, 0, f.hash());
      assertTrue(sc.db.addBlock(f));

      assertTrue(
          sc.guarded(f.hash(), new LedgerPoint(400, f.hash()), List.of(fork(d)))
              .result()
              .switched());
      assertTrue(ProducerWiring.selfAdoptForged(sc.adoption, forged(f), sc.db, () -> {}));

      assertEquals(
          List.of("apply 400", "rollback 400", "begin", "apply 410", "end", "skip 400"),
          sc.probe.snapshot());
    }
  }

  // ── T5 ────────────────────────────────────────────────────────────────────────────────────────

  private static BlockHeader forkHeader(long blockNo, long slot, int variant, byte[] prev) {
    byte[] rawHeader = new byte[] {(byte) blockNo, (byte) variant, 0x5A};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        rawHeader);
  }

  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          ChainDb.Block stored =
              new ChainDb.Block(
                  h.blockNo(),
                  h.slot(),
                  h.headerHash(),
                  h.prevHash(),
                  h.rawHeader(),
                  raw(h.slot()));
          out.add(
              new ReorgCoordinator.ForkBlock(
                  stored, new LedgerPoint(h.slot(), h.headerHash()), raw(h.slot())));
        }
        return Optional.of(out);
      };

  /**
   * T5 — the sink rejects the second branch block while a forge has already appended F on the
   * branch tip. Store and sinks roll back to branch[0] ({@code RejectedBlock.index == 1}; F and
   * branch[2] are gone), then {@code restoreDisplaced} (guarded by {@code restoreGuardAllows}: the
   * live tip is strictly shorter than our displaced chain) puts our own chain back in order.
   */
  @Test
  @Timeout(120)
  void t5_aRejectionAtIndexOneRollsStoreAndSinksBackAndRestoresOurChain(@TempDir Path dir)
      throws Exception {
    try (Scenario sc = new Scenario(dir)) {
      // Our chain: P(0,300) ← m1(100) is below P in slot, so build on P: m1(1,400) ← m2(2,500).
      ChainDb.Block m1 = blk(1, 400, 0, P_HASH);
      ChainDb.Block m2 = blk(2, 500, 0, m1.hash());
      assertTrue(sc.db.addBlock(m1) && sc.db.addBlock(m2));
      sc.probe.applyBlock(new LedgerPoint(400, m1.hash()), raw(400));
      sc.probe.applyBlock(new LedgerPoint(500, m2.hash()), raw(500));
      sc.probe.events.clear();
      // The candidate: three blocks off P, strictly longer than ours.
      BlockHeader h1 = forkHeader(1, 405, 1, P_HASH);
      BlockHeader h2 = forkHeader(2, 505, 1, h1.headerHash());
      BlockHeader h3 = forkHeader(3, 605, 1, h2.headerHash());
      Park park = sc.probe.park("apply 505");
      sc.probe.failures.put("apply 505", new IllegalStateException("sink rejects branch[1]"));
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(sc.db, sc.coordinator, BUILDER, false, 512, 4L * 1024 * 1024);

      CompletableFuture<ChainDbReorgExecutor.ExecReport> exec =
          async(() -> executor.executeReport(P_HASH, List.of(h1, h2, h3), () -> true), "e21-exec");
      park.awaitParked();
      // The store is on the candidate tip; the forge builds on it while the sink is mid-fan-out.
      ChainDb.Block f = blk(4, 700, 5, h3.headerHash());
      assertTrue(await(async(() -> sc.db.addBlock(f), "e21-forge"), "the forge append"));
      park.release.countDown();

      ChainDbReorgExecutor.ExecReport report = await(exec, "the reorg");
      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome());
      assertNotNull(report.rejected());
      assertEquals(1, report.rejected().index(), "branch[1] was the rejected block");
      assertTrue(sc.db.get(f.hash()).isEmpty(), "F is rolled off with the rejected branch");
      assertTrue(sc.db.get(h3.headerHash()).isEmpty(), "branch[2] is gone");
      assertTrue(sc.db.get(h2.headerHash()).isEmpty(), "branch[1] is gone");
      assertEquals(
          List.of(
              "rollback 300",
              "begin",
              "apply 405",
              "apply 505",
              "rollback 405", // rolled back to branch[0] (the restore then puts ours back)
              "end",
              "rollback 300",
              "begin",
              "apply 400",
              "apply 500",
              "end"),
          sc.probe.snapshot());
      assertTrue(
          Arrays.equals(m2.hash(), sc.db.tip().orElseThrow().hash()),
          "our own chain is restored above the ancestor");
      assertEquals(500, sc.probe.applied.slot(), "the sinks agree with the store tip");
      assertEquals(1, sc.probe.maxOccupancy.get());
      assertTrue(
          ChainDbReorgExecutor.restoreGuardAllows(
              Optional.of(new StoredBlock(1, 405, h1.headerHash(), new byte[0], new byte[0])),
              P_HASH,
              2),
          "the restore ran because the live tip (branch[0]) was strictly shorter than ours");
    }
  }

  // ── T6 ────────────────────────────────────────────────────────────────────────────────────────

  /**
   * T6 — deadlock hammer. A third thread (the single-peer follower: it applies a block straight
   * through the adoption sink, so it holds the ordering lock WITHOUT the store monitor) has its
   * sink read the store (get / atNumber / next, not the lock-free tip) while holding the lock. With
   * the old store -> lock order the reorg holds the store monitor and waits for that lock while the
   * sink waits for the monitor: ABBA. With lock -> store it cannot.
   */
  @Test
  @Timeout(180)
  void t6_aSinkReadingTheStoreUnderTheLockNeverDeadlocksWithAReorg(@TempDir Path dir)
      throws Exception {
    try (Scenario sc = new Scenario(dir)) {
      ChainDb.Block fBlk = blk(1, 400, 5, P_HASH);
      ChainDb.Block cBlk = blk(1, 390, 0, P_HASH);
      assertTrue(sc.db.addBlock(fBlk));
      sc.probe.observer =
          ev -> {
            sc.db.get(P_HASH);
            sc.db.atNumber(1);
            sc.db.next(P_HASH);
          };
      int iterations = 300;
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Runnable reorgLoop =
          () -> {
            for (int i = 0; i < iterations; i++) {
              boolean onF =
                  sc.db.tip().map(t -> Arrays.equals(t.hash(), fBlk.hash())).orElse(false);
              sc.guarded(P_HASH, P_POINT, List.of(fork(onF ? cBlk : fBlk)));
            }
          };
      Runnable selfAdoptLoop =
          () -> {
            for (int i = 0; i < iterations; i++) {
              ProducerWiring.selfAdoptForged(sc.adoption, forged(fBlk), sc.db, () -> {});
            }
          };
      Runnable followerLoop =
          () -> {
            for (int i = 0; i < iterations; i++) {
              sc.adoption.applyBlock(P_POINT, raw(300));
            }
          };
      List<Thread> threads = new ArrayList<>();
      for (Map.Entry<String, Runnable> e :
          Map.of(
                  "e21-reorg",
                  reorgLoop,
                  "e21-selfadopt",
                  selfAdoptLoop,
                  "e21-follower",
                  followerLoop)
              .entrySet()) {
        Thread t =
            new Thread(
                () -> {
                  try {
                    e.getValue().run();
                  } catch (Throwable x) {
                    failure.compareAndSet(null, x);
                  }
                },
                e.getKey());
        t.setDaemon(true);
        threads.add(t);
      }
      threads.forEach(Thread::start);
      for (Thread t : threads) {
        t.join(TimeUnit.SECONDS.toMillis(60));
        if (t.isAlive()) {
          sc.abandoned = true; // closing a deadlocked store would hang the test JVM
          fail(t.getName() + " deadlocked (store monitor vs adoption lock)");
        }
      }
      assertNull(failure.get(), "a loop threw: " + failure.get());
    }
  }

  // ── T7 ────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A decorator that parks in the GAP after the sink rollback returned (nothing held but scope).
   */
  private static final class GapParkingSink implements BlockSink {
    private final BlockSink delegate;
    private final Park park;

    GapParkingSink(BlockSink delegate, Park park) {
      this.delegate = delegate;
      this.park = park;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      delegate.applyBlock(point, rawBlock);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      delegate.rollbackTo(point);
      park.hit(); // between the rollback and beginReorgBatch
    }

    @Override
    public void beginReorgBatch() {
      delegate.beginReorgBatch();
    }

    @Override
    public void endReorgBatch() {
      delegate.endReorgBatch();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
    }

    @Override
    public AdoptionScope adoptionScope() {
      return delegate.adoptionScope();
    }
  }

  private void t7(Path dir, boolean guarded, boolean parkInGap) throws Exception {
    Park gap = new Park();
    try (Scenario sc =
        new Scenario(dir, parkInGap ? inner -> new GapParkingSink(inner, gap) : null)) {
      Park park = parkInGap ? gap : sc.probe.park("rollback 300");
      ChainDb.Block c = blk(1, 390, 0, P_HASH);
      ChainDb.Block f2 = blk(2, 400, 5, c.hash());
      CompletableFuture<Boolean> reorg =
          async(
              () ->
                  guarded
                      ? sc.guarded(P_HASH, P_POINT, List.of(fork(c))).result().switched()
                      : sc.coordinator.reorg(P_HASH, P_POINT, List.of(fork(c))),
              "e21-reorg");
      park.awaitParked();
      assertTrue(Arrays.equals(c.hash(), sc.db.tip().orElseThrow().hash()), "store is on C");
      assertTrue(await(async(() -> sc.db.addBlock(f2), "e21-forge"), "the forge append on C"));

      CompletableFuture<Boolean> adopt =
          async(
              () ->
                  ProducerWiring.selfAdoptForged(
                      sc.adoption, forged(f2), sc.db, () -> sc.probe.events.add("drain")),
              "e21-selfadopt");
      awaitParkedOnOrderingLock(threadOf("e21-selfadopt"));
      assertFalse(sc.probe.snapshot().contains("apply 400"), "no apply before endReorgBatch");

      park.release.countDown();
      assertTrue(await(reorg, "the reorg"));
      assertTrue(await(adopt, "the self-adopt"));
      assertEquals(
          List.of("rollback 300", "begin", "apply 390", "end", "apply 400", "drain"),
          sc.probe.snapshot());
      assertEquals(1, sc.probe.maxOccupancy.get());
    }
  }

  @Test
  @Timeout(120)
  void t7_guardedPath_aSelfAdoptWaitsForEndReorgBatch_sinkParkedInRollback(@TempDir Path dir)
      throws Exception {
    t7(dir, true, false);
  }

  @Test
  @Timeout(120)
  void t7_unguardedPath_aSelfAdoptWaitsForEndReorgBatch_sinkParkedInRollback(@TempDir Path dir)
      throws Exception {
    t7(dir, false, false);
  }

  /**
   * The gap between {@code sink.rollbackTo} and {@code beginReorgBatch}: the old unguarded hole.
   */
  @Test
  @Timeout(120)
  void t7_guardedPath_aSelfAdoptCannotSlipIntoTheGapAfterTheRollback(@TempDir Path dir)
      throws Exception {
    t7(dir, true, true);
  }

  @Test
  @Timeout(120)
  void t7_unguardedPath_aSelfAdoptCannotSlipIntoTheGapAfterTheRollback(@TempDir Path dir)
      throws Exception {
    t7(dir, false, true);
  }

  // ── H1: production shape ──────────────────────────────────────────────────────────────────────

  /**
   * H1 — the production reorg sink is {@code CompositeBlockSink(coordinator, forgeAdoption)} (see
   * {@code FollowSinkStage}), not a bare coordinator. From inside a child sink the ordering lock is
   * held by the reorg thread across the guard (before the switch), the heal, the rollback, the
   * batch and every apply: the hold count is 2 or more (the scope plus the call's own acquisition),
   * where the pre-fix coordinator held it only for the call itself.
   */
  @Test
  void h1_theOrderingLockIsHeldAcrossHealRollbackAndApplyThroughTheProductionComposite(
      @TempDir Path dir) {
    Probe probe = new Probe();
    AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(probe);
    BlockSink forgeAdoption = new Probe(); // stands for ForgeAdoptionTracker: a plain observer
    BlockSink production = new CompositeBlockSink(List.of(adoption, forgeAdoption));
    try (ChainDb db = open(dir)) {
      assertTrue(db.addBlock(P));
      probe.applyBlock(P_POINT, raw(300));
      ChainDb.Block f = blk(1, 400, 5, P_HASH); // a forge the sinks have not seen: forces a heal
      ChainDb.Block d = blk(2, 410, 0, f.hash());
      assertTrue(db.addBlock(f));
      probe.events.clear();
      List<String> weak = Collections.synchronizedList(new ArrayList<>());
      probe.observer =
          ev -> {
            if (adoption.orderingHoldCount() < 2) {
              weak.add(ev + " hold=" + adoption.orderingHoldCount());
            }
          };
      AtomicInteger guardSawLock = new AtomicInteger();
      ReorgCoordinator coordinator = new ReorgCoordinator(db, production);

      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              f.hash(),
              new LedgerPoint(400, f.hash()),
              List.of(fork(d)),
              false,
              () -> {
                guardSawLock.set(adoption.isOrderingHeldByCurrentThread() ? 1 : 0);
                return true;
              },
              List::of);

      assertTrue(g.result().switched());
      assertEquals(1, guardSawLock.get(), "the ordering lock is held BEFORE the store switch");
      assertEquals(
          List.of("apply 400", "rollback 400", "begin", "apply 410", "end"),
          probe.snapshot(),
          "heal, rollback, batch and apply all reached the child");
      assertEquals(List.of(), weak, "every child call ran inside the reorg-wide ordering scope");
      assertEquals(0, adoption.orderingHoldCount());
    }
  }

  // ── T9: the hold count returns to zero on every exit path ─────────────────────────────────────

  private static final class Boom extends Error {
    Boom() {
      super("synthetic Error from a sink", null, false, false);
    }
  }

  @Test
  void t9_guardAbortReleasesTheOrderingLock(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      ReorgCoordinator.GuardedSwitch g =
          sc.coordinator.reorgReportingGuarded(
              P_HASH, P_POINT, List.of(fork(blk(1, 390, 0, P_HASH))), false, () -> false, List::of);
      assertTrue(g.guardAborted());
      assertEquals(0, sc.adoption.orderingHoldCount());
      assertEquals(List.of(), sc.probe.snapshot(), "nothing reached the sinks");
    }
  }

  @Test
  void t9_aRefusedSwitchReleasesTheOrderingLock(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      byte[] unknown = hash(999, 7);
      ChainDb.Block c = blk(1, 390, 0, unknown);
      assertFalse(sc.coordinator.reorg(unknown, new LedgerPoint(999, unknown), List.of(fork(c))));
      assertFalse(
          sc.guarded(unknown, new LedgerPoint(999, unknown), List.of(fork(c))).result().switched());
      assertEquals(0, sc.adoption.orderingHoldCount());
      assertEquals(List.of(), sc.probe.snapshot(), "a refused switch leaves the sinks untouched");
    }
  }

  @Test
  void t9_aRejectedBlockReleasesTheOrderingLock(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      sc.probe.failures.put("apply 390", new IllegalStateException("rejected"));
      ReorgCoordinator.GuardedSwitch g =
          sc.guarded(P_HASH, P_POINT, List.of(fork(blk(1, 390, 0, P_HASH))));
      assertNotNull(g.result().rejected());
      assertEquals(0, sc.adoption.orderingHoldCount());
      assertEquals(P_POINT.slot(), sc.db.tip().orElseThrow().slotNo(), "the store is back at P");
    }
  }

  @Test
  void t9_anErrorReleasesTheOrderingLock(@TempDir Path dir) {
    try (Scenario sc = new Scenario(dir)) {
      sc.probe.failures.put("apply 390", new Boom());
      assertThrows(
          Boom.class, () -> sc.guarded(P_HASH, P_POINT, List.of(fork(blk(1, 390, 0, P_HASH)))));
      assertEquals(0, sc.adoption.orderingHoldCount());
    }
  }

  @Test
  void t9_aCompositeBeginReorgBatchThrowReleasesTheOrderingLock(@TempDir Path dir) {
    Probe throwing = new Probe();
    throwing.failures.put("begin", new IllegalStateException("begin failed"));
    Probe other = new Probe();
    AdoptionSinkCoordinator adoption =
        new AdoptionSinkCoordinator(new CompositeBlockSink(List.of(throwing, other)));
    try (ChainDb db = open(dir)) {
      assertTrue(db.addBlock(P));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, adoption);
      assertThrows(
          IllegalStateException.class,
          () ->
              coordinator.reorgReportingGuarded(
                  P_HASH,
                  P_POINT,
                  List.of(fork(blk(1, 390, 0, P_HASH))),
                  false,
                  () -> true,
                  List::of));
      assertEquals(0, adoption.orderingHoldCount());
      assertTrue(
          other.snapshot().contains("begin"), "the contained fan-out still reached the rest");
    }
  }

  // ── M1: reorg-in-flight for the whole adoption ────────────────────────────────────────────────

  private static Mempool armedMempool() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(new byte[32], 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  /**
   * M1 — reorg-in-flight is published BEFORE the store switch (phase 1) and cleared on every exit
   * path, so the forge's empty-body escape ({@code composeMempoolReadiness}) is closed for the
   * whole adoption and the forge waits for readiness instead of building on a tip our sinks may
   * still reject.
   */
  @Test
  void m1_reorgInFlightIsPublishedBeforeTheSwitchAndClearedOnEveryExit(@TempDir Path dir) {
    Mempool mempool = armedMempool();
    AdoptionSinkCoordinator adoption =
        new AdoptionSinkCoordinator(
            new CompositeBlockSink(List.of(new Probe(), new MempoolPruneBlockSink(mempool))));
    try (ChainDb db = open(dir)) {
      assertTrue(db.addBlock(P));
      ChainDb.Block f = blk(1, 400, 5, P_HASH);
      assertTrue(db.addBlock(f));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, adoption);
      assertFalse(mempool.reorgInFlight());

      // Success (a pure rollback to P): in flight already inside the commit guard, i.e. before the
      // switch; cleared afterwards.
      AtomicInteger inFlightAtGuard = new AtomicInteger();
      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              P_HASH,
              P_POINT,
              List.of(),
              false,
              () -> {
                inFlightAtGuard.set(mempool.reorgInFlight() ? 1 : 0);
                return true;
              },
              List::of);
      assertTrue(g.result().switched());
      assertEquals(1, inFlightAtGuard.get(), "published before phase 1");
      assertFalse(mempool.reorgInFlight(), "cleared at scope close");

      // Guard abort and refused switch clear it too.
      coordinator.reorgReportingGuarded(P_HASH, P_POINT, List.of(), false, () -> false, List::of);
      assertFalse(mempool.reorgInFlight(), "cleared after a guard abort");
      assertFalse(coordinator.reorg(hash(999, 7), new LedgerPoint(999, hash(999, 7)), List.of()));
      assertFalse(mempool.reorgInFlight(), "cleared after a refused switch");
    }
  }
}
