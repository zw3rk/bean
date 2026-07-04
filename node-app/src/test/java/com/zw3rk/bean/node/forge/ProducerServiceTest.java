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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochSchedule;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * #71 spin-to-boundary: how long the producer sleeps before busy-spinning the last stretch to the
 * slot boundary. Pure (no clock), so the policy is unit-testable; the busy-spin itself is
 * wall-clock and validated by the live {@code forge-metrics} wake_ms.
 *
 * <p>#104 forge-thread consolidation: the consolidated per-slot step ({@link
 * ProducerService#produceAll}) must forge <em>every</em> leading pool in one pass — the whole point
 * of replacing one busy-spinning thread per pool with a single shared one — and honour the
 * chain-level {@code mayForge} veto once for the whole slot.
 */
final class ProducerServiceTest {

  private static final Instant START = Instant.parse("2022-10-25T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(START, ZoneOffset.UTC);

  /**
   * A stub pool whose {@link com.zw3rk.bean.node.forge.BlockProducer#produce produce} forges
   * a placeholder block iff {@code leads}, counting its invocations in {@code produceCalls}. A
   * non-null {@code followEpochNonce} means {@code produce} never touches the (here unused) Praos
   * nonces, so the leadership/forge step is exercised without any crypto — the helper is what we
   * are testing, not the forge itself.
   */
  private static ProducerService.PoolProducer stubPool(boolean leads, AtomicInteger produceCalls) {
    return stubPool(leads, produceCalls, epoch -> new byte[] {9}, epoch -> Ratio.of(1, 1));
  }

  private static ProducerService.PoolProducer stubPool(
      boolean leads,
      AtomicInteger produceCalls,
      BlockProducer.FollowEpochNonce followEpochNonce,
      LongFunction<Ratio> sigmaForEpoch) {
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
            wallClock -> 0L, // slot 0
            EpochSchedule.forNetwork("preview"),
            0L, // stabilityWindow — unused (followEpochNonce supplied)
            Ratio.of(1, 1),
            null, // seedNonces — unused (followEpochNonce supplied)
            0L, // seedEpoch
            sigmaForEpoch,
            followEpochNonce); // followEpochNonce ≠ null ⇒ no own-nonce maintenance
    // loop + onForged are irrelevant to produceAll (only the forged-block emission reads them).
    return new ProducerService.PoolProducer(producer, null, "stub-pool", new AtomicLong(), null);
  }

