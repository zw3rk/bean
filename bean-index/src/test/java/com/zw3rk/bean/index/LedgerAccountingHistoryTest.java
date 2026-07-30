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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.PotsView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The bounded per-epoch retention store: records/overwrites settled-epoch snapshots +
 * per-credential reward deltas, serves them back by epoch and by account, and evicts beyond the
 * configured bound.
 */
final class LedgerAccountingHistoryTest {

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return new Credential(false, h);
  }

  private static EpochHistory epoch(long e, long activeStake, int pools, long rewardsPaid) {
    return new EpochHistory(
        e,
        new PotsView(100 * e, 200 * e, 7 * e),
        activeStake,
        pools,
        rewardsPaid,
        Map.of("aa", activeStake),
        Map.of("aa", 3L));
  }

  @Test
  void recordsAndServesByEpoch() {
    LedgerAccountingHistory h = new LedgerAccountingHistory(8);
    assertTrue(h.isEmpty());
    h.record(epoch(300, 5_000L, 2, 111L), Map.of(key(0x11), 40L, key(0x22), 2L));

    assertEquals(1, h.size());
    assertTrue(h.contains(300));
    EpochHistory got = h.epoch(300).orElseThrow();
    assertEquals(5_000L, got.totalActiveStake());
    assertEquals(2, got.poolCount());
    assertEquals(111L, got.rewardsPaid());
    assertEquals(3L, got.blockCount()); // Σ blocksPerPool
    assertEquals(7 * 300L, got.fees());
    assertEquals(300L, h.latestEpoch().orElseThrow());
    assertEquals(300L, h.earliestEpoch().orElseThrow());
  }

  @Test
  void servesPerCredentialRewardDeltasAndHistory() {
    LedgerAccountingHistory h = new LedgerAccountingHistory(8);
    h.record(epoch(300, 5_000L, 2, 42L), Map.of(key(0x11), 40L, key(0x22), 2L));
    h.record(epoch(301, 6_000L, 2, 50L), Map.of(key(0x11), 50L));

    // rewardAt: exact per-epoch credit for a credential.
    assertEquals(40L, h.rewardAt(300, key(0x11)));
    assertEquals(50L, h.rewardAt(301, key(0x11)));
    assertEquals(2L, h.rewardAt(300, key(0x22)));
    assertEquals(0L, h.rewardAt(301, key(0x22))); // earned nothing in 301
    assertEquals(0L, h.rewardAt(999, key(0x11))); // no such epoch

    // rewardHistoryOf: ascending, one point per retained epoch (0 where the account earned
    // nothing).
    List<LedgerAccountingHistory.EpochReward> hist = h.rewardHistoryOf(key(0x22));
    assertEquals(2, hist.size());
    assertEquals(300L, hist.get(0).epoch());
    assertEquals(2L, hist.get(0).reward());
    assertEquals(301L, hist.get(1).epoch());
    assertEquals(0L, hist.get(1).reward());
  }

  @Test
  void lastWriteWinsOnReCrossing() {
    // A rollback into an epoch then a re-crossing overwrites its retained snapshot (no journal).
    LedgerAccountingHistory h = new LedgerAccountingHistory(8);
    h.record(epoch(300, 5_000L, 2, 10L), Map.of(key(0x11), 40L));
    h.record(epoch(300, 9_999L, 3, 77L), Map.of(key(0x11), 88L)); // re-cross, different content
    assertEquals(1, h.size());
    assertEquals(9_999L, h.epoch(300).orElseThrow().totalActiveStake());
    assertEquals(88L, h.rewardAt(300, key(0x11)));
  }

  @Test
  void evictsOldestBeyondTheBound() {
    LedgerAccountingHistory h = new LedgerAccountingHistory(3);
    for (long e = 300; e <= 305; e++) {
      h.record(epoch(e, 1_000L + e, 1, e), Map.of(key(0x11), e));
    }
    // Only the newest 3 (303,304,305) survive; the oldest were evicted.
    assertEquals(3, h.size());
    assertFalse(h.contains(302));
    assertTrue(h.contains(303));
    assertTrue(h.contains(305));
    assertEquals(303L, h.earliestEpoch().orElseThrow());
    assertEquals(305L, h.latestEpoch().orElseThrow());
  }

  @Test
  void rewardDeltaWindowIsShallowerThanTheAggregateWindow() {
    // Aggregates kept for 5 epochs, per-credential reward deltas only for the last 2.
    LedgerAccountingHistory h = new LedgerAccountingHistory(5, 2);
    for (long e = 300; e <= 304; e++) {
      h.record(epoch(e, 1_000L, 1, e), Map.of(key(0x11), e));
    }
    // All 5 aggregate snapshots survive; the reward deltas only for 303, 304.
    assertEquals(5, h.size());
    assertTrue(h.contains(300));
    assertEquals(1_000L, h.epoch(300).orElseThrow().totalActiveStake());
    assertEquals(
        0L, h.rewardAt(300, key(0x11)), "reward deltas for 300 fell out of the shallow window");
    assertEquals(0L, h.rewardAt(302, key(0x11)));
    assertEquals(303L, h.rewardAt(303, key(0x11)));
    assertEquals(304L, h.rewardAt(304, key(0x11)));
    // rewardHistoryOf spans only the reward-delta window (2 epochs), not all 5 aggregates.
    assertEquals(2, h.rewardHistoryOf(key(0x11)).size());
  }

  @Test
  void rewardEpochsBoundIsClampedToTheAggregateBound() {
    LedgerAccountingHistory h = new LedgerAccountingHistory(3, 10);
    assertEquals(3, h.maxEpochs());
    assertEquals(3, h.maxRewardEpochs(), "reward window clamped to the aggregate window");
  }

  @Test
  void rejectsNonPositiveBoundAndUnknownReads() {
    assertThrows(IllegalArgumentException.class, () -> new LedgerAccountingHistory(0));
    assertThrows(IllegalArgumentException.class, () -> new LedgerAccountingHistory(-1));
    assertThrows(IllegalArgumentException.class, () -> new LedgerAccountingHistory(5, 0));

    LedgerAccountingHistory empty = new LedgerAccountingHistory();
    assertEquals(LedgerAccountingHistory.DEFAULT_MAX_EPOCHS, empty.maxEpochs());
    assertEquals(LedgerAccountingHistory.DEFAULT_MAX_REWARD_EPOCHS, empty.maxRewardEpochs());
    assertTrue(empty.isEmpty());
    assertTrue(empty.epoch(300).isEmpty());
    assertTrue(empty.earliestEpoch().isEmpty());
    assertTrue(empty.latestEpoch().isEmpty());
    assertTrue(empty.rewardHistoryOf(key(0x11)).isEmpty());
    assertEquals(0L, empty.rewardAt(300, key(0x11)));
  }
}
