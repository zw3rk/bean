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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The producer loop starts the next leader slot's body pre-build {@code prebuildMs} before its
 * boundary, only for a slot the schedule says is led, and never when pre-building is off.
 */
final class ProducerServicePrebuildTriggerTest {

  private static final com.zw3rk.bean.consensus.runtime.EpochSchedule EPOCHS =
      new com.zw3rk.bean.consensus.runtime.EpochSchedule(50, 0, 0, 50);

  private static LeadershipScheduleProvider provider(Ratio sigma) {
    return provider(sigma, true);
  }

  /**
   * {@code member} is whether the pool is in the epoch's stake distribution. At f=1 a present
   * zero-stake member still leads (a832fe4a2); only an absent pool leads nothing.
   */
  private static LeadershipScheduleProvider provider(Ratio sigma, boolean member) {
    Map<Long, byte[]> eta = new HashMap<>();
    byte[] n = new byte[32];
    Arrays.fill(n, (byte) 7);
    eta.put(3L, n);
    Map<Long, Ratio> s = new HashMap<>();
    s.put(3L, sigma);
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            Ratio.ONE,
            10,
            eta::get,
            List.of(Vrf.keypairFromSeed(new byte[Vrf.SEED_SIZE]).secretKey()),
            List.of(s::get),
            null,
            List.of(e -> member));
    p.install(3, p.buildFor(3, 155).orElseThrow());
    return p;
  }

  private static PoolProducer pool(ForgeBodyPrebuild prebuild) {
    return new PoolProducer(null, null, "ab", null, null, prebuild);
  }

  /** A pre-build whose key read records the slot it was started for (and stores nothing). */
  private static ForgeBodyPrebuild recording(long ms, AtomicLong slot, CountDownLatch ran) {
    return new ForgeBodyPrebuild(
        ms,
        s -> {
          slot.set(s);
          ran.countDown();
          return null;
        },
        s -> null,
        null);
  }

  @Test
  void aLedNextSlotStartsThePrebuildAheadOfItsBoundary() throws Exception {
    AtomicLong slot = new AtomicLong(-1);
    CountDownLatch ran = new CountDownLatch(1);
    ForgeBodyPrebuild pb = recording(400L, slot, ran);
    Instant start = Instant.now().plusMillis(500);

    long t0 = System.nanoTime();
    ProducerService.prebuildNextLeaderSlot(
        List.of(pool(pb)), provider(Ratio.of(1, 1)), 160L, start);
    long sleptMs = (System.nanoTime() - t0) / 1_000_000;

    assertTrue(ran.await(5, TimeUnit.SECONDS), "the pre-build ran");
    assertEquals(160L, slot.get(), "for the NEXT slot");
    assertTrue(
        sleptMs >= 60 && sleptMs < 400,
        "it waited until ~prebuildMs before the boundary: " + sleptMs);
    pb.close();
  }

  @Test
  void aSlotNobodyLeadsOrAnOffSwitchStartsNothing() throws Exception {
    AtomicLong slot = new AtomicLong(-1);
    CountDownLatch ran = new CountDownLatch(1);
    ForgeBodyPrebuild on = recording(400L, slot, ran);
    ForgeBodyPrebuild off = recording(0L, slot, ran);
    Instant start = Instant.now().plusMillis(500);

    // sigma 0 and absent from the distribution: the pool leads nothing, so there is nothing to
    // pre-build for.
    ProducerService.prebuildNextLeaderSlot(
        List.of(pool(on)), provider(Ratio.ZERO, false), 160L, start);
    // pre-building off for the elected pool.
    ProducerService.prebuildNextLeaderSlot(
        List.of(pool(off)), provider(Ratio.of(1, 1)), 160L, start);
    // no schedule at all.
    ProducerService.prebuildNextLeaderSlot(List.of(pool(on)), null, 160L, start);

    assertFalse(ran.await(300, TimeUnit.MILLISECONDS), "nothing was started");
    on.close();
  }

  /**
   * The leader slot is forged at the boundary, not a slot late: after the pre-build sleep (which
   * consumes ~prebuildMs of the wait) the boundary wait must be measured from a fresh clock read,
   * in the spin and the plain-sleep mode alike.
   */
  private static void assertForgeAtBoundaryAfterPrebuildSleep(boolean spin) throws Exception {
    AtomicLong slot = new AtomicLong(-1);
    ForgeBodyPrebuild pb = recording(400L, slot, new CountDownLatch(1));
    Instant boundary = Instant.now().plusMillis(700);

    ProducerService.prebuildNextLeaderSlot(
        List.of(pool(pb)), provider(Ratio.of(1, 1)), 160L, boundary); // sleeps ~300 ms
    ProducerService.waitForBoundary(spin, 25L, boundary);
    long lateMs = Duration.between(boundary, Instant.now()).toMillis();

    assertTrue(lateMs >= 0, "never before the boundary: " + lateMs);
    assertTrue(lateMs < 150, "at the boundary, not ~a pre-build sleep (or a slot) late: " + lateMs);
    pb.close();
  }

  @Test
  void theSpinModeForgesAtTheBoundaryAfterAPrebuildSleep() throws Exception {
    assertForgeAtBoundaryAfterPrebuildSleep(true);
  }

  @Test
  void theDefaultSleepModeForgesAtTheBoundaryAfterAPrebuildSleep() throws Exception {
    assertForgeAtBoundaryAfterPrebuildSleep(false);
  }
}
