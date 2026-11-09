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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ZD128: the relaxed to full upgrade ({@link Mempool#setFullValidation}) re-adds every survivor,
 * and that re-add re-stamped the #135 TTL first-admission slot to "now". A transaction admitted at
 * slot 0 therefore got a fresh {@code maxAgeSlots} window at the upgrade, doubling the bound.
 * {@code revalidate(Map)} already restores the original stamp; the upgrade now does too.
 */
final class Regression_zd128_upgrade_keeps_first_admission_stamp {

  private static final long WINDOW = 100;

  /** A relaxed pool holding one transfer admitted at slot 0, upgraded to full at slot 90. */
  private static Mempool upgradedAtSlot90() {
    Transaction.Input in = Phase2AdmitFixture.input(0x61, 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(in, UtxoEntry.ofCoin(2_000_000L));
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxAgeSlots(WINDOW);
    mempool.setCurrentSlot(0);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(Phase2AdmitFixture.transferTx(in, 2_000_000L)),
        "fixture: admitted by the relaxed pool at slot 0");
    mempool.setCurrentSlot(90);
    mempool.setFullValidation(base, Phase2AdmitFixture.FREE, -1);
    assertEquals(1, mempool.size(), "fixture: the transfer survives the upgrade");
    return mempool;
  }

  @Test
  @DisplayName("(-) the TTL runs from the FIRST admission, not from the upgrade")
  void theSurvivorAgesOutWindowSlotsAfterItsFirstAdmission() {
    Mempool mempool = upgradedAtSlot90();
    mempool.setCurrentSlot(150); // 150 - 0 > 100, but only 60 slots after the upgrade
    mempool.revalidate();
    assertEquals(0, mempool.size(), "older than the window since first admission: dropped");
  }

  @Test
  @DisplayName("(+) a survivor still inside the window of its first admission is kept")
  void theSurvivorInsideTheWindowIsKept() {
    Mempool mempool = upgradedAtSlot90();
    mempool.setCurrentSlot(99); // 99 - 0 <= 100
    mempool.revalidate();
    assertEquals(1, mempool.size(), "inside the window: kept");
  }
}
