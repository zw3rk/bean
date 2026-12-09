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
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Pre-signed own votes ({@link LeiosVotePresigner}): signed once the closure is held, before the
 * window; published only at the window, after the same checks as before, in one batch (on W49 in
 * batches of at most the frozen 16); never before the window; discarded when the committee changed;
 * and absent entirely when the closure arrives late or the property is off.
 *
 * <p>Why: on magic-164 (2026-12-09, darwin-2) the closure was verified +476 ms into the announcing
 * slot, yet the 20 casts landed at +3005 … +3036 ms because the pulse woke 5 ms past the window and
 * signed the seats one by one before publishing. Other pools' votes arrive from +3002 ms, and
 * upstream builds a certificate once, from votes in arrival order.
 *
 * <p>Time is driven by hand: the wall clock is a counter, the window wake is a recording scheduler
 * whose tasks the test runs, and signing runs on the calling thread.
 */
final class LeiosVotePresignTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** Slot {@code s} starts at {@code BASE + s · 1000} ms. */
  private static final long BASE = 1_000_000_000L;

  private static final long ANNOUNCE = 100;

  /** {@code onset + 3·L_hdr}: L_hdr = 1 slot of 1000 ms. */
  private static final long OPEN = BASE + ANNOUNCE * 1000 + 3000;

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

  /** A scheduler that records each wake and runs it only when the test says so. */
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

  private static final class Harness {
    final List<byte[]> locals = new ArrayList<>();
    final byte[] remote = pool(50);
    final LeiosProducerService svc;
    final List<Integer> batchSizes = new CopyOnWriteArrayList<>();
    final List<DemoLeiosNotify.Vote> all = new CopyOnWriteArrayList<>();
    final AtomicLong wall = new AtomicLong(BASE);
    final AtomicLong slot = new AtomicLong(0);
    final AtomicInteger signTasks = new AtomicInteger();
    final RecordingWaker waker = new RecordingWaker();
    Optional<byte[]> tip = Optional.empty();

    Harness(int seats, WireGeneration wire) {
      List<PoolStake> dist = new ArrayList<>();
      for (int i = 0; i < seats; i++) {
        locals.add(pool(i));
        dist.add(new PoolStake(pool(i), 100));
      }
      dist.add(new PoolStake(remote, 600));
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
      svc.enableDemoWire()
          .setVoteObserver(
              votes -> {
                batchSizes.add(votes.size());
                all.addAll(votes);
              });
      if (wire != null) {
        svc.setDemoWireGeneration(wire);
      }
      svc.setSlotStartMillis(s -> BASE + s * 1000);
      svc.setVoteWallClock(wall::get);
      svc.setVoteWakeSlot(slot::get);
      svc.setVoteWakeTiming(0, 0); // no spin window: the recorded delays are the targets
      svc.setVotePresigner(
          new LeiosVotePresigner(
              task -> {
                signTasks.incrementAndGet();
                task.run();
              },
              waker));
    }

    void announce(byte[] rbHash) {
      EndorserBlock eb = eb();
      svc.onRbAnnouncement(rbHash, ANNOUNCE, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(ANNOUNCE, eb.id(), 0));
      tip = Optional.of(rbHash);
    }

    void deliverClosure() {
      svc.sink().ebFetched(eb(), List.of(new byte[48]));
    }

    static EndorserBlock eb() {
      return new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    }

    /** A pulse tick at {@code s}, with the wall clock at that slot's onset plus {@code intoMs}. */
    void tick(long s, long intoMs) {
      slot.set(s);
      wall.set(BASE + s * 1000 + intoMs);
      svc.onVoteTick(s);
    }

    /** The armed wake fires at the window open (the wall clock at {@link #OPEN}). */
    void wakeAtOpen() {
      slot.set(ANNOUNCE + 3);
      wall.set(OPEN);
      waker.runNext();
    }

    Map<Integer, byte[]> sigsBySeat() {
      Map<Integer, byte[]> out = new HashMap<>();
      for (DemoLeiosNotify.Vote v : all) {
        out.put(v.voterId(), v.signature());
      }
      return out;
    }
  }

  @Test
  @DisplayName("(+) pre-signed votes go out as ONE batch at the window open, never before it")
  void publishesOneBatchAtTheWindowNeverBefore() {
    Harness h = new Harness(4, null);
    byte[] rbHash = rb(1);
    h.announce(rbHash);
    h.deliverClosure();

    h.tick(ANNOUNCE + 1, 0); // closure held, window 2 s away: sign now, publish nothing
    assertEquals(4, h.signTasks.get(), "every seat signed ahead of the window");
    assertEquals(List.of(), h.batchSizes, "nothing is published before the window");
    assertEquals(List.of(2000L), h.waker.delays, "a wake armed for the window's first instant");

    h.slot.set(ANNOUNCE + 2);
    h.wall.set(OPEN - 1); // the timer fired a millisecond early by the window's clock
    h.waker.runNext();
    assertEquals(List.of(), h.batchSizes, "1 ms before the window: still nothing published");
    assertEquals(List.of(2000L, 1L), h.waker.delays, "the wake sleeps the rest of the way");

    h.slot.set(ANNOUNCE + 3);
    h.wall.set(OPEN);
    h.waker.runNext();
    assertEquals(List.of(4), h.batchSizes, "at the window: one batch with every own vote");
    assertEquals(1, h.svc.presignCasts(), "and it carried the pre-signed votes");
    assertEquals(4, h.signTasks.get(), "nothing was signed again at the window");

    h.tick(ANNOUNCE + 4, 5); // the pulse right behind the wake
    assertEquals(List.of(4), h.batchSizes, "at most once per (pool, RB): the pulse adds nothing");
  }

  @Test
  @DisplayName("(+) W49, 20 seats: pre-signed votes go out in batches of at most 16")
  void w49TwentySeatsBatchesOfAtMostSixteen() {
    Harness h = new Harness(20, WireGeneration.W49);
    h.announce(rb(2));
    h.deliverClosure();

    h.tick(ANNOUNCE + 1, 0);
    h.wakeAtOpen();

    assertEquals(
        List.of(DemoLeiosNotify.MAX_VOTES_W49, 4),
        h.batchSizes,
        "the frozen W49 vote message carries 1..16 votes, and a served batch is never split");
    assertEquals(20, h.all.stream().map(DemoLeiosNotify.Vote::voterId).distinct().count());
    assertEquals(1, h.svc.presignCasts());
  }

  @Test
  @DisplayName("(-) the tip left the announcer by the window: the wake publishes nothing")
  void tipMovedAtTheWindowPublishesNothing() {
    Harness h = new Harness(4, null);
    h.announce(rb(3));
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);
    assertEquals(1, h.waker.tasks.size());

    h.tip = Optional.of(rb(77)); // a block that announces nothing
    h.slot.set(ANNOUNCE + 3);
    h.wall.set(OPEN);
    h.waker.runNext();

    assertEquals(List.of(), h.batchSizes, "the tip check refused: no vote leaves");
    assertEquals(0, h.svc.presignCasts());
  }

  @Test
  @DisplayName("(-) committee changed after pre-signing: signatures discarded, signed inline")
  void committeeChangedDiscardsAndSignsInline() {
    Harness h = new Harness(4, null);
    byte[] rbHash = rb(4);
    h.announce(rbHash);
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);
    assertEquals(4, h.signTasks.get());

    List<PoolStake> changed = new ArrayList<>();
    for (byte[] p : h.locals) {
      changed.add(new PoolStake(p, 100));
    }
    changed.add(new PoolStake(h.remote, 700));
    assertTrue(h.svc.refreshCommittee(0, LeiosTestStake.keyed(changed)), "a new generation");

    h.wakeAtOpen();

    assertEquals(1, h.svc.presignDiscarded(), "the generation differs: pre-signatures discarded");
    assertEquals(0, h.svc.presignCasts(), "no pre-signed vote was published");
    assertEquals(List.of(4), h.batchSizes, "today's path cast every seat");
    assertSignedBy(h, rbHash);
  }

  @Test
  @DisplayName("(-) closure after the window opened: no pre-signing, today's immediate path")
  void closureAfterWindowOpenTakesTheImmediatePath() {
    Harness h = new Harness(4, WireGeneration.W49);
    h.announce(rb(5));
    h.tick(ANNOUNCE + 1, 0); // no closure yet: nothing to sign
    h.tick(ANNOUNCE + 3, 100); // window open, still no closure
    assertEquals(0, h.signTasks.get());

    h.deliverClosure();
    h.tick(ANNOUNCE + 3, 200);

    assertEquals(0, h.signTasks.get(), "nothing pre-signed");
    assertEquals(List.of(), h.waker.delays, "no wake armed");
    assertEquals(0, h.svc.presignCasts());
    assertEquals(List.of(1, 1, 1, 1), h.batchSizes, "W49 today: one published batch per vote");
  }

  @Test
  @DisplayName("(-) bean.leios.vote.presign=false: no pre-signing, no wake, today's batches")
  void presignOffKeepsTodaysPath() {
    Harness h = new Harness(4, WireGeneration.W49);
    h.svc.setVotePresign(false);
    h.announce(rb(6));
    h.deliverClosure();

    h.tick(ANNOUNCE + 1, 0);
    assertEquals(0, h.signTasks.get(), "nothing signed before the window");
    assertEquals(List.of(), h.waker.delays, "no wake armed");

    h.tick(ANNOUNCE + 3, 5);
    assertEquals(List.of(1, 1, 1, 1), h.batchSizes, "W49 today: one published batch per vote");
    assertEquals(0, h.svc.presignCasts());
  }

  @Test
  @DisplayName("(+) a pre-signed vote is byte-identical to the vote the old path signs")
  void presignedSignaturesEqualInlineOnes() {
    byte[] rbHash = rb(7);
    Harness ahead = new Harness(4, null);
    ahead.announce(rbHash);
    ahead.deliverClosure();
    ahead.tick(ANNOUNCE + 1, 0);
    ahead.wakeAtOpen();
    assertEquals(1, ahead.svc.presignCasts());

    Harness inline = new Harness(4, null);
    inline.svc.setVotePresign(false);
    inline.announce(rbHash);
    inline.deliverClosure();
    inline.tick(ANNOUNCE + 1, 0);
    inline.tick(ANNOUNCE + 3, 0);

    Map<Integer, byte[]> a = ahead.sigsBySeat();
    Map<Integer, byte[]> b = inline.sigsBySeat();
    assertEquals(b.keySet(), a.keySet(), "the same seats");
    for (Integer seat : a.keySet()) {
      assertArrayEquals(b.get(seat), a.get(seat), "seat " + seat + ": the same signature");
    }
    assertSignedBy(ahead, rbHash);
  }

  @Test
  @DisplayName("(+) seen2closure dates the closure's arrival, not the vote gate's first look")
  void closureHeldIsDatedByItsArrival() throws InterruptedException {
    Harness h = new Harness(4, null);
    h.svc.setVotePresign(false); // the diagnostic does not depend on pre-signing
    byte[] rbHash = rb(8);
    h.announce(rbHash);
    h.deliverClosure();
    long arrived = System.currentTimeMillis();
    Thread.sleep(60);

    h.tick(ANNOUNCE + 3, 0); // the gate first looks 60 ms after the arrival

    LeiosProducerService.RbContext ctx = h.svc.contextFor(rbHash);
    assertTrue(ctx.closureHeldMillis != 0, "stamped");
    assertTrue(
        ctx.closureHeldMillis <= arrived,
        "held at the deposit (" + ctx.closureHeldMillis + "), not at the gate (> " + arrived + ")");
  }

  @Test
  @DisplayName("(+) the pulse right behind an armed wake does not cast: one publish, not two")
  void pulseDefersToTheArmedWakeSoSeatsAreNotSplit() {
    Harness h = new Harness(4, WireGeneration.W49);
    h.announce(rb(9));
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);

    h.tick(ANNOUNCE + 3, 5); // the pulse lands 5 ms past the boundary, before the wake has run
    assertEquals(List.of(), h.batchSizes, "the pulse leaves an RB with a pending wake alone");

    h.wakeAtOpen();
    h.tick(ANNOUNCE + 3, 10);
    assertEquals(List.of(4), h.batchSizes, "every seat in ONE publish, by the wake");
    assertEquals(1, h.svc.presignCasts());
  }

  @Test
  @DisplayName("(+) a wake that never fires: the pulse casts once its target is 250 ms past")
  void lostWakeFallsBackToThePulseAfterTheGrace() {
    Harness h = new Harness(4, null);
    h.announce(rb(10));
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);

    h.tick(ANNOUNCE + 3, LeiosProducerService.WAKE_GRACE_MILLIS); // still within the grace
    assertEquals(List.of(), h.batchSizes);

    h.tick(ANNOUNCE + 3, LeiosProducerService.WAKE_GRACE_MILLIS + 1);
    assertEquals(List.of(4), h.batchSizes, "past the grace the pulse casts, pre-signed");
    assertEquals(1, h.svc.presignCasts());
  }

  @Test
  @DisplayName("(+) leadMs: the wake releases at voteFrom − lead and never before that")
  void leadReleasesAtVoteFromMinusLeadNeverBefore() {
    Harness h = new Harness(4, null);
    h.svc.setVoteWakeTiming(0, 20);
    h.announce(rb(11));
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);
    assertEquals(List.of(1980L), h.waker.delays, "armed for voteFrom − 20 ms");

    h.slot.set(ANNOUNCE + 2);
    h.wall.set(OPEN - 21);
    h.waker.runNext();
    assertEquals(List.of(), h.batchSizes, "1 ms before voteFrom − lead: nothing published");

    h.wall.set(OPEN - 20);
    h.waker.runNext();
    assertEquals(List.of(4), h.batchSizes, "at voteFrom − lead: one batch");
  }

  @Test
  @DisplayName("(+) the wake is scheduled spinPreBoundaryMs early, to spin the rest")
  void wakeIsScheduledTheSpinWindowEarly() {
    Harness h = new Harness(4, null);
    h.svc.setVoteWakeTiming(15, 0);
    h.announce(rb(12));
    h.deliverClosure();
    h.tick(ANNOUNCE + 1, 0);
    assertEquals(List.of(1985L), h.waker.delays);
  }

  @Test
  @DisplayName("(+) bean.leios.vote.leadMs is clamped to [0, 50]")
  void leadIsClamped() {
    assertEquals(0, LeiosProducerService.clampVoteLeadMillis(-5));
    assertEquals(20, LeiosProducerService.clampVoteLeadMillis(20));
    assertEquals(50, LeiosProducerService.clampVoteLeadMillis(500));
  }

  /** Every published vote carries exactly the signature of its pool's secret over this RB. */
  private static void assertSignedBy(Harness h, byte[] rbHash) {
    byte[] message = LeiosVoteTally.signableMessage(rbHash);
    List<byte[]> expected = new ArrayList<>();
    for (byte[] p : h.locals) {
      expected.add(BlsVote.signDemoVote(LeiosTestStake.secretFor(p), message));
    }
    for (DemoLeiosNotify.Vote v : h.all) {
      assertTrue(
          expected.stream().anyMatch(sig -> java.util.Arrays.equals(sig, v.signature())),
          "seat " + v.voterId() + " carries one of our pools' signatures over this RB");
    }
  }
}