  @Test
  void consolidatedStepForgesEveryLeadingPool() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, produceCalls),
            stubPool(false, produceCalls),
            stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes = ProducerService.produceAll(pools, CLOCK, () -> true);

    long forged = outcomes.stream().filter(o -> o.forged().isPresent()).count();
    assertEquals(2, forged, "both leading pools forge in the shared step — not just the first");
    assertEquals(3, produceCalls.get(), "every pool's produce() is consulted exactly once");
    assertEquals(BlockProducer.OutcomeReason.FORGED, outcomes.get(0).reason());
    assertEquals(Boolean.TRUE, outcomes.get(0).eligibleLed());
    assertEquals(BlockProducer.OutcomeReason.NOT_LED, outcomes.get(1).reason());
    assertEquals(Boolean.FALSE, outcomes.get(1).eligibleLed());
  }

  @Test
  void consolidatedStepForgesNothingWhenMayForgeVetoes() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceAll(pools, CLOCK, () -> false);

    assertEquals(2, outcomes.size(), "a chain-level mayForge veto is now observable per pool");
    assertTrue(outcomes.stream().allMatch(o -> o.forged().isEmpty()));
    assertTrue(
        outcomes.stream().allMatch(o -> o.reason() == BlockProducer.OutcomeReason.CHAIN_VETO));
    assertTrue(
        outcomes.stream().allMatch(o -> o.eligibleLed() == null), "leadership was not evaluated");
    assertEquals(0, produceCalls.get(), "produce() is never called when the slot is vetoed");
  }

  @Test
  void scheduledStepRunsProduceOnlyForElectedPools() {
    // All three pools WOULD lead, but the precomputed schedule elected only pools 0 and 2 for this
    // slot. The schedule-driven step must run produce() (the VRF leader check + forge) for exactly
    // those, and never even consult the un-elected pool — the whole #75 point.
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, produceCalls),
            stubPool(true, produceCalls),
            stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0, 2}, CLOCK, () -> true);

    assertEquals(2, produceCalls.get(), "produce() runs ONLY for the elected pools, not all three");
    assertEquals(3, outcomes.size(), "one outcome per pool (per-pool leadership telemetry parity)");
    assertEquals(
        2,
        outcomes.stream().filter(o -> o.forged().isPresent()).count(),
        "both elected pools forged");
    assertTrue(
        outcomes.get(1).forged().isEmpty(),
        "the un-elected pool has no forged outcome and was never consulted");
    assertEquals(Boolean.TRUE, outcomes.get(0).eligibleLed());
    assertEquals(Boolean.FALSE, outcomes.get(1).eligibleLed());
    assertEquals(Boolean.TRUE, outcomes.get(2).eligibleLed());
  }

  @Test
  void scheduledStepRunsNoProduceWhenNoPoolLeadsTheSlot() {
    // A slot the schedule shows no leader for: no pool's produce() (and thus no VRF check) runs —
    // the batch is skipped entirely.
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {}, CLOCK, () -> true);

    assertEquals(0, produceCalls.get(), "a non-led slot runs NO produce()/VRF for any pool");
    assertEquals(2, outcomes.size(), "still one (empty) outcome per pool for telemetry");
    assertTrue(outcomes.stream().allMatch(o -> o.forged().isEmpty()), "nobody forged");
    assertTrue(
        outcomes.stream().allMatch(o -> o.reason() == BlockProducer.OutcomeReason.NOT_LED),
        "non-led slots are explicit");
    assertTrue(outcomes.stream().allMatch(o -> Boolean.FALSE.equals(o.eligibleLed())));
  }

  @Test
  void scheduledStepHonoursTheMayForgeVeto() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0, 1}, CLOCK, () -> false);

    assertEquals(2, outcomes.size(), "a scheduled veto is attributed to the elected pools");
    assertTrue(outcomes.stream().allMatch(o -> o.forged().isEmpty()));
    assertTrue(
        outcomes.stream().allMatch(o -> o.reason() == BlockProducer.OutcomeReason.FORGE_VETO));
    assertTrue(outcomes.stream().allMatch(o -> Boolean.TRUE.equals(o.eligibleLed())));
    assertEquals(0, produceCalls.get(), "produce() never runs under a veto");
  }

  @Test
  void scheduledLedSlotWithoutEtaStaysInTheEligibleDenominator() {
    AtomicInteger forgeFnCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, forgeFnCalls, epoch -> null, epoch -> Ratio.of(1, 1)));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0}, CLOCK, () -> true);

    assertEquals(1, outcomes.size());
    assertTrue(outcomes.get(0).forged().isEmpty());
    assertEquals(BlockProducer.OutcomeReason.NO_ETA, outcomes.get(0).reason());
    assertEquals(
        Boolean.TRUE,
        outcomes.get(0).eligibleLed(),
        "a scheduled led slot skipped for missing eta remains denominator debt");
    assertEquals(0, forgeFnCalls.get(), "missing eta skips before the forge function");
  }

  @Test
  void scheduledLedSlotWithoutSigmaStaysInTheEligibleDenominator() {
    AtomicInteger forgeFnCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, forgeFnCalls, epoch -> new byte[] {9}, epoch -> null));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0}, CLOCK, () -> true);

    assertEquals(1, outcomes.size());
    assertTrue(outcomes.get(0).forged().isEmpty());
    assertEquals(BlockProducer.OutcomeReason.NO_SIGMA, outcomes.get(0).reason());
    assertEquals(
        Boolean.TRUE,
        outcomes.get(0).eligibleLed(),
        "a scheduled led slot skipped for missing sigma remains denominator debt");
    assertEquals(0, forgeFnCalls.get(), "missing sigma skips before the forge function");
  }

  @Test
  void unscheduledMissingEtaKeepsEligibilityUnknown() {
    AtomicInteger forgeFnCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, forgeFnCalls, epoch -> null, epoch -> Ratio.of(1, 1)));

    List<ProducerService.PoolForge> outcomes = ProducerService.produceAll(pools, CLOCK, () -> true);

    assertEquals(1, outcomes.size());
    assertTrue(outcomes.get(0).forged().isEmpty());
    assertEquals(BlockProducer.OutcomeReason.NO_ETA, outcomes.get(0).reason());
    assertNull(outcomes.get(0).eligibleLed(), "without a schedule, leadership is unknown");
    assertEquals(0, forgeFnCalls.get(), "missing eta skips before the forge function");
  }

  @Test
  void sleepsUntilThePreBoundaryWindow() {
    // now=0, boundary=1000ms, pre-boundary=15ms ⇒ sleep 985ms, then spin the last 15ms.
    assertEquals(985, ProducerService.sleepBeforeSpinMillis(0, 1000, 15));
  }

  @Test
  void sleepsZeroWhenAlreadyInsideTheSpinWindow() {
    // Within pre-boundary of the boundary ⇒ no sleep, spin straight away (never a negative sleep).
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(990, 1000, 15));
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(985, 1000, 15), "exactly at the window");
  }

  @Test
  void sleepsZeroWhenAlreadyPastTheBoundary() {
    // A slot we woke late for (produce overran) ⇒ no sleep, forge immediately.
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(1005, 1000, 15));
  }

  @Test
  void largerPreBoundaryStartsTheSpinEarlier() {
    assertEquals(950, ProducerService.sleepBeforeSpinMillis(0, 1000, 50), "more spin margin");
  }
}
