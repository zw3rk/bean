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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.WithdrawalDelta;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The reward-account withdrawal ledger ({@link WithdrawalTracker}) fed by the provider's ordered
 * neutral deltas. Synthetic ground truth fixes each delta's coin, so the expected cumulative total
 * per account is hand-computable and asserted without any oracle.
 */
final class WithdrawalTrackerTest {

  private final Credential credA = new Credential(false, Fixtures.hash28(0x01));
  private final Credential credB = new Credential(true, Fixtures.hash28(0x02));
  private final Credential credUnknown = new Credential(false, Fixtures.hash28(0x03));

  private static WithdrawalDelta delta(Credential credential, long coin) {
    return new WithdrawalDelta(credential, coin);
  }

  // -------------------------------------------------------------------- positive

  @Test
  void accumulatesWithdrawalsPerAccount() {
    WithdrawalTracker t = new WithdrawalTracker();
    // Block 1: A withdraws 5M, B withdraws 3M.
    t.apply(Fixtures.point(100, 0x11), List.of(delta(credA, 5_000_000L), delta(credB, 3_000_000L)));
    // Block 2: A withdraws a further 2M.
    t.apply(Fixtures.point(200, 0x22), List.of(delta(credA, 2_000_000L)));

    assertEquals(7_000_000L, t.withdrawnBy(credA)); // 5M + 2M
    assertEquals(3_000_000L, t.withdrawnBy(credB));
    assertEquals(2, t.accountCount());
  }

  @Test
  void multipleWithdrawalsToSameAccountInOneBlockSum() {
    WithdrawalTracker t = new WithdrawalTracker();
    // Two txs in the same block both withdraw from A (10M then 1M).
    t.apply(
        Fixtures.point(100, 0x11), List.of(delta(credA, 10_000_000L), delta(credA, 1_000_000L)));
    assertEquals(11_000_000L, t.withdrawnBy(credA));
  }

  // -------------------------------------------------------------------- negative

  @Test
  void accountWithNoWithdrawalsIsZero() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(Fixtures.point(100, 0x11), List.of(delta(credA, 5_000_000L)));
    assertEquals(0L, t.withdrawnBy(credUnknown)); // never withdrew
    assertTrue(t.tip().isPresent());
  }

  @Test
  void providerBlockWithNoValidWithdrawalDeltasCountsNothing() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(Fixtures.point(100, 0x11), List.of());
    assertEquals(0L, t.withdrawnBy(credA));
  }

  // -------------------------------------------------------------------- rollback

  @Test
  void rollbackRevertsWithdrawalsAndOriginClears() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(Fixtures.point(100, 0x11), List.of(delta(credA, 5_000_000L)));
    t.apply(Fixtures.point(200, 0x22), List.of(delta(credA, 2_000_000L), delta(credB, 4_000_000L)));
    assertEquals(7_000_000L, t.withdrawnBy(credA));
    assertEquals(4_000_000L, t.withdrawnBy(credB));

    // Roll back block 2: A is back to 5M, B (first seen in block 2) is cleared to 0.
    t.rollbackTo(Fixtures.point(100, 0x11));
    assertEquals(5_000_000L, t.withdrawnBy(credA));
    assertEquals(0L, t.withdrawnBy(credB));

    // Roll all the way to origin: every total clears.
    t.rollbackToOrigin();
    assertEquals(0L, t.withdrawnBy(credA));
    assertEquals(0, t.accountCount());
    assertTrue(t.tip().isEmpty());
  }

  @Test
  void restartCountsOnlyTheTailActuallyReplayedAfterBootstrap() {
    WithdrawalTracker priorProcess = new WithdrawalTracker();
    priorProcess.apply(Fixtures.point(100, 0x11), List.of(delta(credA, 5_000_000L)));
    assertEquals(5_000_000L, priorProcess.withdrawnBy(credA));

    // Totals are deliberately absent from every provider/bean checkpoint. A restart creates a
    // fresh tracker and observes only the post-bootstrap tail that this process actually replays.
    WithdrawalTracker restarted = new WithdrawalTracker();
    restarted.apply(Fixtures.point(200, 0x22), List.of(delta(credA, 2_000_000L)));
    assertEquals(2_000_000L, restarted.withdrawnBy(credA));
    assertEquals(1, restarted.accountCount());
  }
}
