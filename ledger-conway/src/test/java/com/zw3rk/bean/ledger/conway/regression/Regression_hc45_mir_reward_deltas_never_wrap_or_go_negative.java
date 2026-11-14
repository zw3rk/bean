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
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC45 — {@code applyMir}'s reward-delta arm summed the signed deltas in a plain {@code long} and
 * applied a negative delta without a floor. Upstream's DELEG (cardano-ledger {@code a8202cd7f3},
 * {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:374-400, 447-463}) keeps every
 * credential's accumulated MIR non-negative ({@code MIRProducesNegativeUpdate} / {@code
 * MIRNegativesNotCurrentlyAllowed}) and the total within the pot, in unbounded {@code Coin}. Bean
 * credits a MIR when it is folded rather than at the boundary (the documented timing residual), so
 * a later negative delta can meet a balance already spent; it must not drive the balance below
 * zero, and the source pot moves by exactly what the accounts gained or lost.
 */
final class Regression_hc45_mir_reward_deltas_never_wrap_or_go_negative {

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }

  private static LedgerState ledger() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000L, 10_000L, 0L));
    return ls;
  }

  @Test
  void aNegativeDeltaBeyondTheBalanceFloorsAtZeroAndThePotMovesByWhatWasTaken() {
    // (−) before: the balance became -20 and the reserves gained the whole 30.
    LedgerState ls = ledger();
    ls.seedRewards(Map.of(key(0x61), 10L));
    ls.applyMir(MirMove.toRewards(true, Map.of(key(0x61), -30L)));
    assertEquals(0L, ls.rewardBalanceOf(key(0x61)), "never below zero");
    assertEquals(10_010L, ls.pots().orElseThrow().reserves(), "only the 10 taken returns");
  }

  @Test
  void anOverflowingDeltaSumFailsClosedBeforeAnythingMoves() {
    // (−) before: MAX + MAX wrapped to -2, so the reserves GREW by 2 while both accounts were
    // credited Long.MAX_VALUE.
    LedgerState ls = ledger();
    Map<Credential, Long> deltas = new LinkedHashMap<>();
    deltas.put(key(0x62), Long.MAX_VALUE);
    deltas.put(key(0x63), Long.MAX_VALUE);
    assertThrows(ArithmeticException.class, () -> ls.applyMir(MirMove.toRewards(true, deltas)));
    assertEquals(new Pots(1_000L, 10_000L, 0L), ls.pots().orElseThrow(), "pots untouched");
    assertEquals(0L, ls.rewardBalanceOf(key(0x62)), "no account credited");
    assertEquals(0L, ls.rewardBalanceOf(key(0x63)), "no account credited");
  }

  @Test
  void aPositiveThenNegativeSequenceWithinTheBalanceIsExact() {
    // (+) control: +100 then -30 from the treasury leaves 70 and debits the treasury by 70.
    LedgerState ls = ledger();
    ls.applyMir(MirMove.toRewards(false, Map.of(key(0x64), 100L)));
    ls.applyMir(MirMove.toRewards(false, Map.of(key(0x64), -30L)));
    assertEquals(70L, ls.rewardBalanceOf(key(0x64)));
    assertEquals(930L, ls.pots().orElseThrow().treasury());
  }
}
