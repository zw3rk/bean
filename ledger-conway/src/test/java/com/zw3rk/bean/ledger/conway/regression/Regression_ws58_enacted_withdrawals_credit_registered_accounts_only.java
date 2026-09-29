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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS58 item 1, at the ledger: {@code applyEnactedWithdrawals} as upstream's EPOCH has it
 * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:213-246}): a registered account
 * is credited and the treasury debited by what was credited; an unregistered account's withdrawal
 * never leaves the treasury.
 */
final class Regression_ws58_enacted_withdrawals_credit_registered_accounts_only {

  private static final Credential REGISTERED = Credential.keyHash(filled(0x11));
  private static final Credential UNREGISTERED = Credential.keyHash(filled(0x22));

  private static byte[] filled(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  private static LedgerState sigma(long treasury) {
    LedgerState s = new LedgerState();
    s.seedRegisteredStake(List.of(REGISTERED));
    s.seedPots(new Pots(treasury, 7L, 3L));
    s.enableJournal(10);
    s.beginBlock(point(1));
    s.commitBlock();
    return s;
  }

  private static Map<Credential, Long> withdrawals() {
    Map<Credential, Long> w = new LinkedHashMap<>();
    w.put(REGISTERED, 100L);
    w.put(UNREGISTERED, 50L);
    return w;
  }

  @Test
  void theRegisteredAccountIsCreditedAndTheTreasuryDebitedByThatOnly() {
    LedgerState s = sigma(1_000L);
    s.beginBlock(point(2));
    s.applyEnactedWithdrawals(withdrawals());
    s.commitBlock();
    assertEquals(100L, s.rewardBalanceOf(REGISTERED));
    assertEquals(0L, s.rewardBalanceOf(UNREGISTERED), "unclaimed: nothing credited");
    assertFalse(s.snapshot().rewardBalances().containsKey(UNREGISTERED));
    assertEquals(new Pots(900L, 7L, 3L), s.pots().orElseThrow(), "only the credited 100 leaves");

    s.rollbackTo(point(1));
    assertEquals(0L, s.rewardBalanceOf(REGISTERED), "the boundary's frame undoes the credit");
    assertEquals(new Pots(1_000L, 7L, 3L), s.pots().orElseThrow(), "and the debit");
  }

  @Test
  void nothingEnactedMovesNothing() {
    LedgerState s = sigma(1_000L);
    s.beginBlock(point(2));
    s.applyEnactedWithdrawals(Map.of());
    s.applyEnactedWithdrawals(Map.of(UNREGISTERED, 50L));
    s.commitBlock();
    assertEquals(new Pots(1_000L, 7L, 3L), s.pots().orElseThrow());
    assertEquals(0L, s.rewardBalanceOf(REGISTERED));
  }

  @Test
  void aTreasuryThatHasDriftedBelowTheWithdrawalIsFlooredNotNegative() {
    LedgerState s = sigma(30L);
    s.beginBlock(point(2));
    s.applyEnactedWithdrawals(withdrawals());
    s.commitBlock();
    assertEquals(100L, s.rewardBalanceOf(REGISTERED), "upstream credits the account regardless");
    assertEquals(0L, s.pots().orElseThrow().treasury(), "a checkpoint cannot hold a negative pot");
  }
}
