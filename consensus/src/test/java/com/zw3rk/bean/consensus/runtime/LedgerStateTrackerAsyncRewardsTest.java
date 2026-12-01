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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.BoundaryViewHandle;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P2-A, the async epoch-reward precomputation: {@link LedgerStateTracker} arms a background {@link
 * RewardsCalculator#compute} once the epoch's reward pulser has started, then consumes it at the
 * boundary instead of pausing the fold (and the {@link #tickedView} dry run) on a synchronous
 * computation. Every test pins the same contract: the cache path is bit-for-bit the synchronous
 * path (same pure function over matched inputs), rollback and mutation invalidate it, and an
 * epoch with no pulser never arms it (HC18).
 *
 * <p>The oracle throughout is a bare {@link LedgerState} with identical seeds that computes and
 * ticks synchronously — no tracker, no cache — so equality proves the precomputation changed
 * nothing but the timing.
 */
final class LedgerStateTrackerAsyncRewardsTest {

  private static final long FEES = 1_000_000L;
  private static final long RESERVES = 10_000_000_000_000L;
  private static final long DELEGATOR_STAKE = 1_000_000_000_000L;
  private static final long SLOT_COEFF_INV = 20L;
  private static final long EPOCH_LENGTH = 86_400L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long WINDOW =
      RewardsCalculator.randomnessStabilisationWindow(432, Ratio.of(1, 20));

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final Credential OPERATOR = Credential.keyHash(filled(28, 0x99));
  private static final Credential DELEGATOR = Credential.keyHash(filled(28, 0x11));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The reward-bearing σ of epoch 0: one pool, one delegator, frozen params, blocks made. */
  private static LedgerState newSeededState() {
    PoolParameters params =
        new PoolParameters(0L, 340_000_000L, Ratio.of(0, 1), OPERATOR, List.of());
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(DELEGATOR, DELEGATOR_STAKE),
            Map.of(DELEGATOR, POOL),
            null,
            Map.of(POOL_HEX, params));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(empty, empty, go, 0L);
    ls.seedPots(new Pots(0L, RESERVES, FEES));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(Map.of(POOL_HEX, params));
    ls.seedRegisteredStake(List.of(OPERATOR, DELEGATOR));
    ls.seedBlocksPrevEpoch(Map.of(POOL_HEX, 10L));
    return ls;
  }

  private static LedgerStateTracker newTracker(boolean windowWired) {
    LedgerStateTracker tracker =
        new LedgerStateTracker(
            newSeededState(),
            EpochSchedule.forNetwork("preview"),
            SLOT_COEFF_INV,
            EPOCH_LENGTH,
            MAX_SUPPLY);
    if (windowWired) {
      tracker.setRandomnessStabilisationWindow(WINDOW);
    }
    return tracker;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0x7F)));
  }

  private static void block(LedgerStateTracker tracker, long slot) {
    tracker.applyBlock(point(slot), conwayBlock());
  }

  /**
   * The fully synchronous oracle for a tracker that is about to cross one boundary: identical
   * seeds, the tracker's per-epoch block counts, then compute + tick with no cache in between.
   */
  private static LedgerState synchronousOracleAfterOneTick(
      LedgerStateTracker tracker, RewardsCalculator.Result[] expectedOut) {
    LedgerState oracle = newSeededState();
    oracle.seedBlocksThisEpoch(tracker.ledgerState().blocksThisEpoch());
    RewardsCalculator.Result expected =
        oracle
            .computeRewardUpdate(SLOT_COEFF_INV, EPOCH_LENGTH, MAX_SUPPLY)
            .orElseThrow();
    oracle.tickEpoch(expected);
    expectedOut[0] = expected;
    return oracle;
  }

  private static void assertSameLedgerState(LedgerState expected, LedgerStateTracker actual) {
    assertEquals(expected.pots().orElseThrow(), actual.ledgerState().pots().orElseThrow());
    assertEquals(
        expected.lookup(List.of(OPERATOR, DELEGATOR)).registeredBalances(),
        actual.ledgerState().lookup(List.of(OPERATOR, DELEGATOR)).registeredBalances());
    assertEquals(expected.currentEpoch(), actual.ledgerState().currentEpoch());
  }

  @Test
  void precomputedRewardsMatchSynchronousBitForBitAndReuseAcrossTickedViewAndApply() {
    LedgerStateTracker tracker = newTracker(true);
    block(tracker, 100L);
    assertFalse(
        tracker.hasPrecomputedRewardsForEpoch(0L), "inside the window: nothing armed (HC18)");
    LedgerPoint parent = point(WINDOW + 1L);
    tracker.applyBlock(parent, conwayBlock());
    assertTrue(
        tracker.hasPrecomputedRewardsForEpoch(0L), "past the window: the pulser started, armed");

    RewardsCalculator.Result[] expected = new RewardsCalculator.Result[1];
    LedgerState oracle = synchronousOracleAfterOneTick(tracker, expected);

    TickedLedgerView.Request request =
        new TickedLedgerView.Request(
            EPOCH_LENGTH + 5L, false, List.of(), List.of(), List.of(), List.of());
    tracker.tickedView(request).orElseThrow();
    assertEquals(1L, tracker.precomputedRewardHits(), "the dry run consumes the cache");
    assertTrue(
        tracker.hasPrecomputedRewardsForEpoch(0L),
        "the dry run keeps the slot armed for the live fold");

    tracker.applyBlock(point(EPOCH_LENGTH + 5L), conwayBlock());
    assertEquals(2L, tracker.precomputedRewardHits(), "the live fold reuses the same future");
    assertEquals(0L, tracker.precomputedRewardMisses());
    assertFalse(
        tracker.hasPrecomputedRewardsForEpoch(0L), "the live consume evicts the 80-180 MB map");
    assertEquals(1L, tracker.ledgerState().currentEpoch());

    BoundaryViewHandle handle = tracker.boundaryView(1L, parent).orElseThrow();
    assertEquals(
        expected[0].rewards(),
        handle.updateRewards(),
        "the cached update is bit-for-bit the synchronous one");
    assertSameLedgerState(oracle, tracker);
  }

  @Test
  void unpulsedEpochBeforeRandomnessWindowDoesNotPrecomputeOrApply() {
    LedgerStateTracker tracker = newTracker(true);
    block(tracker, 100L);
    block(tracker, WINDOW);
    assertFalse(
        tracker.hasPrecomputedRewardsForEpoch(0L),
        "the last block is at firstSlot + window: RewardsTooEarly, nothing armed");
    block(tracker, EPOCH_LENGTH + 5L);

    Pots pots = tracker.ledgerState().pots().orElseThrow();
    assertEquals(1L, tracker.ledgerState().currentEpoch());
    assertEquals(FEES, pots.fees(), "no update: the fee pot is not consumed");
    assertEquals(RESERVES, pots.reserves(), "no update: no monetary expansion");
    assertEquals(0L, pots.treasury(), "no update: nothing reaches the treasury");
    assertEquals(0L, tracker.precomputedRewardHits());
    assertEquals(0L, tracker.precomputedRewardMisses());
    assertFalse(tracker.hasPrecomputedRewardsForEpoch(0L));
    assertFalse(tracker.hasPrecomputedRewardsForEpoch(1L));
  }

  @Test
  void rollbackClearsPrecomputedRewardsAndFallsBackCleanly() {
    LedgerStateTracker tracker = newTracker(true);
    LedgerPoint first = point(100L);
    tracker.applyBlock(first, conwayBlock());
    LedgerPoint pastWindow = point(WINDOW + 1L);
    tracker.applyBlock(pastWindow, conwayBlock());
    LedgerPoint later = point(WINDOW + 2L);
    tracker.applyBlock(later, conwayBlock());
    assertTrue(tracker.hasPrecomputedRewardsForEpoch(0L));

    tracker.rollbackTo(pastWindow);
    assertFalse(
        tracker.hasPrecomputedRewardsForEpoch(0L), "rollback unconditionally clears the slot");
    assertEquals(0L, tracker.precomputedRewardHits());

    LedgerStateTracker reference = newTracker(true);
    reference.applyBlock(point(100L), conwayBlock());
    reference.applyBlock(point(WINDOW + 1L), conwayBlock());

    tracker.applyBlock(point(EPOCH_LENGTH + 5L), conwayBlock());
    reference.applyBlock(point(EPOCH_LENGTH + 5L), conwayBlock());

    assertEquals(0L, tracker.precomputedRewardHits(), "the cleared slot cannot hit");
    assertEquals(1L, tracker.precomputedRewardMisses(), "the crossing falls back to synchronous");
    assertEquals(1L, reference.precomputedRewardHits(), "the reference hits its own cache");
    assertEquals(1L, tracker.ledgerState().currentEpoch());
    assertSameLedgerState(reference.ledgerState(), tracker);
  }

  @Test
  void mutatedReservesInvalidatesPrecomputedRewards() {
    LedgerStateTracker tracker = newTracker(true);
    block(tracker, 100L);
    LedgerPoint parent = point(WINDOW + 1L);
    tracker.applyBlock(parent, conwayBlock());
    assertTrue(tracker.hasPrecomputedRewardsForEpoch(0L));

    Pots before = tracker.ledgerState().pots().orElseThrow();
    Pots mutated = new Pots(before.treasury(), before.reserves() - 1_000_000L, before.fees());
    tracker.ledgerState().restorePots(mutated, tracker.ledgerState().rewardFeeSnapshot());

    RewardsCalculator.Result[] expected = new RewardsCalculator.Result[1];
    LedgerState oracle = newSeededState();
    oracle.restorePots(mutated, oracle.rewardFeeSnapshot());
    oracle.seedBlocksThisEpoch(tracker.ledgerState().blocksThisEpoch());
    RewardsCalculator.Result update =
        oracle.computeRewardUpdate(SLOT_COEFF_INV, EPOCH_LENGTH, MAX_SUPPLY).orElseThrow();
    oracle.tickEpoch(update);
    expected[0] = update;

    tracker.applyBlock(point(EPOCH_LENGTH + 5L), conwayBlock());

    assertEquals(0L, tracker.precomputedRewardHits(), "the stale future is never consumed");
    assertEquals(1L, tracker.precomputedRewardMisses(), "the mismatch falls back to synchronous");
    assertFalse(tracker.hasPrecomputedRewardsForEpoch(0L));
    BoundaryViewHandle handle = tracker.boundaryView(1L, parent).orElseThrow();
    assertEquals(
        expected[0].rewards(),
        handle.updateRewards(),
        "the fallback computes the exact updated rewards");
    assertSameLedgerState(oracle, tracker);
  }

  @Test
  void multiEpochJumpUsesCacheForFirstBoundaryAndSynchronousForSubsequent() {
    LedgerStateTracker tracker = newTracker(false);
    block(tracker, 100L);
    assertTrue(
        tracker.hasPrecomputedRewardsForEpoch(0L), "unwired window: armed by the first block");
    block(tracker, 200L);
    assertTrue(tracker.hasPrecomputedRewardsForEpoch(0L), "identical inputs keep the first future");

    LedgerState oracle = newSeededState();
    oracle.seedBlocksThisEpoch(tracker.ledgerState().blocksThisEpoch());
    RewardsCalculator.Result first =
        oracle.computeRewardUpdate(SLOT_COEFF_INV, EPOCH_LENGTH, MAX_SUPPLY).orElseThrow();
    oracle.tickEpoch(first);
    RewardsCalculator.Result second =
        oracle.computeRewardUpdate(SLOT_COEFF_INV, EPOCH_LENGTH, MAX_SUPPLY).orElseThrow();
    oracle.tickEpoch(second);

    tracker.applyBlock(point(2L * EPOCH_LENGTH + 5L), conwayBlock());

    assertEquals(2L, tracker.ledgerState().currentEpoch());
    assertEquals(1L, tracker.precomputedRewardHits(), "the first boundary hits the cache");
    assertEquals(
        1L, tracker.precomputedRewardMisses(), "the second boundary computes synchronously");
    assertSameLedgerState(oracle, tracker);
  }

  /** A Conway block: {@code [7, [header, [], [], {}, []]]}. */
  private static byte[] conwayBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] header() {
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
}
