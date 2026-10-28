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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.ProducerService.PoolProducer;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Plan item 4a, the re-arm state machine in isolation: a fake world (tip, reconciled point,
 * reconcile counter), a same-thread runner and a hand-set clock. Each body records the tip it was
 * computed for, so "never a body built on the old tip" is checked on the body itself, not only on
 * the key.
 */
final class ForgeBodyPrebuildRearmTest {

  private static final long SLOT = 100L;
  private static final Instant START = Instant.parse("2026-01-01T00:01:40Z");

  /** The fake chain/mempool world the key and the signal read. */
  private static final class World implements ForgeBodyPrebuild.RearmSignal {
    final AtomicReference<String> tip = new AtomicReference<>("A");
    final AtomicReference<String> reconciledTip = new AtomicReference<>("A");
    final AtomicLong version = new AtomicLong();
    final AtomicLong publishGeneration = new AtomicLong();
    final AtomicLong nowMs = new AtomicLong(); // milliseconds before START, counting down
    final AtomicInteger computes = new AtomicInteger();
    final AtomicInteger concurrent = new AtomicInteger();
    final AtomicInteger maxConcurrent = new AtomicInteger();
    final AtomicReference<Runnable> duringCompute = new AtomicReference<>();
    final ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    ForgeBodyPrebuild pb;

    World() {
      nowMs.set(400);
    }

    java.time.InstantSource clock() {
      return () -> START.minusMillis(nowMs.get());
    }

    ForgeBodyKey key(long slot) {
      return new ForgeBodyKey(
          slot,
          tip.get(),
          "7:" + reconciledTip.get(),
          publishGeneration.get(),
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
      int c = concurrent.incrementAndGet();
      maxConcurrent.accumulateAndGet(c, Math::max);
      try {
        computes.incrementAndGet();
        String builtOn = tip.get();
        Runnable r = duringCompute.getAndSet(null);
        if (r != null) {
          r.run();
        }
        return new ForgeBodyPrebuild.Built(List.of(), List.of(), List.of(), null, builtOn);
      } finally {
        concurrent.decrementAndGet();
      }
    }

    /**
     * A block is adopted at {@code atMsBeforeStart}: the tip moves, then the mempool reconciles.
     */
    void adopt(String newTip, long atMsBeforeStart) {
      nowMs.set(atMsBeforeStart);
      tip.set(newTip);
      pb.pumpRearm(); // the tip alone is no trigger
      reconciledTip.set(newTip);
      publishGeneration.incrementAndGet(); // the adopted block's txs left the mempool
      version.incrementAndGet();
      pb.pumpRearm();
    }

    @Override
    public long version() {
      return version.get();
    }

    @Override
    public void await(long lastSeen, Duration timeout) {
      throw new AssertionError("the deterministic tests never block");
    }
  }

  private String savedRearm;
  private String savedMin;

  @BeforeEach
  void flagsOn() {
    savedRearm = System.getProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    savedMin = System.getProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY);
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    System.setProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, "150");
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

  private static World armed() {
    World w = new World();
    w.pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    w.pb.armRearm(w);
    w.pb.prebuild(SLOT, START, w.clock()); // at S-400 ms; builds on tip A
    return w;
  }

  @Test
  void aReconcileBeforeTheSlotRebuildsAndTheSlotHitsOnTheNewTip() {
    World w = armed();
    assertEquals(1, w.computes.get());

    w.adopt("B", 300);

    assertEquals(2, w.computes.get(), "re-armed once");
    w.nowMs.set(0);
    ForgeBodyPrebuild.Take take = w.pb.take(SLOT);
    assertEquals("hit", take.status());
    assertEquals("B", take.built().preparedEb(), "the body was built on the NEW tip");
    assertEquals(1L, w.stats.rearms("started"));
  }

  @Test
  void withTheFlagOffTheSameAdoptionIsAMissOnTheTip() {
    System.clearProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    World w = armed();

    w.adopt("B", 300);

    assertEquals(1, w.computes.get(), "no re-arm");
    assertEquals("miss(tip)", w.pb.take(SLOT).status());
  }

