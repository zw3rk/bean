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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Cast-on-closure: a closure that lands inside its RB's cast window is cast at once, on the
 * vote-wake thread, instead of on the next 250 ms pulse tick.
 *
 * <p>Why: on darwin-2 (0df0f0902, 2026-12-09) the casts not released by the window wake were
 * those whose closure was held only at or after the window opened; the pulse cast them 80-304 ms
 * after the closure landed ({@code wake_lag_ms} 254 … 760, multiples of the pulse period).
 */
final class LeiosVoteCastOnClosureTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long BASE = 1_000_000_000L;
  private static final long ANNOUNCE = 100;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 5 + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  /** A scheduler that records each task and runs it only when the test says so. */
  private static final class RecordingWaker extends ScheduledThreadPoolExecutor {
    final List<Long> delays = new CopyOnWriteArrayList<>();
    final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

    RecordingWaker() {
      super(1);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
      delays.add(unit.toMillis(delay));
      tasks.add(task);
      return null;
    }

    void runNext() {
      tasks.removeFirst().run();
    }
  }

  /** Every harness a test built, so its executor is shut down after the test. */
  private static final List<Harness> HARNESSES = new CopyOnWriteArrayList<>();

  @AfterEach
  void shutDownExecutors() {
    for (Harness h : HARNESSES) {
      h.waker.shutdownNow();
    }
    HARNESSES.clear();
  }

  private static final class Harness {
    final List<byte[]> locals = new ArrayList<>();
    final LeiosProducerService svc;
    final List<Integer> batchSizes = new CopyOnWriteArrayList<>();
    final AtomicLong wall = new AtomicLong(BASE);
    final AtomicLong slot = new AtomicLong(0);
    final RecordingWaker waker = new RecordingWaker();
    /** Cast-on-closure decisions the deposit enqueued, run only when the test says so. */
    final ArrayDeque<Runnable> closureCasts = new ArrayDeque<>();
    volatile Optional<byte[]> tip = Optional.empty();

    final AtomicInteger signTasks = new AtomicInteger();

    Harness(int seats) {
      List<PoolStake> dist = new ArrayList<>();
      for (int i = 0; i < seats; i++) {
        locals.add(pool(i));
        dist.add(new PoolStake(pool(i), 100));
      }
      dist.add(new PoolStake(pool(50), 600));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(locals),
                  locals,
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(votes -> batchSizes.add(votes.size()));
      svc.setSlotStartMillis(s -> BASE + s * 1000);
      svc.setVoteWallClock(wall::get);
      svc.setVoteWakeSlot(slot::get);
      svc.setVoteWakeTiming(0, 0);
      svc.setVotePresigner(
          new LeiosVotePresigner(
              task -> {
                signTasks.incrementAndGet();
                task.run();
              },
              waker));
      svc.setClosureCastExecutor(closureCasts::add);
      HARNESSES.add(this);
    }

    void announce(byte[] rbHash) {
      svc.onRbAnnouncement(rbHash, ANNOUNCE, eb().id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(ANNOUNCE, eb().id(), 0));
      tip = Optional.of(rbHash);
    }

    void deliverClosure() {
      svc.sink().ebFetched(eb(), List.of(new byte[48]));
    }

    static EndorserBlock eb() {
      return new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    }

    /** Move the clocks to {@code intoMs} past slot {@code s}'s onset, without a pulse tick. */
    void at(long s, long intoMs) {
      slot.set(s);
      wall.set(BASE + s * 1000 + intoMs);
    }

    void tick(long s, long intoMs) {
      at(s, intoMs);
      svc.onVoteTick(s);
    }
  }

  @Test
  @DisplayName("(+) a closure landing inside the window casts at once, once, with no pulse tick")
  void closureInsideTheWindowCastsAtOnceAndOnce() {
    Harness h = new Harness(4);
    h.announce(rb(1));
    h.tick(ANNOUNCE + 1, 0); // no closure yet: nothing to pre-sign, no wake
    assertEquals(List.of(), h.waker.delays);

    h.at(ANNOUNCE + 3, 300); // the window has been open for 300 ms, the pulse has not ticked
    h.deliverClosure();
    assertEquals(1, h.closureCasts.size(), "the deposit only enqueued the cast");
    assertEquals(List.of(), h.batchSizes, "nothing was cast on the depositing thread");

    PrintStream out = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      h.closureCasts.removeFirst().run();
    } finally {
      System.setOut(out);
    }
    assertEquals(List.of(4), h.batchSizes, "every seat in one batch, at once");
    assertEquals(1, h.svc.closureTriggeredCasts(), "one cast started by the closure");
    assertEquals(1, h.svc.presignCasts(), "its seats were signed on the pool, in parallel");
    assertEquals(4, h.signTasks.get());
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("pos=1/4") && log.contains("trigger=closure"),
        "the first cast line names its trigger: " + log);

    h.deliverClosure(); // a second deposit of the same EB
    h.closureCasts.removeFirst().run();
    h.tick(ANNOUNCE + 3, 500);
    h.tick(ANNOUNCE + 4, 5);
    assertEquals(List.of(4), h.batchSizes, "exactly once");
    assertEquals(1, h.svc.closureTriggeredCasts());
  }

  @Test
  @DisplayName("(-) a closure before the window keeps the pre-sign + wake path")
  void closureBeforeTheWindowKeepsPresignAndWake() {
    Harness h = new Harness(4);
    h.announce(rb(2));
    h.at(ANNOUNCE, 600);
    h.deliverClosure();
    h.closureCasts.removeFirst().run(); // the closure trigger: outside the window, no cast
    assertEquals(List.of(), h.batchSizes);

    h.tick(ANNOUNCE + 1, 0); // pre-signs and arms the wake
    assertEquals(List.of(2000L), h.waker.delays);

    h.at(ANNOUNCE + 3, 0);
    h.waker.runNext();
    assertEquals(List.of(4), h.batchSizes, "released by the wake");
    assertEquals(1, h.svc.presignCasts());
    assertEquals(0, h.svc.closureTriggeredCasts());
  }

  @Test
  @DisplayName("(-) bean.leios.vote.castOnClosure=false: the closure waits for the pulse")
  void switchedOffLeavesItToThePulse() {
    Harness h = new Harness(4);
    h.svc.setCastOnClosure(false);
    h.announce(rb(3));
    h.tick(ANNOUNCE + 1, 0);
    h.at(ANNOUNCE + 3, 300);
    h.deliverClosure();
    assertEquals(0, h.closureCasts.size(), "nothing enqueued");
    assertEquals(List.of(), h.batchSizes);

    h.tick(ANNOUNCE + 3, 505);
    assertEquals(List.of(4), h.batchSizes, "the pulse casts, as before");
    assertEquals(0, h.svc.closureTriggeredCasts());
  }

  @Test
  @DisplayName("(+) a pulse during a running decision casts nothing; the trigger casts one batch")
  void pulseDuringADecisionCastsNothingAndTheTriggerCastsOneBatch() throws Exception {
    Harness h = new Harness(20);
    byte[] rbHash = rb(10);
    h.announce(rbHash);
    h.tick(ANNOUNCE + 1, 0);
    h.at(ANNOUNCE + 3, 300);
    h.deliverClosure();
    assertEquals(1, h.closureCasts.size());

    // Another decision for this RB is running: hold its lock on another thread (it is reentrant).
    LeiosProducerService.RbContext ctx = h.svc.contextFor(rbHash);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread decision =
        Thread.ofPlatform()
            .start(
                () -> {
                  ctx.castDecision.lock();
                  try {
                    held.countDown();
                    release.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  } finally {
                    ctx.castDecision.unlock();
                  }
                });
    assertTrue(held.await(10, TimeUnit.SECONDS));
    h.svc.onVoteTick(ANNOUNCE + 3); // the pulse, with the closure held and the window open
    assertEquals(List.of(), h.batchSizes, "the pulse skips an RB whose decision is running");
    release.countDown();
    decision.join();

    h.closureCasts.removeFirst().run();
    h.tick(ANNOUNCE + 3, 550);
    assertEquals(List.of(20), h.batchSizes, "every seat in ONE batch, by one decision");
    assertEquals(1, h.svc.closureTriggeredCasts());
  }

  @Test
  @DisplayName("(+) presign=false, castOnClosure=true: casts once at once, no pool signing")
  void castOnClosureWithoutPresignSignsInline() {
    Harness h = new Harness(4);
    h.svc.setVotePresign(false);
    h.announce(rb(5));
    h.tick(ANNOUNCE + 1, 0);
    h.at(ANNOUNCE + 3, 300);
    h.deliverClosure();
    h.closureCasts.removeFirst().run();

    assertEquals(List.of(4), h.batchSizes, "cast at once, one batch");
    assertEquals(1, h.svc.closureTriggeredCasts());
    assertEquals(0, h.svc.presignCasts(), "no pre-signatures");
    assertEquals(0, h.signTasks.get(), "nothing signed on the pool: no duplicate BLS work");

    h.tick(ANNOUNCE + 3, 550);
    assertEquals(List.of(4), h.batchSizes, "and only once");
  }

  @Test
  @DisplayName("(+) 20 seats signed on the pool equal those signed one by one (timings printed)")
  void parallelSigningEqualsSequential() {
    byte[] rbHash = rb(4);
    byte[] message = LeiosVoteTally.signableMessage(rbHash);
    List<LeiosVotePresigner.Seat> seats = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      seats.add(new LeiosVotePresigner.Seat("p" + i, LeiosTestStake.secretFor(pool(i))));
    }
    LeiosVotePresigner presigner = new LeiosVotePresigner();
    long bestSeq = Long.MAX_VALUE;
    long bestPar = Long.MAX_VALUE;
    try {
      for (int round = 0; round < 6; round++) {
        long t0 = System.nanoTime();
        List<byte[]> sequential = new ArrayList<>();
        for (LeiosVotePresigner.Seat s : seats) {
          sequential.add(BlsVote.signDemoVote(s.secret(), message));
        }
        long t1 = System.nanoTime();
        LeiosVotePresigner.Signed parallel = presigner.sign(rbHash, 0, seats).join();
        long t2 = System.nanoTime();
        bestSeq = Math.min(bestSeq, t1 - t0);
        bestPar = Math.min(bestPar, t2 - t1);
        for (int i = 0; i < seats.size(); i++) {
          assertArrayEquals(
              sequential.get(i), parallel.signatureFor("p" + i, seats.get(i).secret()));
        }
      }
    } finally {
      presigner.close();
    }
    System.out.printf(
        "20-seat signing, best of 6: sequential %d us, parallel %d us (%d cores)%n",
        bestSeq / 1000, bestPar / 1000, Runtime.getRuntime().availableProcessors());
  }
}
