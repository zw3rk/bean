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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction.Withdrawal;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The reward-account withdrawal ledger ({@link WithdrawalTracker}). Synthetic ground truth: each
 * withdrawal's coin is fixed by construction, so the expected cumulative total per account is
 * hand-computable and asserted without any oracle.
 */
final class WithdrawalTrackerTest {

  // Reward accounts (29-byte header ‖ 28-byte stake credential hash) and their credential keys.
  private final byte[] acctA = Fixtures.rewardAccount(0x01);
  private final byte[] acctB = Fixtures.rewardAccount(0x02);
  private final Credential credA = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential credB = Credential.keyHash(Fixtures.hash28(0x02));
  private final Credential credUnknown = Credential.keyHash(Fixtures.hash28(0x03));

  private static Withdrawal w(byte[] account, long coin) {
    return new Withdrawal(account, coin);
  }

  /** A block whose single tx withdraws {@code entries}. */
  private static IngestBlock block(long slot, int hash, long blockNo, Withdrawal... entries) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(Fixtures.btx(Fixtures.txWithdraw(hash, List.of(entries)))));
  }

  // -------------------------------------------------------------------- positive

  @Test
  void accumulatesWithdrawalsPerAccount() {
    WithdrawalTracker t = new WithdrawalTracker();
    // Block 1: A withdraws 5M, B withdraws 3M.
    t.apply(block(100, 0x11, 1, w(acctA, 5_000_000L), w(acctB, 3_000_000L)));
    // Block 2: A withdraws a further 2M.
    t.apply(block(200, 0x22, 2, w(acctA, 2_000_000L)));

    assertEquals(7_000_000L, t.withdrawnBy(credA)); // 5M + 2M
    assertEquals(3_000_000L, t.withdrawnBy(credB));
    assertEquals(2, t.accountCount());
  }

  @Test
  void multipleWithdrawalsToSameAccountInOneBlockSum() {
    WithdrawalTracker t = new WithdrawalTracker();
    // Two txs in the same block both withdraw from A (10M then 1M).
    t.apply(
        new IngestBlock(
            Fixtures.point(100, 0x11),
            1,
            List.of(
                Fixtures.btx(Fixtures.txWithdraw(0x11, List.of(w(acctA, 10_000_000L)))),
                Fixtures.btx(Fixtures.txWithdraw(0x12, List.of(w(acctA, 1_000_000L)))))));
    assertEquals(11_000_000L, t.withdrawnBy(credA));
  }

  // -------------------------------------------------------------------- negative

  @Test
  void accountWithNoWithdrawalsIsZero() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(block(100, 0x11, 1, w(acctA, 5_000_000L)));
    assertEquals(0L, t.withdrawnBy(credUnknown)); // never withdrew
    assertTrue(t.tip().isPresent());
  }

  @Test
  void invalidTransactionWithdrawalsAreNotCounted() {
    WithdrawalTracker t = new WithdrawalTracker();
    BlockTransaction invalid =
        Fixtures.btx(
            Fixtures.txWithdraw(0x11, List.of(w(acctA, 5_000_000L))),
            Fixtures.emptyWits(),
            null,
            false);
    t.apply(new IngestBlock(Fixtures.point(100, 0x11), 1, List.of(invalid)));
    assertEquals(0L, t.withdrawnBy(credA)); // phase-2-failed tx withdraws nothing
  }

  // -------------------------------------------------------------------- rollback

  @Test
  void rollbackRevertsWithdrawalsAndOriginClears() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(block(100, 0x11, 1, w(acctA, 5_000_000L)));
    t.apply(block(200, 0x22, 2, w(acctA, 2_000_000L), w(acctB, 4_000_000L)));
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
}