  @Test
  void aTipChangeAloneIsNoTriggerAndTheOldBodyIsNeverServed() {
    World w = armed();
    w.tip.set("B");
    w.pb.pumpRearm();
    assertEquals(1, w.computes.get(), "a raw tip change does not re-arm");
    assertEquals("miss(tip)", w.pb.take(SLOT).status());
  }

  @Test
  void aReconcileWithTooLittleTimeLeftFallsBackToAFreshBuild() {
    World w = armed();

    w.adopt("B", 149); // less than the 150 ms a build is assumed to need

    assertEquals(1, w.computes.get());
    assertEquals(1L, w.stats.rearms("late"));
    assertEquals("miss(tip)", w.pb.take(SLOT).status());
  }

  @Test
  void theBoundaryOfTheTimeBoundIsInclusive() {
    World w = armed();
    w.adopt("B", 150);
    assertEquals(2, w.computes.get());
    assertEquals("hit", w.pb.take(SLOT).status());
  }

  @Test
  void aReconcileThatChangedNothingTheKeyDependsOnDoesNotRebuild() {
    World w = armed();
    w.version.incrementAndGet(); // the same point republished
    w.pb.pumpRearm();
    assertEquals(1, w.computes.get());
    assertEquals("hit", w.pb.take(SLOT).status());
  }

  @Test
  void aPublishGenerationMoveAtAReconcileRebuilds() {
    World w = armed();
    w.nowMs.set(250);
    w.publishGeneration.incrementAndGet(); // a removal, re-indexed
    w.version.incrementAndGet();
    w.pb.pumpRearm();
    assertEquals(2, w.computes.get());
    assertEquals("hit", w.pb.take(SLOT).status());
  }

  @Test
  void reconcilesDuringABuildCoalesceIntoOneFollowUpAndTheStaleBuildDoesNotPublish() {
    World w = new World();
    w.pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    w.pb.armRearm(w);
    // Three adoptions land while the first build is in flight (it started on tip A).
    w.duringCompute.set(
        () -> {
          w.adopt("B", 350);
          w.adopt("C", 330);
          w.adopt("D", 310);
        });

    w.pb.prebuild(SLOT, START, w.clock());

    assertEquals(2, w.computes.get(), "the first build plus ONE coalesced follow-up");
    assertEquals(1, w.maxConcurrent.get(), "never two builds in flight");
    w.nowMs.set(0);
    ForgeBodyPrebuild.Take take = w.pb.take(SLOT);
    assertEquals("hit", take.status());
    assertEquals(
        "D", take.built().preparedEb(), "latest request wins; the stale build never ran on");
  }

  @Test
  void aConsumedSlotIsNeverReArmed() {
    World w = armed();
    assertEquals("hit", w.pb.take(SLOT).status());

    w.adopt("B", 100); // the TIP_MOVED situation: the slot was already taken

    assertEquals(1, w.computes.get(), "tombstone: nothing re-armed");
    assertEquals("miss(none)", w.pb.take(SLOT).status(), "the re-forge builds fresh");
  }

  @Test
  void aWorkerFinishingAfterTakeDoesNotPublishForTheConsumedSlot() {
    World w = new World();
    w.pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    w.pb.armRearm(w);
    AtomicReference<ForgeBodyPrebuild.Take> taken = new AtomicReference<>();
    w.duringCompute.set(() -> taken.set(w.pb.take(SLOT))); // the slot fires while we build

    w.pb.prebuild(SLOT, START, w.clock());

    assertNull(taken.get().built());
    assertEquals("miss(inflight)", taken.get().status());
    assertEquals("miss(none)", w.pb.take(SLOT).status(), "the late body was never stored");
  }

  @Test
  void aPendingFollowUpIsDroppedWhenItsSlotIsTaken() {
    World w = new World();
    w.pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    w.pb.armRearm(w);
    w.duringCompute.set(
        () -> {
          w.adopt("B", 300); // queues the follow-up
          w.pb.take(SLOT); // then the slot is taken before the first build returns
        });

    w.pb.prebuild(SLOT, START, w.clock());

    assertEquals(1, w.computes.get(), "the follow-up never started");
    assertEquals("miss(none)", w.pb.take(SLOT).status());
  }

