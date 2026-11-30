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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LocliTraceHookup;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #71 spin-to-boundary: how long the producer sleeps before busy-spinning the last stretch to the
 * slot boundary. Pure (no clock), so the policy is unit-testable; the busy-spin itself is
 * wall-clock and validated by the live {@code forge-metrics} wake_ms.
 *
 * <p>#104 forge-thread consolidation: the consolidated per-slot step ({@link
 * ProducerService#produceAll}) consults pools serially and honours the chain-level {@code mayForge}
 * veto once for the whole slot. The production-only local-slot variant stops after the first
 * successful forge because the node stores one linear chain; later pools are reported as suppressed
 * rather than forming a same-slot parent/child chain.
 */
final class ProducerServiceTest {

  private static final Instant START = Instant.parse("2022-10-25T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(START, ZoneOffset.UTC);

  /**
   * A stub pool whose {@link com.zw3rk.bean.node.forge.BlockProducer#produce produce} forges a
   * placeholder block iff {@code leads}, counting its invocations in {@code produceCalls}. A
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
    return stubPool(leads, produceCalls, followEpochNonce, sigmaForEpoch, new AtomicLong());
  }

  private static ProducerService.PoolProducer stubPool(
      boolean leads,
      AtomicInteger produceCalls,
      BlockProducer.FollowEpochNonce followEpochNonce,
      LongFunction<Ratio> sigmaForEpoch,
      AtomicLong slot) {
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
            wallClock -> slot.get(),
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
  void localSlotStepStopsAfterTheFirstSuccessfulForge() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, produceCalls),
            stubPool(false, produceCalls),
            stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceAllForLocalSlot(pools, CLOCK, () -> true);

    assertEquals(1, outcomes.stream().filter(o -> o.forged().isPresent()).count());
    assertEquals(1, produceCalls.get(), "the production slot pass stops after the first forge");
    assertEquals(BlockProducer.OutcomeReason.FORGED, outcomes.get(0).reason());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(1).reason());
    assertNull(outcomes.get(1).eligibleLed(), "an unconsulted pool's leadership is unknown");
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(2).reason());
  }

  @Test
  void localSlotStepContinuesPastNonLeadersUntilOneForges() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(false, produceCalls),
            stubPool(true, produceCalls),
            stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceAllForLocalSlot(pools, CLOCK, () -> true);

    assertEquals(BlockProducer.OutcomeReason.NOT_LED, outcomes.get(0).reason());
    assertEquals(BlockProducer.OutcomeReason.FORGED, outcomes.get(1).reason());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(2).reason());
    assertEquals(
        2, produceCalls.get(), "a non-leader does not prevent a later elected pool forging");
  }

  @Test
  void suppressionIsScopedToOneSlotAndTheNextSlotRemainsLive() {
    AtomicLong slot = new AtomicLong(10);
    AtomicInteger firstCalls = new AtomicInteger();
    AtomicInteger secondCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, firstCalls, epoch -> new byte[] {9}, epoch -> Ratio.of(1, 1), slot),
            stubPool(true, secondCalls, epoch -> new byte[] {9}, epoch -> Ratio.of(1, 1), slot));

    List<ProducerService.PoolForge> atTen =
        ProducerService.produceAllForLocalSlot(pools, CLOCK, () -> true);
    slot.incrementAndGet();
    List<ProducerService.PoolForge> atEleven =
        ProducerService.produceAllForLocalSlot(pools, CLOCK, () -> true);

    assertEquals(1, atTen.stream().filter(o -> o.forged().isPresent()).count());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, atTen.get(1).reason());
    assertEquals(1, atEleven.stream().filter(o -> o.forged().isPresent()).count());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, atEleven.get(1).reason());
    assertEquals(2, firstCalls.get(), "the winning pool can forge again in the next slot");
    assertEquals(0, secondCalls.get(), "the second eligible pool is suppressed in each slot");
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
  void localScheduledSlotSuppressesLaterElectedPools() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, produceCalls),
            stubPool(true, produceCalls),
            stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduledForLocalSlot(pools, new int[] {0, 2}, CLOCK, () -> true);

    assertEquals(1, produceCalls.get());
    assertEquals(1, outcomes.stream().filter(o -> o.forged().isPresent()).count());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(2).reason());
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

  /**
   * F2: the per-slot cost of the skipped-slot sequence with the trace on — one lock-free tip read
   * plus five line builds, no lock, no ledger work. The bound is generous so it never flakes; the
   * printed mean is the evidence for the parity report.
   */
  @Test
  void skippedSlotSequenceCostsMicrosecondsWithTraceOn() {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));
    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {}, CLOCK, () -> true);
    boolean[] elected = new boolean[] {false, false};
    com.zw3rk.bean.node.LocliForgeCapture capture = new com.zw3rk.bean.node.LocliForgeCapture();
    capture.install();
    com.zw3rk.bean.node.ProducerWiring.setBlockContextTip(() -> Optional.of(SKIPPED_TIP));
    try {
      for (ProducerService.PoolForge outcome : outcomes) {
        ProducerService.maybeEmitScheduleSkippedLeadership(5L, elected, pools, outcome);
      }
      int reps = 3000;
      long start = System.nanoTime();
      for (int i = 0; i < reps; i++) {
        for (ProducerService.PoolForge outcome : outcomes) {
          ProducerService.maybeEmitScheduleSkippedLeadership(5L + i, elected, pools, outcome);
        }
      }
      long meanNanos = (System.nanoTime() - start) / (reps * (long) outcomes.size());
      System.out.println("F2-TRIO-NANOS-PER-SLOT=" + meanNanos);
      assertTrue(
          meanNanos < 1_000_000L,
          "skipped-slot sequence must cost microseconds, got ns=" + meanNanos);
    } finally {
      com.zw3rk.bean.node.ProducerWiring.setBlockContextTip(null);
      capture.uninstall();
    }
  }

  /**
   * A2: a slot no pool leads runs no produce()/VRF, so {@code ForgeLoop} emits nothing — the
   * consolidated loop emits the check plus the schedule's not-leader verdict per pool instead, so
   * locli sees every checked slot.
   */
  @Test
  void scheduleSkippedPoolsEmitLeadershipCheckAndNotLeader(@TempDir Path dir) throws Exception {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {}, CLOCK, () -> true);
    assertEquals(0, produceCalls.get(), "a non-led slot runs no produce()/VRF for any pool");

    String content = emitSkippedVerdicts(dir, outcomes, 5L, new boolean[] {false, false}, pools);

    List<String> updates = content.lines().filter(line -> line.contains("Forge.Loop.")).toList();
    assertEquals(
        10, updates.size(), "check plus trio plus verdict per skipped pool, got: " + content);
    assertSkippedSlotSequence(updates, 0, "Forge.Loop.NodeNotLeader", content);
    assertSkippedSlotSequence(updates, 5, "Forge.Loop.NodeNotLeader", content);
  }

  /**
   * A2: an elected pool that never reaches {@code ForgeLoop} (suppressed behind another pool's
   * forge here) gets its check plus the schedule's leader verdict from the consolidated loop —
   * never from the live VRF path, which did not run.
   */
  @Test
  void scheduleElectedButSuppressedPoolEmitsLeaderVerdict(@TempDir Path dir) throws Exception {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduledForLocalSlot(pools, new int[] {0, 1}, CLOCK, () -> true);
    assertEquals(1, produceCalls.get(), "only the first elected pool forges");
    assertTrue(outcomes.get(0).forged().isPresent());
    assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(1).reason());

    String content = emitSkippedVerdicts(dir, outcomes, 0L, new boolean[] {true, true}, pools);

    List<String> updates = content.lines().filter(line -> line.contains("Forge.Loop.")).toList();
    assertEquals(5, updates.size(), "only the suppressed pool emits, got: " + content);
    assertSkippedSlotSequence(updates, 0, "Forge.Loop.NodeIsLeader", content);
  }

  /**
   * A2: a chain-vetoed slot runs no produce() either, but the schedule still decided leadership —
   * the loop emits the check plus the schedule's verdict per pool.
   */
  @Test
  void vetoedScheduledSlotStillEmitsScheduleVerdicts(@TempDir Path dir) throws Exception {
    AtomicInteger produceCalls = new AtomicInteger();
    List<ProducerService.PoolProducer> pools =
        List.of(stubPool(true, produceCalls), stubPool(true, produceCalls));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0}, CLOCK, () -> false);
    assertEquals(0, produceCalls.get(), "produce() never runs under a veto");

    String content = emitSkippedVerdicts(dir, outcomes, 5L, new boolean[] {true, false}, pools);

    List<String> updates = content.lines().filter(line -> line.contains("Forge.Loop.")).toList();
    assertEquals(
        10, updates.size(), "check plus trio plus verdict per vetoed pool, got: " + content);
    assertSkippedSlotSequence(updates, 0, "Forge.Loop.NodeIsLeader", content);
    assertSkippedSlotSequence(updates, 5, "Forge.Loop.NodeNotLeader", content);
  }

  /** The pinned chain tip the skipped-slot trio renders (block 41 at slot 99). */
  private static final ImmutableDb.StoredBlock SKIPPED_TIP =
      new ImmutableDb.StoredBlock(41L, 99L, new byte[32], new byte[0], new byte[0]);

  static {
    Arrays.fill(SKIPPED_TIP.hash(), (byte) 0xab);
  }

  /**
   * Runs the consolidated loop's schedule-verdict emit over {@code outcomes} with the trace
   * installed on a file sink, returning the file content. Pins the BlockContext tip so the
   * skipped-slot context trio renders deterministic real values.
   */
  private static String emitSkippedVerdicts(
      Path dir,
      List<ProducerService.PoolForge> outcomes,
      long slot,
      boolean[] elected,
      List<ProducerService.PoolProducer> pools)
      throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Path trace = dir.resolve("node.jsonl");
    com.zw3rk.bean.node.ProducerWiring.setBlockContextTip(() -> Optional.of(SKIPPED_TIP));
    try (var install = LocliTraceHookup.maybeInstall(mempool, trace.toString())) {
      assertNotNull(install, "a file spec installs the hookup");
      for (ProducerService.PoolForge outcome : outcomes) {
        ProducerService.maybeEmitScheduleSkippedLeadership(slot, elected, pools, outcome);
      }
    } finally {
      com.zw3rk.bean.node.ProducerWiring.setBlockContextTip(null);
    }
    return Files.readString(trace, StandardCharsets.UTF_8);
  }

  /**
   * F2: one pool's skipped-slot lines, in upstream's order — check, context trio, verdict — with
   * the trio's real tip values.
   */
  private static void assertSkippedSlotSequence(
      List<String> updates, int from, String verdictNs, String content) {
    assertTrue(
        updates.get(from).contains("\"ns\":\"Forge.Loop.StartLeadershipCheck\""),
        "check first, got: " + content);
    assertTrue(
        updates.get(from + 1).contains("\"ns\":\"Forge.Loop.BlockContext\"")
            && updates.get(from + 1).contains("ab".repeat(32) + "@99")
            && updates.get(from + 1).contains("\"tipBlockNo\":42"),
        "context renders the live tip, got: " + content);
    assertTrue(
        updates.get(from + 2).contains("\"ns\":\"Forge.Loop.LedgerState\""),
        "ledger state third, got: " + content);
    assertTrue(
        updates.get(from + 3).contains("\"ns\":\"Forge.Loop.LedgerView\""),
        "ledger view fourth, got: " + content);
    assertTrue(
        updates.get(from + 4).contains("\"ns\":\"" + verdictNs + "\""),
        "verdict last, got: " + content);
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
  void scheduledLedSlotPastEmptyChainHorizonStaysInTheEligibleDenominator() {
    // Fable nit: the EMPTY_CHAIN_PAST_HORIZON reason must pass through outcomeReason and map to
    // unknown/null eligibility exactly like NO_ETA — never forged, never a bare NO_ETA.
    AtomicInteger forgeFnCalls = new AtomicInteger();
    BlockProducer.FollowEpochNonce pastHorizon =
        new BlockProducer.FollowEpochNonce() {
          @Override
          public byte[] forEpoch(long epoch) {
            return new byte[] {9};
          }

          @Override
          public boolean isEmptyChainPastHorizon(long slot) {
            return true;
          }
        };
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, forgeFnCalls, pastHorizon, epoch -> Ratio.of(1, 1)));

    List<ProducerService.PoolForge> outcomes =
        ProducerService.produceScheduled(pools, new int[] {0}, CLOCK, () -> true);

    assertEquals(1, outcomes.size());
    assertTrue(outcomes.get(0).forged().isEmpty());
    assertEquals(
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, outcomes.get(0).reason());
    assertEquals(
        Boolean.TRUE,
        outcomes.get(0).eligibleLed(),
        "a scheduled led slot skipped past the horizon remains denominator debt");
    assertEquals(0, forgeFnCalls.get(), "a past-horizon skip never reaches the forge function");
  }

  @Test
  void unscheduledPastEmptyChainHorizonKeepsEligibilityUnknown() {
    AtomicInteger forgeFnCalls = new AtomicInteger();
    BlockProducer.FollowEpochNonce pastHorizon =
        new BlockProducer.FollowEpochNonce() {
          @Override
          public byte[] forEpoch(long epoch) {
            return new byte[] {9};
          }

          @Override
          public boolean isEmptyChainPastHorizon(long slot) {
            return true;
          }
        };
    List<ProducerService.PoolProducer> pools =
        List.of(
            stubPool(true, forgeFnCalls, pastHorizon, epoch -> Ratio.of(1, 1)));

    List<ProducerService.PoolForge> outcomes = ProducerService.produceAll(pools, CLOCK, () -> true);

    assertEquals(1, outcomes.size());
    assertTrue(outcomes.get(0).forged().isEmpty());
    assertEquals(
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, outcomes.get(0).reason());
    assertNull(outcomes.get(0).eligibleLed(), "without a schedule, leadership is unknown");
    assertEquals(0, forgeFnCalls.get(), "a past-horizon skip never reaches the forge function");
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

  // --- KE-1 (#179): pre-produce KES warm keeps the from-base catch-up off the forge path ---

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static byte[] seedBytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * A PoolProducer over a REAL ForgeLoop (opcert at KES period 0); producer/onForged unused here.
   */
  private static ProducerService.PoolProducer realLoopPool(Path dir, int kesSeedByte)
      throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(kesSeedByte, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = seedBytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable" + kesSeedByte)), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
    return new ProducerService.PoolProducer(null, loop, "real-pool", new AtomicLong(), null);
  }

  @Test
  void warmPoolsEvolvesEveryPoolToTheSlotPeriodOffTheForgePath(@TempDir Path dir)
      throws IOException {
    // The consolidated loop calls warmPools BEFORE the produce pass, so the ~30 ms from-base
    // catch-up (0 → currentPeriod) is paid off the forge-timing window and never races the first
    // forge after a (re)start. Two pools start fresh at period 0; warming to a period-4 slot leaves
    // each cache at period 4 with exactly 4 forward steps — so the subsequent forge evolves
    // nothing.
    ProducerService.PoolProducer a = realLoopPool(dir, 1);
    ProducerService.PoolProducer b = realLoopPool(dir, 5);
    List<ProducerService.PoolProducer> pools = List.of(a, b);
    long slot = 4 * SLOTS_PER_KES_PERIOD + 10;

    for (ProducerService.PoolProducer pp : pools) {
      assertEquals(0, pp.loop().kesKeyPeriod(), "each pool starts fresh at period 0");
      assertEquals(0L, pp.loop().kesEvolutions(), "…with no evolution yet");
    }

    ProducerService.warmPools(pools, slot);

    for (ProducerService.PoolProducer pp : pools) {
      assertEquals(4, pp.loop().kesKeyPeriod(), "warmed forward to the slot's KES period 4");
      assertEquals(4L, pp.loop().kesEvolutions(), "exactly 4 forward steps, off the forge path");
    }

    // Idempotent: a second warm at the same slot does nothing (the boundary is already crossed).
    ProducerService.warmPools(pools, slot);
    for (ProducerService.PoolProducer pp : pools) {
      assertEquals(4L, pp.loop().kesEvolutions(), "re-warming the same period is a no-op");
    }

    // The payoff: a forge at that already-warmed slot performs ZERO forge-path evolution.
    ForgeLoop led = a.loop();
    long before = led.kesEvolutions();
    led.forgeSlot(slot, seedBytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(
        before, led.kesEvolutions(), "the forge after a warm evolves nothing (kes_evolve ~0)");
  }

  @Test
  void runConsolidatedBacksOffWhenCollaboratorThrowsRuntimeException(@TempDir Path dir)
      throws InterruptedException {
    AtomicInteger calls = new AtomicInteger();
    java.util.concurrent.atomic.AtomicBoolean running =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    com.zw3rk.bean.consensus.SlotClock slotClock =
        new com.zw3rk.bean.consensus.SlotClock(Instant.now(), java.time.Duration.ofSeconds(1));
    java.util.function.BooleanSupplier throwingMayForge =
        () -> {
          if (calls.incrementAndGet() >= 50) {
            running.set(false);
          }
          throw new IllegalStateException("simulated transient collaborator failure");
        };

    Thread producerThread =
        ProducerService.runConsolidated(
            List.of(),
            "preview",
            slotClock,
            throwingMayForge,
            null,
            false,
            0L,
            new com.zw3rk.bean.node.LatencyStats(),
            dir.resolve("forge-metrics.csv"),
            10,
            com.zw3rk.bean.ledger.conway.ConwayProtocolParams.MAX_BLOCK_BODY_SIZE,
            null,
            running::get,
            null);
    try {
      Thread.sleep(100);
    } finally {
      running.set(false);
      producerThread.interrupt();
      producerThread.join(2_000);
    }

    assertTrue(
        calls.get() <= 3,
        "runConsolidated must sleep after a RuntimeException instead of hot-spinning in the same"
            + " slot; saw "
            + calls.get()
            + " iterations in 100ms");
  }
}
