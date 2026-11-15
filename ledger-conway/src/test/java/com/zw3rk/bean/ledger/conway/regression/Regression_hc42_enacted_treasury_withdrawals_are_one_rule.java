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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HC42 — the Conway-order enacted-withdrawal path ({@code applyEnactedTreasuryWithdrawals}) is the
 * same rule as the Dijkstra-order one ({@code applyEnactedWithdrawals}): upstream has one {@code
 * applyEnactedWithdrawals} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:213-246}) that pays each registered
 * account and debits the treasury by exactly what it paid; an unclaimed withdrawal never leaves the
 * treasury.
 *
 * <p>Before the fix the Conway path debited the whole total first, so it (a) ignored {@code
 * strictTreasury} and threw on any drift, even for a withdrawal whose targets are all unregistered
 * (upstream moves nothing then), and (b) silently did nothing for a total above {@code 2^63}.
 */
final class Regression_hc42_enacted_treasury_withdrawals_are_one_rule {

  private static Credential cred(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return Credential.keyHash(h);
  }

  private static byte[] rewardAccount(int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static LedgerState ledger(long treasury, Credential... registered) {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(treasury, 0L, 0L));
    ls.seedRegisteredStake(Set.of(registered));
    return ls;
  }

  @Test
  void aDriftedTreasuryFloorsAndPaysOnTheLenientLedgerLikeTheSibling() {
    // (−) before: IllegalStateException regardless of strictTreasury.
    LedgerState conway = ledger(100L, cred(0x21));
    conway.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x21)), List.of(300L));

    LedgerState dijkstra = ledger(100L, cred(0x21));
    dijkstra.applyEnactedWithdrawals(java.util.Map.of(cred(0x21), 300L));

    assertEquals(0L, conway.pots().orElseThrow().treasury(), "floored at 0, as the sibling does");
    assertEquals(300L, conway.rewardBalanceOf(cred(0x21)), "the registered target is paid");
    assertEquals(dijkstra.pots(), conway.pots(), "one rule: both paths leave the same pots");
    assertEquals(dijkstra.rewardBalanceOf(cred(0x21)), conway.rewardBalanceOf(cred(0x21)));
  }

  @Test
  void aDriftedTreasuryFailsTheStrictLedger() {
    // (+) control: strictTreasury still fails closed on a debit the treasury cannot cover.
    LedgerState ls = ledger(100L, cred(0x22));
    ls.setStrictTreasury(true);
    assertThrows(
        IllegalStateException.class,
        () -> ls.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x22)), List.of(300L)));
  }

  @Test
  void anUnclaimedWithdrawalAboveTheTreasuryMovesNothingEvenWhenStrict() {
    // (−) before: the total was debited first, so this threw although upstream debits only what
    // it pays (here nothing: the target is not registered).
    LedgerState ls = ledger(100L);
    ls.setStrictTreasury(true);
    ls.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x23)), List.of(300L));
    assertEquals(100L, ls.pots().orElseThrow().treasury(), "unclaimed: it never left the treasury");
  }

  @Test
  void aTotalAboveTwoToTheSixtyThreeFailsClosedInsteadOfDoingNothing() {
    // (−) before: a silent no-op (no debit, no credit). RATIFY bounds every enacted withdrawal by
    // the treasury (Ratify.hs:292-295), so such a total is a broken input: fail, move nothing.
    LedgerState ls = ledger(1_000L, cred(0x24));
    byte[] acct = rewardAccount(0x24);
    assertThrows(
        RuntimeException.class,
        () ->
            ls.applyEnactedTreasuryWithdrawals(
                List.of(acct, acct.clone()), List.of(Long.MAX_VALUE, Long.MAX_VALUE)));
    assertEquals(1_000L, ls.pots().orElseThrow().treasury(), "nothing moved before the failure");
    assertEquals(0L, ls.rewardBalanceOf(cred(0x24)));
  }

  @Test
  void aCoveredWithdrawalPaysAndDebits() {
    // (+) control: the ordinary case is unchanged.
    LedgerState ls = ledger(1_000L, cred(0x25));
    ls.applyEnactedTreasuryWithdrawals(
        List.of(rewardAccount(0x25), rewardAccount(0x26)), List.of(400L, 50L));
    assertEquals(600L, ls.pots().orElseThrow().treasury(), "only the registered 400 leaves");
    assertEquals(400L, ls.rewardBalanceOf(cred(0x25)));
    assertEquals(0L, ls.rewardBalanceOf(cred(0x26)));
  }
}