  @Test
  void aSecondTakeForTheSameSlotIsAMissAsBefore() {
    World w = armed();
    w.adopt("B", 300);
    assertEquals("hit", w.pb.take(SLOT).status());
    assertEquals("miss(none)", w.pb.take(SLOT).status());
  }

  @Test
  void aTipMovedBeforeReconcileThenAReconcileAfterTheMarginStaysFresh() {
    World w = armed();
    w.tip.set("B");
    w.pb.pumpRearm(); // no signal yet
    w.nowMs.set(40);
    w.reconciledTip.set("B");
    w.publishGeneration.incrementAndGet();
    w.version.incrementAndGet();
    w.pb.pumpRearm();
    assertEquals(1, w.computes.get());
    assertEquals(1L, w.stats.rearms("late"));
    assertEquals("miss(tip)", w.pb.take(SLOT).status());
  }

  @Test
  void aMeasuredLongBuildRaisesTheTimeBoundAboveTheFloor() throws Exception {
    World w = new World();
    w.pb =
        new ForgeBodyPrebuild(
            400L,
            w::key,
            k -> {
              try {
                Thread.sleep(40);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return w.compute(k);
            },
            w.stats,
            Runnable::run);
    w.pb.armRearm(w);
    System.setProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, "10");
    w.pb.prebuild(SLOT, START, w.clock());

    w.adopt("B", 30); // 30 ms left: above the 10 ms floor, below the measured ~40 ms build

    assertEquals(1, w.computes.get());
    assertEquals(1L, w.stats.rearms("late"));
  }

  @Test
  void aNewSlotArmsFreshAfterTheOldOneIsTaken() {
    World w = armed();
    assertEquals("hit", w.pb.take(SLOT).status());
    w.nowMs.set(400);
    w.pb.prebuild(SLOT + 1, START.plusSeconds(1), w.clock());
    assertEquals(2, w.computes.get());
    w.adopt("B", 300);
    assertEquals(3, w.computes.get());
    assertEquals("hit", w.pb.take(SLOT + 1).status());
  }

  // ---- the producer loop's trigger arms the re-arm
  // -----------------------------------------------

  private static final com.zw3rk.bean.consensus.runtime.EpochSchedule EPOCHS =
      new com.zw3rk.bean.consensus.runtime.EpochSchedule(50, 0, 0, 50);

  private static LeadershipScheduleProvider provider() {
    Map<Long, byte[]> eta = new HashMap<>();
    byte[] n = new byte[32];
    Arrays.fill(n, (byte) 7);
    eta.put(3L, n);
    Map<Long, Ratio> s = new HashMap<>();
    s.put(3L, Ratio.of(1, 1));
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            Ratio.ONE,
            10,
            eta::get,
            List.of(Vrf.keypairFromSeed(new byte[Vrf.SEED_SIZE]).secretKey()),
            List.of(s::get));
    p.install(3, p.buildFor(3, 155).orElseThrow());
    return p;
  }

  @Test
  void prebuildNextLeaderSlotPassesTheBoundaryAndClockSoTheReArmFires() throws Exception {
    World w = new World();
    w.pb = new ForgeBodyPrebuild(400L, w::key, w::compute, w.stats, Runnable::run);
    w.pb.armRearm(w);
    Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
    SimulatedLoopClock sim = new SimulatedLoopClock(t0, (start, ms) -> 0L);
    Instant boundary = t0.plusMillis(900);
    PoolProducer pool = new PoolProducer(null, null, "ab", null, null, w.pb);

    // The loop sleeps to boundary-400 ms, then starts the build on tip A.
    ProducerService.prebuildNextLeaderSlot(List.of(pool), provider(), 160L, boundary, sim);
    assertEquals(1, w.computes.get());
    assertEquals(500L, Duration.between(t0, sim.now()).toMillis());

    // An adoption 250 ms before the boundary (simulated time 650 ms): the re-arm needs `start` and
    // `clock` from the trigger to judge the time left.
    sim.advance(150);
    w.tip.set("B");
    w.reconciledTip.set("B");
    w.publishGeneration.incrementAndGet();
    w.version.incrementAndGet();
    w.pb.pumpRearm();

    assertEquals(2, w.computes.get());
    assertTrue(w.pb.take(160L).status().equals("hit"));
  }
}
