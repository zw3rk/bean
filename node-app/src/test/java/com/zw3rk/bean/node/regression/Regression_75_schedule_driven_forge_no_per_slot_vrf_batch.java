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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.forge.LeadershipSchedule;
import com.zw3rk.bean.node.forge.ProducerService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for #75 (forge announce lag), on top of the #104 shared-producer-thread consolidation.
 *
 * <p><b>The bug.</b> #104 made the block producer a single thread that, each slot, ran {@code
 * produceAll} — a serial loop that called {@code produce()} (a full VRF leader check) for
 * <em>every</em> one of the node's ~20 pools. The one elected pool therefore forged only
 * <em>after</em> the other ~19 pools' VRF checks finished: measured at ~7-20 ms after slot start
 * while the elected pool's own work was ~1-3 ms — a serial-VRF gap on every forge that delayed the
 * block announce and lost same-height races.
 *
 * <p><b>The fix.</b> The producer consults a precomputed per-epoch {@link LeadershipSchedule}: a
 * non-led slot runs no VRF for any pool, and a led slot runs {@code produce()} only for the elected
 * pool(s) ({@link ProducerService#produceScheduled}). So the announce-critical work is O(elected),
 * <b>independent of pool count</b> — the property this regression pins.
 */
final class Regression_75_schedule_driven_forge_no_per_slot_vrf_batch {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2022-10-25T00:00:00Z"), ZoneOffset.UTC);

  /**
   * A stub pool whose {@code produce()} increments {@code produceCalls} and forges a placeholder
   * iff {@code leads} — so we can count exactly how many pools' leadership/VRF step ran, with no
   * crypto.
   */
  private static ProducerService.PoolProducer stubPool(boolean leads, AtomicInteger produceCalls) {
    BlockProducer.ForgeFn fn =
        (wallClock, nonce, sigma, f) -> {
          produceCalls.incrementAndGet();
          return leads
              ? Optional.of(
                  new ForgeLoop.Forged(
                      0, 0, new byte[] {1}, new byte[] {2}, new byte[] {3}, new byte[] {4}, null))
              : Optional.empty();
        };
    BlockProducer producer =
        new BlockProducer(
            fn,
            wallClock -> 0L,
            EpochSchedule.forNetwork("preview"),
            0L,
            Ratio.of(1, 1),
            null,
            0L,
            epoch -> Ratio.of(1, 1),
            epoch -> new byte[] {9}); // followEpochNonce ≠ null ⇒ no own-nonce maintenance
    return new ProducerService.PoolProducer(producer, null, "stub", new AtomicLong(), null);
  }

  /** {@code n} pools that would all lead, sharing one produce()-call counter. */
  private static List<ProducerService.PoolProducer> leadingPools(int n, AtomicInteger calls) {
    List<ProducerService.PoolProducer> pools = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      pools.add(stubPool(true, calls));
    }
    return pools;
  }

  @Test
  void scheduleDrivenForgeReplacesThePerSlotVrfBatchWithAnElectedOnlyForge() {
    int n = 20; // the live node's ~20 pools
    AtomicInteger calls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools = leadingPools(n, calls);

    // The pre-#75 batch: produceAll ran one VRF leader check per pool, every slot.
    ProducerService.produceAll(pools, CLOCK, () -> true);
    assertEquals(n, calls.get(), "the old consolidated step ran a VRF leader check for EVERY pool");

    // #75: the schedule elects ONE pool (index 13); only its produce() runs.
    calls.set(0);
    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {13}, CLOCK, () -> true);
    assertEquals(1, calls.get(), "schedule-driven: only the elected pool's produce()/VRF runs");
    assertEquals(
        n, outcomes.size(), "…yet every pool still yields a leadership outcome (telemetry)");
    assertEquals(
        1,
        outcomes.stream().filter(o -> o.forged().isPresent()).count(),
        "exactly the elected pool forged");
  }

  @Test
  void announceCriticalPathWorkDoesNotScaleWithPoolCount() {
    // The core #75 property: the produce()-call count on the announce-critical path depends on how
    // many pools are ELECTED this slot, never on how many pools the node runs.
    for (int n : new int[] {2, 10, 50}) {
      AtomicInteger nonLed = new AtomicInteger();
      ProducerService.produceScheduled(leadingPools(n, nonLed), new int[] {}, CLOCK, () -> true);
      assertEquals(
          0,
          nonLed.get(),
          "a non-led slot runs NO produce() regardless of pool count (n=" + n + ")");

      AtomicInteger oneLed = new AtomicInteger();
      ProducerService.produceScheduled(leadingPools(n, oneLed), new int[] {0}, CLOCK, () -> true);
      assertEquals(
          1, oneLed.get(), "a single-leader slot runs exactly one produce() regardless of n=" + n);
    }
  }

  @Test
  void aRealScheduleLookupDrivesTheNoBatchStepEndToEnd() {
    // Tie the real precomputed schedule to the no-batch step: the schedule's leadersAt(slot)
    // indices
    // are exactly the pools produceScheduled runs. Build a real 3-pool schedule (real VRF), then
    // for
    // a non-led slot expect 0 produce() and for a led slot expect exactly the elected count — never
    // the pool count.
    byte[] eta = new byte[32];
    for (int i = 0; i < eta.length; i++) {
      eta[i] = (byte) (5 + i);
    }
    Ratio f = Ratio.of(1, 20);
    List<byte[]> keys = new ArrayList<>();
    List<LeadershipSchedule.PoolLeadershipInputs> inputs = new ArrayList<>();
    for (int p = 0; p < 3; p++) {
      byte[] seed = new byte[SodiumVrf.SEED_SIZE];
      for (int i = 0; i < seed.length; i++) {
        seed[i] = (byte) (10 * (p + 1) + i);
      }
      byte[] sk = SodiumVrf.keypairFromSeed(seed).secretKey();
      keys.add(sk);
      inputs.add(new LeadershipSchedule.PoolLeadershipInputs(sk, Ratio.of(1, 3)));
    }
    long from = 1000;
    long to = 2000;
    LeadershipSchedule schedule = LeadershipSchedule.compute(1, from, to, eta, f, inputs);

    long nonLedSlot = -1;
    long ledSlot = -1;
    for (long slot = from; slot < to && (nonLedSlot < 0 || ledSlot < 0); slot++) {
      if (schedule.anyLeadsAt(slot)) {
        if (ledSlot < 0) {
          ledSlot = slot;
        }
      } else if (nonLedSlot < 0) {
        nonLedSlot = slot;
      }
    }
    assertTrue(nonLedSlot >= 0, "the sweep must contain a non-led slot");
    assertTrue(ledSlot >= 0, "the sweep must contain a led slot");

    // Non-led slot: 0 produce() calls (the batch is skipped).
    AtomicInteger nonLedCalls = new AtomicInteger();
    ProducerService.produceScheduled(
        leadingPools(3, nonLedCalls), schedule.leadersAt(nonLedSlot), CLOCK, () -> true);
    assertEquals(0, nonLedCalls.get(), "a scheduled non-led slot runs no produce()/VRF");

    // Led slot: exactly as many produce() calls as the schedule elected (1 or 2), not 3.
    AtomicInteger ledCalls = new AtomicInteger();
    int elected = schedule.leadersAt(ledSlot).length;
    ProducerService.produceScheduled(
        leadingPools(3, ledCalls), schedule.leadersAt(ledSlot), CLOCK, () -> true);
    assertEquals(
        elected, ledCalls.get(), "a led slot runs produce() for exactly the elected pools");
    assertTrue(elected >= 1 && elected < 3, "the elected count is below the pool count");
  }
}
